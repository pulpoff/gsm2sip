package com.callagent.gateway

import android.media.AudioAttributes
import android.os.Build
import android.os.SystemClock
import android.util.Log

/**
 * Device-specific audio profile.  Each supported device has different
 * mixer controls, volume calibration, and audio HAL behavior.
 *
 * The mixer commands are shell strings executed via RootShell in a
 * single `su` call.  Tinymix control names and default volumes are
 * entirely SoC/codec-specific.
 *
 * Auto-detection uses Build.HARDWARE and Build.BOARD.  Unknown devices
 * fall back to GenericProfile which skips mixer hacks and relies on
 * Android APIs only.
 */
data class DeviceProfile(
    val name: String,
    val a10Bridge: Boolean = false,

    // ── Mixer commands (executed via RootShell) ──

    /** Shell command to set up audio bridge (mute speaker, mute mic,
     *  enable incall_music, etc.).  All 2>/dev/null for missing controls. */
    val mixerSetupCmd: String,

    /** Shell command to restore mixer state when call ends. */
    val mixerRestoreCmd: String,

    /** Shell command to enable incall_music mixer (called from RtpSession
     *  after AudioTrack.play() when route is settled). */
    val mixerIncallMusicCmd: String,

    /** Keep the phone's own speaker and microphone out of the call.
     *
     *  For a digital bridge they are not part of the audio path at all, and
     *  leaving them live is actively harmful: the microphone mixes the room
     *  into the GSM uplink, and whatever the speaker plays comes back through
     *  it, so the caller hears their own voice repeating.
     *
     *  Muting goes through AudioManager rather than the ALSA voice controls —
     *  Voice Rx/Tx Device Mute are re-applied by the HAL when it programs the
     *  voice-call mixer path and had no lasting effect. */
    val silenceLocalAudio: Boolean = false,
    /** Telecom and AudioManager mic mute, without muting STREAM_VOICE_CALL
     *  and without tinymix. On kona the ALSA mic path is the same path as
     *  incall_music, so the mixer mute takes the agent with it. */
    val muteUplinkMic: Boolean = false,
    /** Start capture before the incall_music playback track is created.
     *  Pixel 4a needs this order (the modem TX path otherwise waits on a
     *  voice path not yet opened -> random one-way calls).  The S4 Mini
     *  needs the opposite: capture and incall_music share its MultiMedia1
     *  front-end, and opening capture first left the caller silent
     *  (rawCapRMS 6-7 on every source, 2026-10-23) where 1.2.0, which
     *  opened playback first, captured the caller cleanly. */
    val primeCaptureBeforePlayback: Boolean = true,
    /** Give up on a capture source that has not yet carried sound once it
     *  has been silent for SILENCE_FRAME_LIMIT frames.  Off where the
     *  source is known: on the S4 Mini the caller's line is digital silence
     *  until they first speak, so a caller who listened to the agent's
     *  greeting got VOICE_RECOGNITION retired after ~5 s and the call fell
     *  through to VOICE_CALL@16k and MIC, which carry nothing there — the
     *  agent never heard them (2026-10-23, three calls). */
    val silenceFallback: Boolean = true,
    /** 5 ms fade-in on the agent's audio after a silent stretch.  Off where
     *  the call is digital end to end and the owner wants it passed through
     *  untouched (S4 Mini, 2026-10-24). */
    val playbackFadeIn: Boolean = true,

    /** Consecutive silent frames before a capture source is abandoned.
     *
     *  The default is deliberately impatient, which is right when the fallback
     *  is a microphone that always works.  Where the digital source is the only
     *  acceptable one, bailing out after half a second throws it away during
     *  the ordinary gap before the far end starts talking.
     *
     *  25 frames was the old hard-coded value and is why in-call capture looked
     *  impossible on SM6150 for a long time: the source was working, and was
     *  being discarded during the pause before either party spoke.  The default
     *  is now 100 (~2s), which is still prompt enough to fall back off a source
     *  that is genuinely dead. */
    val captureSilenceFrames: Int = 100,

    /** Voice sessions to mark ACTIVE with the audio HAL, as hex VSIDs.
     *
     *  The Qualcomm HAL gates in-call recording — and the per-session voice
     *  mutes — on voice_is_call_state_active().  On this device that flag is
     *  never set: `voice_extn: update_call_states is_call_active:0, in_call:1,
     *  mode:2` with `cur_state=1` (CALL_INACTIVE) for every VSID, even while
     *  MODE_IN_CALL is set and the VoiceMMode2 ALSA session is running.  So the
     *  HAL never starts the record session, every in-call capture source
     *  returns silence, and Voice Tx Device Mute does nothing.
     *
     *  voice_extn accepts "vsid=<hex>;call_state=<n>" and implements an
     *  INACTIVE -> ACTIVE transition, which is what this announces. */
    val halCallActiveVsids: List<String> = emptyList(),

    /** Shell command run immediately after AudioRecord.startRecording().
     *
     *  Opening a capture stream resets that front-end's mixer state, so in-call
     *  capture routing set during bridge setup is already gone by the time the
     *  stream exists.  Measured on SM6150: AudioSource.VOICE_CALL opens
     *  MultiMedia9 (pcm27c), and that front-end's VOC_REC_DL/UL read Off once
     *  capture is running even though the ones set on MultiMedia1/4/8 stay On. */
    val mixerCaptureCmd: String = "",

    /** Carry the call over raw ALSA PCMs opened as root, not AudioRecord and
     *  AudioTrack.  For a device whose HAL cannot reach the call audio at all;
     *  null everywhere else.  See [RootPcmRoute]. */
    val rootPcm: RootPcmRoute? = null,

    /** `key=value` HAL parameters set through AudioManager.setParameters()
     *  once the call is up and before the playback track is created.
     *
     *  For HALs that do their in-call routing internally and expose no mixer
     *  to drive.  MediaTek's is one: during MODE_IN_CALL every output stream is
     *  handed to the modem's background-sound (BGS) player, but that player
     *  opens with its uplink gain at 0, so the caller hears nothing and only
     *  the handset's own earpiece plays the agent. */
    val halCallParams: List<String> = emptyList(),

    /** Parameters that put [halCallParams] back for ordinary phone use. */
    val halCallParamsRestore: List<String> = emptyList(),

    /** Parameters that keep this device's own output quiet for the life of the
     *  gateway.
     *
     *  The network's early media arrives on the voice downlink before anyone
     *  here has answered: the operator's balance warning, then the ringback the
     *  caller hears.  This app deliberately does not answer an incoming call
     *  until the SIP side picks up, so with nothing muted the HAL plays all of
     *  it out of the handset — measured on MT6765 (2026-11-30): the low-balance
     *  notice came out of the gateway's own speaker.
     *
     *  Muting per call cannot cover that: the notice starts before Telecom
     *  reports the call, and a mute applied at ring-time still lets the first
     *  part through, then has to be cleared again at teardown (which leaks the
     *  tail).  On a gateway nothing wants a local speaker at any point, so these
     *  go on when the gateway starts and stay on; they are re-asserted on the
     *  ACTIVE transition, where the HAL reprograms the voice path and drops
     *  them, and are deliberately left out of [halCallParamsRestore].
     *
     *  The caller still hears their own announcement from the network, which is
     *  where it belongs. */
    val halLocalMutes: List<String> = emptyList(),

    /** [halLocalMutes] undone — the flags that put this device's own output back
     *  on.
     *
     *  The mute is not absolute: SNOOP plays the call on this device's speaker on
     *  purpose, so monitoring clears the mute that keeps it quiet and restores
     *  it when it stops.  Which flag that is depends on where the HAL plays call
     *  audio from — on MediaTek the caller is played by the speech-call path, so
     *  that is the downlink mute to clear (see [monitorCallAudioFromHal]). */
    val halLocalUnmutes: List<String> = emptyList(),

    /** Answer the SIP leg as soon as an outgoing GSM call has been dialled,
     *  instead of waiting for the far end to pick up.
     *
     *  The network plays its own audio while the call dials — the ringback, and
     *  the operator's notice ("your balance is low", "this call is recorded").
     *  It is on the modem's voice downlink from the moment the call goes out, so
     *  the capture path has to be running before the answer to hear any of it;
     *  answering late means the agent hears the server's ringback instead and
     *  the notice is lost.
     *
     *  Off by default: until the far end answers, the SIP side is listening to a
     *  call that has not connected, which is not what a normal bridge should do.
     *  A profile turns it on for the HALs whose dial-time audio is worth
     *  passing on. */
    val answerSipBeforeGsmAnswer: Boolean = false,

    /** True when the call itself plays on this device's speaker while snooping,
     *  so the monitor track must carry only the agent (otherwise the caller is
     *  heard twice: once live from the HAL, once delayed through the capture
     *  path).  Profiles that clear a downlink mute for monitoring
     *  ([halLocalUnmutes]) want this on. */
    val monitorCallAudioFromHal: Boolean = silenceLocalAudio,

    /** Re-issue Call.answer() while the call is still ringing.
     *
     *  For modems that refuse ATA until some time after the call has appeared
     *  (the MediaTek one: +CME ERROR: 604).  Off elsewhere, where a repeated
     *  answer would only be extra modem traffic. */
    val answerRetry: Boolean = false,


    /** Readback of the handful of controls this SoC's bridge depends on.
     *  Logged before and after [mixerSetupCmd] so a failed setup is visible in
     *  the call log.  The interesting controls are entirely SoC-specific, so
     *  each profile owns its own command; empty = skip the readback. */
    val mixerVerifyCmd: String,

    // ── Volume calibration ──

    /** STREAM_MUSIC volume as percent of max.  Controls incall_music
     *  injection level into the modem uplink. */
    val musicVolPercent: Int,

    /** Software gain for captured audio (before encoding). */
    val captureGain: Int,

    /** Software gain for playback audio (agent → caller). */
    val playbackGain: Int,

    /** A trim on top of [playbackGain], in dB.  Negative where the agent goes
     *  into the call in place of the microphone: the voice processor raises
     *  a mic input by far more than a line-level voice can take. */
    val playbackGainDb: Double = 0.0,

    // ── Echo/noise gate thresholds ──

    /** RMS below this = modem DSP noise, send silence. */
    val noiseGateThreshold: Int,

    /** RMS above this = playback active for echo gate. */
    val echoGateThreshold: Int,

    /** Capture must exceed expectedEcho * this to count as barge-in. */
    val doubleTalkRatio: Float,

    // ── Audio HAL behavior ──

    /** Speaker mode required for incall_music to work. */
    val requireSpeakerMode: Boolean,

    /** HAL parameter name for incall_music (set via AudioManager.setParameters). */
    val incallMusicParam: String,

    /** Whether VOICE_DOWNLINK returns real audio on this device. */
    val voiceDownlinkWorks: Boolean,

    /** Voice call stream volume as percentage of max (0=minimum non-zero).
     *  Controls the caller's voice volume on the speaker.
     *  MSM8930: 0 (muted via tinymix muteVoiceRx).
     *  Exynos 9820: higher value needed for mic-based acoustic capture. */
    val voiceCallVolPercent: Int = 0,

    /** AudioTrack usage attribute for playback (agent→caller).
     *  USAGE_MEDIA (default): Maps to STREAM_MUSIC.  Works with Qualcomm
     *  incall_music mixer (MultiMedia1/2) for digital modem TX injection.
     *  USAGE_VOICE_COMMUNICATION: Maps to STREAM_VOICE_CALL.  May trigger
     *  Samsung Exynos HAL to route playback into the voice call TX path.
     *  -1 = use USAGE_MEDIA (default). */
    val playbackUsage: Int = -1,

    // ── Timing ──

    /** Whether our own playback is audible to the capture source.
     *
     *  The double-talk/echo gate exists because on most devices the injected
     *  agent audio leaks back into capture.  Once playback is routed straight
     *  to Telephony Tx it never reaches the speaker, so the microphone cannot
     *  hear it — and the gate then does nothing but discard the caller's voice
     *  every time the agent talks. */
    val playbackLeaksIntoCapture: Boolean = true,

    /** Prefer UNPROCESSED/CAMCORDER over the voice-tuned capture sources.
     *
     *  When the caller is heard acoustically, the voice sources are the wrong
     *  tool: their echo canceller and noise suppression are built to remove
     *  exactly the loudspeaker signal we are trying to record, and their AGC
     *  pumps the room.  UNPROCESSED bypasses that chain. */
    val preferUnprocessedMic: Boolean = false,

    /** Put VOICE_RECOGNITION at the head of the capture list.
     *
     *  For handsets where VOICE_CALL opens and reports a plausible level but
     *  does not deliver frames at a steady 50/s.  That failure is invisible to
     *  the silence detector -- there *is* audio, it simply arrives in bursts --
     *  and the resulting gappy uplink reads to an AI agent's barge-in detector
     *  as the caller interrupting, so it stops mid-sentence.  Measured on the
     *  S4 Mini: VOICE_CALL@16k sent 1173 packets where 1676 arrived, while
     *  VOICE_RECOGNITION on the same call sent 1650 of 1675.
     *
     *  The rest of the list is kept as fallback rather than pinning this one
     *  source: if it ever fails to open, a call with no audio at all is worse
     *  than a call on a second-choice source. */
    val preferVoiceRecognition: Boolean = false,

    /** Ask AudioRecord to capture from the telephony RX device.
     *
     *  The mirror of [playbackToTelephonyTx].  Without it, capture on a device
     *  whose HAL refuses AudioSource.VOICE_CALL falls back to the microphone,
     *  which records the room rather than the call — the far end is only heard
     *  at all if the downlink happens to be audible on the speaker, and once
     *  the downlink is muted there the agent hears nothing but background. */
    val captureFromTelephonyRx: Boolean = false,

    /** Read the caller straight from an ALSA PCM over root (tinycap) instead
     *  of through AudioRecord — see [RootCapture].  null = off.
     *
     *  For HALs where every AudioRecord route to the downlink is silent but
     *  the DSP's own capture stream is not.  AudioRecord sources remain the
     *  fallback if tinycap cannot be started or exits. */
    val rootCapture: RootCapture? = null,

    /** Ask for the playback track to be routed to the telephony TX device.
     *
     *  Setting incall_music_enabled is not by itself enough to make
     *  AudioPolicyManager choose the incall_music_uplink output: the track is
     *  still attached to the speaker backend.  Naming the telephony device as
     *  the track's preferred device asks the policy manager for that route
     *  explicitly, which is something only a privileged app can get away with. */
    val playbackToTelephonyTx: Boolean = false,

    /** Require the modem on both ends of the bridge. Never substitute a
     *  microphone or play the peer on the handset if routing fails: audio
     *  stays muted while either stream is off the modem.  The call is never
     *  ended for it. */
    val requireTelephonyRoute: Boolean = false,

    /** Turn incall_music on before the AudioTrack is created, not after.
     *
     *  This HAL decides the output usecase when the track is *created*:
     *  AudioPolicyManager only offers the incall_music_uplink mixPort — the one
     *  routed to Telephony Tx — while incall_music_enabled is already true, so
     *  setting the parameter after play() leaves the track bound to the speaker
     *  for its whole life.  MSM8930 wants the opposite order (its HAL starts
     *  the incall-music usecase only once a STREAM_MUSIC output exists), which
     *  is why this is per-profile rather than simply reordered. */
    val incallMusicBeforeTrack: Boolean = false,

    /** Open the playback track as stereo rather than mono.
     *
     *  Purely a routing key, not a quality choice: the HAL's
     *  "incall_music_uplink" mixPort — the one the audio policy routes to
     *  "Telephony Tx" — declares AUDIO_CHANNEL_OUT_STEREO and nothing else, so
     *  AudioPolicyManager cannot match a mono track to it and quietly hands the
     *  track to the speaker path instead.  Mono samples are duplicated into
     *  both channels on the way out. */
    val playbackStereo: Boolean = false,

    /** Request PERFORMANCE_MODE_LOW_LATENCY for the playback track.
     *
     *  Worth roughly 60ms: AudioTrack's ordinary minimum for 16 kHz stereo is
     *  about 80ms, and the low-latency path is a fraction of that.
     *
     *  Historically this was the thing NOT to do — low-latency made the HAL
     *  serve the track from low-latency-playback on MultiMedia5, a front-end
     *  wired to the speaker rather than to the modem, so the caller heard
     *  nothing from the agent.  That is why the code carries a warning against
     *  it.  Since routing is now requested explicitly through
     *  setPreferredDevice(TYPE_TELEPHONY) rather than inferred from the buffer
     *  size, the usecase may no longer follow the performance mode — but that
     *  has to be confirmed on the device, by checking that playback still
     *  reports routedTo=18 and the caller still hears the agent. */
    val playbackLowLatency: Boolean = false,

    /** Playback buffer size in milliseconds, or 0 for AudioTrack's minimum.
     *
     *  This decides which HAL output the track lands on, and therefore whether
     *  incall_music can reach the modem uplink at all.  A minimum-sized buffer
     *  qualifies for AudioFlinger's fast path, which the Qualcomm HAL serves
     *  with low-latency-playback on MultiMedia5; a larger request falls back to
     *  deep-buffer-playback on MultiMedia1.  On SM6150 the fast path left the
     *  agent audible on the phone's own speaker while the caller heard nothing
     *  from it. */
    val playbackBufferMs: Int = 0,

    /** Delay (ms) after speaker route change before mixer setup. */
    val routeChangeDelayMs: Long,

    /** Delay (ms) before opening AudioRecord/AudioTrack after call activation.
     *
     * Some Qualcomm builds destroy and recreate an AudioTrack while the
     * Telecom speaker route is still settling.  If that happens to the track
     * used for incall_music, Android may silently recreate it as an ordinary
     * output even though routedDevice later reports TELEPHONY. */
    val audioRouteSettleDelayMs: Long = 0,

    /** Delay (ms) after RTP release before reusing the Qualcomm voice output.
     *
     * Pixel 4a's deep-buffer incall_music output can remain blocked in
     * AudioFlinger for several seconds after the Java AudioTrack is released.
     * A following call must wait for that output to drain or it may inherit a
     * stale TELEPHONY_TX stream.
     */
    val audioStopSettleDelayMs: Long = 0,

    /** Delay (ms) for appops propagation on cold boot. */
    val appopsPropagationMs: Long,

    /** Use the playback soft limiter for boosted capture peaks as well. */
    val softLimitCapture: Boolean = false,
) {
    /** Keep playback muted until the bridge has verified its digital route. */
    internal val requiresRouteCheck: Boolean get() = a10Bridge || requireTelephonyRoute

    companion object {
        private const val TAG = "DeviceProfile"

        /**
         * Resolved path to tinymix binary.  Empty string if not found.
         *
         * Checked paths (in order):
         *   /data/local/tmp/tinymix   (Magisk module installs here — permissive SELinux)
         *   /vendor/bin/tinymix
         *   /system/bin/tinymix       (Magisk overlay — may lack +x or SELinux context)
         *   /system/xbin/tinymix
         *
         * Falls back to `which tinymix` in the root shell PATH.
         */
        @Volatile private var cachedTinymix: String = ""
        @Volatile private var lastProbeMs: Long = 0L
        @Volatile private var missingReported = false

        /** Minimum gap between discovery attempts once one has come back empty. */
        private const val TINYMIX_REPROBE_MS = 5_000L

        /**
         * Resolved path to the tinymix binary, re-probed until one is found.
         *
         * Only a *successful* discovery is cached.  Discovery runs through the
         * root shell, so a shell that was denied — or had just died and not yet
         * been replaced — makes a perfectly good binary look absent.  This was
         * a `by lazy`, which cached that empty answer for the life of the
         * process: a single transient root failure disabled every mixer control
         * until the app was force-stopped, and the gateway went on answering
         * calls it could no longer bridge, silently.
         *
         * Re-probing is rate-limited to [TINYMIX_REPROBE_MS] so a genuinely
         * rootless device does not run four tinymix invocations per frame.
         */
        val tinymixBin: String
            get() {
                cachedTinymix.let { if (it.isNotEmpty()) return it }
                synchronized(this) {
                    cachedTinymix.let { if (it.isNotEmpty()) return it }
                    val now = SystemClock.elapsedRealtime()
                    if (lastProbeMs != 0L && now - lastProbeMs < TINYMIX_REPROBE_MS) return ""
                    lastProbeMs = now
                    val found = discoverTinymix()
                    if (found.isNotEmpty()) {
                        cachedTinymix = found
                        missingReported = false
                    }
                    return found
                }
            }

        private fun discoverTinymix(): String {
            val paths = listOf(
                "/data/local/tmp/tinymix",
                "/vendor/bin/tinymix",
                "/system/bin/tinymix",
                "/system/xbin/tinymix",
            )
            try {
                // Batch-check all paths in a single su call for speed.
                // The executable bit alone is not enough: a Magisk overlay can
                // put a binary of the wrong ABI on the path (an ARM64 tinymix
                // over a 32-bit ROM's own), and the shell then refuses every
                // invocation with "not executable: 64-bit ELF file" while the
                // file still looks perfectly runnable.  Run it once and keep
                // only a path that actually came back.
                val checks = paths.joinToString("; ") { p ->
                    "[ -x '$p' ] && '$p' >/dev/null 2>&1 && echo 'FOUND:$p'"
                }
                val result = RootShell.execForOutput(
                    "$checks; which tinymix 2>/dev/null | head -1",
                    timeoutMs = 3000
                )
                // Check explicit path matches first
                for (line in result.lines()) {
                    if (line.startsWith("FOUND:")) {
                        val path = line.removePrefix("FOUND:")
                        Log.i(TAG, "tinymix found: $path")
                        return path
                    }
                }
                // Check 'which' output (last line)
                val whichResult = result.lines().lastOrNull { it.startsWith("/") }?.trim()
                if (!whichResult.isNullOrEmpty()) {
                    Log.i(TAG, "tinymix found via which: $whichResult")
                    return whichResult
                }
            } catch (e: Exception) {
                Log.w(TAG, "tinymix discovery error: ${e.message}")
            }

            // Report the transition, not every probe: discovery now retries
            // for as long as it keeps failing, and logging on each attempt
            // would bury the call it is breaking.
            if (!missingReported) {
                missingReported = true
                Log.e(TAG, "no runnable tinymix on device! ABOX/ALSA mixer controls will not work. " +
                    "root=${RootShell.rootState()}. " +
                    "Push a static tinymix for ${Build.SUPPORTED_ABIS.firstOrNull()} to " +
                    "/data/local/tmp/tinymix (chmod 755)")
            }
            return ""
        }

        /**
         * Dump mixer state for diagnostics, once on the first audio bridge
         * setup.  The device-specific half comes from the profile's
         * [mixerVerifyCmd]; everything here is SoC-agnostic.
         */
        fun discoverMixerControls(profile: DeviceProfile): String {
            return try {
                val bin = tinymixBin
                if (bin.isEmpty()) {
                    return "=== tinymix not available ===\n" + RootShell.execForOutput(
                        "cat /proc/asound/cards 2>/dev/null", timeoutMs = 3000
                    )
                }
                val verify = resolveCmd(profile.mixerVerifyCmd)
                RootShell.execForOutput(
                    "echo '=== ALSA cards ==='; cat /proc/asound/cards 2>/dev/null; " +
                        (if (verify.isNotEmpty()) "echo '=== ${profile.name} ==='; $verify; " else "") +
                        "echo '=== total controls ==='; $bin 2>&1 | wc -l",
                    timeoutMs = 8000
                )
            } catch (e: Exception) {
                "Mixer discovery failed: ${e.message}"
            }
        }

        /**
         * Replace bare 'tinymix' in a command string with the resolved
         * full path.  Returns empty string if tinymix is not available.
         */
        fun resolveCmd(cmd: String): String {
            if (cmd.isEmpty()) return ""
            val bin = tinymixBin
            if (bin.isEmpty()) return ""
            return cmd.replace("tinymix", bin)
        }

        /** A system property, or "" — android.os.SystemProperties is hidden API. */
        private fun sysProp(key: String): String = try {
            Class.forName("android.os.SystemProperties")
                .getMethod("get", String::class.java)
                .invoke(null, key) as? String ?: ""
        } catch (_: Throwable) { "" }

        /** A small sysfs file, or "" if it cannot be read. */
        private fun readSys(path: String): String = try {
            java.io.File(path).readText().trim()
        } catch (_: Throwable) { "" }

        /** Auto-detect the device and return the appropriate profile. */
        fun detect(): DeviceProfile {
            val hw = Build.HARDWARE.lowercase()
            val board = Build.BOARD.lowercase()
            val model = Build.MODEL.lowercase()
            val device = Build.DEVICE.lowercase()
            // The chip itself, whatever the ROM calls the phone.  Build.BOARD
            // is not it: LineageOS puts the platform there ("sm6150"), MIUI
            // the codename ("surya"), and a codename list never covers every
            // Xiaomi/Poco/Redmi model.  All four of these are readable without
            // root on MIUI 14 — /proc/device-tree and /proc/asound are not.
            val platform = sysProp("ro.board.platform").lowercase()
            val socModel = (if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else sysProp("ro.soc.model")).lowercase()
            val socMachine = readSys("/sys/devices/soc0/machine").lowercase()
            val socId = readSys("/sys/devices/soc0/soc_id")
            Log.i(TAG, "Detecting device: hw=$hw board=$board model=${Build.MODEL} device=${Build.DEVICE} " +
                "platform=$platform soc=$socModel machine=$socMachine socId=$socId")
            val sm6150Family =
                listOf(board, hw, platform, socModel).any { it.contains("sm6150") || it.contains("sm7150") } ||
                // Qualcomm's own names: talos = SM6150, sdmmagpie = SM7150,
                // sdmmagpiep = SM7150-AC/P (Poco X3 NFC reports "SDMMAGPIE").
                socMachine in setOf("talos", "sdmmagpie", "sdmmagpiep", "magpie") ||
                socId in setOf("355", "365", "366")

            // MediaTek MT6735/MT6753 family.  The platform string is the MT6753's
            // own ("mt6753"), while Build.HARDWARE reports the family ("mt6735");
            // match either, plus the Ulefone Metal's codename.
            val mt6735Family =
                listOf(platform, hw, board, socModel).any { it.contains("mt6735") || it.contains("mt6753") } ||
                device == "metal" && Build.MANUFACTURER.equals("Ulefone", ignoreCase = true)

            // MediaTek MT6765.  Checked before mt6735Family because the strings
            // are disjoint, so order is only for readability.
            val mt6765Family =
                listOf(platform, hw, board, socModel).any { it.contains("mt6765") }

            return when {
                // Samsung Galaxy A03s (SM-A037F) and other MT6765 phones.
                mt6765Family -> mt6765()

                // Ulefone Metal and other MT6735/MT6753 phones sharing its audio HAL.
                mt6735Family -> mt6753()

                // Samsung Galaxy S4 Mini (MSM8930 / WCD9304)
                board.contains("msm8930") || hw.contains("qcom") && model.contains("gt-i919") ->
                    msm8930()

                A10Bridge.matches(model, device, hw, Build.DISPLAY) -> a10Cvh1()

                // Samsung Galaxy S10e Exynos (Exynos 9820)
                board.contains("exynos9820") || hw.contains("exynos") && model.contains("sm-g970") ->
                    exynos9820()

                // Snapdragon 710/670.  The audio machine driver calls the card
                // "sdm670-mtp-snd-card" even on a 710 (710 is a binned 670), so
                // match both.  Mi 8 SE: BOARD="sdm710", DEVICE="sirius".
                listOf(board, hw, platform, socModel).any {
                    it.contains("sdm710") || it.contains("sdm670")
                } || device == "sirius" || socId == "360" ||
                    socMachine.contains("sdm710") || socMachine.contains("sdm670") ->
                    sdm710()

                // Snapdragon 845 with WCD9340 (tavil) — OnePlus 6/6T.  The
                // Snapdragon 855 (msmnile, WCD9341 "sm8150-tavil-snd-card",
                // OnePlus 7 Pro) has the same FE PCMs and mixer controls.
                platform == "sdm845" || board.contains("sdm845") ||
                    platform == "msmnile" || board.contains("msmnile") -> sdm845()

                // Snapdragon 7-series (SM6150/SM7150) with WCD9375 codec —
                // e.g. Poco X3 NFC.  Same incall_music path as MSM8930 but a
                // different codec, so the WCD9304 control names do not apply.
                // Pixel 4a (sunfish) reports the platform as sm6150 through
                // ro.board.platform, but Build.BOARD/Build.HARDWARE are both
                // "sunfish".  Match its codename (not the model name, which
                // could also match the differently-routed Pixel 4a 5G) so it
                // does not fall through to Generic and leave the mic live.
                //
                // MIUI reports Build.BOARD as the codename ("surya"), not the
                // platform ("sm6150") that LineageOS puts there, so on the
                // stock ROM the Poco fell through to Generic Qualcomm: agent
                // audio played on the loudspeaker instead of into the call and
                // the caller was never captured.  Match the codenames too —
                // surya (X3 NFC) and karna (X3, same SoC and codec).
                sm6150Family ||
                    device == "surya" || device == "karna" ||
                    device == "sunfish" || board == "sunfish" || hw == "sunfish" ->
                    sm6150()

                // Only this stock Pixel 10a image has been checked on Tensor G4.
                matchesStallion(device, model, socModel, Build.ID) -> stallion()

                // Google Tensor G1 / G2 (Pixel 6a / Pixel 7).  An exact match
                // on the platform name: the SoC is Samsung-derived but the
                // audio runs on Google's AoC DSP.  Other Tensor generations
                // (zuma, and zumapro apart from the Pixel 10a above) are
                // untested, so they are not matched here.
                platform == "gs101" || socModel == "gs101" ||
                    platform == "gs201" || socModel == "gs201" ->
                    tensorGs201()

                // Snapdragon 865 / kona, checked only on the OnePlus 9R.
                // Lineage 24 reports the platform as kona, not sm8250.
                // Build.DEVICE is OnePlus9R and Build.BOARD is kona. The
                // codename is ro.lineage.device, but that property is not
                // visible to the app, and Build.FINGERPRINT is the vendor
                // OnePlus9R_IND string, which does not contain lemonades.
                // Match the codename where a ROM exposes it, and the 9R
                // model numbers the app can always read. The OnePlus 8T
                // (kebab, KB200x) is matched the same way (#66). Another
                // SM8250 stays on genericQualcomm until someone tests it.
                platform == "kona" && (
                    device == "lemonades" || board == "lemonades" ||
                        device == "kebab" || board == "kebab" || device == "oneplus8t" ||
                        model == "le2100" || model == "le2101" ||
                        model == "kb2000" || model == "kb2001" || model == "kb2003" || model == "kb2005" ||
                        sysProp("ro.lineage.device").lowercase() == "lemonades" ||
                        sysProp("ro.build.flavor").lowercase().contains("lemonades") ||
                        sysProp("ro.build.flavor").lowercase().contains("kebab") ||
                        Build.FINGERPRINT.lowercase().contains("lemonades") ||
                        Build.FINGERPRINT.lowercase().contains("oneplus8t")
                    ) ->
                    kona()

                // Motorola Edge+ 2023 / Snapdragon 8 Gen 2 (SM8550)
                platform == "kalama" || socModel.contains("sm8550") ->
                    kalama()

                matchesParrot(model, device, platform, socModel) -> parrot()

                // Generic Qualcomm — try incall_music, skip WCD9304-specific controls
                hw.contains("qcom") || hw.contains("qualcomm") ->
                    genericQualcomm()

                // Generic Samsung Exynos
                hw.contains("exynos") || hw.contains("samsung") ->
                    genericExynos()

                // Unknown device — minimal mixer interaction
                else -> generic()
            }.also {
                Log.i(TAG, "Selected profile: ${it.name}")
            }
        }

        // ── Known device profiles ──

        /** Samsung Galaxy S4 Mini (MSM8930 / WCD9304 codec) */
        fun msm8930() = DeviceProfile(
            name = "MSM8930 (S4 Mini)",
            preferVoiceRecognition = true,
            mixerSetupCmd = buildString {
                // Voice Rx mute (silence speaker)
                append("tinymix 'Voice Rx Device Mute' 1 2>/dev/null; ")
                append("tinymix 'Voice Rx Mute' 1 2>/dev/null; ")
                append("tinymix 'Voip Rx Device Mute' 1 2>/dev/null; ")
                // Voice Tx: keep open for incall_music injection
                append("tinymix 'Voice Tx Mute' 0 2>/dev/null; ")
                // Full mic mute: disconnect DEC MUX, zero DEC/ADC volumes, cut MICBIAS
                append("tinymix 'DEC1 MUX' 'ZERO' 2>/dev/null; ")
                append("tinymix 'DEC2 MUX' 'ZERO' 2>/dev/null; ")
                append("tinymix 'DEC3 MUX' 'ZERO' 2>/dev/null; ")
                append("tinymix 'DEC1 Volume' 0 2>/dev/null; ")
                append("tinymix 'DEC2 Volume' 0 2>/dev/null; ")
                append("tinymix 'DEC3 Volume' 0 2>/dev/null; ")
                append("tinymix 'DEC4 Volume' 0 2>/dev/null; ")
                append("tinymix 'ADC1 Volume' 0 2>/dev/null; ")
                append("tinymix 'ADC2 Volume' 0 2>/dev/null; ")
                append("tinymix 'ADC3 Volume' 0 2>/dev/null; ")
                append("tinymix 'MICBIAS1 CAPLESS Switch' 0 2>/dev/null; ")
                append("tinymix 'MICBIAS2 CAPLESS Switch' 0 2>/dev/null; ")
                append("tinymix 'MICBIAS3 CAPLESS Switch' 0 2>/dev/null; ")
                append("tinymix 'Voice Tx Device Mute' 1 2>/dev/null; ")
                // Disable echo reference
                append("tinymix 291 0 2>/dev/null; ")
                // The agent's stream also feeds PRI_RX, the I2S output to the
                // PMIC speaker amp.  The WCD controls below (RX3, SPK DRV) are
                // a different speaker path and never silenced this one, which
                // is why STREAM_MUSIC had to be held at 14% (-47 dB) and the
                // agent reached the caller barely audible.  Cut it here; the
                // call gets the stream through Incall_Music only.
                append("tinymix 'PRI_RX Audio Mixer MultiMedia1' 0 2>/dev/null; ")
                append("tinymix 'PRI_RX Audio Mixer MultiMedia2' 0 2>/dev/null; ")
                // Enable incall_music mixer
                append("tinymix 'Incall_Music Audio Mixer MultiMedia1' 1 2>/dev/null; ")
                append("tinymix 'Incall_Music Audio Mixer MultiMedia2' 1 2>/dev/null; ")
                // Speaker codec-level mute
                append("tinymix 'RX3 Digital Volume' 0 2>/dev/null; ")
                append("tinymix 'SPK DRV Volume' 0 2>/dev/null; ")
                append("tinymix 'Speaker Boost Volume' 0 2>/dev/null; ")
                append("tinymix 'LINEOUT1 Volume' 0 2>/dev/null; ")
                append("tinymix 'LINEOUT2 Volume' 0 2>/dev/null")
            },
            mixerRestoreCmd = buildString {
                // Unmute voice RX (restore speaker audio)
                append("tinymix 'Voice Rx Device Mute' 0 2>/dev/null; ")
                append("tinymix 'Voice Rx Mute' 0 2>/dev/null; ")
                append("tinymix 'Voip Rx Device Mute' 0 2>/dev/null; ")
                // Unmute voice TX (was muted during bridge to block physical mic).
                // CRITICAL: must restore to 0 or subsequent calls can't set up
                // the voice TX path (S4 Mini: "second call never answered").
                append("tinymix 'Voice Tx Device Mute' 0 2>/dev/null; ")
                append("tinymix 'Voice Tx Mute' 0 2>/dev/null; ")
                // Reset incall_music mixer — prevents stale state on next call.
                // HAL may not reset these automatically on call end.
                append("tinymix 'Incall_Music Audio Mixer MultiMedia1' 0 2>/dev/null; ")
                append("tinymix 'Incall_Music Audio Mixer MultiMedia2' 0 2>/dev/null; ")
                // Restore mic path: DEC MUX back to ADC, MICBIAS re-enabled
                append("tinymix 'DEC1 MUX' 'ADC1' 2>/dev/null; ")
                append("tinymix 'DEC2 MUX' 'ADC2' 2>/dev/null; ")
                append("tinymix 'DEC3 MUX' 'ADC3' 2>/dev/null; ")
                append("tinymix 'MICBIAS1 CAPLESS Switch' 1 2>/dev/null; ")
                append("tinymix 'MICBIAS2 CAPLESS Switch' 1 2>/dev/null; ")
                append("tinymix 'MICBIAS3 CAPLESS Switch' 1 2>/dev/null; ")
                // Restore volumes
                append("tinymix 'DEC1 Volume' 84 2>/dev/null; ")
                append("tinymix 'DEC2 Volume' 84 2>/dev/null; ")
                append("tinymix 'DEC3 Volume' 84 2>/dev/null; ")
                append("tinymix 'DEC4 Volume' 84 2>/dev/null; ")
                append("tinymix 'ADC1 Volume' 100 2>/dev/null; ")
                append("tinymix 'ADC2 Volume' 100 2>/dev/null; ")
                append("tinymix 'ADC3 Volume' 12 2>/dev/null; ")
                append("tinymix 'RX3 Digital Volume' 68 2>/dev/null; ")
                append("tinymix 'SPK DRV Volume' 8 2>/dev/null; ")
                append("tinymix 'Speaker Boost Volume' 5 2>/dev/null; ")
                append("tinymix 'LINEOUT1 Volume' 100 2>/dev/null; ")
                append("tinymix 'LINEOUT2 Volume' 100 2>/dev/null; ")
                // Media back on the speaker
                append("tinymix 'PRI_RX Audio Mixer MultiMedia1' 1 2>/dev/null; ")
                // Restore echo reference
                append("tinymix 291 1 2>/dev/null")
            },
            mixerIncallMusicCmd = buildString {
                // Again here: the HAL re-routes MultiMedia1 to PRI_RX whenever
                // it reopens the output.
                append("tinymix 'PRI_RX Audio Mixer MultiMedia1' 0 2>/dev/null; ")
                append("tinymix 'PRI_RX Audio Mixer MultiMedia2' 0 2>/dev/null; ")
                append("tinymix 'Incall_Music Audio Mixer MultiMedia1' 1 2>/dev/null; ")
                append("tinymix 'Incall_Music Audio Mixer MultiMedia2' 1 2>/dev/null; ")
                append("tinymix 'Voice Tx Mute' 0 2>/dev/null; ")
                append("sleep 1; ")
                append("tinymix 'Incall_Music Audio Mixer MultiMedia1' 1 2>/dev/null; ")
                append("tinymix 'Incall_Music Audio Mixer MultiMedia2' 1 2>/dev/null; ")
                append("tinymix 'PRI_RX Audio Mixer MultiMedia1' 0 2>/dev/null; ")
                append("tinymix 'PRI_RX Audio Mixer MultiMedia2' 0 2>/dev/null")
            },
            mixerVerifyCmd = buildString {
                append("echo -n 'VoiceRxDevMute='; tinymix 'Voice Rx Device Mute' 2>&1; ")
                append("echo -n 'VoiceTxMute='; tinymix 'Voice Tx Mute' 2>&1; ")
                append("echo -n 'IncallMM1='; tinymix 'Incall_Music Audio Mixer MultiMedia1' 2>&1; ")
                append("echo -n 'IncallMM2='; tinymix 'Incall_Music Audio Mixer MultiMedia2' 2>&1; ")
                append("echo -n 'PriRxMM1='; tinymix 'PRI_RX Audio Mixer MultiMedia1' 2>&1")
            },
            // UNVERIFIED — the S4 Mini was not available to test against.
            // voice_extn is generic Qualcomm code, so the in-call recording
            // gate (voice_is_call_state_active) is very likely the same one
            // that kept SM6150 on acoustic capture.  This profile captures the
            // caller through the microphone today for what may be exactly that
            // reason.  The HAL rejects VSIDs it does not know, so listing the
            // full set is harmless; VOICE_SESSION (10c01000) is the one an
            // MSM8930-era HAL would actually use.
            halCallActiveVsids = listOf("10c01000", "10dc1000", "11c05000"),
            // Calibrated, not arbitrary: above roughly this the injected
            // stream clips.  Raising it to index 5/15 was tried on a live call
            // and made no audible difference at the far end — the incall_music
            // path does not take its level from the STREAM_MUSIC index — so
            // loudness has to come from playbackGain or the agent itself.
            // Full scale since PRI_RX is cut (above).  At 14% the mixer output
            // took -47 dB off the agent, measured mid-call 2026-10-23 -- the
            // September note that the index "made no audible difference" was
            // wrong; it was also what kept the speaker leak quiet.
            musicVolPercent = 100,
            // Unity both ways: the call is digital end to end here (modem DSP
            // in, incall_music out), so the gateway passes it through
            // untouched.  What made the agent mishear was the gate below
            // chopping words, not the level.
            captureGain = 1,
            playbackGain = 1,   // x2 only made up for the -47 dB above
            // Measured on live calls: the modem's silence floor sits at
            // rawCapRMS 6-174, while speech runs 471-4132.  At 500 the gate was
            // biting into speech — a frame at 471 was zeroed outright — and the
            // hard on/off at the threshold was audible as chatter at the starts
            // and ends of words.  100 keeps the gate almost entirely out of the
            // way, at the cost of relaying some of the modem's own hiss.
            //
            // On VOICE_RECOGNITION (VOC_REC_DL) the floor is far lower: the
            // line is digital silence, rawCapRMS 6-10.  At 100 the gate cut
            // the soft ends of words (-50..-60 dBFS), so the agent got clipped
            // fragments.  Even at 30 the hard cut to zero between words split
            // one sentence into several turns at the agent ("Я говорю как-то..."
            // / "Viva", 2026-10-24).  The line is already silent between words,
            // so there is nothing for a gate to remove: off.
            noiseGateThreshold = 0,
            echoGateThreshold = 300,
            doubleTalkRatio = 1.5f,
            // Nothing to cancel: capture is AudioSource.VOICE_CALL straight off
            // the modem and playback is injected digitally through
            // incall_music, so the handset's speaker and microphone are not in
            // the path and playback cannot reach the capture side.  Left on
            // (the default) the echo gate and double-talk logic ran on every
            // frame and did nothing but discard the caller whenever the agent
            // spoke — the counters bore this out, gates:echo climbing steadily
            // through a call where no acoustic echo was possible.
            playbackLeaksIntoCapture = false,
            // AudioSource.VOICE_CALL is uplink AND downlink mixed, and the
            // uplink is where incall_music injects the agent — so the agent's
            // own voice came straight back to it as if the caller had spoken,
            // and its barge-in detector cut every phrase in half while the
            // caller was silent.  Confirmed from the server's recordings.
            //
            // Downlink alone is the caller.  These are the two front-end
            // switches the HAL's incall-rec paths use, and they have to be set
            // after startRecording(): opening the capture stream reprograms
            // that front-end, discarding anything written earlier.
            mixerCaptureCmd = buildString {
                append("tinymix 'MultiMedia1 Mixer VOC_REC_DL' 1 2>/dev/null; ")
                append("tinymix 'MultiMedia1 Mixer VOC_REC_UL' 0 2>/dev/null; ")
                append("echo -n 'VOC_REC_DL='; tinymix 'MultiMedia1 Mixer VOC_REC_DL' 2>&1; ")
                append("echo -n 'VOC_REC_UL='; tinymix 'MultiMedia1 Mixer VOC_REC_UL' 2>&1")
            },
            requireSpeakerMode = true,
            incallMusicParam = "incall_music_enabled",
            voiceDownlinkWorks = false,
            primeCaptureBeforePlayback = false,
            silenceFallback = false,
            playbackFadeIn = false,
            routeChangeDelayMs = 700,
            appopsPropagationMs = 500,
        )

        /** Samsung Galaxy S10e (Exynos 9820), LineageOS: both directions digital,
         *  inside the ABOX DSP, through PCMs the audio HAL never opens.
         *
         *  The HAL offers nothing to work with — no telephony device in its
         *  audio policy, no incall_music, no in-call capture — so the bridge
         *  bypasses it and drives ABOX's own routing (card 0, all controls
         *  "ABOX ..."):
         *
         *    agent:  RDMA8 -> SPUS OUT8 -> SIFS2 -> NSRC0/NSRC1 -> VSS uplink.
         *            NSRC0/1 carry the microphone (UAIF0) in a stock call;
         *            pointing them at SIFS2 replaces it, so the room never
         *            reaches the caller and nothing needs muting.
         *    caller: SIFS0, the call's playback mix (downlink + media), ->
         *            NSRC5 -> WDMA6.
         *
         *  Three things this depends on, each found the hard way:
         *    - SIFS2 runs at 24 bit, the format NSRC1 gets from UAIF0.  The VSS
         *      resampler behind NSRC1 is configured for that when the call
         *      starts and is not reconfigured when its source changes; 16-bit
         *      audio came out as a buzz.
         *    - A SIFS is only clocked while a capture stream runs through it, so
         *      WDMA5 (NSRC4 = SIFS2) runs alongside the agent's playback as a
         *      pacer.
         *    - The ABOX firmware reports no position for WDMA5/6, so the vendor
         *      driver never moves those streams; the abox_pos kernel module
         *      (tools/abox-pos, loaded by the Magisk module) reports for it.
         *
         *  Do not mute the microphone through Android here: the HAL mutes the
         *  whole VSS uplink for that, the agent included. */
        /** The S10e's own earpiece, speaker and mics, off for a bridged call
         *  and back to the values the HAL's mixer paths use. */
        private const val S10E_MICS = "IN1L IN1R IN2L IN2R IN3L IN3R IN4L IN4R"
        private const val S10E_LOCAL_MUTE =
            "tinymix 'Left AMP Mute' Muted; tinymix 'Right AMP Mute' Muted; " +
            "for i in $S10E_MICS; do tinymix \"\$i Digital Volume\" 0; done"
        private const val S10E_LOCAL_UNMUTE =
            "tinymix 'Left AMP Mute' Unmuted; tinymix 'Right AMP Mute' Unmuted; " +
            "for i in $S10E_MICS; do tinymix \"\$i Digital Volume\" 128; done"

        fun exynos9820() = DeviceProfile(
            name = "Exynos 9820 (S10e, ABOX)",
            rootPcm = RootPcmRoute(
                card = 0,
                playDevice = 8,       // RDMA8
                pacerDevice = 17,     // WDMA5
                captureDevice = 18,   // WDMA6
                setupCmd = buildString {
                    append("[ -d /sys/module/abox_pos ] || insmod /data/local/tmp/abox_pos.ko; ")
                    append("echo 0x100 > /sys/module/abox_pos/parameters/rdma; ")
                    append("echo 0x60 > /sys/module/abox_pos/parameters/wdma; ")
                    append("tinymix 'ABOX SIFS2 Width' 24 >/dev/null; ")
                    append("tinymix 'ABOX SPUS OUT8' SIFS2 >/dev/null; ")
                    append("tinymix 'ABOX SIFS2' 'SPUS OUT8' >/dev/null; ")
                    append("tinymix 'ABOX NSRC4' SIFS2 >/dev/null; ")
                    append("tinymix 'ABOX NSRC5' SIFS0 >/dev/null; ")
                    append("echo -n 'abox_pos='; [ -d /sys/module/abox_pos ] && echo loaded || echo MISSING")
                },
                // The agent replaces the mic in the uplink, and the phone itself
                // goes quiet: both amps (Left is the earpiece, Right the
                // speaker) muted the way the HAL's spk-amp-mute path does it,
                // and the mic inputs turned down to -64 dB.  None of that is
                // in the gateway's path — the downlink is tapped at SIFS0,
                // before the codec, and NSRC0/1 no longer read the codec.
                connectCmd = buildString {
                    append("tinymix 'ABOX NSRC0' SIFS2; tinymix 'ABOX NSRC1' SIFS2; ")
                    append(S10E_LOCAL_MUTE)
                },
                // Only what is still ours: when the call ends first the HAL has
                // already put NSRC0/1 back to RESERVED, and that must stand.
                // The tap comes off SIFS0 before its capture stops, because a
                // consumer that stops stalls every other one on the same SIFS.
                disconnectCmd = buildString {
                    append("for n in NSRC0 NSRC1; do ")
                    append("tinymix \"ABOX \$n\" | grep -q SIFS2 && tinymix \"ABOX \$n\" UAIF0; done; ")
                    append("tinymix 'ABOX NSRC5' RESERVED; ")
                    append(S10E_LOCAL_UNMUTE)
                },
                teardownCmd = buildString {
                    append("tinymix 'ABOX NSRC4' RESERVED; ")
                    append("tinymix 'ABOX SPUS OUT8' SIFS0; ")
                    append("tinymix 'ABOX SIFS2' 'SPUS OUT6'; ")
                    append("tinymix 'ABOX SIFS2 Width' 16")
                },
            ),
            // The routing lives in rootPcm, around the streams it serves.
            mixerSetupCmd = "",
            // At call end: hand the call its own audio back, and undo the rest
            // only once no stream of ours is left on it — RtpSession tears down
            // on its own thread and may not have got there yet.
            mixerRestoreCmd = buildString {
                append("for n in NSRC0 NSRC1; do ")
                append("tinymix \"ABOX \$n\" | grep -q SIFS2 && tinymix \"ABOX \$n\" UAIF0; done; ")
                append(S10E_LOCAL_UNMUTE).append("; ")
                append("pgrep -f 'tinypcm play' >/dev/null || { ")
                append("tinymix 'ABOX NSRC5' RESERVED; tinymix 'ABOX NSRC4' RESERVED; ")
                append("tinymix 'ABOX SPUS OUT8' SIFS0; tinymix 'ABOX SIFS2' 'SPUS OUT6'; ")
                append("tinymix 'ABOX SIFS2 Width' 16; }")
            },
            mixerIncallMusicCmd = "",
            mixerVerifyCmd = buildString {
                append("echo -n 'NSRC0='; tinymix 'ABOX NSRC0' 2>&1; ")
                append("echo -n 'NSRC1='; tinymix 'ABOX NSRC1' 2>&1; ")
                append("echo -n 'NSRC4='; tinymix 'ABOX NSRC4' 2>&1; ")
                append("echo -n 'NSRC5='; tinymix 'ABOX NSRC5' 2>&1; ")
                append("echo -n 'OUT8='; tinymix 'ABOX SPUS OUT8' 2>&1; ")
                append("echo -n 'SIFS2W='; tinymix 'ABOX SIFS2 Width' 2>&1; ")
                append("echo -n 'AMP='; tinymix 'Left AMP Mute' 2>&1; tinymix 'Right AMP Mute' 2>&1; ")
                append("echo -n 'MIC='; tinymix 'IN1L Digital Volume' 2>&1")
            },
            musicVolPercent = 40,
            // Digital end to end: passed through untouched, as on the S4 Mini.
            captureGain = 1,
            playbackGain = 1,
            // NSRC0/1 apply the mic gain to whatever they read: at 0 dB the
            // agent clipped on the caller's end.  The same -10 dB gsm2sipd
            // uses on this voice processor.
            playbackGainDb = -10.0,
            noiseGateThreshold = 0,
            echoGateThreshold = 300,
            doubleTalkRatio = 1.5f,
            // The agent goes to SIFS2 and the caller is read off SIFS0; the two
            // never meet.
            playbackLeaksIntoCapture = false,
            silenceFallback = false,
            playbackFadeIn = false,
            requireSpeakerMode = false,
            incallMusicParam = "",
            voiceDownlinkWorks = false,
            // The firmware applies the call volume ("ABOX Speech Volume") to
            // the downlink before SIFS0, so this sets the level the agent
            // hears.  The minimum the other profiles use would starve it.
            voiceCallVolPercent = 70,
            routeChangeDelayMs = 0,
            appopsPropagationMs = 300,
        )

        /** Qualcomm SM6150/SM7150 (Snapdragon 730/732G) with WCD9375 codec.
         *
         *  ALSA card: sm6150-wcd9375-snd-card (3436 controls).
         *
         *  Present and used here:
         *    Incall_Music Audio Mixer MultiMedia1/2/5/9  — digital injection
         *      of STREAM_MUSIC into the modem uplink, the same mechanism the
         *      S4 Mini uses and the one the Exynos S10e turned out to lack.
         *    MultiMedia{1,4,8,9} Mixer VOC_REC_DL/UL     — in-call capture.
         *      The HAL is supposed to set these when an app opens
         *      AudioSource.VOICE_CALL; enabling them explicitly costs nothing
         *      and covers the case where it does not.
         *    Voice Rx Device Mute / Voice Tx Mute / Voice Tx Device Mute
         *
         *  Absent (WCD9304-only, so nothing from the MSM8930 profile that
         *  touches them applies): MICBIAS* CAPLESS Switch, RX3 Digital Volume,
         *  SPK DRV Volume, LINEOUT* Volume, Voice Rx Mute, Voip Rx Device Mute.
         *
         *  Note the Voice* controls are write-only on this firmware — reading
         *  them returns "operation not permitted", which is expected and not a
         *  failure.
         *
         *  Levels: capture on this device comes in very quiet (rawCapRMS in the
         *  20-30 range), so the generic profile's 350 noise gate discarded
         *  every frame and the far end heard pure silence.
         */
        /**
         * MediaTek MT6735/MT6753 — tested on one Ulefone Metal (madOS 8.1).
         *
         * No mixer work at all: the ALSA card has ~85 controls and no routing
         * matrix, the audio HAL does the in-call routing itself.  Both
         * directions are digital:
         *  - agent -> caller: a track played during MODE_IN_CALL (seen with
         *    USAGE_VOICE_COMMUNICATION and STREAM_VOICE_CALL) is handed to the
         *    modem's background-sound player (AudioALSAPlaybackHandlerVoice ->
         *    BGSPlayer).  It opens with UL gain 0 / DL gain 255, i.e. the
         *    earpiece plays it and the caller does not, which is what
         *    [halCallParams] turns around.
         *  - caller -> agent: AudioSource.VOICE_DOWNLINK; 16 kHz and 8 kHz
         *    both deliver audio.
         *
         * Local audio is silenced through the HAL's own call mutes rather than
         * silenceLocalAudio, which mutes STREAM_VOICE_CALL.  Presumably (not
         * measured) the BGS data is scaled by that stream's volume, so muting it
         * would mute the agent too.  isMicrophoneMute stays off for the same
         * reason on the Exynos (see GsmCallManager.configureAudioBridge).
         */
        fun mt6753() = DeviceProfile(
            name = "MT6735/MT6753 (MediaTek)",
            mixerSetupCmd = "",
            mixerRestoreCmd = "",
            mixerIncallMusicCmd = "",
            mixerVerifyCmd = "",
            halCallParams = listOf(
                "Set_BGS_UL_Mute=0",        // injected audio reaches the caller
                "Set_BGS_DL_Mute=1",        // ... and no longer plays on the earpiece
                "Set_SpeechCall_UL_Mute=1", // handset microphone out of the call
                "Set_SpeechCall_DL_Mute=1", // caller no longer plays on the earpiece
            ),
            halCallParamsRestore = listOf(
                "Set_BGS_UL_Mute=1",
                "Set_BGS_DL_Mute=0",
                "Set_SpeechCall_UL_Mute=0",
                "Set_SpeechCall_DL_Mute=0",
            ),
            musicVolPercent = 20,
            // Digital both ways: pass the audio through untouched, as on the
            // other digital profiles.
            captureGain = 1,
            playbackGain = 1,
            noiseGateThreshold = 0,
            echoGateThreshold = 300,
            doubleTalkRatio = 1.5f,
            requireSpeakerMode = false,
            incallMusicParam = "",
            voiceDownlinkWorks = true,
            // Presumably the BGS data is scaled by STREAM_VOICE_CALL's volume
            // (not measured), so keep it at maximum; the earpiece is silenced
            // separately by Set_SpeechCall_DL_Mute.
            voiceCallVolPercent = 100,
            // STREAM_VOICE_CALL: the stream type verified to reach the BGS player.
            playbackUsage = AudioAttributes.USAGE_VOICE_COMMUNICATION,
            // The modem sends its first RING ~1.6 s after the call appears and
            // answers ATA with +CME ERROR: 604 before that.
            answerRetry = true,
            playbackLeaksIntoCapture = false,
            playbackFadeIn = false,
            // The line between words on the digital source is silence; give it
            // the same patience as the other digital sources.
            captureSilenceFrames = 300,
            routeChangeDelayMs = 500,
            appopsPropagationMs = 300,
        )

        /**
         * MediaTek MT6765 — verified on a Samsung Galaxy A03s (SM-A037F),
         * Android 13, on live calls in both directions.
         *
         * The same legacy MTK audio HAL as [mt6753], and its vendor library
         * exports the very pieces that profile depends on:
         * /vendor/lib64/hw/audio.primary.mt6765.so contains
         * SpeechPcmMixerBGSPlayer, AudioALSAPlaybackHandlerVoice and all four of
         * Set_BGS_UL_Mute / Set_BGS_DL_Mute / Set_SpeechCall_UL_Mute /
         * Set_SpeechCall_DL_Mute.
         *
         * Spelled out rather than derived from [mt6753], like the other
         * profiles: the two chips are expected to drift, and a tweak for the
         * Ulefone must not change the A03s.  The differences from that profile
         * are all measured on the A03s and marked below.
         */
        fun mt6765() = DeviceProfile(
            name = "MT6765 (MediaTek)",
            mixerSetupCmd = "",
            mixerRestoreCmd = "",
            mixerIncallMusicCmd = "",
            mixerVerifyCmd = "",
            halCallParams = listOf(
                "Set_BGS_UL_Mute=0",        // injected audio reaches the caller
                "Set_BGS_DL_Mute=1",        // ... and no longer plays on the earpiece
                "Set_SpeechCall_UL_Mute=1", // handset microphone out of the call
                "Set_SpeechCall_DL_Mute=1", // caller no longer plays on the earpiece
            ),
            halCallParamsRestore = listOf(
                // Uplink only.  The downlink mutes belong to [halLocalMutes] and
                // stay on for the life of the gateway; clearing them at teardown
                // is what let the tail of a call out of the speaker.
                "Set_BGS_UL_Mute=1",
                "Set_SpeechCall_UL_Mute=0",
            ),
            // Nothing the modem plays reaches this device's own speaker, from
            // the moment the gateway starts.  See [halLocalMutes].
            halLocalMutes = listOf(
                "Set_BGS_DL_Mute=1",
                "Set_SpeechCall_DL_Mute=1",
            ),
            // SNOOP listens on this device's speaker on purpose.  The caller is
            // played by the HAL itself — the state a phone is in during an
            // ordinary call — so the speech-call downlink is the mute to clear;
            // the BGS downlink stays muted, because the agent's audio is
            // injected there and would otherwise be heard twice (live, and again
            // delayed through the capture path).  See [halLocalUnmutes].
            halLocalUnmutes = listOf(
                "Set_SpeechCall_DL_Mute=0",
            ),
            // The caller is on the speaker through the HAL while snooping, so
            // the monitor track carries the agent alone.
            monitorCallAudioFromHal = true,
            // The network's dial-time audio is on the voice downlink here —
            // ringback and the operator's notices — and the agent should hear
            // it, so the SIP leg is answered as soon as the call goes out.
            answerSipBeforeGsmAnswer = true,
            musicVolPercent = 20,
            // Digital both ways: pass the audio through untouched, as on the
            // other digital profiles.
            captureGain = 1,
            playbackGain = 1,
            noiseGateThreshold = 0,
            echoGateThreshold = 300,
            doubleTalkRatio = 1.5f,
            requireSpeakerMode = false,
            incallMusicParam = "",
            voiceDownlinkWorks = true,
            // Presumably the BGS data is scaled by STREAM_VOICE_CALL's volume
            // (not measured), so keep it at maximum; the earpiece is silenced
            // separately by Set_SpeechCall_DL_Mute.
            voiceCallVolPercent = 100,
            // STREAM_VOICE_CALL: the stream type verified to reach the BGS player.
            playbackUsage = AudioAttributes.USAGE_VOICE_COMMUNICATION,
            // The modem sends its first RING ~1.6 s after the call appears and
            // answers ATA with +CME ERROR: 604 before that.
            answerRetry = true,
            playbackLeaksIntoCapture = false,
            playbackFadeIn = false,
            // The line between words on the digital source is silence; give it
            // the same patience as the other digital sources.
            captureSilenceFrames = 300,
            // ... but do not act on it: this HAL's voice downlink is the only
            // source that carries the caller, and the alternatives
            // (VOICE_RECOGNITION, MIC, VOICE_COMMUNICATION) read silence.  With
            // the inherited 6s patience a call that opened on dead air retired
            // the working source before either party spoke, exhausted the list,
            // and left capture disabled for the rest of the call — the caller
            // kept hearing the SIP party and the SIP party heard nothing
            // (2026-11-30).  See [silenceFallback].
            silenceFallback = false,
            routeChangeDelayMs = 500,
            appopsPropagationMs = 300,
        )

        fun sm6150() = DeviceProfile(
            name = "SM6150/SM7150 (WCD9375)",
            mixerSetupCmd = buildString {
                // The downlink has to stay audible on the speaker: capture on
                // this device is acoustic (the HAL gives no in-call recording
                // and no telephony-RX capture), so the microphone hearing the
                // speaker is the only way the agent hears the caller at all.
                // Muting it is why the agent ended up hearing just the room.
                append("tinymix 'Voice Rx Device Mute' 0 4294967295 20 2>/dev/null; ")
                // Keep the uplink stream itself open — incall_music injects
                // into it — but mute the *device* (microphone) leg of it.
                // Without this the physical mic is mixed into the modem
                // uplink, so the caller hears the room and their own voice
                // coming back off the phone's speaker.  The two controls are
                // separate on purpose: 'Voice Tx Mute' would silence the whole
                // TX path including the injected agent audio, whereas
                // 'Voice Tx Device Mute' drops only the mic contribution.
                // AudioRecord keeps working — it reads the mic directly rather
                // than through the voice TX path.
                // These voice controls are 3-element arrays — the QCOM HAL
                // writes them as {mute, session_vsid, ramp_ms} with
                // ALL_SESSION_VSID = 0xFFFFFFFF.  "tinymix 'X' 1" only sets
                // element 0, leaving mute untouched, which is why the earlier
                // single-value writes silently did nothing.
                append("tinymix 'Voice Tx Mute' 0 4294967295 20 2>/dev/null; ")
                append("tinymix 'Voice Tx Device Mute' 1 4294967295 20 2>/dev/null; ")
                // Digital injection: agent audio -> modem uplink.
                // MultiMedia5 is the one that matters here: with a voice call
                // up, the AudioTrack lands on MultiMedia5 (visible as
                // "TERT_MI2S_RX Audio Mixer MultiMedia5: On"), not MultiMedia1/2
                // the way it does on MSM8930.  Opening only MM1/MM2 left the
                // agent's audio going to the speaker instead of the uplink, so
                // the caller heard nothing from the agent — only their own
                // voice echoing back off the mic.  All four available ports are
                // opened so this survives the HAL choosing another front-end.
                append("tinymix 'Incall_Music Audio Mixer MultiMedia1' 1 2>/dev/null; ")
                append("tinymix 'Incall_Music Audio Mixer MultiMedia2' 1 2>/dev/null; ")
                append("tinymix 'Incall_Music Audio Mixer MultiMedia5' 1 2>/dev/null; ")
                append("tinymix 'Incall_Music Audio Mixer MultiMedia9' 1 2>/dev/null; ")
                // In-call record direction.  The driver accepts 0-2 only
                // (3/"both" is rejected as invalid argument), and it sits at 1
                // — uplink — by default.  Uplink is our own side of the call,
                // i.e. the audio incall_music injects, so capturing it fed the
                // agent its own echo and read rawCapRMS≈5.  Downlink is the
                // caller's voice, which is what the agent needs to hear.
                append("tinymix 'Voc Rec Config' 2 2>/dev/null; ")
                // In-call capture: DOWNLINK ONLY.
                // The uplink leg must stay off.  It carries what we inject via
                // incall_music, so routing it into the capture front-end feeds
                // the agent its own voice — an echo entirely inside this phone,
                // which is why it persisted even with the far end's microphone
                // muted.  VOC_REC_UL was enabled here while the uplink was
                // still silent and the mistake was invisible.
                append("tinymix 'MultiMedia1 Mixer VOC_REC_DL' 1 2>/dev/null; ")
                append("tinymix 'MultiMedia1 Mixer VOC_REC_UL' 0 2>/dev/null; ")
                append("tinymix 'MultiMedia4 Mixer VOC_REC_DL' 1 2>/dev/null; ")
                append("tinymix 'MultiMedia4 Mixer VOC_REC_UL' 0 2>/dev/null; ")
                append("tinymix 'MultiMedia8 Mixer VOC_REC_DL' 1 2>/dev/null; ")
                append("tinymix 'MultiMedia8 Mixer VOC_REC_UL' 0 2>/dev/null; ")
                append("tinymix 'MultiMedia9 Mixer VOC_REC_DL' 1 2>/dev/null; ")
                append("tinymix 'MultiMedia9 Mixer VOC_REC_UL' 0 2>/dev/null")
            },
            mixerRestoreCmd = buildString {
                append("tinymix 'Voice Rx Device Mute' 0 4294967295 20 2>/dev/null; ")
                append("tinymix 'Voice Tx Device Mute' 0 4294967295 20 2>/dev/null; ")
                append("tinymix 'Voice Tx Mute' 0 4294967295 20 2>/dev/null; ")
                append("tinymix 'Voc Rec Config' 1 2>/dev/null; ")
                append("tinymix 'DEC1 MUX' 'ADC1' 2>/dev/null; ")
                append("tinymix 'DEC2 MUX' 'ADC2' 2>/dev/null; ")
                append("tinymix 'DEC3 MUX' 'ADC3' 2>/dev/null; ")
                append("tinymix 'ADC1 Volume' 100 2>/dev/null; ")
                append("tinymix 'ADC2 Volume' 100 2>/dev/null; ")
                append("tinymix 'ADC3 Volume' 100 2>/dev/null; ")
                append("tinymix 'Incall_Music Audio Mixer MultiMedia1' 0 2>/dev/null; ")
                append("tinymix 'Incall_Music Audio Mixer MultiMedia2' 0 2>/dev/null; ")
                append("tinymix 'Incall_Music Audio Mixer MultiMedia5' 0 2>/dev/null; ")
                append("tinymix 'Incall_Music Audio Mixer MultiMedia9' 0 2>/dev/null; ")
                append("tinymix 'MultiMedia1 Mixer VOC_REC_DL' 0 2>/dev/null; ")
                append("tinymix 'MultiMedia1 Mixer VOC_REC_UL' 0 2>/dev/null; ")
                append("tinymix 'MultiMedia4 Mixer VOC_REC_DL' 0 2>/dev/null; ")
                append("tinymix 'MultiMedia4 Mixer VOC_REC_UL' 0 2>/dev/null; ")
                append("tinymix 'MultiMedia8 Mixer VOC_REC_DL' 0 2>/dev/null; ")
                append("tinymix 'MultiMedia8 Mixer VOC_REC_UL' 0 2>/dev/null; ")
                append("tinymix 'MultiMedia9 Mixer VOC_REC_DL' 0 2>/dev/null; ")
                append("tinymix 'MultiMedia9 Mixer VOC_REC_UL' 0 2>/dev/null")
            },
            mixerIncallMusicCmd = buildString {
                append("tinymix 'Incall_Music Audio Mixer MultiMedia1' 1 2>/dev/null; ")
                append("tinymix 'Incall_Music Audio Mixer MultiMedia2' 1 2>/dev/null; ")
                append("tinymix 'Incall_Music Audio Mixer MultiMedia5' 1 2>/dev/null; ")
                append("tinymix 'Incall_Music Audio Mixer MultiMedia9' 1 2>/dev/null; ")
                append("tinymix 'Voice Tx Mute' 0 4294967295 20 2>/dev/null; ")
                // Re-assert the mic mute here as well as in mixerSetupCmd.  The
                // write is accepted either way (rc=0), but the HAL rewrites the
                // voice mutes while it brings the call up, so the one issued
                // during mixer setup is overwritten before the call is
                // established and the caller keeps hearing the room.  This
                // command runs once playback is going, i.e. after the HAL has
                // settled.
                append("tinymix 'Voice Tx Device Mute' 1 4294967295 20 2>/dev/null")
            },
            // VoiceMMode1 and VoiceMMode2 — VoiceMMode2 is the session
            // actually running here (pcm19c / TERT_MI2S_RX_Voice Mixer).
            halCallActiveVsids = listOf("11c05000", "11dc5000"),
            // ~6s: long enough to survive the silence before the agent speaks,
            // since the digital source is the only one that counts here.
            captureSilenceFrames = 300,
            silenceLocalAudio = true,
            // Re-assert in-call capture routing once the stream is open.
            // MultiMedia9 is the front-end VOICE_CALL lands on here, so it is
            // the one that actually has to carry VOC_REC.
            mixerCaptureCmd = buildString {
                // DIAGNOSTIC: silence everything local, so the only audio that
                // can reach the far end is the digital in-call path.  These
                // mutes are issued here rather than in mixerSetupCmd because
                // the voice mutes are gated on the HAL's is_call_active flag,
                // which RtpSession only sets on the way into initAudio — a
                // mute written before that is discarded, which is why every
                // earlier attempt at muting the mic did nothing.
                //   Voice Rx Device Mute -> downlink no longer reaches the
                //     speaker, so nothing is audible on the phone.
                //   Voice Tx Device Mute -> microphone leaves the GSM uplink,
                //     so the caller stops hearing the room and their own echo.
                //   DEC MUX / ADC volumes -> the microphone is dead at the
                //     codec, so AudioRecord cannot pick the room up either.
                // If the agent can still hear the caller with all of this on,
                // in-call digital capture is genuinely working.
                append("tinymix 'Voice Rx Device Mute' 1 4294967295 20 2>/dev/null; ")
                append("tinymix 'Voice Tx Device Mute' 1 4294967295 20 2>/dev/null; ")
                append("tinymix 'DEC1 MUX' 'ZERO' 2>/dev/null; ")
                append("tinymix 'DEC2 MUX' 'ZERO' 2>/dev/null; ")
                append("tinymix 'DEC3 MUX' 'ZERO' 2>/dev/null; ")
                append("tinymix 'ADC1 Volume' 0 2>/dev/null; ")
                append("tinymix 'ADC2 Volume' 0 2>/dev/null; ")
                append("tinymix 'ADC3 Volume' 0 2>/dev/null; ")
                // No VOC_REC / Voc Rec Config writes here any more.  Those
                // were added while the HAL considered the call inactive and was
                // doing nothing; now that is_call_active is set the HAL selects
                // SND_DEVICE_IN_INCALL_REC_* and programs these itself, and
                // overwriting them underneath it is more likely to break the
                // record session than to help.  Report what the HAL chose.
                // Kill the uplink leg again once the stream exists — opening
                // the capture front-end reprograms its mixers.
                append("tinymix 'MultiMedia9 Mixer VOC_REC_UL' 0 2>/dev/null; ")
                append("tinymix 'MultiMedia1 Mixer VOC_REC_UL' 0 2>/dev/null; ")
                append("echo -n 'MM9_DL='; tinymix 'MultiMedia9 Mixer VOC_REC_DL' 2>&1; ")
                append("echo -n 'MM9_UL='; tinymix 'MultiMedia9 Mixer VOC_REC_UL' 2>&1; ")
                append("echo -n 'VocRecCfg='; tinymix 'Voc Rec Config' 2>&1")
            },
            mixerVerifyCmd = buildString {
                append("echo -n 'IncallMM1='; tinymix 'Incall_Music Audio Mixer MultiMedia1' 2>&1; ")
                append("echo -n 'IncallMM2='; tinymix 'Incall_Music Audio Mixer MultiMedia2' 2>&1; ")
                append("echo -n 'IncallMM5='; tinymix 'Incall_Music Audio Mixer MultiMedia5' 2>&1; ")
                append("echo -n 'VocRecDL='; tinymix 'MultiMedia1 Mixer VOC_REC_DL' 2>&1; ")
                append("echo -n 'VocRecUL='; tinymix 'MultiMedia1 Mixer VOC_REC_UL' 2>&1; ")
                append("echo -n 'VocRecCfg='; tinymix 'Voc Rec Config' 2>&1")
            },
            musicVolPercent = 20,
            // Digital in-call capture arrives at full scale — measured
            // rawCapRMS 1000-5200 against 26-190 on the acoustic path — so it
            // needs no gain at all.  At 4x it clipped (capRMS ~20000 of 32767).
            captureGain = 1,
            // Unity: the agent leaves on an INCALL_MUSIC output at 0 dB, so
            // x2 was pure boost -- peaks at -0.5 dBFS, into the limiter, heard
            // as distortion (Poco, 2026-10-24).  Passed through untouched.
            playbackGain = 1,
            // 40-55 was measured against a loud recorded announcement; a real
            // caller coming through the speaker only reaches rawCapRMS 19-26,
            // and a gate of 30 discarded nearly all of it (noise=561 vs
            // fwd=481, capRMS=0) so the agent heard nothing at all.  Sits just
            // under the speech floor instead; voiceCallVolPercent below is what
            // buys back the headroom over room noise.
            //
            // On the digital VOICE_DOWNLINK capture the line between words is
            // digital silence (Poco, 2026-10-24), so a gate only chops word
            // tails: off, like the S4 Mini.
            noiseGateThreshold = 0,
            echoGateThreshold = 300,
            doubleTalkRatio = 1.5f,
            requireSpeakerMode = true,
            incallMusicParam = "incall_music_enabled",
            // Capture is acoustic, so the caller's voice has to be loud on the
            // speaker for the microphone to pick it out of the room.  Nothing
            // of ours plays locally any more — the agent's audio goes straight
            // to Telephony Tx — so there is no feedback cost to turning this up.
            voiceCallVolPercent = 100,
            // It reads silent only while the HAL believes the call is
            // inactive.  With call_state announced first the in-call record
            // session runs, and downlink-only is what we want: VOICE_CALL also
            // captures the uplink, which carries the agent's injected audio.
            voiceDownlinkWorks = true,
            // The echo this gate existed for was VOC_REC_UL folding our own
            // uplink into the capture, and that is fixed at the routing level
            // now.  Left on, it only destroys real audio: measured echo=601 and
            // noise=585 gated against fwd=166 forwarded, i.e. it was dropping
            // most of the caller, and its echoGainRatio estimate sits at 0.00
            // because it can only learn from frames it has already classified
            // as echo — a deadlock it cannot leave on its own.
            playbackLeaksIntoCapture = false,
            preferUnprocessedMic = true,
            // Measured: TYPE_TELEPHONY is offered as an input and
            // setPreferredDevice is accepted (routedFrom=18), but every source
            // then reads rawCapRMS=0 — this HAL provides no downlink capture,
            // and forcing the route takes the working mic fallback with it.
            captureFromTelephonyRx = false,
            playbackToTelephonyTx = true,
            // The HAL binds the usecase at track creation, so the parameter
            // has to be set first.
            incallMusicBeforeTrack = true,
            // The incall_music_uplink mixPort accepts stereo only.
            playbackStereo = true,
            // The low-latency output is unstable on this firmware when
            // Telecom changes the voice route: AudioTrack reports a dead
            // IAudioTrack and its native write can block for several seconds.
            // A deep-buffer track is still explicitly routed to TELEPHONY,
            // but survives the route transition and releases cleanly between
            // consecutive calls.
            playbackLowLatency = false,
            playbackBufferMs = 100,
            playbackFadeIn = false,
            routeChangeDelayMs = 500,
            audioRouteSettleDelayMs = 500,
            audioStopSettleDelayMs = 18_000,
            appopsPropagationMs = 300,
        )

        internal fun matchesStallion(device: String, model: String, soc: String, build: String) =
            device == "stallion" && model == "pixel 10a" &&
                soc == "tensor g4" && build == "CP3A.260905.009"

        /** Pixel 10a (stallion, Tensor G4), stock Android 17 CP3A.260905.009.
         *
         *  The same AoC routes and handset mutes as the Pixel 7
         *  ([tensorGs201]), so the values start from that profile's, spelled
         *  out so that a later Pixel 7 change does not move this one.  What
         *  differs was measured on live G.722 calls (#59): 2x capture with the
         *  soft limiter on its peaks, and +3 dB on playback. */
        internal fun stallion(): DeviceProfile {
            // Mic and earpiece in (0) or out (1) of the call.
            fun handsetMutes(v: Int) =
                "tinymix 'Incall Mic Mute' $v 2>/dev/null; tinymix 'Incall Sink Mute' $v 2>/dev/null"
            return DeviceProfile(
            name = "Pixel 10a (Tensor G4, stallion)",
            mixerSetupCmd = handsetMutes(1),
            mixerRestoreCmd = handsetMutes(0),
            mixerIncallMusicCmd = handsetMutes(1),
            mixerVerifyCmd = buildString {
                append("echo -n 'CapStream0='; tinymix 'Incall Capture Stream0' 2>&1; ")
                append("echo -n 'CapStream1='; tinymix 'Incall Capture Stream1' 2>&1; ")
                append("echo -n 'PbStream0='; tinymix 'Incall Playback Stream0' 2>&1; ")
                append("echo -n 'PbStream1='; tinymix 'Incall Playback Stream1' 2>&1; ")
                append("echo -n 'MicMute='; tinymix 'Incall Mic Mute' 2>&1; ")
                append("echo -n 'SinkMute='; tinymix 'Incall Sink Mute' 2>&1")
            },
            musicVolPercent = 100,
            captureGain = 2,
            softLimitCapture = true,
            playbackGain = 1,
            playbackGainDb = 3.0,
            noiseGateThreshold = 0,
            echoGateThreshold = 300,
            doubleTalkRatio = 1.5f,
            requireSpeakerMode = false,
            incallMusicParam = "incall_music_enabled",
            voiceDownlinkWorks = true,
            playbackLeaksIntoCapture = false,
            silenceFallback = false,
            rootCapture = RootCapture(
                card = 0,
                device = 20,
                rate = 48000,
                setupCmd = "tinymix 'Incall Capture Stream0' DL 2>/dev/null",
                restoreCmd = "tinymix 'Incall Capture Stream0' Off 2>/dev/null",
            ),
            playbackToTelephonyTx = true,
            incallMusicBeforeTrack = true,
            playbackStereo = true,
            routeChangeDelayMs = 500,
            appopsPropagationMs = 300,
            )
        }

        /** Google Tensor G2 / gs201 (Pixel 7, LineageOS 24 on Android 17).
         *
         *  Audio is handled by the AoC DSP (aoc-snd-card), not a Qualcomm or
         *  Samsung codec, and its audio policy declares both telephony routes:
         *    "incall playback" (AUDIO_OUTPUT_FLAG_INCALL_MUSIC, 48k stereo)
         *        -> Telephony Tx
         *    Voice Call And Telephony Rx -> "voice call rx" / "incall capture"
         *        (48k mono)
         *  — the same paths Call Screen uses.
         *
         *  Capture cannot go through AudioRecord.  VOICE_DOWNLINK lands on
         *  incall-capture1 (Incall Capture Stream1), which read exact zeros on
         *  every call, and asking for the Telephony Rx device is accepted but
         *  the policy still picks the same "incall capture" mixPort.  The
         *  telephony-rx stream next to it, Incall Capture Stream0 on pcm20,
         *  carried the caller cleanly through tinycap at 48k — on its own and
         *  alongside the app's open streams, with the handset muted
         *  (2026-10-30) — so the caller is read from there over root.
         *
         *  The HAL programs the Incall streams itself when the usecases open.
         *  Incall Mic Mute / Incall Sink Mute take the handset's own mic and
         *  earpiece out of the call while incall playback still reaches the
         *  caller (verified on a live call, 2026-10-30) — without them the
         *  mic picked the caller up off the earpiece and sent them back as a
         *  muffled echo.  They are AoC controls, not AudioManager mutes, so
         *  [silenceLocalAudio] stays off. */
        fun tensorGs201(): DeviceProfile {
            // Mic and earpiece in (0) or out (1) of the call.
            fun handsetMutes(v: Int) =
                "tinymix 'Incall Mic Mute' $v 2>/dev/null; tinymix 'Incall Sink Mute' $v 2>/dev/null"
            return DeviceProfile(
            name = "Tensor GS201 (Pixel 7)",
            mixerSetupCmd = handsetMutes(1),
            mixerRestoreCmd = handsetMutes(0),
            // Re-asserted once playback is up, in case the HAL rewrote them
            // while programming the incall playback usecase.
            mixerIncallMusicCmd = handsetMutes(1),
            mixerVerifyCmd = buildString {
                append("echo -n 'CapStream0='; tinymix 'Incall Capture Stream0' 2>&1; ")
                append("echo -n 'CapStream1='; tinymix 'Incall Capture Stream1' 2>&1; ")
                append("echo -n 'PbStream0='; tinymix 'Incall Playback Stream0' 2>&1; ")
                append("echo -n 'PbStream1='; tinymix 'Incall Playback Stream1' 2>&1; ")
                append("echo -n 'MicMute='; tinymix 'Incall Mic Mute' 2>&1; ")
                append("echo -n 'SinkMute='; tinymix 'Incall Sink Mute' 2>&1")
            },
            musicVolPercent = 100,
            // The AoC downlink arrives quiet: speech at RMS 180-490, peaks
            // ~2500 (about -36 dBFS RMS), heard as low on a softphone.  x4 puts
            // it near -24 dBFS with headroom; the capture loop clamps.
            captureGain = 4,
            playbackGain = 1,
            // VoLTE downlink is digital silence between words, so a gate only
            // chops word tails.
            noiseGateThreshold = 0,
            echoGateThreshold = 300,
            doubleTalkRatio = 1.5f,
            // Both directions are digital: nothing needs the loudspeaker.
            requireSpeakerMode = false,
            incallMusicParam = "incall_music_enabled",
            voiceDownlinkWorks = true,
            // Downlink only — our own uplink is not folded into it.
            playbackLeaksIntoCapture = false,
            // The caller is silent until they speak; do not retire the only
            // digital source during the pause before they do.
            silenceFallback = false,
            rootCapture = RootCapture(
                card = 0,
                device = 20,
                rate = 48000,
                setupCmd = "tinymix 'Incall Capture Stream0' DL 2>/dev/null",
                restoreCmd = "tinymix 'Incall Capture Stream0' Off 2>/dev/null",
            ),
            playbackToTelephonyTx = true,
            // The policy only offers the incall playback mixPort while
            // incall_music is on, and binds it when the track is created.
            incallMusicBeforeTrack = true,
            // "incall playback" declares AUDIO_CHANNEL_OUT_STEREO only.
            playbackStereo = true,
            routeChangeDelayMs = 500,
            appopsPropagationMs = 300,
            )
        }

        /**
         * Snapdragon 710/670 (SDM710/SDM670) — Xiaomi Mi 8 SE (sirius).
         * Verified: Android 10, WCD937x + TAS2557 smart-PA on PRI_MI2S.
         *
         * Unlike SM6150, in-call capture here is DIGITAL (VOC_REC_DL returns
         * real samples), so the handset does not have to stay audible.  The
         * loudspeaker is muted at the amplifier ('SmartPA Mute'): it sits below
         * the AudioFlinger routing the app drives, so setSpeakerphoneOn(true)
         * and the HAL re-applying its paths cannot undo it.  'Voice Rx Device
         * Mute', COMP1/COMP2 and 'Speaker Boost' all failed to silence it.
         *
         * The playback front-end follows the negotiated codec (G.722/16k landed
         * on MultiMedia5, G.711/8k on another port), so every Incall_Music and
         * VOC_REC_DL port is opened — that is what makes the bridge survive a
         * codec change.  'Voc Rec Config' is absent on this vendor image; the
         * write is kept, silenced, for siblings that have it.
         */
        fun sdm710() = DeviceProfile(
            name = "SDM710/SDM670 (TAS2557)",
            mixerSetupCmd = buildString {
                append("tinymix 'SmartPA Mute' 1 2>/dev/null; ")
                append("tinymix 'Voice Tx Mute' 0 4294967295 20 2>/dev/null; ")
                append("tinymix 'Voice Tx Device Mute' 1 4294967295 20 2>/dev/null; ")
                append("tinymix 'Incall_Music Audio Mixer MultiMedia1' 1 2>/dev/null; ")
                append("tinymix 'Incall_Music Audio Mixer MultiMedia2' 1 2>/dev/null; ")
                append("tinymix 'Incall_Music Audio Mixer MultiMedia5' 1 2>/dev/null; ")
                append("tinymix 'Incall_Music Audio Mixer MultiMedia9' 1 2>/dev/null; ")
                append("tinymix 'Voc Rec Config' 2 2>/dev/null; ")
                append("tinymix 'MultiMedia1 Mixer VOC_REC_DL' 1 2>/dev/null; ")
                append("tinymix 'MultiMedia1 Mixer VOC_REC_UL' 0 2>/dev/null; ")
                append("tinymix 'MultiMedia4 Mixer VOC_REC_DL' 1 2>/dev/null; ")
                append("tinymix 'MultiMedia4 Mixer VOC_REC_UL' 0 2>/dev/null; ")
                append("tinymix 'MultiMedia8 Mixer VOC_REC_DL' 1 2>/dev/null; ")
                append("tinymix 'MultiMedia8 Mixer VOC_REC_UL' 0 2>/dev/null")
            },
            mixerRestoreCmd = buildString {
                append("tinymix 'SmartPA Mute' 0 2>/dev/null; ")
                append("tinymix 'Voice Tx Device Mute' 0 4294967295 20 2>/dev/null; ")
                append("tinymix 'Voice Rx Device Mute' 0 4294967295 20 2>/dev/null")
            },
            mixerIncallMusicCmd = buildString {
                append("tinymix 'Incall_Music Audio Mixer MultiMedia1' 1 2>/dev/null; ")
                append("tinymix 'Incall_Music Audio Mixer MultiMedia2' 1 2>/dev/null; ")
                append("tinymix 'Incall_Music Audio Mixer MultiMedia5' 1 2>/dev/null; ")
                append("tinymix 'Incall_Music Audio Mixer MultiMedia9' 1 2>/dev/null; ")
                append("tinymix 'MultiMedia1 Mixer VOC_REC_DL' 1 2>/dev/null; ")
                append("tinymix 'MultiMedia4 Mixer VOC_REC_DL' 1 2>/dev/null; ")
                append("tinymix 'MultiMedia8 Mixer VOC_REC_DL' 1 2>/dev/null; ")
                append("tinymix 'SmartPA Mute' 1 2>/dev/null; ")
                append("tinymix 'Voice Tx Mute' 0 4294967295 20 2>/dev/null")
            },
            mixerCaptureCmd = buildString {
                append("tinymix 'Voc Rec Config' 2 2>/dev/null; ")
                append("tinymix 'MultiMedia1 Mixer VOC_REC_DL' 1 2>/dev/null; ")
                append("tinymix 'MultiMedia1 Mixer VOC_REC_UL' 0 2>/dev/null; ")
                append("tinymix 'MultiMedia4 Mixer VOC_REC_DL' 1 2>/dev/null; ")
                append("tinymix 'MultiMedia4 Mixer VOC_REC_UL' 0 2>/dev/null; ")
                append("tinymix 'MultiMedia8 Mixer VOC_REC_DL' 1 2>/dev/null; ")
                append("tinymix 'MultiMedia8 Mixer VOC_REC_UL' 0 2>/dev/null")
            },
            mixerVerifyCmd = buildString {
                append("echo -n 'SmartPAMute='; tinymix 'SmartPA Mute' 2>&1; ")
                append("echo -n 'IncallMM5='; tinymix 'Incall_Music Audio Mixer MultiMedia5' 2>&1; ")
                append("echo -n 'MM8DL='; tinymix 'MultiMedia8 Mixer VOC_REC_DL' 2>&1; ")
                append("echo -n 'VoiceTxDevMute='; tinymix 'Voice Tx Device Mute' 2>&1")
            },
            musicVolPercent = 30,
            captureGain = 2,
            playbackGain = 2,
            noiseGateThreshold = 150,
            echoGateThreshold = 300,
            doubleTalkRatio = 1.5f,
            requireSpeakerMode = true,
            incallMusicParam = "incall_music_enabled",
            voiceDownlinkWorks = false,
            routeChangeDelayMs = 500,
            appopsPropagationMs = 300,
        )

        /** Snapdragon 845 / WCD9340 — OnePlus 6T (fajita), LineageOS 22.2.
         *
         *  The audio policy has no incall_music_uplink mixPort, so the HAL is
         *  left out and the call is reached over two PCMs it does not open:
         *    agent -> caller: MultiMedia2 (pcm1) -> Incall_Music -> modem uplink
         *    caller -> agent: VOC_REC_DL -> MultiMedia9 (pcm27)
         *  Both verified on a live VoLTE call with an echo line (2026-12-13).
         *
         *  The handset's mic (DEC7/DEC8) and earpiece (RX0) are turned down in
         *  the codec, outside the DSP, so neither tap is affected.
         *
         *  SIM slot 1 only.  It uses VoiceMMode1 = Incall_Music; a
         *  slot 2 call uses VoiceMMode2 and needs Incall_Music_2. */
        fun sdm845() = DeviceProfile(
            name = "SDM845 (WCD9340)",
            rootPcm = RootPcmRoute(
                card = 0,
                playDevice = 1,
                captureDevice = 27,
                setupCmd = "tinymix 'Voc Rec Config' 2; " +
                    "tinymix 'MultiMedia9 Mixer VOC_REC_UL' 0 0; " +
                    "tinymix 'MultiMedia9 Mixer VOC_REC_DL' 1 1; " +
                    "tinymix 'Incall_Music Audio Mixer MultiMedia2' 1 1",
                connectCmd = SDM845_LOCAL_MUTE,
                disconnectCmd = SDM845_LOCAL_UNMUTE,
                teardownCmd = "tinymix 'Incall_Music Audio Mixer MultiMedia2' 0 0; " +
                    "tinymix 'MultiMedia9 Mixer VOC_REC_DL' 0 0; " +
                    "tinymix 'Voc Rec Config' 1",
            ),
            mixerSetupCmd = "",
            mixerRestoreCmd = SDM845_LOCAL_UNMUTE,
            mixerIncallMusicCmd = "",
            mixerVerifyCmd = "echo -n 'Incall='; tinymix 'Incall_Music Audio Mixer MultiMedia2' 2>&1; " +
                "echo -n 'DL='; tinymix 'MultiMedia9 Mixer VOC_REC_DL' 2>&1; " +
                "echo -n 'Mic='; tinymix 'DEC7 Volume' 2>&1; " +
                "echo -n 'Ear='; tinymix 'RX0 Digital Volume' 2>&1",
            musicVolPercent = 20,
            captureGain = 1,
            playbackGain = 1,
            noiseGateThreshold = 0,
            echoGateThreshold = 300,
            doubleTalkRatio = 1.5f,
            playbackLeaksIntoCapture = false,
            silenceFallback = false,
            playbackFadeIn = false,
            requireSpeakerMode = false,
            incallMusicParam = "",
            voiceDownlinkWorks = false,
            routeChangeDelayMs = 0,
            appopsPropagationMs = 300,
        )

        private const val SDM845_LOCAL_MUTE = "tinymix 'DEC7 Volume' 0; " +
            "tinymix 'DEC8 Volume' 0; tinymix 'RX0 Digital Volume' 0"
        private const val SDM845_LOCAL_UNMUTE = "tinymix 'DEC7 Volume' 84; " +
            "tinymix 'DEC8 Volume' 84; tinymix 'RX0 Digital Volume' 84"

        /** Snapdragon 865 / kona, checked on a OnePlus 9R (lemonades, Lineage 24).
         *
         *  genericQualcomm left the track mono, so AudioPolicy could not match
         *  the stereo-only incall_music_uplink mixPort and handed it to the
         *  speaker. The same stream was then held at 20% so the handset would
         *  not blast, and the caller heard the agent barely. Cutting the
         *  speaker (Speaker_Mute_Switch, not TX DEC — zeroing TX DEC kills the
         *  uplink on this codec) lets the stream sit at full scale. Voice Tx
         *  Device Mute cannot be written here; the room mic is the DMIC
         *  switches. Snapshot those switches before turning them off and put
         *  the same values back: forcing all eight On leaves a switch that
         *  was off by default on after the call. playbackGain stays 1: x2
         *  already clips into the limiter.
         *
         *  OnePlus 8T (kebab, #66): Speaker_Mute_Switch does not reach the
         *  earpiece and top speaker, which hang off an NXP TFA98xx stereo
         *  smart PA; 'stereo Stop' 1 1 silences both, and 0 0 after the call
         *  gives them back.  The control is absent on other kona phones, and
         *  the writes fail silently there. */
        fun kona() = DeviceProfile(
            name = "SM8250 (kona)",
            mixerSetupCmd = buildString {
                append("mkdir -p /data/local/tmp/gsm2sip-dmic; ")
                for (i in 1..8) {
                    append("line=\$(tinymix 'DMIC${i}_MIXER Switch' 2>/dev/null); v=\${line##*: }; echo \"\$v\" | tr -d ' \\r' > /data/local/tmp/gsm2sip-dmic/${i}; ")
                    append("tinymix 'DMIC${i}_MIXER Switch' Off 2>/dev/null; ")
                }
                append("tinymix 'Speaker_Mute_Switch' On 2>/dev/null; ")
                append("tinymix 'stereo Stop' 1 1 2>/dev/null; ")
                for (p in listOf(1, 2, 4, 5, 9)) {
                    append("tinymix 'Incall_Music Audio Mixer MultiMedia$p' 1 1 2>/dev/null; ")
                }
                append("tinymix 'Voc Rec Config' 2 2>/dev/null; ")
            },
            mixerRestoreCmd = buildString {
                append("tinymix 'Speaker_Mute_Switch' Off 2>/dev/null; ")
                append("tinymix 'stereo Stop' 0 0 2>/dev/null; ")
                for (p in listOf(1, 2, 4, 5, 9)) {
                    append("tinymix 'Incall_Music Audio Mixer MultiMedia$p' 0 0 2>/dev/null; ")
                }
                for (i in 1..8) {
                    append("v=\$(tr -d ' \\r' < /data/local/tmp/gsm2sip-dmic/${i} 2>/dev/null); case \"\$v\" in On|Off|0|1) tinymix 'DMIC${i}_MIXER Switch' \"\$v\" ;; esac; ")
                }
                append("rm -f /data/local/tmp/gsm2sip-dmic/1 /data/local/tmp/gsm2sip-dmic/2 /data/local/tmp/gsm2sip-dmic/3 /data/local/tmp/gsm2sip-dmic/4 /data/local/tmp/gsm2sip-dmic/5 /data/local/tmp/gsm2sip-dmic/6 /data/local/tmp/gsm2sip-dmic/7 /data/local/tmp/gsm2sip-dmic/8; ")
            },
            mixerIncallMusicCmd = buildString {
                append("tinymix 'Speaker_Mute_Switch' On 2>/dev/null; ")
                append("tinymix 'stereo Stop' 1 1 2>/dev/null; ")
                for (p in listOf(1, 2, 4, 5, 9)) {
                    append("tinymix 'Incall_Music Audio Mixer MultiMedia$p' 1 1 2>/dev/null; ")
                }
                for (i in 1..8) {
                    append("tinymix 'DMIC${i}_MIXER Switch' Off 2>/dev/null; ")
                }
            },
            mixerVerifyCmd = buildString {
                append("echo -n 'SpkMute='; tinymix 'Speaker_Mute_Switch' 2>&1; ")
                append("echo -n 'StereoStop='; tinymix 'stereo Stop' 2>&1; ")
                append("echo -n 'IncallMM1='; tinymix 'Incall_Music Audio Mixer MultiMedia1' 2>&1; ")
                append("echo -n 'IncallMM5='; tinymix 'Incall_Music Audio Mixer MultiMedia5' 2>&1; ")
                append("echo -n 'VocRecCfg='; tinymix 'Voc Rec Config' 2>&1; ")
                append("echo -n ' dmicSaved='; cat /data/local/tmp/gsm2sip-dmic/1 /data/local/tmp/gsm2sip-dmic/2 /data/local/tmp/gsm2sip-dmic/3 /data/local/tmp/gsm2sip-dmic/4 /data/local/tmp/gsm2sip-dmic/5 /data/local/tmp/gsm2sip-dmic/6 /data/local/tmp/gsm2sip-dmic/7 /data/local/tmp/gsm2sip-dmic/8 2>/dev/null")
            },
            // Announce the call so the HAL opens in-call recording. Unknown
            // VSIDs are rejected and do not hurt the one that is actually up.
            halCallActiveVsids = listOf("10c01000", "10dc1000", "11c05000", "11dc5000"),
            captureSilenceFrames = 300,
            mixerCaptureCmd = buildString {
                append("tinymix 'Voc Rec Config' 2 2>/dev/null; ")
                append("tinymix 'stereo Stop' 1 1 2>/dev/null; ")
                for (p in listOf(1, 2, 4, 8, 9)) {
                    append("tinymix 'MultiMedia$p Mixer VOC_REC_UL' 0 0 2>/dev/null; ")
                    append("tinymix 'MultiMedia$p Mixer VOC_REC_DL' 1 1 2>/dev/null; ")
                }
                for (i in 1..8) {
                    append("tinymix 'DMIC${i}_MIXER Switch' Off 2>/dev/null; ")
                }
            },
            musicVolPercent = 100,
            captureGain = 1,
            playbackGain = 1,
            noiseGateThreshold = 0,
            echoGateThreshold = 300,
            doubleTalkRatio = 1.5f,
            requireSpeakerMode = true,
            muteUplinkMic = true,
            incallMusicParam = "incall_music_enabled",
            voiceDownlinkWorks = true,
            playbackToTelephonyTx = true,
            incallMusicBeforeTrack = true,
            playbackStereo = true,
            playbackLowLatency = false,
            routeChangeDelayMs = 500,
            appopsPropagationMs = 300,
        )
        /**
         * Motorola Edge+ 2023 — Snapdragon 8 Gen 2 (Kalama / SM8550).
         *
         * Uses Android's dedicated incall_music_uplink output route.
         * No Kona-specific mixer controls: those controls are not present
         * on the Kalama audio HAL.
         */
        fun kalama() = DeviceProfile(
            name = "Kalama (SM8550)",
            mixerSetupCmd = "",
            mixerRestoreCmd = "",
            mixerIncallMusicCmd = "",
            mixerVerifyCmd = "",
            musicVolPercent = 100,
            captureGain = 1,
            playbackGain = 1,
            noiseGateThreshold = 350,
            echoGateThreshold = 300,
            doubleTalkRatio = 1.5f,
            requireSpeakerMode = true,
            incallMusicParam = "incall_music_enabled",
            voiceDownlinkWorks = true,
            playbackToTelephonyTx = true,
            incallMusicBeforeTrack = true,
            playbackStereo = true,
            playbackLowLatency = false,
            routeChangeDelayMs = 500,
            appopsPropagationMs = 300,
        )

        // Match only the XT2533-4. Some builds expose the SoC but hide
        // ro.board.platform from apps. The older g100 (nio) is unrelated.
        internal fun matchesParrot(model: String, device: String, platform: String, socModel: String) =
            model == "xt2533-4" && device == "portov" &&
                (platform == "parrot" || socModel == "sm7435")

        /** moto g100 XT2533-4, stock Motorola Android 15 (QTI AIDL).
         *  Both voice_tx and in_call_music expose TELEPHONY_TX. Open the
         *  stereo music track in call mode and verify both active routes. */
        fun parrot() = DeviceProfile(
            name = "moto g100 XT2533-4 (parrot / SM7435)",
            mixerSetupCmd = "",
            mixerRestoreCmd = "",
            mixerIncallMusicCmd = "",
            mixerVerifyCmd = "",
            musicVolPercent = 100,
            captureGain = 1,
            playbackGain = 1,
            noiseGateThreshold = 0,
            echoGateThreshold = 300,
            doubleTalkRatio = 1.5f,
            requireSpeakerMode = false,
            incallMusicParam = "",
            voiceDownlinkWorks = true,
            playbackToTelephonyTx = true,
            incallMusicBeforeTrack = true,
            playbackStereo = true,
            playbackLowLatency = false,
            silenceLocalAudio = true,
            captureFromTelephonyRx = true,
            requireTelephonyRoute = true,
            silenceFallback = false,
            playbackLeaksIntoCapture = false,
            routeChangeDelayMs = 500,
            appopsPropagationMs = 300,
        )

        /** Generic Qualcomm device — tries incall_music, generic controls */
        fun genericQualcomm() = DeviceProfile(
            name = "Generic Qualcomm",
            mixerSetupCmd = buildString {
                append("tinymix 'Voice Rx Device Mute' 1 2>/dev/null; ")
                append("tinymix 'Voice Tx Mute' 0 2>/dev/null; ")
                append("tinymix 'Incall_Music Audio Mixer MultiMedia1' 1 2>/dev/null; ")
                append("tinymix 'Incall_Music Audio Mixer MultiMedia2' 1 2>/dev/null")
            },
            mixerRestoreCmd = buildString {
                append("tinymix 'Voice Rx Device Mute' 0 2>/dev/null")
            },
            mixerIncallMusicCmd = buildString {
                append("tinymix 'Incall_Music Audio Mixer MultiMedia1' 1 2>/dev/null; ")
                append("tinymix 'Incall_Music Audio Mixer MultiMedia2' 1 2>/dev/null; ")
                append("tinymix 'Voice Tx Mute' 0 2>/dev/null")
            },
            mixerVerifyCmd = buildString {
                append("echo -n 'VoiceRxDevMute='; tinymix 'Voice Rx Device Mute' 2>&1; ")
                append("echo -n 'VoiceTxMute='; tinymix 'Voice Tx Mute' 2>&1; ")
                append("echo -n 'IncallMM1='; tinymix 'Incall_Music Audio Mixer MultiMedia1' 2>&1; ")
                append("echo -n 'IncallMM2='; tinymix 'Incall_Music Audio Mixer MultiMedia2' 2>&1")
            },
            musicVolPercent = 20,
            captureGain = 1,
            playbackGain = 2,
            noiseGateThreshold = 350,
            echoGateThreshold = 300,
            doubleTalkRatio = 1.5f,
            requireSpeakerMode = true,
            incallMusicParam = "incall_music_enabled",
            voiceDownlinkWorks = false,
            routeChangeDelayMs = 500,
            appopsPropagationMs = 300,
        )

        // The stock audio HAL owns CALLFWD and its mixer paths. No raw mixer writes.
        fun a10Cvh1() = DeviceProfile(
            name = "Galaxy A10 CVH1 (Samsung CALLFWD)",
            mixerSetupCmd = "",
            mixerRestoreCmd = "",
            mixerIncallMusicCmd = "",
            mixerVerifyCmd = "",
            musicVolPercent = 20,
            captureGain = 1,
            playbackGain = 1,
            noiseGateThreshold = 0,
            echoGateThreshold = 300,
            doubleTalkRatio = 1.5f,
            requireSpeakerMode = false,
            incallMusicParam = "",
            voiceDownlinkWorks = true,
            playbackLeaksIntoCapture = false,
            primeCaptureBeforePlayback = false,
            silenceFallback = false,
            a10Bridge = true,
            audioRouteSettleDelayMs = 200L,
            routeChangeDelayMs = 500,
            appopsPropagationMs = 300,
        )

        /** Generic Samsung Exynos — minimal mixer, rely on Android APIs */
        fun genericExynos() = DeviceProfile(
            name = "Generic Exynos",
            mixerSetupCmd = buildString {
                append("tinymix 'Main Mic Switch' 0 2>/dev/null; ")
                append("tinymix 'Sub Mic Switch' 0 2>/dev/null; ")
                append("tinymix 'Third Mic Switch' 0 2>/dev/null")
            },
            mixerRestoreCmd = buildString {
                append("tinymix 'Main Mic Switch' 1 2>/dev/null; ")
                append("tinymix 'Sub Mic Switch' 1 2>/dev/null")
            },
            mixerIncallMusicCmd = "",  // May not have incall_music
            mixerVerifyCmd = buildString {
                append("echo -n 'MainMic='; tinymix 'Main Mic Switch' 2>&1; ")
                append("echo -n 'SubMic='; tinymix 'Sub Mic Switch' 2>&1")
            },
            musicVolPercent = 20,
            captureGain = 1,
            playbackGain = 2,
            noiseGateThreshold = 300,
            echoGateThreshold = 300,
            doubleTalkRatio = 1.5f,
            requireSpeakerMode = true,
            incallMusicParam = "incall_music_enabled",
            voiceDownlinkWorks = true,
            routeChangeDelayMs = 500,
            appopsPropagationMs = 300,
        )

        /** Unknown device — no mixer hacks, pure Android APIs */
        fun generic() = DeviceProfile(
            name = "Generic",
            mixerSetupCmd = "",
            mixerRestoreCmd = "",
            mixerIncallMusicCmd = "",
            mixerVerifyCmd = "",
            musicVolPercent = 20,
            captureGain = 1,
            playbackGain = 2,
            noiseGateThreshold = 300,
            echoGateThreshold = 300,
            doubleTalkRatio = 1.5f,
            requireSpeakerMode = true,
            incallMusicParam = "incall_music_enabled",
            voiceDownlinkWorks = true,
            routeChangeDelayMs = 500,
            appopsPropagationMs = 300,
        )
    }
}

