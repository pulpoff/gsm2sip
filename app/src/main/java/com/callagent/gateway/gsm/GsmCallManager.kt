package com.callagent.gateway.gsm

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.telecom.Call
import android.telecom.DisconnectCause
import android.telecom.CallAudioState
import android.telecom.InCallService
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.util.Log
import com.callagent.gateway.DeviceProfile
import com.callagent.gateway.RootShell

/**
 * GSM call manager: answers/makes/hangs up GSM calls, tracks state.
 *
 * Calls are controlled through the InCallService (GsmCallService).
 * Audio routing uses device-specific mixer controls via [DeviceProfile].
 *
 * SIP→GSM: AudioTrack (USAGE_MEDIA / deep-buffer) → incall_music →
 * HAL injects STREAM_MUSIC digitally into voice TX (uplink).
 *
 * GSM→SIP: VOICE_CALL capture provides digital uplink+downlink audio.
 *
 * ALL tinymix commands are batched into a single su call to minimise
 * JVM spawning on low-end devices.
 */
object GsmCallManager {

    private const val TAG = "GsmCallManager"


    /** Active device profile — initialized on first use. */
    val profile: DeviceProfile by lazy { DeviceProfile.detect() }

    // Current active GSM call
    @Volatile var activeCall: Call? = null; private set
    @Volatile var activeCallState: Int = Call.STATE_NEW; private set

    /**
     * Why the last GSM call ended.
     *
     * Read at STATE_DISCONNECTED and kept, because the bridge tears down
     * afterwards and the Call object may be invalidated by then — and the
     * cause is what decides the SIP status the server is told.
     */
    @Volatile var lastDisconnectCause: DisconnectCause? = null
        private set
    @Volatile var inCallService: InCallService? = null; private set

    @Volatile var listener: Listener? = null

    /** Optional callback for routing important audio diagnostics to the
     *  app log viewer (Settings tab).  Set by GatewayService. */
    @Volatile var logCallback: ((String) -> Unit)? = null

    /** Log to both Android logcat AND the app log viewer. */
    private fun appLog(msg: String) {
        Log.i(TAG, msg)
        logCallback?.invoke(msg)
    }

    /**
     * Key presses from the SIP side, played on the GSM call.
     *
     * Call.playDtmfTone()/stopDtmfTone() go through Telecom to the telephony
     * stack, which signals them the right way for the bearer: RFC 4733 events
     * on VoLTE/VoWiFi, START/STOP DTMF to the modem on a circuit-switched
     * call.  Either way the IVR receives a clean digit, which in-band tones
     * squeezed through AMR do not reliably give it.
     */
    val dtmfRelay = com.callagent.gateway.rtp.DtmfRelay(
        sink = object : com.callagent.gateway.rtp.DtmfSink {
            override fun start(digit: Char) {
                val call = activeCall ?: throw IllegalStateException("no GSM call")
                if (activeCallState != Call.STATE_ACTIVE) {
                    throw IllegalStateException("GSM call not active (state=$activeCallState)")
                }
                call.playDtmfTone(digit)
            }
            override fun stop() {
                activeCall?.stopDtmfTone()
            }
        },
        log = { appLog(it) }
    )

    interface Listener {
        /** Incoming GSM call ringing — caller number provided */
        fun onIncomingGsmCall(call: Call, number: String)
        /** GSM call connected (active) */
        fun onGsmCallActive(call: Call)
        /** GSM call state changed */
        fun onGsmCallStateChanged(call: Call, state: Int)
        /** GSM call ended */
        fun onGsmCallEnded(call: Call)
    }

    // ── InCallService callbacks ─────────────────────────

    fun onCallAdded(call: Call, service: InCallService) {
        inCallService = service
        activeCall = call
        activeCallState = call.state
        lastDisconnectCause = null
        // Release the previous call's object; the dedupe only needs to span
        // one call's own disconnect.
        endedCall = null

        val number = call.details?.handle?.schemeSpecificPart ?: "unknown"

        when (call.state) {
            Call.STATE_RINGING -> {
                Log.i(TAG, "Incoming GSM call from $number")
                // Silence the ringtone immediately — this is a gateway device,
                // not a user-facing phone.  The call will be auto-answered
                // once the SIP leg is established.
                try {
                    val am = service.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                    am.setStreamVolume(AudioManager.STREAM_RING, 0, 0)
                } catch (e: Exception) {
                    Log.w(TAG, "Ringer silence failed: ${e.message}")
                }
                listener?.onIncomingGsmCall(call, number)
            }
            Call.STATE_DIALING, Call.STATE_CONNECTING -> {
                Log.i(TAG, "Outgoing GSM call to $number")
            }
            Call.STATE_ACTIVE -> {
                Log.i(TAG, "GSM call active: $number")
                configureAudioBridge()
                listener?.onGsmCallActive(call)
            }
        }
    }

    /** The call already reported as ended, so it is reported exactly once.
     *
     *  A disconnect arrives twice: once as a STATE_DISCONNECTED callback and
     *  again as onCallRemoved.  Both used to fire onGsmCallEnded, so the
     *  orchestrator tore the bridge down twice for one call — harmless only
     *  because tearDown happens to be state-guarded, which is not a property
     *  worth depending on. */
    @Volatile private var endedCall: Call? = null

