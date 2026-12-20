package io.vocaguard.service

import android.content.Context
import android.media.AudioManager
import android.util.Log
import io.vocaguard.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.linphone.core.*

/**
 * Manages VocaGuard's embedded SIP client (Linphone Core).
 * Registers as PJSIP endpoint "vocaguard" on the Asterisk server.
 * When Asterisk originates a call here (after AMI Originate), the SDK
 * auto-answers if [pendingAccept] is set, and provides audio directly in-app.
 */
object VocaGuardSipManager {

    private const val TAG           = "VocaGuardSIP"
    private const val SIP_REALM     = "asterisk"
    private const val SIP_TLS_PORT  = 5061
    /** Root CA bundle shipped inside the Linphone SDK AAR (assets). */
    private const val ROOT_CA_ASSET = "org.linphone.core/share/linphone/rootca.pem"
    private const val FALLBACK_USER = "vocaguard"

    enum class CallState { IDLE, INCOMING, ACTIVE, ENDED }

    private val _callState = MutableStateFlow(CallState.IDLE)
    val callState: StateFlow<CallState> = _callState

    private val _registrationState = MutableStateFlow(RegistrationState.None)
    /** Observed by UI to show SIP connectivity status. */
    val registrationState: StateFlow<RegistrationState> = _registrationState

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var retryJob: Job? = null
    private var retryCount = 0

    private var core: Core? = null
    private var appContext: Context? = null
    private var iterateJob: Job? = null

    /** Set to true when user taps Accept — SDK will auto-answer the next incoming INVITE. */
    @Volatile var pendingAccept = false

    /**
     * Make sure Linphone has a root CA bundle to verify the server's TLS certificate.
     * The SDK normally points [Core.rootCa] at its own extracted copy; if that path is
     * missing, copy the bundle out of the APK assets and use it. Without a bundle,
     * certificate verification would fail and the app could not register.
     */
    private fun ensureRootCa(c: Core, context: Context) {
        val current = c.rootCa
        if (!current.isNullOrEmpty() && java.io.File(current).isFile) {
            Log.i(TAG, "TLS root CA bundle: $current")
            return
        }
        try {
            val out = java.io.File(context.filesDir, "rootca.pem")
            if (!out.isFile || out.length() == 0L) {
                context.assets.open(ROOT_CA_ASSET).use { input ->
                    out.outputStream().use { input.copyTo(it) }
                }
            }
            c.rootCa = out.absolutePath
            Log.i(TAG, "TLS root CA bundle copied to ${out.absolutePath} (was '$current')")
        } catch (e: Exception) {
            Log.e(TAG, "Could not install TLS root CA bundle", e)
        }
    }

