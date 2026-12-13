package com.callagent.gateway

/**
 * Single-owner Samsung CVH1 call route. The flag cannot establish audio quality.
 */
internal class A10Bridge(private val inCall: () -> Boolean,
                         private val read: () -> String,
                         private val write: (String) -> Unit) {
    companion object {
        const val KEY = "g_call_forwarding_enable"
        const val PREFS = "a10_audio"
        const val PENDING = "restore_pending"
        fun matches(model: String, device: String, hardware: String, display: String) =
            model.equals("SM-A105FN", true) && device == "a10" &&
            hardware.equals("exynos7884b", true) && display == "RP1A.200720.012.A105FNXXS8CVH1"
    }
    private var owned = false
    @Synchronized fun open(): Boolean {
        if (owned) return false
        return try {
            if (!inCall() || read() != "$KEY=false") return false
            owned = true
            write("$KEY=true")
            if (read() == "$KEY=true" && inCall()) true else { close(); false }
        } catch (_: Exception) { close(); false }
    }
    @Synchronized fun healthy(): Boolean =
        try { owned && inCall() && read() == "$KEY=true" } catch (_: Exception) { false }

    @Synchronized fun close(): Boolean {
        if (!owned) return true
        repeat(3) {
            try {
                write("$KEY=false")
                if (read() == "$KEY=false") { owned = false; return true }
            } catch (_: Exception) { /* Report failure after bounded retries. */ }
        }
        return false
    }
}


/**
 * CVH1 can invalidate the input PCM during either route change. Keep the
 * recorder dormant until the switch completes. Serialize its nonblocking
 * reads with stop/release so the HAL never changes route under our reader.
 */
internal class A10CaptureGate(
    private val route: A10Bridge,
    private val stopped: () -> Boolean,
    private val startInput: () -> Boolean,
    private val releaseInput: () -> Unit,
    private val readInput: (ByteArray, Int) -> Int,
    private val media: A10Media? = null
) {
    private var started = false
    private var closed = false
    private var released = false

    @Synchronized fun start(): Boolean {
        if (closed || started) return false
        var ok = false
        try {
            if (!stopped() || !route.open() || !route.healthy()) return false
            if (!startInput() || !route.healthy()) return false
            started = true
            ok = true
            return true
        } finally {
            if (!ok) close()
        }
    }

    // Called only once both streams have advanced after the route switch.
    // Serialize the last readiness check and volume write with close().
    @Synchronized fun enableMedia(): Boolean {
        if (closed || !started || !route.healthy()) return false
        val ok = media?.activate() == true && route.healthy()
        if (!ok) close()
        return ok
    }

    @Synchronized fun read(frame: ByteArray, offset: Int): Int {
        if (closed) return -1
        if (!started) return 0
        return readInput(frame, offset)
    }

    @Synchronized fun close(): Boolean {
        closed = true
        started = false
        val restored = media?.restore() ?: true
        if (!released) {
            try {
                releaseInput()
                released = true
            } catch (_: Exception) {
                // Never toggle a live input. Leave the pending flag for
                // another cleanup attempt or recovery after process exit.
                return false
            }
        }
        return route.close() && restored
    }
}


/** Save before writing. A pending value survives process death and is never
 * overwritten by a later bridge. A readback failure also triggers rollback. */
internal class A10Media(
    private val maximum: () -> Int,
    private val get: () -> Int,
    private val set: (Int) -> Unit,
    private val saved: () -> Int?,
    private val persist: (Int?) -> Boolean
) {
    companion object {
        const val ORIGINAL = "media_before_bridge"
        const val TARGET = 15
    }
    private var original: Int? = null

    fun activate(): Boolean {
        if (original != null) return false
        return try {
            if (maximum() != 15 || saved() != null) return false
            val before = get()
            if (before !in 0..15) return false
            if (before == TARGET) return true
            if (!persist(before)) return false
            original = before
            set(TARGET)
            if (get() == TARGET) true else { restore(); false }
        } catch (_: Exception) { restore(); false }
    }

    fun recover(): Boolean {
        return try {
            original = saved()
            restore()
        } catch (_: Exception) { false }
    }

    fun restore(): Boolean {
        val before = original ?: return true
        if (before !in 0..15) return false
        repeat(3) {
            try {
                if (maximum() != 15) return false
                if (get() != before) set(before)
                if (get() == before && persist(null)) {
                    original = null
                    return true
                }
            } catch (_: Exception) { /* Retain the durable recovery marker. */ }
        }
        return false
    }
}