    /**
     * The caller as the SIP side should see it: (number, display name).  A
     * withheld / unknown / payphone caller has no usable number; it is sent
     * as "anonymous" with a name instead of the literal word "unknown", which
     * softphones showed and offered to call back.
     */
    fun callerOf(call: Call?): Pair<String, String> {
        val d = call?.details
        val number = d?.handle?.schemeSpecificPart.orEmpty()
        return when {
            d?.handlePresentation == android.telecom.TelecomManager.PRESENTATION_RESTRICTED -> "anonymous" to "Withheld"
            d?.handlePresentation == android.telecom.TelecomManager.PRESENTATION_PAYPHONE -> "anonymous" to "Payphone"
            number.isBlank() || d?.handlePresentation == android.telecom.TelecomManager.PRESENTATION_UNKNOWN ->
                "anonymous" to "Unknown"
            else -> number to number
        }
    }



    private fun notifyCallEnded(call: Call) {
        if (endedCall === call) return
        endedCall = call
        listener?.onGsmCallEnded(call)
    }

    /**
     * Telecom has unbound the InCallService.
     *
     * [inCallService] is a static reference to a Service — a full Context —
     * and nothing ever cleared it, so every unbind/rebind cycle (dialer role
     * change, service restart) left the previous instance pinned for the life
     * of the process.
     */
    fun onServiceUnbound(service: InCallService) {
        if (inCallService === service) {
            inCallService = null
            Log.i(TAG, "InCallService unbound")
        }
    }

    fun onCallRemoved(call: Call) {
        Log.i(TAG, "GSM call removed")
        if (activeCall == call) {
            activeCall = null
            activeCallState = Call.STATE_DISCONNECTED
        }
        restoreAudio()
        notifyCallEnded(call)
    }

    fun onCallStateChanged(call: Call, state: Int) {
        activeCallState = state

        when (state) {
            Call.STATE_RINGING -> {
                // Handle calls that arrive as STATE_NEW in onCallAdded and
                // transition to RINGING via the callback.  Without this,
                // the orchestrator never learns about the incoming call.
                val number = call.details?.handle?.schemeSpecificPart ?: "unknown"
                Log.i(TAG, "GSM call ringing: $number (via state change)")
                listener?.onIncomingGsmCall(call, number)
            }
            Call.STATE_ACTIVE -> {
                Log.i(TAG, "GSM call active")
                configureAudioBridge()
                listener?.onGsmCallActive(call)
            }
            Call.STATE_DISCONNECTED -> {
                lastDisconnectCause = try {
                    call.details?.disconnectCause
                } catch (e: Exception) {
                    Log.w(TAG, "Disconnect cause unavailable: ${e.message}")
                    null
                }
                Log.i(TAG, "GSM call disconnected (cause=${lastDisconnectCause?.code})")
                notifyCallEnded(call)
                if (activeCall == call) {
                    activeCall = null
                }
            }
        }
        listener?.onGsmCallStateChanged(call, state)
    }

    // ── Call control ────────────────────────────────────

    /** Keep this device's own output quiet for the life of the gateway.
     *
     *  The network's early media — the operator's balance warning, then the
     *  ringback — is already playing through the modem's voice path before
     *  Telecom ever reports the call, and the app deliberately does not answer
     *  the call until an extension picks up.  Muting per call therefore cannot
     *  cover the start of it: by the time a call callback runs, part of the
     *  notice has been heard (2026-11-30, MT6765).  So the mutes go on when the
     *  gateway starts and stay on; the caller still hears their own announcement
     *  from the network, which is where it belongs.
     *
     *  Called from [GatewayService] at start, and again whenever a call becomes
     *  ACTIVE — the HAL reprograms the voice path on that transition and drops
     *  these with it.  Deliberately absent from [DeviceProfile.halCallParamsRestore]:
     *  on a gateway there is nothing to restore them for. */
    fun muteLocalOutput(context: Context) {
        val params = profile.halLocalMutes
        if (params.isEmpty()) return
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        try {
            for (p in params) am.setParameters(p)
            Log.i(TAG, "Local output muted for the gateway: ${params.joinToString()}")
        } catch (e: Exception) {
            Log.w(TAG, "Local output mute failed: ${e.message}")
        }
    }

    /** Apply a profile HAL parameter set, logging the outcome.  These go through
     *  AudioManager because the MediaTek HAL only accepts the Set_* flags that
     *  way — the ALSA voice controls are overwritten when it programs a path. */
    private fun applyHalParams(params: List<String>, what: String) {
        if (params.isEmpty()) return
        val am = inCallService?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        try {
            for (p in params) am.setParameters(p)
            Log.i(TAG, "$what: ${params.joinToString()}")
        } catch (e: Exception) {
            Log.w(TAG, "$what failed: ${e.message}")
        }
    }