    fun initialize(context: Context) {
        if (core != null) return
        appContext = context.applicationContext
        try {
            val factory = Factory.instance()
            factory.setDebugMode(false, "VocaGuard")

            val c = factory.createCore(null, null, context)

            // Audio-only — disable video
            c.isVideoCaptureEnabled = false
            c.isVideoDisplayEnabled = false

            // Opus with in-band FEC (forward error correction) is the key to resilient,
            // clear voice over lossy cellular — the same technique apps like WhatsApp
            // use. FEC lets the decoder reconstruct lost packets instead of producing
            // gaps / robotic dropouts (reported as mid-call "hang-ups" 2026-10-25).
            for (pt in c.audioPayloadTypes) {
                when (pt.mimeType.lowercase()) {
                    "opus" -> {
                        pt.enable(true)
                        // useinbandfec=1 → recover lost packets; wideband playback.
                        pt.sendFmtp = "useinbandfec=1;maxplaybackrate=16000;maxaveragebitrate=32000;stereo=0"
                        pt.recvFmtp = "useinbandfec=1;maxplaybackrate=16000"
                        pt.normalBitrate = 32  // kbps — ample for wideband voice on the app leg
                    }
                    "pcmu", "pcma" -> pt.enable(true)    // keep G.711 as fallback
                    else -> pt.enable(false)
                }
            }

            // Larger, adaptive jitter buffer absorbs cellular jitter and loss bursts so
            // audio stays smooth instead of clicking or cutting out mid-call.
            c.isAudioAdaptiveJittcompEnabled = true
            c.audioJittcomp = 160   // ms (was 80)

            // Enable adaptive rate control for smoother audio
            c.isAdaptiveRateControlEnabled = true

            // Echo cancellation: prefer the DEVICE's hardware canceller (what WhatsApp
            // and the native dialer use) for clean full-duplex. The old software echo
            // *limiter* stopped speaker echo but attenuated the mic whenever the remote
            // party spoke, making audio choppy/half-duplex (reported as "low quality"
            // 2026-10-25). Use hardware AEC where present and drop the limiter entirely.
            //
            // 2026-12-16: echo cancellation must stay ENABLED even on devices with a
            // built-in canceller. mediastreamer2 decides per stream: use_ec=1 +
            // builtin AEC → it turns ON the Android AcousticEchoCanceler and skips the
            // software filter; use_ec=0 → "Disabling hardware echo canceller (if any)".
            // The old code set it false on builtin-AEC phones, which switched the
            // hardware AEC OFF too — no echo cancellation at all. On speaker the caller
            // heard themselves twice and lost our voice (user …9497 left over it).
            c.isEchoCancellationEnabled = true
            if (!c.hasBuiltinEchoCanceller()) {
                // Longer software filter tail covers the speakerphone echo path on
                // devices without a hardware canceller.
                c.config?.setInt("sound", "ec_tail_len", 200)
            }
            // No echo limiter — it was the main cause of choppy, half-duplex audio.
            c.isEchoLimiterEnabled = false

            // Battery: do NOT run 24/7 CRLF keep-alives. They fire every ~30s all day
            // just to hold the NAT/TCP binding open while idle — a major background
            // drain. We don't need them: the incoming_call FCM triggers
            // refreshRegistrationNow() (a fresh REGISTER) seconds before the user can
            // accept, which re-opens the binding on demand for each real call. The
            // periodic re-register below (params.expires) is the only idle upkeep left.
            c.isKeepAliveEnabled = false

            // Be lenient with the no-RTP timeout (default ~30s) so a transient RTP
            // gap during a cellular NAT rebind doesn't terminate an otherwise healthy
            // call. 90s is plenty for the path to re-learn.
            c.config?.setInt("rtp", "nortp_timeout", 90)

            // Encryption (2026-11-24): signalling over TLS (see serverAddr below) and
            // audio over SRTP-SDES, whose keys travel inside that TLS connection.
            // NOT "mandatory": Asterisk's user endpoints run SDES in *optimistic* mode
            // (so older app builds without SRTP keep working), which offers the audio
            // as RTP/AVP with an a=crypto key. Mandatory mode rejects anything that
            // isn't RTP/SAVP with "488 Not acceptable here" — every call stuck on
            // "Connecting". Non-mandatory SRTP accepts the AVP offer and uses its key,
            // so the audio is still encrypted; the server always includes a key.
            // logMediaEncryption() records what each call actually negotiated.
            c.mediaEncryption = MediaEncryption.SRTP
            c.isMediaEncryptionMandatory = false
            // Verify the server's certificate (Let's Encrypt, api.vocaguard.com)
            // against the root CAs bundled with the Linphone SDK — never trust-all.
            c.verifyServerCertificates(true)
            c.verifyServerCn(true)
            ensureRootCa(c, context)

            // Use per-user SIP credentials if registered, otherwise fall back to legacy
            val serverIp = BuildConfig.TOKEN_SERVER_HOST
            val sipUser  = if (ServerDetectionManager.isRegistered()) ServerDetectionManager.getSipExtension() else FALLBACK_USER
            val sipPass  = if (ServerDetectionManager.isRegistered()) ServerDetectionManager.getSipPassword() else BuildConfig.SIP_PASSWORD

            // SIP auth credentials
            val authInfo = factory.createAuthInfo(
                sipUser, null, sipPass, null, SIP_REALM, serverIp
            )
            c.addAuthInfo(authInfo)

            // SIP account
            val params = c.createAccountParams()
            params.identityAddress = factory.createAddress("sip:$sipUser@$serverIp")
            val serverAddr = factory.createAddress("sip:$serverIp:$SIP_TLS_PORT")
            // TCP, not UDP. On cellular CGNAT the accept-bridge INVITE (~1459 bytes,
            // bloated by the FCM push-param contact + SDP) exceeded the path MTU, was
            // fragmented, and the carrier dropped the fragments — so the app never got
            // the INVITE and the call stuck on "Connecting" (diagnosed 2026-10-04:
            // REGISTER/OPTIONS <1400B worked, only the 1459B INVITE failed). TCP
            // segments properly (no fragmentation) and keeps the NAT connection open,
            // which also removes the pinhole-expiry problem. TLS (2026-11-24) is TCP
            // underneath, so all of that still holds; the server listens on tls:5061.
            // Older app builds keep using tcp:5060 unencrypted.
            serverAddr?.transport = TransportType.Tls
            params.serverAddress = serverAddr
            params.isRegisterEnabled = true
            // Battery: re-register every 15min instead of 5min. With CRLF keep-alives
            // off, this periodic REGISTER is the only idle network activity; stretching
            // it 3x cuts the idle wake-ups accordingly. It still keeps Asterisk's
            // registration fresh (server qualify/expiry tolerate this), and the
            // incoming_call push does an on-demand REGISTER right before each call
            // anyway, so a slightly staler idle binding is harmless.
            params.expires = 900  // re-register every 15min — on-demand refresh covers calls

            val account = c.createAccount(params)
            c.addAccount(account)
            c.defaultAccount = account

            c.addListener(object : CoreListenerStub() {
                override fun onCallStateChanged(
                    core: Core, call: Call, state: Call.State, message: String
                ) {
                    Log.i(TAG, "Call state: $state — $message")
                    when (state) {
                        Call.State.IncomingReceived -> {
                            _callState.value = CallState.INCOMING
                            if (pendingAccept) {
                                pendingAccept = false
                                answerCall(core, call)
                            }
                        }
                        Call.State.StreamsRunning, Call.State.Connected -> {
                            _callState.value = CallState.ACTIVE
                            if (state == Call.State.StreamsRunning) {
                                // What this call actually negotiated — SRTP expected
                                // (TLS + SDES); "None" would mean a plain-RTP downgrade.
                                val enc = call.currentParams.mediaEncryption
                                if (enc == MediaEncryption.SRTP) Log.i(TAG, "Media encryption: $enc")
                                else Log.w(TAG, "Media encryption: $enc — call audio is NOT encrypted")
                            }
                        }
                        Call.State.End, Call.State.Released, Call.State.Error -> {
                            // DIAGNOSTIC: log exactly why the call ended (reason + SIP
                            // protocol code + phrase + duration). no-RTP timeout shows a
                            // distinct reason vs a real remote BYE.
                            Log.i(TAG, "Call END state=$state msg='$message' " +
                                "reason=${call.reason} dur=${call.duration}s " +
                                "err=${call.errorInfo?.protocolCode}/${call.errorInfo?.phrase}")
                            _callState.value = CallState.ENDED
                            pendingAccept = false
                            currentRecordFile = null
                        }
                        else -> {}
                    }
                }

                override fun onAccountRegistrationStateChanged(
                    core: Core, account: Account,
                    state: RegistrationState, message: String
                ) {
                    Log.i(TAG, "Registration: $state — $message")
                    _registrationState.value = state
                    when (state) {
                        RegistrationState.Ok -> {
                            retryJob?.cancel()
                            retryCount = 0
                        }
                        RegistrationState.Failed -> {
                            scheduleReregister(account)
                        }
                        else -> {}
                    }
                }
            })

            c.start()
            core = c

            // Linphone requires periodic iterate() calls to process SIP messages.
            // Adaptive interval: 20ms during active/incoming calls for real-time
            // audio; 500ms when idle. The idle loop only needs to keep the
            // registration alive and notice an inbound INVITE — 500ms instead of
            // 100ms cuts idle CPU wake-ups 5× (2/sec vs 10/sec), letting the phone
            // sleep more between them. Incoming calls are announced by the FCM
            // "incoming_call" push first, and the state flips to INCOMING as soon
            // as the INVITE is seen, so answer latency stays sub-second.
            iterateJob = scope.launch(Dispatchers.Main) {
                while (isActive) {
                    core?.iterate()
                    val interval = if (_callState.value == CallState.ACTIVE ||
                                       _callState.value == CallState.INCOMING) 20L else 500L
                    delay(interval)
                }
            }

            Log.i(TAG, "SIP core initialised and registered")
        } catch (e: Exception) {
            Log.e(TAG, "SIP init failed", e)
        }
    }

