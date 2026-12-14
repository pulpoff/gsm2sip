package com.callagent.gateway.rtp

import android.util.Log
import com.callagent.gateway.RootShell
import java.io.DataInputStream
import java.io.EOFException

/**
 * Caller capture straight from an ALSA PCM over root, for HALs whose
 * AudioRecord route to the downlink is silent.
 *
 * On the Pixel 7 AudioPolicyManager always opens VOICE_DOWNLINK on the
 * "incall capture" mixPort, whose AoC stream reads exact zeros, while the
 * telephony-rx stream next to it carries the caller cleanly — but only the
 * framework's own call-audio patch can reach that one through the policy.
 * tinycap reaches it directly.
 *
 * Runs `tinycap --` under su and reads its raw stdout (S16LE mono at
 * [pcmRate]), low-passes and decimates it to [outRate], and hands out frames
 * through [read] under the [CaptureSource] contract.
 */
class RootPcmCapture(
    private val card: Int,
    private val device: Int,
    private val pcmRate: Int,
    private val outRate: Int,
    private val setupCmd: String,
    private val restoreCmd: String,
) : CaptureSource {

    init {
        require(outRate > 0 && pcmRate % outRate == 0) {
            "PCM rate $pcmRate is not a multiple of the capture rate $outRate"
        }
    }

    private val factor = pcmRate / outRate
    private val taps = lowPassTaps(factor)

    // Input samples as floats, with the previous frame's last taps.size-1
    // samples kept in front so the filter can run straight across the frame
    // boundary.  Sized on the first read, when the frame size is known.
    private var window = FloatArray(0)
    private var raw = ByteArray(0)

    @Volatile private var proc: Process? = null
    @Volatile private var input: DataInputStream? = null

    /** tinycap's own pid, once it has told us; 0 until then. */
    @Volatile private var pid = 0
    @Volatile private var closing = false
    private val released = java.util.concurrent.atomic.AtomicBoolean(false)

    /** The last few things tinycap or the shell said on stderr. */
    private val messages = ArrayDeque<String>()

    private val key = "$card:$device"

    override val name = "PCM$card:$device@${pcmRate / 1000}k"

    /**
     * Launch tinycap and wait for its first bytes.
     *
     * Returning only once audio has arrived is what makes a missing or
     * non-executable tinycap, or a denied su, fail here rather than on the
     * first read: su launches fine either way, so the launch alone proves
     * nothing.  Idempotent once running.
     */
    override fun start(): Boolean {
        if (proc != null) return true
        // One capture owns the PCM and its mixer route at a time.  The one
        // before us may still be letting go: give it a moment, since opening
        // the device under it fails, then take over the route.
        synchronized(LOCK) {
            owners[key]?.takeIf { it !== this }?.awaitExit(PREDECESSOR_WAIT_MS)
            owners[key] = this
        }
        try {
            val p = ProcessBuilder("su", "-c", command(setupCmd, card, device, pcmRate)).start()
            proc = p
            p.outputStream.close()
            Thread({ readStderr(p) }, "pcm-capture-stderr").start()
            val inp = DataInputStream(p.inputStream.buffered(pcmRate / 50 * 2 * 4))
            input = inp
            // One sample, discarded.  Blocks until tinycap writes or exits.
            inp.readFully(ByteArray(2))
            Log.i(TAG, "Started $name -> ${outRate}Hz (decimate x$factor, ${taps.size} taps, pid $pid)")
            return true
        } catch (e: Exception) {
            val why = if (e is EOFException) "exited before producing audio" else e.message
            // Wait a moment for stderr: the reason usually arrives just
            // after stdout closes.
            try { Thread.sleep(100) } catch (_: InterruptedException) {}
            Log.w(TAG, "Could not start $name: $why${recentMessages().let { if (it.isEmpty()) "" else " — $it" }}")
            // A failed start still ran the setup command and may have left a
            // process behind: undo both now rather than leaving the route on.
            release()
            return false
        }
    }

    /** What tinycap last said, for the log line that reports a failure. */
    fun recentMessages(): String = synchronized(messages) { messages.joinToString(" | ") }

    private fun readStderr(p: Process) {
        try {
            p.errorStream.bufferedReader().forEachLine { line ->
                if (line.startsWith(PID_TAG)) {
                    pid = line.removePrefix(PID_TAG).trim().toIntOrNull() ?: 0
                } else if (line.isNotBlank()) {
                    synchronized(messages) {
                        messages.addLast(line.trim())
                        while (messages.size > 6) messages.removeFirst()
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun awaitExit(ms: Long) {
        val p = proc ?: return
        try { p.waitFor(ms, java.util.concurrent.TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {}
    }

    override fun read(buf: ByteArray): Int {
        if (closing) return -1
        val inp = input ?: return -1
        val outSamples = buf.size / 2
        val inSamples = outSamples * factor
        val keep = taps.size - 1
        if (raw.size != inSamples * 2) {
            raw = ByteArray(inSamples * 2)
            window = FloatArray(keep + inSamples)
        }
        try {
            inp.readFully(raw)
        } catch (_: EOFException) {
            return -1
        } catch (e: Exception) {
            if (!closing) Log.w(TAG, "$name read failed: ${e.message}")
            return -1
        }

        // Carry the tail of the last frame, append this one as floats.
        System.arraycopy(window, inSamples, window, 0, keep)
        var w = keep
        var i = 0
        while (i < raw.size) {
            window[w++] = ((raw[i + 1].toInt() shl 8) or (raw[i].toInt() and 0xFF)).toFloat()
            i += 2
        }

        // One FIR evaluation per output sample, over a contiguous run of the
        // window: no ring buffer, no modulo, nothing data-dependent.
        var o = 0
        for (k in 0 until outSamples) {
            val base = k * factor
            var acc = 0f
            for (t in taps.indices) acc += taps[t] * window[base + t]
            val s = acc.toInt().coerceIn(-32768, 32767)
            buf[o++] = (s and 0xFF).toByte()
            buf[o++] = ((s shr 8) and 0xFF).toByte()
        }
        return o
    }

    /** Kill tinycap.  Also unblocks a [read] in progress. */
    /**
     * Ask tinycap to stop, without waiting for it.
     *
     * It gets SIGINT, which it handles by leaving its loop and closing the
     * PCM itself.  That matters on the Pixel 7: when tinycap is killed
     * outright (as destroying su used to do, and as closing our end of the
     * pipe does through SIGPIPE) the kernel closes the device on its behalf
     * with a fatal signal pending, the AoC driver's wait for the DSP to stop
     * the stream is interrupted ("fail to STOP stream", -EINTR), and the
     * in-call capture service is never freed — every later open fails until
     * the audio DSP is reset.
     *
     * A read in progress returns when tinycap exits and the pipe reaches
     * EOF.  If it has not exited shortly, it is killed the old way so the
     * reader can never hang.
     */
    override fun close() {
        if (closing) return
        closing = true
        val p = proc ?: return
        Thread({ stop(p) }, "pcm-capture-stop").start()
    }

    private fun stop(p: Process) {
        val id = pid
        if (id > 0) RootShell.exec("kill -INT $id 2>/dev/null; true")
        val exited = id > 0 && try {
            p.waitFor(GRACEFUL_EXIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) { false }
        if (!exited) {
            Log.w(TAG, "$name: tinycap (pid $id) did not stop on SIGINT — killing it")
            if (id > 0) RootShell.exec("kill -KILL $id 2>/dev/null; true")
            try { p.destroy() } catch (_: Exception) {}
        }
        try { input?.close() } catch (_: Exception) {}
    }

    /**
     * Wait for tinycap to be gone and undo [setupCmd].
     *
     * Only this capture's own process is signalled, by pid, and the mixer
     * route is restored only while this capture still owns it: a release
     * runs on a background thread and can finish after the next capture has
     * started, which a pattern-wide pkill and an unconditional restore would
     * have killed and un-routed.
     */
    override fun release() {
        if (!released.compareAndSet(false, true)) return
        val p = proc
        if (p != null) {
            if (!closing) {
                closing = true
                stop(p)
            } else {
                awaitExit(GRACEFUL_EXIT_MS + 1000)
            }
        }
        proc = null
        input = null
        synchronized(LOCK) {
            if (owners[key] === this) {
                owners.remove(key)
                if (restoreCmd.isNotEmpty()) RootShell.exec(restoreCmd)
            }
        }
    }

    companion object {
        private const val TAG = "RootPcmCapture"
        /** Where the Magisk module's service.sh installs it. */
        const val TINYCAP = "/data/local/tmp/tinycap"

        /** Marks the stderr line that carries tinycap's pid. */
        const val PID_TAG = "gsm2sip-pid:"

        /** How long tinycap gets to close the PCM after SIGINT. */
        private const val GRACEFUL_EXIT_MS = 1500L
        private const val PREDECESSOR_WAIT_MS = 2000L

        private val LOCK = Any()
        /** Which capture owns each "card:device" and its mixer route. */
        private val owners = HashMap<String, RootPcmCapture>()

        /**
         * The command line run under su.
         *
         * Nothing but tinycap may write to stdout: tinymix echoes the control
         * it set ("Incall Capture Stream0: DL", 27 bytes), and an odd byte
         * count ahead of the audio splits every sample across two — heard as
         * loud, heavily distorted capture.  So the setup command's output is
         * discarded and the pid goes to stderr.  `exec` keeps that pid: the
         * shell that printed it becomes tinycap, which is what lets [close]
         * signal exactly this process.  tinycap's own stderr is kept, so a
         * failed open says why.
         */
        internal fun command(setupCmd: String, card: Int, device: Int, pcmRate: Int): String = buildString {
            if (setupCmd.isNotEmpty()) append("{ ").append(setupCmd).append("; } >/dev/null 2>&1; ")
            append("echo $PID_TAG\$\$ >&2; ")
            append("exec $TINYCAP -- -D $card -d $device -c 1 -r $pcmRate -b 16")
        }

        /** Hamming-windowed sinc low-pass with its cutoff just under the
         *  output Nyquist, normalised to unity gain at DC. */
        private fun lowPassTaps(factor: Int): FloatArray {
            val n = 12 * factor + 1
            val fc = 0.45 / factor                 // cycles per input sample
            val mid = (n - 1) / 2.0
            val taps = DoubleArray(n) { k ->
                val x = k - mid
                val sinc = if (x == 0.0) 2 * fc else Math.sin(2 * Math.PI * fc * x) / (Math.PI * x)
                sinc * (0.54 - 0.46 * Math.cos(2 * Math.PI * k / (n - 1)))
            }
            val sum = taps.sum()
            return FloatArray(n) { (taps[it] / sum).toFloat() }
        }
    }
}
