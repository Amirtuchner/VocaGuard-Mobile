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
import org.linphone.mediastream.MediastreamerAndroidContext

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
                    // The in-app sound test is the app's only OUTGOING call (real calls
                    // all come in from the server): it must not touch the real-call
                    // state the call screen and services watch. By direction, because
                    // Linphone reports the first states inside inviteAddressWithParams,
                    // before testCall is set.
                    if (call.dir == Call.Dir.Outgoing) { onSoundTestState(core, call, state); return }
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
                                // Re-assert once audio runs: some HALs reset the mode
                                // when the streams open.
                                setCommunicationMode(true)
                                startLevelSampling(call)
                            }
                        }
                        Call.State.End, Call.State.Released, Call.State.Error -> {
                            // DIAGNOSTIC: log exactly why the call ended (reason + SIP
                            // protocol code + phrase + duration). no-RTP timeout shows a
                            // distinct reason vs a real remote BYE.
                            Log.i(TAG, "Call END state=$state msg='$message' " +
                                "reason=${call.reason} dur=${call.duration}s " +
                                "err=${call.errorInfo?.protocolCode}/${call.errorInfo?.phrase}")
                            if (state != Call.State.Released) finishQuality(call)
                            stopLevelSampling()
                            setCommunicationMode(false)
                            speakerOn = false
                            _callState.value = CallState.ENDED
                            pendingAccept = false
                            currentRecordFile = null
                        }
                        else -> {}
                    }
                }

                // A car/headset connecting mid-call takes the call (like the dialer);
                // one disconnecting falls back to the earpiece via routeAudio.
                override fun onAudioDevicesListUpdated(core: Core) {
                    if (_callState.value != CallState.ACTIVE || speakerOn) return
                    Log.i(TAG, "Audio devices changed mid-call: " +
                        core.audioDevices.joinToString { it.type.name })
                    routeAudio(core, speaker = false)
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
                                       _callState.value == CallState.INCOMING ||
                                       testCall != null) 20L else 500L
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
        lastCallQuality = ""   // never report the previous call's numbers for this one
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
            beginCallRouting()
            call.acceptWithParams(callParams)
            // VoIP call mode, as WhatsApp and every other calling app use. The mic
            // FGS diagnostics showed mode=0 (NORMAL) during every call; on Samsung
            // the voice-communication capture path + hardware echo canceller is
            // built for IN_COMMUNICATION, and the S26+ (…9497) callers heard nothing
            // with every other mic check green (2026-12-24). Restored at call end.
            setCommunicationMode(true)
            // Car/headset if one is connected, else the earpiece (phone at the ear).
            // Was earpiece unconditionally — calls in the car never reached it.
            routeAudio(core, speaker = false)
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
        // max/median dB (samples) of what the mic captured and what we played.
        synchronized(micLevels) {
            parts += "micDb=${levelSummary(micLevels)}"
            parts += "spkDb=${levelSummary(spkLevels)}"
        }
        parts += "micFix=a$autoMicFixes/u$userMicFixes"
        parts += "sysBt=$systemBtRouted"
        parts += "sysRoute=$systemRouteMode"
        parts += "btPerm=" + (android.os.Build.VERSION.SDK_INT < 31 ||
            context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED)
        parts += "dev=${android.os.Build.MANUFACTURER}/${android.os.Build.MODEL}/${android.os.Build.VERSION.SDK_INT}"
        val line = parts.joinToString(" ")
        if (line.contains("silenced=true")) Log.w(TAG, "Call mic SILENCED by Android: $line")
        else Log.i(TAG, "Call audio diag: $line")
        return line.take(400)
    }

    // ── Audio routing (2026-12-24) ───────────────────────────────────────────

    @Volatile private var speakerOn = false
    private var modeSetByUs = false
    private var systemBtRouted = false
    /** This call's streams follow Android's call route (see [beginCallRouting]). */
    @Volatile private var systemRouteMode = false

    /** Call-capable headsets, most preferred first (car/BT, hearing aid, wired). */
    private val HEADSET_TYPES = listOf(
        AudioDevice.Type.Bluetooth, AudioDevice.Type.HearingAid,
        AudioDevice.Type.Headset, AudioDevice.Type.Headphones,
    )

    private fun headsetDevice(c: Core, cap: AudioDevice.Capabilities): AudioDevice? =
        HEADSET_TYPES.firstNotNullOfOrNull { t ->
            c.audioDevices.firstOrNull { it.type == t && it.hasCapability(cap) }
        }

    /**
     * Send the call to the speaker, or else to a connected car/headset, or else the
     * earpiece. Linphone only lists Bluetooth devices once BLUETOOTH_CONNECT is
     * granted (Android 12+); without it, fall back to Android's own communication-
     * device routing, which needs no permission.
     */
    private fun routeAudio(c: Core, speaker: Boolean) {
        try {
            val ctx = appContext
            val am = ctx?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (systemRouteMode && am != null && android.os.Build.VERSION.SDK_INT >= 31) {
                // Linphone's streams aren't tied to a device in this mode: they play
                // wherever Android's call route points, so choose it there.
                val devs = am.availableCommunicationDevices
                val target = if (speaker) {
                    devs.firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                } else {
                    devs.firstOrNull { isBtCallDevice(it) }
                        ?: devs.firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
                }
                val ok = target != null && am.setCommunicationDevice(target)
                systemBtRouted = ok && target != null && isBtCallDevice(target)
                Log.i(TAG, "routeAudio(speaker=$speaker) via Android: " +
                    "${target?.productName}/${target?.type} ok=$ok sysBt=$systemBtRouted")
                return
            }
            if (systemBtRouted && android.os.Build.VERSION.SDK_INT >= 31) {
                am?.clearCommunicationDevice()
                systemBtRouted = false
            }
            val out: AudioDevice?
            if (speaker) {
                out = c.audioDevices.firstOrNull { it.type == AudioDevice.Type.Speaker }
            } else {
                val headsetOut = headsetDevice(c, AudioDevice.Capabilities.CapabilityPlay)
                out = headsetOut ?: c.audioDevices.firstOrNull { it.type == AudioDevice.Type.Earpiece }
                // Mic of the same headset (car mic), else the phone's own.
                val headsetIn = headsetOut?.let { o ->
                    c.audioDevices.firstOrNull {
                        it.type == o.type && it.hasCapability(AudioDevice.Capabilities.CapabilityRecord)
                    }
                }
                c.inputAudioDevice = headsetIn
                    ?: c.audioDevices.firstOrNull { it.type == AudioDevice.Type.Microphone }
                    ?: c.inputAudioDevice
                // A car/headset Linphone can't see (no "Nearby devices") that connected
                // after the call started: the streams are already tied to the earpiece,
                // so Android's route can't move them (car test 2026-12-29). Only logged;
                // the call screen asks for the permission, which brings it into the list.
                if (headsetOut == null && ctx != null && bluetoothHeadsetConnected(ctx)) {
                    Log.w(TAG, "routeAudio: Bluetooth connected but not usable (btPerm=${hasBluetoothPermission(ctx)})")
                }
            }
            if (out != null) c.outputAudioDevice = out
            Log.i(TAG, "routeAudio(speaker=$speaker): out=${c.outputAudioDevice?.type} " +
                "in=${c.inputAudioDevice?.type} sysBt=$systemBtRouted")
        } catch (e: Exception) {
            Log.w(TAG, "routeAudio failed", e)
        }
    }

    private fun isBtCallDevice(d: android.media.AudioDeviceInfo): Boolean =
        d.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            (android.os.Build.VERSION.SDK_INT >= 31 && d.type == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET)

    /** "Nearby devices" (BLUETOOTH_CONNECT): Linphone lists a car/BT headset only with it. */
    fun hasBluetoothPermission(context: Context): Boolean =
        android.os.Build.VERSION.SDK_INT < 31 ||
            context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED

    /**
     * Called just before a call's audio starts. Without "Nearby devices" Linphone can't
     * see a connected car, and it ties its streams to the earpiece by device id, which
     * Android's own call route can't override. The 12-24 fallback opened the car's
     * call link while the voice stayed on the earpiece (car test 2026-12-29). In that
     * case open the streams untied, so they follow Android's call route.
     */
    private fun beginCallRouting() {
        val ctx = appContext ?: return
        val use = android.os.Build.VERSION.SDK_INT >= 31 &&
            !hasBluetoothPermission(ctx) && bluetoothHeadsetConnected(ctx)
        systemRouteMode = use
        try {
            MediastreamerAndroidContext.disableAudioRouteChanges(use)
        } catch (e: Throwable) {
            Log.w(TAG, "disableAudioRouteChanges($use) failed", e)
            systemRouteMode = false
        }
        if (systemRouteMode) Log.i(TAG, "Car/headset without Nearby-devices permission: audio follows Android's call route")
    }

    /** Call over: back to Linphone choosing the device. */
    private fun endCallRouting() {
        if (!systemRouteMode) return
        systemRouteMode = false
        try { MediastreamerAndroidContext.disableAudioRouteChanges(false) } catch (_: Throwable) {}
        // The route may point at the speaker (not only Bluetooth): always clear it.
        if (android.os.Build.VERSION.SDK_INT >= 31) try {
            (appContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.clearCommunicationDevice()
        } catch (_: Exception) {}
        systemBtRouted = false
    }

    /** True if a Bluetooth call headset (car, earbuds) is connected — no permission needed. */
    fun bluetoothHeadsetConnected(context: Context): Boolean = try {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
            it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                (android.os.Build.VERSION.SDK_INT >= 31 &&
                    it.type == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET)
        }
    } catch (_: Exception) { false }

    /** BLUETOOTH_CONNECT just granted mid-call: let Linphone see the headset and use it. */
    fun onBluetoothPermissionGranted() {
        scope.launch(Dispatchers.Main) {
            val c = core ?: return@launch
            c.reloadSoundDevices()
            delay(500)
            if (_callState.value == CallState.ACTIVE && !speakerOn) routeAudio(c, speaker = false)
        }
    }

    /** MODE_IN_COMMUNICATION for the call; back to NORMAL afterwards (only if we set it). */
    private fun setCommunicationMode(on: Boolean) {
        val am = appContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        try {
            if (on) {
                if (am.mode != AudioManager.MODE_IN_COMMUNICATION) {
                    am.mode = AudioManager.MODE_IN_COMMUNICATION
                    Log.i(TAG, "Audio mode → IN_COMMUNICATION (now ${am.mode})")
                }
                modeSetByUs = true
            } else {
                endCallRouting()
                if (!modeSetByUs) return
                modeSetByUs = false
                if (systemBtRouted && android.os.Build.VERSION.SDK_INT >= 31) {
                    am.clearCommunicationDevice()
                    systemBtRouted = false
                }
                if (am.mode == AudioManager.MODE_IN_COMMUNICATION) am.mode = AudioManager.MODE_NORMAL
            }
        } catch (e: Exception) {
            Log.w(TAG, "setCommunicationMode($on) failed", e)
        }
    }

    // ── Real audio levels for diagnostics ────────────────────────────────────
    // isClientSilenced/fgs/upload kbit/s were all "healthy" on the S26+ while the
    // callers heard nothing: Opus keeps sending ~28 kbit/s of digital silence.
    // Linphone's record/play volume (dB) shows whether the mic delivers sound.

    private var levelJob: Job? = null
    private val micLevels = ArrayList<Float>()
    private val spkLevels = ArrayList<Float>()

    private fun startLevelSampling(call: Call, watchdog: Boolean = true) {
        if (levelJob?.isActive == true) return
        synchronized(micLevels) { micLevels.clear(); spkLevels.clear() }
        autoMicFixes = 0
        userMicFixes = 0
        _micProblem.value = false
        resetQuality()
        levelJob = scope.launch(Dispatchers.Main) {
            var n = 0
            var deadRun = 0
            while (isActive) {
                try {
                    if (n % 4 == 0) qualityTick(call)
                    val mic = call.recordVolume
                    val spk = call.playVolume
                    synchronized(micLevels) {
                        if (micLevels.size < 240) { micLevels += mic; spkLevels += spk }
                    }
                    _liveMicDb.value = mic
                    n++
                    // Silent-mic watchdog (2026-12-28). A working mic never delivers
                    // digital silence: even a quiet room reads far above DEAD_MIC_DB.
                    // Skipped while muted and for the first second (stream warm-up).
                    if (watchdog && n > 4) {
                        val dead = (!mic.isFinite() || mic < DEAD_MIC_DB) && !call.microphoneMuted
                        if (dead) deadRun++ else {
                            deadRun = 0
                            if (_micProblem.value && mic > DEAD_MIC_DB + 10) {
                                Log.i(TAG, "Mic sound is back (${"%.0f".format(mic)} dB)")
                                _micProblem.value = false
                            }
                        }
                        if (deadRun >= DEAD_SAMPLES) {
                            deadRun = 0
                            if (autoMicFixes == 0) {
                                autoMicFixes++
                                Log.w(TAG, "Mic silent for ${DEAD_SAMPLES / 4} s — restarting capture")
                                core?.let { restartCapture(it) }
                            } else if (!_micProblem.value) {
                                Log.w(TAG, "Mic still silent after a restart — asking the user")
                                _micProblem.value = true
                            }
                        }
                    }
                } catch (_: Exception) { break }
                delay(250)
            }
        }
    }

    // ── Network quality per call (2026-12-29) ────────────────────────────────
    // A 7-min call had ~1 s gaps in BOTH directions several times and nothing said
    // which link lost the packets. Once a second: packets received/sent since the
    // last second (Opus/G.711 = 50 a second; under half = a gap second), Linphone's
    // loss/late/jitter, and the network type. Summed up at hangup and sent to the
    // server as the "quality" call-event; the server logs its own side per leg
    // (VocaGuard QoS in the Asterisk log).

    private var qSecs = 0
    private var qPrevRecv = -1
    private var qPrevSent = -1
    private val qGapsIn = mutableListOf<IntArray>()    // [start second, length]
    private val qGapsOut = mutableListOf<IntArray>()
    private var qGapSecsIn = 0
    private var qGapSecsOut = 0
    private var qMaxJitterMs = 0f
    private var qMaxRttMs = 0f
    private var qNet = ""
    private var qNetChanges = 0
    private var qSummary = ""
    /** Last finished call's quality summary (see [qualitySummary]); "" if none. */
    @Volatile var lastCallQuality: String = ""
        private set

    private fun resetQuality() {
        qSecs = 0; qPrevRecv = -1; qPrevSent = -1
        qGapsIn.clear(); qGapsOut.clear(); qGapSecsIn = 0; qGapSecsOut = 0
        qMaxJitterMs = 0f; qMaxRttMs = 0f; qNet = ""; qNetChanges = 0; qSummary = ""
    }

    private fun addGapSecond(gaps: MutableList<IntArray>, sec: Int) {
        val last = gaps.lastOrNull()
        if (last != null && last[0] + last[1] == sec) last[1]++
        else if (gaps.size < 12) gaps += intArrayOf(sec, 1)
    }

    private fun networkType(): String = try {
        val cm = appContext?.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
        val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
        when {
            caps == null -> "none"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "cell"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) -> "eth"
            else -> "other"
        }
    } catch (_: Exception) { "?" }

    private fun qualityTick(call: Call) {
        val st = call.audioStats ?: return
        val recv = st.rtpPacketRecv
        val sent = st.rtpPacketSent
        // The first two seconds are stream start-up, not gaps.
        if (qPrevRecv >= 0 && qSecs >= 2) {
            if (recv - qPrevRecv < GAP_PACKETS) { qGapSecsIn++; addGapSecond(qGapsIn, qSecs) }
            if (sent - qPrevSent < GAP_PACKETS && !call.microphoneMuted) { qGapSecsOut++; addGapSecond(qGapsOut, qSecs) }
        }
        qPrevRecv = recv; qPrevSent = sent; qSecs++
        val jit = st.receiverInterarrivalJitter * 1000f
        if (jit.isFinite() && jit > qMaxJitterMs) qMaxJitterMs = jit
        val rtt = st.roundTripDelay * 1000f
        if (rtt.isFinite() && rtt > qMaxRttMs) qMaxRttMs = rtt
        val net = networkType()
        if (qNet.isNotEmpty() && net != qNet) qNetChanges++
        qNet = net
        // Kept up to date: at End the stats may already be gone.
        qSummary = qualitySummary(st)
    }

    private fun gapList(gaps: List<IntArray>): String =
        gaps.joinToString(",", "[", "]") { "${it[0]}+${it[1]}" }

    /**
     * e.g. "secs=408 net=cell netChg=0 recv=20300 sent=20380 lost=12 late=3 disc=0
     * lossIn=0.5% lossOut=1.0% jit=8/60ms jb=60ms rtt=140/420ms gapsIn=3[45+1,112+2]
     * gapsOut=0[]". lossIn/lossOut: what Linphone and the server's RTCP reports say
     * this phone and the server lost; gaps: seconds with under half the packets
     * (start second + length).
     */
    private fun qualitySummary(st: CallStats): String =
        "secs=$qSecs net=$qNet netChg=$qNetChanges recv=${st.rtpPacketRecv} sent=${st.rtpPacketSent} " +
            "lost=${st.rtpCumPacketLoss} late=${st.latePacketsCumulativeNumber} disc=${st.rtpDiscarded} " +
            "lossIn=${"%.1f".format(java.util.Locale.US, st.receiverLossRate)}% " +
            "lossOut=${"%.1f".format(java.util.Locale.US, st.senderLossRate)}% " +
            "jit=${(st.receiverInterarrivalJitter * 1000f).toInt()}/${qMaxJitterMs.toInt()}ms " +
            "jb=${st.jitterBufferSizeMs.toInt()}ms " +
            "rtt=${(st.roundTripDelay * 1000f).toInt()}/${qMaxRttMs.toInt()}ms " +
            "gapsIn=$qGapSecsIn${gapList(qGapsIn)} gapsOut=$qGapSecsOut${gapList(qGapsOut)}"

    /** Freeze this call's summary (call ending): read by the call screen for the report. */
    private fun finishQuality(call: Call?) {
        try { call?.audioStats?.let { qSummary = qualitySummary(it) } } catch (_: Exception) { }
        lastCallQuality = qSummary
        if (qSummary.isNotEmpty()) Log.i(TAG, "Call quality: $qSummary")
    }

    private fun stopLevelSampling() {
        levelJob?.cancel()
        levelJob = null
        _micProblem.value = false
    }

    // ── Silent-mic recovery (2026-12-28) ─────────────────────────────────────
    // Callers of user …9497 (Galaxy S26+) couldn't hear him while every other
    // check looked fine. If the phone's mic delivers digital silence, restart the
    // capture once by itself; if it's still silent, the call screen shows "The
    // caller may not hear you" with a Fix sound button (fixMicNow).

    /** Below this (dB, Linphone record volume) the mic is delivering digital silence. */
    private const val DEAD_MIC_DB = -90f
    /** 12 samples × 250 ms = 3 s of silence before acting. */
    private const val DEAD_SAMPLES = 12

    private val _micProblem = MutableStateFlow(false)
    /** True while the current call's mic is silent even after an automatic restart. */
    val micProblem: StateFlow<Boolean> = _micProblem

    private val _liveMicDb = MutableStateFlow(-120f)
    /** Latest mic level (dB) of the running call or sound test, 4 times a second. */
    val liveMicDb: StateFlow<Float> = _liveMicDb

    private var autoMicFixes = 0
    private var userMicFixes = 0
    /** Alternates the audio mode on repeated manual fixes (some phones capture only in one). */
    private var preferNormalMode = false

    /**
     * Restart the mic capture: switch the audio mode and the input device away and
     * back, which makes Android and Linphone reopen the recording stream.
     */
    private fun restartCapture(c: Core) {
        scope.launch(Dispatchers.Main) {
            try {
                val am = appContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                val current = c.inputAudioDevice
                val other = c.audioDevices.firstOrNull {
                    it.hasCapability(AudioDevice.Capabilities.CapabilityRecord) && it.id != current?.id
                }
                Log.w(TAG, "restartCapture: in=${current?.type} via=${other?.type} " +
                    "mode=${am?.mode} normalPreferred=$preferNormalMode")
                am?.mode = AudioManager.MODE_NORMAL
                if (other != null) c.inputAudioDevice = other
                delay(300)
                if (!preferNormalMode) am?.mode = AudioManager.MODE_IN_COMMUNICATION
                routeAudio(c, speakerOn)
                if (current != null && c.inputAudioDevice?.id != current.id &&
                    current.type != AudioDevice.Type.Microphone) {
                    c.inputAudioDevice = current   // keep the car/headset mic
                }
                Log.i(TAG, "restartCapture done: in=${c.inputAudioDevice?.type} mode=${am?.mode}")
            } catch (e: Exception) {
                Log.w(TAG, "restartCapture failed", e)
            }
        }
    }

    /**
     * "Fix sound" on the call screen. First press while a car/headset mic is in use:
     * switch to the phone's own mic. Otherwise restart the capture, alternating the
     * audio mode each time.
     */
    fun fixMicNow() {
        val c = core ?: return
        userMicFixes++
        _micProblem.value = false   // shown again if it stays silent
        scope.launch(Dispatchers.Main) {
            val cur = c.inputAudioDevice
            val phoneMic = c.audioDevices.firstOrNull { it.type == AudioDevice.Type.Microphone }
            if (cur != null && cur.type != AudioDevice.Type.Microphone && phoneMic != null) {
                Log.w(TAG, "fixMicNow: ${cur.type} mic silent → phone mic")
                c.inputAudioDevice = phoneMic
            } else {
                if (userMicFixes > 1) preferNormalMode = !preferNormalMode
                restartCapture(c)
            }
        }
    }

    private fun levelSummary(v: List<Float>): String {
        val f = v.filter { it.isFinite() }.sorted()
        if (f.isEmpty()) return "none(${v.size})"
        return "%.0f/%.0f(%d)".format(java.util.Locale.US, f.last(), f[f.size / 2], f.size)
    }

    // ── "Test my sound" (2026-12-28) ─────────────────────────────────────────
    // A short call to the server's echo extension (vg-sound-test): the user speaks
    // and hears themselves back over the exact path of a real call — phone mic,
    // Linphone, TLS/SRTP, Asterisk with the same gain. The server logs the levels
    // and texts the admin on a silent mic; here we judge from Linphone's levels.

    enum class SoundTestStage { IDLE, CONNECTING, LISTENING, DONE, FAILED }
    enum class SoundTestResult { OK, NO_MIC, NO_ECHO, CAR_NOT_USED }
    /** Where the test call plays: shown while it runs. */
    enum class SoundTestRoute { SPEAKER, HEADSET, EARPIECE }
    enum class SoundTestError { NOT_REGISTERED, BUSY, CONNECT }

    data class SoundTestState(
        val stage: SoundTestStage = SoundTestStage.IDLE,
        val secondsLeft: Int = 0,
        val result: SoundTestResult? = null,
        val error: SoundTestError? = null,
        val route: SoundTestRoute? = null,
    )

    private const val SOUND_TEST_EXT = "vg-sound-test"
    private const val SOUND_TEST_SECS = 12
    /** Under this many packets in a second (50 expected) counts as a gap second. */
    private const val GAP_PACKETS = 25
    /** Speech (mic or returned echo) reads well above this; room noise well below. */
    private const val VOICE_DB = -40f

    private val _soundTest = MutableStateFlow(SoundTestState())
    val soundTest: StateFlow<SoundTestState> = _soundTest

    @Volatile private var testCall: Call? = null
    private var testJob: Job? = null

    /** Start the sound test. Progress and the verdict arrive on [soundTest]. */
    fun startSoundTest() {
        scope.launch(Dispatchers.Main) {
            val c = core
            if (c == null || !ServerDetectionManager.isRegistered()) {
                _soundTest.value = SoundTestState(SoundTestStage.FAILED, error = SoundTestError.NOT_REGISTERED)
                return@launch
            }
            if (testCall != null || c.callsNb > 0 || _callState.value == CallState.ACTIVE ||
                _callState.value == CallState.INCOMING) {
                _soundTest.value = SoundTestState(SoundTestStage.FAILED, error = SoundTestError.BUSY)
                return@launch
            }
            try {
                val host = BuildConfig.TOKEN_SERVER_HOST
                val addr = Factory.instance()
                    .createAddress("sip:$SOUND_TEST_EXT@$host:$SIP_TLS_PORT;transport=tls")
                val params = c.createCallParams(null)
                if (addr == null || params == null) throw IllegalStateException("no address/params")
                params.isVideoEnabled = false
                params.isAudioEnabled = true
                _soundTest.value = SoundTestState(SoundTestStage.CONNECTING)
                beginCallRouting()
                setCommunicationMode(true)
                val call = c.inviteAddressWithParams(addr, params)
                    ?: throw IllegalStateException("invite failed")
                testCall = call
                Log.i(TAG, "Sound test: calling $SOUND_TEST_EXT")
                testJob?.cancel()
                testJob = scope.launch(Dispatchers.Main) {
                    delay(20_000)
                    if (_soundTest.value.stage == SoundTestStage.CONNECTING) {
                        Log.w(TAG, "Sound test: no answer in 20 s")
                        finishSoundTest(SoundTestState(SoundTestStage.FAILED, error = SoundTestError.CONNECT))
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Sound test start failed", e)
                finishSoundTest(SoundTestState(SoundTestStage.FAILED, error = SoundTestError.CONNECT))
            }
        }
    }

    /** Cancel a running test (dialog closed) and go back to IDLE. */
    fun stopSoundTest() {
        scope.launch(Dispatchers.Main) {
            if (testCall != null) finishSoundTest(SoundTestState())
            else _soundTest.value = SoundTestState()
        }
    }

    private fun onSoundTestState(c: Core, call: Call, state: Call.State) {
        when (state) {
            Call.State.StreamsRunning -> if (_soundTest.value.stage == SoundTestStage.CONNECTING) {
                setCommunicationMode(true)
                // In the car / with a headset: test that path. Otherwise the speaker,
                // so the user can hold the phone in front of them and listen.
                val headset = headsetDevice(c, AudioDevice.Capabilities.CapabilityPlay) != null ||
                    (appContext?.let { bluetoothHeadsetConnected(it) } ?: false)
                speakerOn = !headset
                routeAudio(c, speaker = !headset)
                // A connected car/headset that the call isn't actually using means the
                // user hears nothing, though the levels look fine (car test 2026-12-29).
                val route = when {
                    !headset -> SoundTestRoute.SPEAKER
                    usingHeadset(c) -> SoundTestRoute.HEADSET
                    else -> SoundTestRoute.EARPIECE
                }
                startLevelSampling(call, watchdog = false)
                testJob?.cancel()
                testJob = scope.launch(Dispatchers.Main) {
                    for (left in SOUND_TEST_SECS downTo 1) {
                        _soundTest.value = SoundTestState(SoundTestStage.LISTENING, secondsLeft = left, route = route)
                        delay(1000)
                    }
                    val result = if (route == SoundTestRoute.EARPIECE) SoundTestResult.CAR_NOT_USED
                        else judgeSoundTest()
                    Log.i(TAG, "Sound test result: $result route=$route " + synchronized(micLevels) {
                        "mic=${levelSummary(micLevels)} echo=${levelSummary(spkLevels)}"
                    } + " in=${c.inputAudioDevice?.type} out=${c.outputAudioDevice?.type}" +
                        " sysRoute=$systemRouteMode sysBt=$systemBtRouted | $qSummary")
                    finishSoundTest(SoundTestState(SoundTestStage.DONE, result = result, route = route))
                }
            }
            Call.State.End, Call.State.Error, Call.State.Released -> {
                if (_soundTest.value.stage == SoundTestStage.CONNECTING ||
                    _soundTest.value.stage == SoundTestStage.LISTENING) {
                    Log.w(TAG, "Sound test call ended early: ${call.reason} " +
                        "${call.errorInfo?.protocolCode}/${call.errorInfo?.phrase}")
                    finishSoundTest(SoundTestState(SoundTestStage.FAILED, error = SoundTestError.CONNECT))
                } else if (testCall != null) {
                    cleanupSoundTest()
                }
            }
            else -> {}
        }
    }

    /** Is the call playing through the car/headset (Linphone's device or Android's route)? */
    private fun usingHeadset(c: Core): Boolean =
        if (systemRouteMode) systemBtRouted
        else c.outputAudioDevice?.type in HEADSET_TYPES

    /** Mic heard the user? Did their voice come back from the server? */
    private fun judgeSoundTest(): SoundTestResult = synchronized(micLevels) {
        // Skip the first second: the echo of nothing, stream warm-up.
        val mic = micLevels.drop(4).filter { it.isFinite() }
        val echo = spkLevels.drop(4).filter { it.isFinite() }
        when {
            mic.count { it > VOICE_DB } < 2 -> SoundTestResult.NO_MIC
            echo.count { it > VOICE_DB } < 2 -> SoundTestResult.NO_ECHO
            else -> SoundTestResult.OK
        }
    }

    private fun finishSoundTest(state: SoundTestState) {
        testJob?.cancel()
        testJob = null
        val call = testCall
        cleanupSoundTest()
        // State first: terminate() reports End at once, and the End handler would
        // still see LISTENING and log "ended early" after every normal finish.
        _soundTest.value = state
        try { call?.terminate() } catch (_: Exception) {}
    }

    private fun cleanupSoundTest() {
        testCall = null
        stopLevelSampling()
        setCommunicationMode(false)
        speakerOn = false
    }

    /** Toggle earpiece ↔ speaker during an active call. */
    fun setSpeaker(on: Boolean) {
        val c = core ?: return
        speakerOn = on
        // Speaker off → back to the car/headset when one is connected, else earpiece.
        routeAudio(c, speaker = on)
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