    private fun scheduleReregister(account: Account) {
        retryJob?.cancel()
        val delayMs = when (retryCount) {
            0    -> 5_000L
            1    -> 15_000L
            2    -> 30_000L
            else -> 60_000L
        }
        retryCount++
        retryJob = scope.launch {
            delay(delayMs)
            Log.w(TAG, "Re-registration attempt $retryCount after ${delayMs}ms")
            account.refreshRegister()
        }
    }

    /**
     * Tear down and re-initialize the SIP core with fresh credentials.
     * Call after a successful server registration to switch to the per-user extension.
     * After an unregister (delete account / change number) it only tears down: without
     * an account there is nothing to register, and starting the core blocks the main
     * thread (see VocaGuardApplication).
     */
    fun reinitialize(context: Context) {
        iterateJob?.cancel()
        core?.stop()
        core = null
        retryJob?.cancel()
        retryCount = 0
        _callState.value = CallState.IDLE
        _registrationState.value = RegistrationState.None
        if (ServerDetectionManager.isRegistered()) initialize(context)
    }

    /**
     * Force a registration refresh. Call from MainActivity.onResume() so the
     * app re-registers promptly after returning to the foreground (e.g. after
     * Asterisk was restarted while the app was in the background).
     */
    fun ensureRegistered() {
        val account = core?.defaultAccount ?: return
        if (_registrationState.value != RegistrationState.Ok) {
            Log.i(TAG, "ensureRegistered: state=${_registrationState.value}, refreshing")
            account.refreshRegister()
        }
    }