    /** Answer a ringing GSM call */
    fun answerCall(call: Call? = activeCall) {
        call?.let {
            Log.i(TAG, "Answering GSM call")
            it.answer(it.details.videoState)
            if (profile.answerRetry) retryAnswerWhileRinging(it, 1)
        }
    }

    // On the Ulefone Metal the modem accepts ATA ~1.6 s after the call
    // appears, so a short interval keeps the answer close to that.
    private const val ANSWER_RETRY_DELAY_MS = 250L
    private const val ANSWER_RETRY_MAX = 20

    /**
     * Ask again while the call is still ringing (profiles with
     * [DeviceProfile.answerRetry] only).
     *
     * The SIP side can answer before the modem is ready for it: the Ulefone
     * Metal (MediaTek) sends its first RING ~1.6 s after the incoming-call
     * notification and an ATA before that returns `+CME ERROR: 604`.  The
     * call then just keeps ringing for the caller; the gateway used to ask
     * once and never again.
     *
     * A retry sent after the modem has already accepted the answer, but before
     * Telecom reports ACTIVE, makes one more ATA that the modem rejects (604) —
     * harmless, and it stops as soon as the call is no longer ringing.
     */
    private fun retryAnswerWhileRinging(call: Call, attempt: Int) {
        if (attempt > ANSWER_RETRY_MAX) return
        Handler(Looper.getMainLooper()).postDelayed({
            try {
                if (call.state == Call.STATE_RINGING) {
                    Log.i(TAG, "GSM call still ringing — answering again ($attempt/$ANSWER_RETRY_MAX)")
                    call.answer(call.details.videoState)
                    retryAnswerWhileRinging(call, attempt + 1)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Answer retry failed: ${e.message}")
            }
        }, ANSWER_RETRY_DELAY_MS)
    }

    /** Reject a ringing GSM call */
    fun rejectCall(call: Call? = activeCall) {
        call?.let {
            Log.i(TAG, "Rejecting GSM call")
            it.reject(false, "")
        }
    }

    /** Hang up active GSM call */
    fun hangupCall(call: Call? = activeCall) {
        call?.let {
            Log.i(TAG, "Hanging up GSM call")
            it.disconnect()
        }
    }

    /** Place outgoing GSM call via the SIM */
    /**
     * Place an outgoing GSM call.
     *
     * Uses TelecomManager.placeCall rather than startActivity(ACTION_CALL).
     * The gateway dials from a foreground service with no visible Activity,
     * and Android 15+ blocks background activity launches, so the intent form
     * never reaches Telecom at all — it is dropped with BAL_BLOCK and the call
     * simply never happens.  placeCall is a binder call into Telecom, needs no
     * Activity, and we hold CALL_PHONE (plus CALL_PRIVILEGED as a priv-app);
     * as the default dialer, Telecom hands the call back to our InCallService.
     *
     * The ACTION_CALL path is kept as a fallback for the case where Telecom
     * refuses the direct call — it still works whenever an Activity is up.
     */
    /**
     * True for dial strings that are MMI/USSD codes rather than phone numbers
     * — anything containing '*' or '#', e.g. *132# (balance) or *#06# (IMEI).
     *
     * These must never reach placeCall: Telecom rejects them with
     * "Connection is null, DIALED_MMI", and on this build that took
     * TelephonyConnectionService down with it.
     */
    fun isMmiCode(dialString: String): Boolean {
        val s = dialString.trim()
        return s.isNotEmpty() && (s.contains('*') || s.contains('#'))
    }

    /**
     * Run an MMI/USSD code and report the network's answer via [onResult].
     *
     * USSD codes (those ending in '#') go through sendUssdRequest, which hands
     * the reply back to us so it can be logged — useful on a headless gateway
     * where nobody is watching for a system dialog.  Anything else (IMEI
     * lookups, call-forwarding shortcuts) goes to Telecom's own MMI handling.
     */
    @SuppressLint("MissingPermission")
    fun sendMmi(context: Context, dialString: String, onResult: (String) -> Unit) {
        val code = dialString.trim()
        if (code.endsWith("#")) {
            try {
                val telephony =
                    context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
                telephony.sendUssdRequest(
                    code,
                    object : TelephonyManager.UssdResponseCallback() {
                        override fun onReceiveUssdResponse(
                            tm: TelephonyManager, request: String, response: CharSequence
                        ) {
                            Log.i(TAG, "USSD $request → $response")
                            onResult(response.toString())
                        }

                        override fun onReceiveUssdResponseFailed(
                            tm: TelephonyManager, request: String, failureCode: Int
                        ) {
                            Log.w(TAG, "USSD $request failed (code $failureCode)")
                            onResult("USSD $request failed (code $failureCode)")
                        }
                    },
                    Handler(Looper.getMainLooper())
                )
                return
            } catch (e: Exception) {
                Log.w(TAG, "sendUssdRequest failed (${e.message}) — falling back to Telecom")
            }
        }
        try {
            val telecom = context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
            val handled = telecom.handleMmi(code)
            onResult(if (handled) "MMI $code sent" else "MMI $code not recognised")
        } catch (e: Exception) {
            onResult("MMI $code failed: ${e.message}")
        }
    }

    @SuppressLint("MissingPermission")
    /**
     * [headless]: the call comes from SIP, with nobody at the screen to answer
     * Telecom's "which SIM?" — so it must name its SIM or be refused.  The
     * in-app dialler passes false and lets a dual-SIM phone ask.
     */
    fun makeCall(
        context: Context,
        destination: String,
        outboundCid: String? = null,
        headless: Boolean = false,
    ): Boolean {
        Log.i(TAG, "Making GSM call to $destination (outbound CID=${outboundCid ?: "none"})")
        val uri = Uri.fromParts("tel", destination, null)
        val telecom = context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
        // One SIM: it is the only way out, so the caller ID has nothing to
        // choose between.  Requiring it to match anyway refused every
        // outbound call from a server that sends an extension or an account
        // name as the caller ID — which was the README's own example.  The
        // match is only needed where a wrong guess would dial from the wrong
        // number: on a dual-SIM phone.
        val sims = simPhoneAccounts(context, telecom)
        val account = when {
            sims.size == 1 -> sims.single().also {
                if (outboundCid != null && findPhoneAccountForCid(context, telecom, outboundCid) == null) {
                    Log.i(TAG, "Outbound CID $outboundCid matches no SIM; single SIM, dialling on it anyway")
                }
            }
            outboundCid != null -> findPhoneAccountForCid(context, telecom, outboundCid)
            else -> null
        }
        if (account == null && (headless || outboundCid != null)) {
            Log.e(TAG, "Outbound CID ${outboundCid ?: "none"} selects no unique SIM among ${sims.size}; refusing to dial")
            return false
        }
        try {
            val extras = Bundle()
            if (account != null) {
                extras.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, account)
                Log.i(TAG, "Dialling on SIM phone account ${account.id}")
            }
            telecom.placeCall(uri, extras)
            return true
        } catch (e: Exception) {
            Log.w(TAG, "placeCall failed (${e.message}) — falling back to ACTION_CALL")
        }
        // An ACTION_CALL intent cannot reliably carry the selected account
        // from a background service.  Refuse rather than dial on the wrong
        // SIM — unless there is only one SIM to dial on.
        if (account != null && sims.size != 1) return false
        try {
            context.startActivity(
                Intent(Intent.ACTION_CALL, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            return true
        } catch (e: Exception) {
            Log.e(TAG, "ACTION_CALL fallback failed: ${e.message}")
            return false
        }
    }

    /**
     * The subscription a telephony PhoneAccount belongs to, or
     * INVALID_SUBSCRIPTION_ID.
     *
     * TelephonyManager.getSubscriptionId(PhoneAccountHandle) only exists from
     * Android 11.  Below that the call throws NoSuchMethodError, an Error that
     * `catch (e: Exception)` lets through, and the gateway crashed on every
     * incoming call on the S4 Mini (Android 9).  There the account id is the
     * SIM's ICCID (PstnPhoneAccountHandle), so match it against the active
     * subscriptions; some builds use the subId itself as the id.
     */
    @SuppressLint("MissingPermission", "NewApi")
    fun subscriptionIdOf(context: Context, account: PhoneAccountHandle): Int {
        val invalid = SubscriptionManager.INVALID_SUBSCRIPTION_ID
        return try {
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                context.getSystemService(TelephonyManager::class.java).getSubscriptionId(account)
            } else {
                val subs = context.getSystemService(SubscriptionManager::class.java)
                    ?.activeSubscriptionInfoList.orEmpty()
                val id = account.id.orEmpty().trimEnd('F', 'f')
                subs.firstOrNull { sub ->
                    val icc = sub.iccId.orEmpty().trimEnd('F', 'f')
                    icc.isNotEmpty() && id.isNotEmpty() && (icc.startsWith(id) || id.startsWith(icc))
                }?.subscriptionId
                    ?: id.toIntOrNull()?.takeIf { n -> subs.any { it.subscriptionId == n } }
                    ?: subs.singleOrNull()?.subscriptionId
                    ?: invalid
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Could not resolve subscription for phone account: ${e.message}")
            invalid
        }
    }

    /** The call-capable accounts that belong to an active SIM. */
    @SuppressLint("MissingPermission")
    private fun simPhoneAccounts(context: Context, telecom: TelecomManager): List<PhoneAccountHandle> {
        return try {
            telecom.callCapablePhoneAccounts.filter {
                subscriptionIdOf(context, it) != SubscriptionManager.INVALID_SUBSCRIPTION_ID
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not enumerate SIM phone accounts: ${e.message}")
            emptyList()
        }
    }

    /**
     * Resolve an outbound caller ID to the PhoneAccount belonging to that SIM.
     * The configured own_number_slot_N values are deliberately used instead
     * of the number reported by the SIM: carriers often leave line1Number
     * blank or expose it in a different format.
     */
    @SuppressLint("MissingPermission")
    private fun findPhoneAccountForCid(
        context: Context,
        telecom: TelecomManager,
        outboundCid: String
    ): PhoneAccountHandle? {
        val prefs = com.callagent.gateway.Storage.prefs(context)
        val configuredFallback = prefs.getString("own_number", "")?.trim().orEmpty()
        val accounts = try {
            telecom.callCapablePhoneAccounts
        } catch (e: Exception) {
            Log.w(TAG, "Could not enumerate phone accounts: ${e.message}")
            return null
        }

        val sm = context.getSystemService(SubscriptionManager::class.java)
        // The legacy own_number value was assigned to the lowest active slot
        // when the per-SIM fields were introduced.  Do not apply it to every
        // account on a dual-SIM phone, or an unset slot could steal the match.
        val lowestActiveSlot = try {
            sm.activeSubscriptionInfoList
                ?.map { it.simSlotIndex }
                ?.filter { it >= 0 }
                ?.minOrNull()
        } catch (_: Exception) {
            null
        }
        val matches = mutableListOf<PhoneAccountHandle>()
        for (account in accounts) {
            val subId = subscriptionIdOf(context, account)
            if (subId == SubscriptionManager.INVALID_SUBSCRIPTION_ID) continue

            val slot = try {
                sm.getActiveSubscriptionInfo(subId)?.simSlotIndex ?: -1
            } catch (e: Exception) {
                Log.w(TAG, "Could not resolve SIM slot for subscription $subId: ${e.message}")
                -1
            }
            if (slot < 0) continue

            val slotNumber = prefs.getString("own_number_slot_$slot", "")
                ?.trim()
                ?.ifEmpty { null }
            val configured = slotNumber ?: if (accounts.size == 1 || slot == lowestActiveSlot) {
                configuredFallback
            } else {
                ""
            }
            if (configured.isNotEmpty() && samePhoneNumber(outboundCid, configured)) {
                Log.i(TAG, "Outbound CID $outboundCid matched SIM slot $slot (subscription $subId)")
                matches += account
            } else {
                Log.d(TAG, "SIM slot $slot candidate number=${configured.ifEmpty { "unset" }} did not match CID $outboundCid")
            }
        }
        if (matches.size != 1) {
            Log.w(TAG, "Outbound CID $outboundCid matched ${matches.size} SIM accounts; cannot select a unique SIM")
            return null
        }
        return matches.single()
    }

    private fun samePhoneNumber(first: String, second: String): Boolean {
        val a = first.filter(Char::isDigit)
        val b = second.filter(Char::isDigit)
        if (a.length < 10 || b.length < 10) return false
        if (a == b) return true
        // US national numbers may be configured with or without +1.  Do not
        // match arbitrary last-seven/last-ten digits across other countries.
        return (a.length == 11 && a.startsWith('1') && a.drop(1) == b) ||
            (b.length == 11 && b.startsWith('1') && b.drop(1) == a)
    }

    /** Music volume percent — from device profile. */
    /**
     * Manual trim on the agent's level into the GSM uplink, -3..+3, 0 being
     * the device profile's own value.
     *
     * It multiplies [DeviceProfile.playbackGain] rather than the music stream
     * volume, because the stream is not where the loudness lives: it clips
     * above about 14% on the devices that inject through incall_music, so
     * raising it buys distortion rather than level.  The digital gain applied
     * before the AudioTrack write is the one that carries.
     *
     * Steps are geometric so a step means the same thing on a profile that
     * starts at gain 1 and one that starts at 2.
     */
    @Volatile var agentVolumeStep: Int = 0

    private val AGENT_GAIN_FACTORS =
        doubleArrayOf(0.40, 0.55, 0.75, 1.0, 1.4, 2.0, 2.8)

    /** Multiplier the step asks for, 1.0 at step 0. */
    val agentGainFactor: Double
        get() = AGENT_GAIN_FACTORS[agentVolumeStep.coerceIn(-3, 3) + 3]

    val MUSIC_VOL_PERCENT: Int get() = profile.musicVolPercent

    /** Run mixer discovery once on first audio bridge setup. */
    @Volatile private var discoveryDone = false

    private fun runMixerDiscovery() {
        if (discoveryDone) return
        discoveryDone = true
        Thread({
            try {
                val discovery = DeviceProfile.discoverMixerControls(profile)
                for (line in discovery.lines()) {
                    if (line.isNotBlank()) Log.i(TAG, "MixerDiscovery: $line")
                }
                // Send summary to app log viewer (not the full dump)
                val cards = discovery.lines()
                    .filter { it.contains("[") && it.contains("]") && it.contains(":") }
                    .joinToString(", ") { it.trim() }
                val tinymix = if (DeviceProfile.tinymixBin.isNotEmpty())
                    DeviceProfile.tinymixBin else "NOT FOUND"
                appLog("ALSA: tinymix=$tinymix cards=[$cards]")
            } catch (e: Exception) {
                appLog("Mixer discovery failed: ${e.message}")
            }
        }, "MixerDiscovery").start()
    }

    /** Configure audio for GSM↔SIP bridge using the active device profile. */
    private fun configureAudioBridge() {
        try {
            // The call is answered: the HAL reprograms the voice path on this
            // transition, dropping the local-output mutes with it — that is the
            // ~ms-1s of the far end that used to reach this speaker between the
            // answer and the bridge.  setParameters() is synchronous through
            // AudioFlinger into the HAL, so re-asserting it first — ahead of the
            // mixer discovery below and before any thread is spawned — closes
            // the gap.  The RTP session applies the full in-call set, uplink
            // included, once its AudioRecord exists.  A monitor that is already
            // running keeps the speaker audible instead — that is its purpose.
            applyHalParams(
                if (monitoring) profile.halLocalUnmutes else profile.halLocalMutes,
                if (monitoring) "Answer: local output left audible for the monitor"
                else "Answer: local output mutes re-asserted",
            )
            // Run ALSA mixer discovery on first call for diagnostics
            runMixerDiscovery()

            inCallService?.let { service ->
                val audioManager = service.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

                // Samsung HAL params (incall_music_enabled, g_call_path, etc.)
                // are NOT set here — they fire in RtpSession.enableIncallMusic()
                // AFTER the AudioRecord is running.  Setting them before capture
                // kills VOICE_CALL capture (confirmed v2.8.33).

                if (profile.requireSpeakerMode) {
                    service.setAudioRoute(CallAudioState.ROUTE_SPEAKER)
                }

                if (profile.silenceLocalAudio || profile.muteUplinkMic) {
                    // Mute through Telecom as well as AudioManager.  Telecom
                    // owns the call's mute state and re-applies it whenever the
                    // audio route changes, so an AudioManager-only mute can be
                    // quietly undone underneath us.
                    try {
                        service.setMuted(true)
                        appLog("Telecom mute requested")
                    } catch (e: Exception) {
                        Log.w(TAG, "Telecom setMuted failed: ${e.message}")
                    }
                }

                audioManager?.let { am ->
                    // Do NOT set isMicrophoneMute = true here!
                    // v2.8.50: Samsung Exynos HAL interprets mic mute as "mute
                    // entire voice uplink to modem", which blocks NSRC-injected
                    // AudioTrack audio from reaching the caller.
                    // MSM8930: mic muting is handled at ALSA level (DEC MUX=ZERO,
                    // MICBIAS=0) in mixerSetupCmd — no need for API-level mute.
                    // Profiles that silence the handset re-mute in
                    // enforceVolumes() immediately below.
                    if (!profile.silenceLocalAudio && !profile.muteUplinkMic) {
                        am.isMicrophoneMute = false
                    } else if (profile.muteUplinkMic) {
                        am.isMicrophoneMute = true
                        appLog("Uplink mic muted via AudioManager")
                    }
                    enforceVolumes(am)

                    // Delay mixer/volume setup until speaker route change settles.
                    Thread({
                        try {
                            Thread.sleep(profile.routeChangeDelayMs)
                            enforceVolumes(am)
                            batchMixerSetup()
                        } catch (_: Exception) {}
                    }, "VolEnforce").start()

                    // Samsung Exynos re-route dance REMOVED (v2.8.39):
                    // v2.8.38 tried earpiece→speaker re-route at t=3s to force HAL
                    // voice path recreation with incall_music ausage.  Results:
                    //   - Audio moved from speaker to earpiece and STAYED there
                    //   - 300ms delay was insufficient for route to settle
                    //   - No incall_music mixer controls exist on Exynos 9820 anyway
                    //     (confirmed: 1267 tinymix controls, zero match incall/inject)
                    //   - No ausage config files on this firmware
                    // The re-route served no purpose and broke speaker mode.

                    val tinymixStatus = if (DeviceProfile.tinymixBin.isNotEmpty()) "available" else "NOT FOUND"
                    val route = if (profile.requireSpeakerMode) "speaker" else "earpiece"
                    appLog("Audio bridge: $route, mode=${am.mode}, tinymix=$tinymixStatus, profile=${profile.name}")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to configure audio: ${e.message}")
        }
    }

    /** True while SNOOP is on — see the first branch of [enforceVolumes]. */
    @Volatile var monitoring = false
        private set

    /** Turn SNOOP's speaker path on or off and re-apply the volumes. */
    fun setMonitoring(am: AudioManager, on: Boolean) {
        monitoring = on
        // The local-output mutes are what keep the handset quiet for a normal
        // bridged call; SNOOP wants the call audible, so they come off while it
        // is on and go back on when it stops (2026-11-30: monitor on, nothing
        // audible, because the mute was still in place).
        applyLocalOutput(am, muted = !on)
        // Snooping is listening on the loudspeaker, so the call has to be routed
        // there too — the downlink mute being clear only means the earpiece is
        // allowed to play it.
        try {
            inCallService?.setAudioRoute(
                if (on) android.telecom.CallAudioState.ROUTE_SPEAKER
                else android.telecom.CallAudioState.ROUTE_EARPIECE
            )
        } catch (e: Exception) {
            Log.w(TAG, "Snoop route change failed: ${e.message}")
        }
        enforceVolumes(am)
    }

    /** Apply or clear the profile's local-output mutes.  See
     *  [DeviceProfile.halLocalMutes] and [DeviceProfile.halLocalUnmutes]. */
    private fun applyLocalOutput(am: AudioManager, muted: Boolean) {
        val params = if (muted) profile.halLocalMutes else profile.halLocalUnmutes
        if (params.isEmpty()) return
        try {
            for (p in params) am.setParameters(p)
            Log.i(TAG, if (muted) "Local output muted: ${params.joinToString()}"
                          else "Local output audible for monitor: ${params.joinToString()}")
        } catch (e: Exception) {
            Log.w(TAG, "Local output ${if (muted) "mute" else "unmute"} failed: ${e.message}")
        }
    }

    /** True when the call itself plays on the speaker while snooping, so the
     *  monitor track must carry only the agent (or the caller is heard twice). */
    val monitorCarriesCallAudio: Boolean get() = profile.monitorCallAudioFromHal

    /** Set audio stream volumes for the GSM↔SIP bridge.
     *  Called multiple times: immediately, after delayed route change,
     *  and from RtpSession as a secondary safeguard. */
    fun enforceVolumes(am: AudioManager) {
        // Clear any stale ADJUST_MUTE flag from a previous call.
        // CRITICAL: Do NOT use ADJUST_MUTE on STREAM_VOICE_CALL — on
        // MSM8930 it kills the incall_music injection path, preventing
        // the agent's audio from reaching the GSM caller.  Speaker
        // silencing is handled by muteVoiceRx() at the ALSA mixer level.
        try {
            am.adjustStreamVolume(AudioManager.STREAM_VOICE_CALL, AudioManager.ADJUST_UNMUTE, 0)
        } catch (_: SecurityException) {}

        if (profile.silenceLocalAudio && monitoring) {
            // SNOOP on: the call itself is what plays on the speaker — unmute
            // and raise the voice stream (the caller), and RtpSession's monitor
            // track adds the agent on the same stream.  The microphone stays
            // muted, so the room is never sent to either side.  Re-applied by
            // every enforceVolumes() call while snooping, so the call-setup
            // and 3-s safety passes cannot silence it again.
            try {
                am.adjustStreamVolume(AudioManager.STREAM_VOICE_CALL, AudioManager.ADJUST_UNMUTE, 0)
                val max = am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
                am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, (max * 7 + 9) / 10, 0)
            } catch (_: SecurityException) {}
            try { am.isMicrophoneMute = true } catch (_: Exception) {}
            appLog("Snoop: call audio on the speaker, mic muted")
            return
        }

        if (profile.silenceLocalAudio) {
            // Digital bridge: silence the handset itself.  Done through
            // AudioManager because it goes via the HAL, unlike the ALSA voice
            // mutes which the HAL overwrites when it programs the call path.
            try {
                am.adjustStreamVolume(AudioManager.STREAM_VOICE_CALL, AudioManager.ADJUST_MUTE, 0)
            } catch (_: SecurityException) {}
            try {
                am.isMicrophoneMute = true
            } catch (e: Exception) {
                Log.w(TAG, "Mic mute failed: ${e.message}")
            }
            appLog("Local audio silenced: speaker muted, mic muted (digital only)")
            return
        }

        // Voice call volume: controls caller's voice on speaker.
        // MSM8930: minimum (1) — speaker silenced by muteVoiceRx via tinymix.
        // Exynos 9820: 80% — no muteVoiceRx, need loud speaker for mic capture.
        // Volume=0 can confuse audio policy into treating call as inactive.
        // Clear any user mute on the voice stream before setting the in-call
        // level: a stream muted with ADJUST_MUTE does not reliably unmute from
        // a positive volume alone.
        try {
            am.adjustStreamVolume(AudioManager.STREAM_VOICE_CALL, AudioManager.ADJUST_UNMUTE, 0)
        } catch (_: SecurityException) {}
        try {
            val vcVol = if (profile.voiceCallVolPercent > 0) {
                val maxVc = am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
                (maxVc * profile.voiceCallVolPercent / 100).coerceAtLeast(1)
            } else {
                1
            }
            am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, vcVol, 0)
        } catch (_: SecurityException) {}
        // The verified A10 bridge owns music volume, including during the
        // delayed enforcement pass. Leave non-bridged media untouched.
        if (profile.a10Bridge) return
        // Music stream controls incall_music injection level into
        // the modem uplink.  Lower value = quieter speaker + quieter
        // agent voice for the GSM caller.
        val maxMusic = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val musicVol = (maxMusic * MUSIC_VOL_PERCENT / 100).coerceAtLeast(1)
        am.setStreamVolume(AudioManager.STREAM_MUSIC, musicVol, 0)
        // Read back actual values to confirm they stuck
        val actualVoice = am.getStreamVolume(AudioManager.STREAM_VOICE_CALL)
        val actualMusic = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val muted = am.isStreamMute(AudioManager.STREAM_VOICE_CALL)
        appLog("Vol: voice=$actualVoice(m=$muted), music=$actualMusic/$maxMusic(target=$musicVol)")
    }

    /** Restore audio state when call ends */
    private fun restoreAudio() {
        // The mixer restore is a root shell round trip, and this runs on the
        // main thread: onCallRemoved is an InCallService callback.  Setup
        // already does its su work on a thread of its own; teardown did not,
        // so the end of every call blocked the main thread until the shell
        // answered -- up to the full RootShell timeout when it was slow, and
        // for the whole timeout when root had been denied.  That stalls the
        // UI and the service's own callbacks together, since both live in
        // this one process.
        //
        // The caller's last frames are still playing through the HAL's voice path
        // after Telecom reports the call gone, so nothing here clears the
        // local-output mutes — they are not in halCallParamsRestore for this
        // profile, and [muteLocalOutput] keeps them on for the life of the
        // gateway.  That is what stops the tail of a call reaching the speaker.
        Thread({ batchMixerRestore() }, "MixerRestore").start()
        restoreAudioNow()
    }

    /** Put the audio stack back for ordinary phone use.  Note that the profile's
     *  local-output mutes are deliberately not part of this: see
     *  [muteLocalOutput]. */
    private fun restoreAudioNow() {
        // A call that arrived while the settle delay ran owns the audio stack
        // now; its own setup re-applies everything this would be undoing.
        val remaining = try { inCallService?.calls.orEmpty() } catch (_: Exception) { emptyList() }
        if (activeCall != null || remaining.isNotEmpty()) {
            Log.i(TAG, "Call still up (${remaining.size}) — audio restore skipped")
            return
        }
        try {
            inCallService?.let { service ->
                service.setAudioRoute(CallAudioState.ROUTE_EARPIECE)

                val audioManager = service.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                audioManager?.let { am ->
                    am.isMicrophoneMute = false
                    // Clear incall_music HAL parameter for clean state on next call
                    if (profile.incallMusicParam.isNotEmpty()) {
                        am.setParameters("${profile.incallMusicParam}=false")
                    }
                    // In-call HAL parameters (MediaTek): back to the defaults, so
                    // the next ordinary call on this phone has a live earpiece.
                    applyHalParams(profile.halCallParamsRestore, "HAL call params restored")

                    // Unmute voice call stream and restore volume for normal phone use
                    try {
                        try { am.isMicrophoneMute = false } catch (_: Exception) {}
                        am.adjustStreamVolume(AudioManager.STREAM_VOICE_CALL, AudioManager.ADJUST_UNMUTE, 0)
                    } catch (_: SecurityException) {}
                    try {
                        val maxVc = am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
                        am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, (maxVc * 2 / 3).coerceAtLeast(1), 0)
                    } catch (_: SecurityException) {}
                    Log.i(TAG, "Audio restored: earpiece, VoiceRx unmuted, echoRef=SLIM_RX, incall_music=false")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to restore audio: ${e.message}")
        }
    }

    /**
     * Set up mixer controls for audio bridge using the device profile.
     * All commands batched into a single su call for efficiency.
     *
     * Commands reference bare 'tinymix' — [DeviceProfile.resolveCmd] replaces
     * it with the discovered full path at runtime.
     */
    fun batchMixerSetup() {
        if (profile.mixerSetupCmd.isEmpty()) {
            appLog("Mixer: no commands for ${profile.name}")
            return
        }
        val resolvedSetup = DeviceProfile.resolveCmd(profile.mixerSetupCmd)
        if (resolvedSetup.isEmpty()) {
            appLog("Mixer: tinymix NOT FOUND — cannot set controls for ${profile.name}")
            return
        }
        try {
            // Readback before/after so a setup that silently did nothing is
            // visible in the call log.  Which controls matter is SoC-specific,
            // so the profile supplies the command — the ABOX names this used
            // to hardcode exist only on Samsung's DSP and answered "control
            // not found" on every other device.
            val verify = DeviceProfile.resolveCmd(profile.mixerVerifyCmd)
            if (verify.isNotEmpty()) {
                appLog("Mixer BEFORE: ${RootShell.execForOutput(verify, timeoutMs = 8000)}")
            }

            val setupOutput = RootShell.execForOutput(resolvedSetup, timeoutMs = 8000)
            if (setupOutput.isNotBlank()) appLog("Mixer setup: $setupOutput")

            if (verify.isNotEmpty()) {
                appLog("Mixer AFTER: ${RootShell.execForOutput(verify, timeoutMs = 10000)}")
            }
        } catch (e: Exception) {
            appLog("Mixer setup FAILED: ${e.message}")
        }
    }

    /** Restore mixer state when call ends using the device profile. */
    fun batchMixerRestore() {
        if (profile.mixerRestoreCmd.isEmpty()) {
            Log.i(TAG, "batchMixerRestore: no mixer commands for ${profile.name}")
            return
        }
        val resolvedRestore = DeviceProfile.resolveCmd(profile.mixerRestoreCmd)
        if (resolvedRestore.isEmpty()) {
            Log.i(TAG, "batchMixerRestore: tinymix not found, skipping")
            return
        }
        try {
            RootShell.exec(resolvedRestore)
            appLog("Mixer restored")
        } catch (e: Exception) {
            appLog("Mixer restore FAILED: ${e.message}")
        }
    }

    /** Check if a GSM call is currently active */
    val isCallActive: Boolean
        get() = activeCall != null && activeCallState == Call.STATE_ACTIVE

    /** Get current call number */
    val currentNumber: String?
        get() = activeCall?.details?.handle?.schemeSpecificPart
}