/**
 * Call audio through two PCMs the audio HAL never opens, streamed by tinypcm
 * running as root (installed to /data/local/tmp by the Magisk module).
 *
 * The commands run through [RootShell], with tinymix resolved as for the
 * other mixer commands, in this order around one RTP session:
 * [setupCmd], the PCMs open, [connectCmd] ... [disconnectCmd], the PCMs
 * close, [teardownCmd].  Each is safe to run twice.
 */
data class RootPcmRoute(
    val card: Int,
    /** Playback PCM the agent is written to. */
    val playDevice: Int,
    /** Capture PCM run alongside playback and discarded, for a path that is
     *  only clocked while something captures through it; -1 for none. */
    val pacerDevice: Int = -1,
    /** Capture PCM the caller is read from. */
    val captureDevice: Int,
    /** Channels the PCMs are opened with.  The pipe is always mono. */
    val channels: Int = 2,
    /** Routes the PCMs need to exist at all: a PCM with nothing behind it
     *  fails to prepare. */
    val setupCmd: String,
    /** Once both stream: give the call our audio instead of its own. */
    val connectCmd: String,
    /** Before they close: give the call its own audio back. */
    val disconnectCmd: String,
    /** After: undo the rest of [setupCmd]. */
    val teardownCmd: String,
)

/**
 * Where [DeviceProfile.rootCapture] reads the caller from: an ALSA PCM that
 * tinycap opens under su, and the mixer commands around it.
 *
 * [setupCmd] runs in the same su invocation as tinycap, just before it, so
 * the routing is set by the time the PCM opens; [restoreCmd] runs once
 * capture stops.  Both are tinymix commands in the [DeviceProfile.resolveCmd]
 * sense.  [rate] must be a multiple of the codec rates (8000 and 16000).
 */
data class RootCapture(
    val card: Int,
    val device: Int,
    val rate: Int,
    val setupCmd: String = "",
    val restoreCmd: String = "",
)