    /**
     * Force an UNCONDITIONAL REGISTER refresh to reopen the NAT pinhole, even when
     * the registration state is already Ok. Call the instant the incoming_call push
     * arrives: on cellular CGNAT the UDP binding Asterisk holds for our contact goes
     * stale between the 5-minute re-registrations, so the accept-bridge INVITE never
     * reaches us and the call sticks on "Connecting" (diagnosed 2026-10-04 — the
     * server retransmitted the INVITE 6× with no response, app never saw the call).
     * Re-registering here pushes a fresh contact/port seconds before the user accepts.
     */
    fun refreshRegistrationNow() {
        scope.launch(Dispatchers.Main) {
            val account = core?.defaultAccount ?: return@launch
            Log.i(TAG, "refreshRegistrationNow: forcing REGISTER to reopen NAT pinhole")
            account.refreshRegister()
        }
    }

    /** Called when user taps Accept — accepts an already-incoming call or waits for the next. */
    fun acceptCall() {
        val incomingCall = core?.calls?.firstOrNull { it.state == Call.State.IncomingReceived }
        if (incomingCall != null) {
            pendingAccept = false
            answerCall(core!!, incomingCall)
        } else {
            pendingAccept = true   // AMI Originate hasn't arrived yet — answer when it does
        }
    }

    /** Path of the current call's recording file (pre-set at answer time). */
    private var currentRecordFile: String? = null

    private fun answerCall(core: Core, call: Call) {
        val callParams = core.createCallParams(call)
        callParams?.isAudioEnabled = true
        callParams?.isVideoEnabled = false
        // Pre-set record file so startRecording() works mid-call
        appContext?.let { ctx ->
            val dir = java.io.File(ctx.getExternalFilesDir(null), "recordings")
            dir.mkdirs()
            val ts = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US)
                .format(java.util.Date())
            val file = java.io.File(dir, "call_$ts.wav")
            callParams?.recordFile = file.absolutePath
            currentRecordFile = file.absolutePath
            Log.i(TAG, "Record file pre-set: ${file.absolutePath}")
        }
        try {
            call.acceptWithParams(callParams)
            // Route audio to earpiece by default (user holds phone to ear)
            core.outputAudioDevice = core.audioDevices
                .firstOrNull { it.type == AudioDevice.Type.Earpiece }
                ?: core.outputAudioDevice
            // Modest boost for loudness. +6 dB previously could clip/distort narrowband
            // PSTN audio; +3 dB stays loud without the distortion that read as "low quality".
            core.playbackGainDb = 3.0f
            // Maximize the Android voice call stream volume
            appContext?.let { ctx ->
                val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val max = am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
                am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, max, 0)
            }
        } catch (e: Exception) {
            Log.e(TAG, "acceptWithParams failed", e)
        }
    }

    fun hangupCurrentCall() {
        val call = core?.currentCall ?: core?.calls?.firstOrNull()
        call?.terminate()
        _callState.value = CallState.IDLE
    }

    /** Start recording the current call. Record file is pre-set at answer time. */
    fun startRecording(context: Context): String? {
        val call = core?.currentCall ?: return null
        val path = currentRecordFile ?: return null
        call.startRecording()
        Log.i(TAG, "Recording started: $path")
        return path
    }

    /** Stop recording the current call. */
    fun stopRecording() {
        core?.currentCall?.stopRecording()
        Log.i(TAG, "Recording stopped")
    }

    /**
     * One-line snapshot of the call's microphone path, sent to the server a few
     * seconds into each call (2026-12-20, one-way audio: caller hears nothing).
     * silenced=true means Android itself is feeding the app silence (background
     * mic restriction); micPerm/osMute/sipMic/muted cover the other ways the mic
     * can be off; up= upload kbit/s shows whether audio packets actually leave.
     */
    fun audioDiagnostics(context: Context): String {
        val parts = mutableListOf<String>()
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val recs = am.activeRecordingConfigurations
            parts += "recs=${recs.size}"
            parts += "silenced=${recs.any { it.isClientSilenced }}"
            parts += "osMute=${am.isMicrophoneMute}"
            parts += "mode=${am.mode}"
        } catch (e: Exception) { parts += "am_err=${e.javaClass.simpleName}" }
        parts += "micPerm=" + (context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED)
        parts += "fgs=${InCallAudioService.running}"
        try {
            val info = android.app.ActivityManager.RunningAppProcessInfo()
            android.app.ActivityManager.getMyMemoryState(info)
            parts += "imp=${info.importance}"
        } catch (_: Exception) {}
        try {
            val c = core
            val call = c?.currentCall ?: c?.calls?.firstOrNull()
            if (c != null) {
                parts += "sipMic=${c.isMicEnabled}"
                parts += "in=${c.inputAudioDevice?.type}"
                parts += "out=${c.outputAudioDevice?.type}"
            }
            if (call != null) {
                parts += "muted=${call.microphoneMuted}"
                call.audioStats?.let {
                    parts += "up=%.1f".format(java.util.Locale.US, it.uploadBandwidth)
                    parts += "down=%.1f".format(java.util.Locale.US, it.downloadBandwidth)
                }
            } else parts += "call=none"
        } catch (e: Exception) { parts += "sip_err=${e.javaClass.simpleName}" }
        parts += "dev=${android.os.Build.MANUFACTURER}/${android.os.Build.MODEL}/${android.os.Build.VERSION.SDK_INT}"
        val line = parts.joinToString(" ")
        if (line.contains("silenced=true")) Log.w(TAG, "Call mic SILENCED by Android: $line")
        else Log.i(TAG, "Call audio diag: $line")
        return line.take(400)
    }

    /** Toggle earpiece ↔ speaker during an active call. */
    fun setSpeaker(on: Boolean) {
        val c = core ?: return
        c.outputAudioDevice = c.audioDevices.firstOrNull {
            it.type == if (on) AudioDevice.Type.Speaker else AudioDevice.Type.Earpiece
        } ?: c.outputAudioDevice
        // Speaker echo tuning (2026-11-10): the speaker→mic echo path is far stronger
        // than the earpiece, so the +3 dB playback boost made the echo canceller
        // over-suppress the mic — the far party lost our voice for a few seconds during
        // double-talk (reported on speaker). Drop the boost to unity on speaker so the
        // echo is weaker and the AEC leaves the near-end mic alone; restore +3 dB on
        // earpiece (where echo is negligible and loudness matters more). Iteration 1 —
        // if double-talk cutouts persist on-device, lower further / force software AEC.
        c.playbackGainDb = if (on) 0.0f else 3.0f
        // 2026-12-16: answer() maxes STREAM_VOICE_CALL for the earpiece. At full
        // volume the loudspeaker overpowers the echo canceller (caller hears
        // themselves, our voice gets suppressed), so cap it on speaker; the user can
        // still raise it with the keys. Back on the earpiece, restore full volume.
        appContext?.let { ctx ->
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val max = am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
            val cur = am.getStreamVolume(AudioManager.STREAM_VOICE_CALL)
            val speakerCap = (max * SPEAKER_VOLUME_FRACTION).toInt().coerceAtLeast(1)
            if (on && cur > speakerCap) {
                am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, speakerCap, 0)
            } else if (!on) {
                am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, max, 0)
            }
            Log.i(TAG, "setSpeaker($on): voice volume $cur → " +
                am.getStreamVolume(AudioManager.STREAM_VOICE_CALL) + "/$max, " +
                "ec=${c.isEchoCancellationEnabled} builtinEc=${c.hasBuiltinEchoCanceller()}")
        }
    }

    /** Speakerphone volume cap (fraction of max) so the echo canceller keeps up. */
    private const val SPEAKER_VOLUME_FRACTION = 0.7f

    /** Send a DTMF tone on the active call (for navigating IVR menus, entering
     *  PINs, etc.). Linphone relays it as RFC 2833 / SIP INFO, and Asterisk
     *  forwards it to the PSTN leg. Accepts 0-9, * and #. */
    fun sendDtmf(digit: Char) {
        val call = core?.currentCall ?: core?.calls?.firstOrNull() ?: return
        try {
            call.sendDtmf(digit)
            Log.i(TAG, "Sent DTMF: $digit")
        } catch (e: Exception) {
            Log.w(TAG, "sendDtmf($digit) failed: ${e.message}")
        }
    }

    fun resetState() {
        _callState.value = CallState.IDLE
    }
}
