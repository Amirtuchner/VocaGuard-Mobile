package io.vocaguard.ui

import android.app.KeyguardManager
import android.app.NotificationChannel
import android.media.AudioManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.activity.compose.setContent
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import io.vocaguard.service.InCallAudioService
import io.vocaguard.service.PhoneMonitorService
import io.vocaguard.service.VocaGuardSipManager
import androidx.core.app.NotificationCompat
import io.vocaguard.R
import io.vocaguard.data.CallTranscript
import io.vocaguard.data.ContactsHelper
import io.vocaguard.data.DetectionSettings
import io.vocaguard.data.ScamType
import io.vocaguard.data.TranscriptRepository
import io.vocaguard.receiver.ActiveCallReceiver
import io.vocaguard.service.ServerDetectionManager
import io.vocaguard.service.VocaGuardFcmService
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import io.vocaguard.service.ReEnableForwardingWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.util.concurrent.TimeUnit
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

class IncomingCallActivity : ComponentActivity() {
    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(io.vocaguard.LocaleHelper.wrap(newBase))
    }


    companion object {
        const val EXTRA_CALLER_NUMBER = "caller_number"
        const val EXTRA_CHANNEL       = "asterisk_channel"
        // Reviewer/testing demo: opens the active-call screen with a sample scam
        // warning and the foreground-service notification, with no real SIP call —
        // so an app reviewer can see the core feature + FGS on any device.
        const val EXTRA_DEMO          = "demo_mode"
        const val NOTIFICATION_ID     = 2001
        /** Set by the notification's Answer button: answer as soon as the screen opens. */
        const val EXTRA_ACTION        = "call_action"
        const val ACTION_ANSWER       = "answer"
        /** Longest a call can ring: the dialplan waits 60 s for an answer, plus margin. */
        private const val RING_MAX_MS = 70_000L

        /**
         * Decline a ringing call — the ring screen's Decline button and the
         * notification's (IncomingCallDeclineReceiver) both land here.
         */
        fun declineCall(context: android.content.Context, channel: String, callerNumber: String) {
            if (!userDeclined) {
                VocaGuardFcmService.reportCallEvent(channel, "declined")
                // A declined call gets no missed-call notification, but it must still
                // be in History: VocaGuard calls never reach the phone's own call log,
                // so this is the only place the user can find the number to call back
                // (2026-12-20: a declined caller was nowhere on the phone).
                if (channel != "DEMO") {
                    val app = context.applicationContext
                    CoroutineScope(Dispatchers.IO + SupervisorJob()).launch {
                        TranscriptRepository.getInstance(app).save(
                            CallTranscript(
                                text = "",
                                detectedScamTypes = emptyList(),
                                phoneNumber = callerNumber,
                                direction = io.vocaguard.data.CallDirection.DECLINED
                            )
                        )
                    }
                }
            }
            userDeclined = true
            context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
            // Closes a ring screen showing this call, and keeps a launch Android
            // blocked for it from surfacing later.
            VocaGuardFcmService.markCallGone(channel)
            VocaGuardFcmService.callGoneFlow.value = channel
            // Asterisk waits 60s then calls Answer() which deactivates *21*.
            // Schedule a re-enable 70s from now to cover that case.
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                ReEnableForwardingWorker.WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<ReEnableForwardingWorker>()
                    .setInitialDelay(70, TimeUnit.SECONDS)
                    .build()
            )
        }

        /** True while an IncomingCallActivity instance is alive (onCreate → onDestroy). */
        @Volatile private var activityAlive = false

        /** When the FCM service last asked to launch this screen (0 = none pending). */
        @Volatile private var launchRequestedAt = 0L

        /** How long a requested-but-not-yet-created launch keeps blocking duplicate pushes. */
        private const val LAUNCH_GRACE_MS = 15_000L

        /**
         * True while a ring screen is up, or was requested in the last few seconds and
         * may still be starting — used to drop duplicate incoming_call pushes.
         *
         * This used to be a plain flag set by the FCM service and cleared only in
         * onDestroy(). When Android blocked the launch (background activity start with
         * full-screen intents denied), onCreate/onDestroy never ran and the flag stayed
         * true for the life of the process — every later call was silently ignored as a
         * "duplicate" (2026-11-26, v1.0.23). The pending-launch half now expires.
         */
        val isShowing: Boolean
            get() = activityAlive ||
                (launchRequestedAt != 0L &&
                    android.os.SystemClock.elapsedRealtime() - launchRequestedAt < LAUNCH_GRACE_MS)

        /** Called by the FCM service right before it launches the ring screen. */
        fun markLaunchRequested() {
            launchRequestedAt = android.os.SystemClock.elapsedRealtime()
        }

        /** The call this launch was for is gone (server call_cancelled) — stop blocking. */
        fun clearPendingLaunch() {
            launchRequestedAt = 0L
        }

        /** Set when the user explicitly taps Decline, so the later server call_cancelled
         *  push does NOT raise a "missed call" for a call they deliberately rejected.
         *  Reset by VocaGuardFcmService when a fresh incoming_call arrives. */
        @Volatile var userDeclined = false

        /** Channel the last "shown" call-event was sent for (one ack per call). */
        @Volatile private var lastShownChannel = ""
    }

    private var ringtone: Ringtone? = null
    /** Demo call only: speaks the sample scam warning; released in onDestroy. */
    private var demoAlertManager: io.vocaguard.alert.ScamAlertManager? = null

    // Microphone safety net (2026-12-13): a mic permission granted "Only this time"
    // during setup is revoked by Android a few minutes later, and the next answered
    // call then has no audio in either direction (the record track is refused and the
    // audio graph never starts). If the mic is missing when Accept is tapped, ask for
    // it here first (the dialog shows over the lock screen, on top of this activity),
    // then answer whatever the result.
    private var micAsked = false
    private var pendingAnswer: Pair<String, String>? = null
    private val micPermLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { granted ->
        android.util.Log.i("IncomingCallActivity", "Mic permission at answer: granted=$granted")
        val p = pendingAnswer ?: return@registerForActivityResult
        pendingAnswer = null
        answer(p.first, p.second)
    }

    // Car / Bluetooth headset (2026-12-24, user in a car heard nothing and wasn't
    // heard: the call stayed on the earpiece). On Android 12+ Linphone can't see a
    // Bluetooth headset without BLUETOOTH_CONNECT ("Nearby devices"). Asked only when
    // one is actually connected, AFTER the call is answered so the caller isn't kept
    // waiting; on Allow the call moves to the car/headset.
    private val btPermLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { granted ->
        android.util.Log.i("IncomingCallActivity", "Bluetooth permission at answer: granted=$granted")
        if (granted) VocaGuardSipManager.onBluetoothPermissionGranted()
    }

    private fun maybeAskBluetooth() {
        if (android.os.Build.VERSION.SDK_INT < 31) return
        if (checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT)
                == android.content.pm.PackageManager.PERMISSION_GRANTED) return
        if (!VocaGuardSipManager.bluetoothHeadsetConnected(this)) return
        try {
            btPermLauncher.launch(android.Manifest.permission.BLUETOOTH_CONNECT)
        } catch (e: Exception) {
            android.util.Log.w("IncomingCallActivity", "Bluetooth permission request failed", e)
        }
    }

    private var activeChannel: String = ""
    private var audioDiagSent = false
    private var callActive by mutableStateOf(false)
    private var activeCallerNumber: String = ""
    private var pendingCancel by mutableStateOf(false)
    private var volumeLevel by mutableStateOf(0f)
    private var showVolumeMeter by mutableStateOf(false)
    private var volumeHideJob: Job? = null
    private var isRecording by mutableStateOf(false)
    private var recordingPath: String? = null
    private var connectFailed by mutableStateOf(false)
    private var contactName by mutableStateOf<String?>(null)

    /** Set when onCreate bails out on a stale relaunch: onDestroy then skips the
     *  end-of-call work (clean-call record, re-enabling forwarding). */
    private var staleLaunch = false

    /** The call this ring screen is for. */
    private var ringingChannel = ""
    private var ringingCaller = ""

    /** Close the call screen. When it's the root of its own task (the app wasn't open
     *  when the call came in), also drop that task: otherwise it stays in Recents, and
     *  tapping it relaunched the original intent → rang again for a call long gone
     *  (2026-11-28). Inside MainActivity's task a plain finish() keeps the app's task. */
    private fun closeScreen() {
        // Trial over, not subscribed, still set up: every call ends on the
        // Subscribe / Leave screen (they can't keep free protection by ignoring it).
        if (io.vocaguard.service.TrialEndLeave.isChoiceRequired(this)) {
            try {
                startActivity(Intent(this, io.vocaguard.MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
            } catch (_: Exception) { }
        }
        if (isTaskRoot) finishAndRemoveTask() else finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Relaunched from Recents (also after the process died): the call this screen
        // was opened for is over unless a SIP call is still live — never ring again.
        val fromHistory = intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        if (fromHistory &&
            VocaGuardSipManager.callState.value != VocaGuardSipManager.CallState.ACTIVE
        ) {
            android.util.Log.i("IncomingCallActivity", "Stale call screen relaunched from Recents — closing")
            staleLaunch = true
            closeScreen()
            return
        }

        // A launch Android blocked earlier can surface later (e.g. when the user taps
        // the NEXT call's notification) still carrying a call that is already over
        // (2026-12-07). Never ring for a dead call: switch to the newest live call,
        // or close if there is none.
        if (!intent.getBooleanExtra(EXTRA_DEMO, false) &&
            VocaGuardSipManager.callState.value != VocaGuardSipManager.CallState.ACTIVE
        ) {
            val launchChannel = intent.getStringExtra(EXTRA_CHANNEL) ?: ""
            // A newer call has come in since this launch was made: this one is over
            // even if its call_cancelled never arrived (2026-12-17: dedicated-DID
            // users got no cancel push, so the screen kept showing the dead call
            // and the new one never rang).
            val latest = VocaGuardFcmService.latestCall
            val superseded = launchChannel.isNotEmpty() && latest != null && latest.second != launchChannel
            if (superseded || VocaGuardFcmService.isCallGone(launchChannel)) {
                val live = VocaGuardFcmService.liveLatestCall()
                if (live != null) {
                    android.util.Log.i("IncomingCallActivity", "Launch was for ended call $launchChannel — showing ${live.second}")
                    intent.putExtra(EXTRA_CALLER_NUMBER, live.first)
                    intent.putExtra(EXTRA_CHANNEL, live.second)
                } else {
                    android.util.Log.i("IncomingCallActivity", "Launch was for ended call $launchChannel — closing")
                    staleLaunch = true
                    closeScreen()
                    return
                }
            }
        }

        // Opt in to edge-to-edge explicitly (Android 15 / targetSdk 35+ forces it
        // anyway). Our call screens already apply systemBarsPadding(), so content
        // stays clear of the status/nav bars; this call satisfies Play's
        // edge-to-edge check for this activity too (MainActivity already does it).
        enableEdgeToEdge()

        // Volume buttons: the RINGTONE while ringing, the call audio once answered
        // (answer() switches it). They used to always control the call volume, so
        // pressing them while ringing never changed how loud it rang (2026-12-16).
        volumeControlStream = AudioManager.STREAM_RING

        // Show over lock screen
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
            )
        }
        val km = getSystemService(KeyguardManager::class.java)
        km.requestDismissKeyguard(this, null)

        activityAlive = true
        launchRequestedAt = 0L

        // Proximity screen-off is taken when the call is ANSWERED, not here: held
        // while ringing, a covered sensor (closed cover, pocket, face-down) kept the
        // screen dark — the phone rang but no call screen showed (2026-12-15).

        val callerNumber    = intent.getStringExtra(EXTRA_CALLER_NUMBER) ?: ""
        val asteriskChannel = intent.getStringExtra(EXTRA_CHANNEL) ?: ""
        val demoMode        = intent.getBooleanExtra(EXTRA_DEMO, false)

        ringingChannel = asteriskChannel
        ringingCaller = callerNumber

        // Never ring longer than the server waits for an answer (Wait 60 in the
        // dialplan). The call_cancelled push normally stops the ring; if it is lost,
        // this screen used to ring for a dead call indefinitely and every new call
        // was dropped as "busy" while it stayed up (2026-12-17).
        if (!demoMode) {
            val pushedAt = VocaGuardFcmService.latestCall
                ?.takeIf { it.second == asteriskChannel }?.third
                ?: android.os.SystemClock.elapsedRealtime()
            lifecycleScope.launch {
                val elapsed = android.os.SystemClock.elapsedRealtime() - pushedAt
                delay((RING_MAX_MS - elapsed).coerceAtLeast(0L))
                if (!callActive && !isFinishing && ringingChannel == asteriskChannel) {
                    android.util.Log.i("IncomingCallActivity", "Ring timeout for $asteriskChannel — closing")
                    VocaGuardFcmService.markCallGone(asteriskChannel)
                    VocaGuardFcmService.callGoneFlow.value = asteriskChannel
                }
            }
        }

        // Call-delivery tracking: the ring screen really came up for this call.
        // Once per call — a config-change recreate is the same ring.
        if (!demoMode && asteriskChannel != lastShownChannel) {
            lastShownChannel = asteriskChannel
            VocaGuardFcmService.reportCallEvent(asteriskChannel, "shown")
        }

        // Resolve the caller's saved contact name, if any. Runs off the main thread
        // since ContentResolver.query() against the contacts provider hits disk.
        if (callerNumber.isNotBlank()) {
            lifecycleScope.launch {
                contactName = withContext(Dispatchers.IO) {
                    ContactsHelper.getContactName(this@IncomingCallActivity, callerNumber)
                }
            }
        }

        val answerNow = !demoMode && intent.getStringExtra(EXTRA_ACTION) == ACTION_ANSWER

        // The incoming-call notification already rings (looping ringtone) and keeps
        // ringing until the call is answered, declined or gone — so this screen only
        // plays its own ringtone when there is no such notification (notifications
        // blocked, or the demo). Playing both was the "double ringing" (2026-12-07):
        // re-posting the notification silently does NOT stop a sound already playing.
        val notificationRinging = !demoMode && try {
            getSystemService(NotificationManager::class.java).activeNotifications
                .any { it.id == NOTIFICATION_ID }
        } catch (_: Exception) { false }

        // Start looping ringtone. In demo it rings briefly then auto-answers (below),
        // so the recorded clip shows the full incoming-call → answer → alert story.
        fun startOwnRingtone() {
            if (ringtone != null || callActive || isFinishing) return
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ringtone = RingtoneManager.getRingtone(this, uri)?.also {
                it.audioAttributes = android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                it.isLooping = true
                it.play()
            }
        }
        if (!answerNow && !notificationRinging) startOwnRingtone()
        // The screen is up and the notification is ringing: take the ringing over.
        // Android silences a NOTIFICATION's sound at the first volume-key press, so
        // the keys could only switch the ring off — never set a volume (2026-12-16).
        // Our own ringtone keeps playing and the keys step the ring volume
        // (onKeyDown). The notification stays, silent, for its Answer/Decline buttons.
        if (!answerNow && notificationRinging) lifecycleScope.launch {
            val name = if (callerNumber.isBlank()) null else withContext(Dispatchers.IO) {
                try { ContactsHelper.getContactName(this@IncomingCallActivity, callerNumber) }
                catch (_: Exception) { null }
            }
            if (callActive || isFinishing || VocaGuardFcmService.isCallGone(asteriskChannel)) return@launch
            val nm = getSystemService(NotificationManager::class.java)
            nm.cancel(NOTIFICATION_ID)   // stops the notification's ringtone
            VocaGuardFcmService.postIncomingCallNotification(
                this@IncomingCallActivity, callerNumber, asteriskChannel, name, ringing = false)
            startOwnRingtone()
        }

        // Reviewer/testing demo: jump straight to the active-call screen (no SIP) and
        // raise a sample scam warning after a moment, so the foreground-service
        // notification + on-screen scam alert are visible on any device.
        if (demoMode) {
            activeChannel = "DEMO"
            activeCallerNumber = callerNumber.ifBlank { "Unknown" }
            // Phased demo (for the website/marketing clip AND the reviewer): ring →
            // auto-answer → live scam alert, so the full story is on screen without a
            // real call. callActive stays false during the ring so IncomingCallScreen
            // shows; then we "answer" and raise the sample alert a few seconds later.
            lifecycleScope.launch {
                delay(5000)                                   // phase 1: ringing (generous for recording)
                ringtone?.stop()
                callActive = true                             // phase 2: answered
                volumeControlStream = AudioManager.STREAM_VOICE_CALL
                acquireProximityLock()
                showActiveCallNotification(activeChannel, activeCallerNumber, contactName)
                // Persistent specialUse FGS so its "Scam protection active" notification
                // is visible during the demo (also what the Play reviewer needs to see).
                startForegroundService(Intent(this@IncomingCallActivity, PhoneMonitorService::class.java))
                // Also show the in-call microphone FGS notification — this is the
                // service the Play mic-FGS declaration video must demonstrate.
                // demo=true skips its SIP-state watcher (there is no real call).
                InCallAudioService.start(this@IncomingCallActivity, demo = true)
                // TTS engine starts now so it is ready when the alert fires.
                val demoAlert = io.vocaguard.alert.ScamAlertManager(applicationContext)
                demoAlertManager = demoAlert
                delay(4000)                                   // phase 3: a few seconds into the call
                VocaGuardFcmService.scamAlertFlow.value =
                    Pair(io.vocaguard.data.ScamType.INVESTMENT_SCAM, 0.92f)
                // Voice alert, like a real detection (no family SMS/call in the demo).
                demoAlert.playDemoAlert(io.vocaguard.data.ScamType.INVESTMENT_SCAM)
            }
        }

        // Answer was tapped on the notification: go straight to the call.
        if (answerNow) answer(callerNumber, asteriskChannel)

        setContent {
            val sipState by VocaGuardSipManager.callState.collectAsState()
            val scamAlert by VocaGuardFcmService.scamAlertFlow.collectAsState()
            val scamWarning by VocaGuardFcmService.scamWarningFlow.collectAsState()

            // When the remote side hangs up, clean up and finish.
            // If user cancelled during connecting, fire hangup once bridge is active.
            LaunchedEffect(sipState) {
                when {
                    sipState == VocaGuardSipManager.CallState.ACTIVE && pendingCancel -> {
                        // Wait for the Asterisk dialplan's Wait(1)+Bridge() to execute
                        // before sending BYE — otherwise Bridge() never runs and
                        // ORIG_CHANNEL is never cleaned up (scammer keeps ringing).
                        delay(2000)
                        hangUpAndFinish()
                    }
                    sipState == VocaGuardSipManager.CallState.ACTIVE && callActive && !pendingCancel -> {
                        // Bridge is established. Do NOT re-enable *21* here — doing so
                        // mid-call causes the carrier to re-forward the same call to
                        // Asterisk, triggering a duplicate incoming-call notification.
                        // Forwarding is re-enabled in onDestroy() after the call ends.
                        // Start the microphone-type FGS NOW, while this activity is
                        // foreground (while-in-use rule) — it keeps the far end hearing
                        // the user if they navigate away mid-call. Idempotent: the
                        // LaunchedEffect re-fires on activity recreation with the same
                        // ACTIVE state, which just re-posts the same notification.
                        InCallAudioService.start(this@IncomingCallActivity)
                        // A few seconds in, ask Android whether it is feeding us
                        // silence and tell the server (one-way-audio diagnosis).
                        if (!audioDiagSent) {
                            audioDiagSent = true
                            val ch = activeChannel
                            lifecycleScope.launch {
                                // 8 s (was 5): long enough for the user's first
                                // "hello" to land in the mic-level samples (micDb).
                                delay(8000)
                                VocaGuardFcmService.reportCallEvent(
                                    ch, "audio",
                                    VocaGuardSipManager.audioDiagnostics(applicationContext))
                            }
                        }
                    }
                    sipState == VocaGuardSipManager.CallState.ENDED && callActive && !demoMode -> {
                        // (demo has no SIP call — a leftover ENDED state must not
                        // close the demo screen the instant it opens)
                        // Packets lost/late and 1-s gaps for the whole call (2026-12-29).
                        VocaGuardSipManager.lastCallQuality.takeIf { it.isNotEmpty() }?.let {
                            VocaGuardFcmService.reportCallEvent(activeChannel, "quality", it)
                        }
                        getSystemService(NotificationManager::class.java)
                            .cancel(ActiveCallReceiver.NOTIFICATION_ID)
                        closeScreen()
                    }
                }
            }

            // Guard against the bridge attempt never producing any SIP event at all —
            // e.g. the user's stale/dead registration makes the AMI Originate fail
            // silently server-side. Without this, sipState never leaves its initial
            // value and the "Connecting…" screen is stuck forever with no way out.
            // 35s gives a margin over the server's own 30s AMI Originate timeout so we
            // don't cut off calls that were still genuinely connecting.
            LaunchedEffect(callActive) {
                if (callActive && !demoMode) {
                    delay(35_000)
                    val state = VocaGuardSipManager.callState.value
                    if (state != VocaGuardSipManager.CallState.ACTIVE &&
                        state != VocaGuardSipManager.CallState.ENDED
                    ) {
                        if (pendingCancel) {
                            hangUpAndFinish()
                        } else {
                            connectFailed = true
                        }
                    }
                }
            }

            // The caller hung up before (or just as) we accepted — server pushed
            // call_cancelled, or /accept-call answered 410 call_gone. Stop ringing /
            // abandon "Connecting…" immediately; channel names are unique per call,
            // so a stale value from a previous call can never match this one.
            LaunchedEffect(Unit) {
                VocaGuardFcmService.callGoneFlow.collect { gone ->
                    if (!demoMode && gone != null && (gone == asteriskChannel || gone == activeChannel)) {
                        VocaGuardFcmService.callGoneFlow.value = null
                        val state = VocaGuardSipManager.callState.value
                        if (state != VocaGuardSipManager.CallState.ACTIVE) {
                            ringtone?.stop()
                            ringtone = null
                            val nm = getSystemService(NotificationManager::class.java)
                            nm.cancel(NOTIFICATION_ID)
                            nm.cancel(ActiveCallReceiver.NOTIFICATION_ID)
                            VocaGuardSipManager.hangupCurrentCall()
                            closeScreen()
                        }
                    }
                }
            }

            // The accept-call HTTP signal exhausted all its retries — the server never
            // heard the accept, so no bridge is coming. Fail fast instead of letting the
            // user sit on "Connecting…" for the full 35s while the caller gives up.
            LaunchedEffect(callActive) {
                if (callActive) {
                    VocaGuardFcmService.acceptFailedFlow.collect { failed ->
                        if (failed && !connectFailed) {
                            val state = VocaGuardSipManager.callState.value
                            if (state != VocaGuardSipManager.CallState.ACTIVE &&
                                state != VocaGuardSipManager.CallState.ENDED
                            ) {
                                connectFailed = true
                            }
                        }
                    }
                }
            }

            if (callActive) {
                if (connectFailed) {
                    ConnectFailedScreen(
                        callerNumber = activeCallerNumber,
                        contactName = contactName,
                        onDismiss = { hangUpAndFinish() }
                    )
                } else {
                    ActiveCallScreen(
                        callerNumber = activeCallerNumber,
                        contactName = contactName,
                        connected = demoMode || (sipState == VocaGuardSipManager.CallState.ACTIVE),
                        scamAlert = scamAlert,
                        scamWarning = scamWarning,
                        volumeLevel = volumeLevel,
                        showVolumeMeter = showVolumeMeter,
                        isRecording = isRecording,
                        onToggleRecord = {
                            if (demoMode) {
                                isRecording = !isRecording   // visual only in demo
                            } else if (isRecording) {
                                VocaGuardSipManager.stopRecording()
                                isRecording = false
                            } else {
                                recordingPath = VocaGuardSipManager.startRecording(this@IncomingCallActivity)
                                isRecording = recordingPath != null
                            }
                        },
                        onEndCall = {
                            if (demoMode) {
                                VocaGuardFcmService.scamAlertFlow.value = null
                                getSystemService(NotificationManager::class.java)
                                    .cancel(ActiveCallReceiver.NOTIFICATION_ID)
                                closeScreen()
                            } else hangUpAndFinish()
                        },
                        onCancelConnecting = {
                            // "End" during Connecting must respond immediately — previously
                            // it only set pendingCancel and waited for the bridge (or the 35s
                            // timeout), so if the bridge never formed the button looked frozen.
                            // Tear down the waiting call on the server and close the screen now.
                            pendingCancel = true
                            if (demoMode) closeScreen() else hangUpAndFinish()
                        },
                        onDtmf = { if (!demoMode) VocaGuardSipManager.sendDtmf(it) }
                    )
                }
            } else {
                IncomingCallScreen(
                    callerNumber = callerNumber,
                    contactName = contactName,
                    // Contacts are never flagged: a known caller is not a campaign.
                    suspicious = contactName == null && !demoMode &&
                        VocaGuardFcmService.spreadFor(asteriskChannel) > 0,
                    onAccept = { if (!demoMode) answer(callerNumber, asteriskChannel) },
                    onDecline = { if (demoMode) closeScreen() else dismiss() }
                )
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        // While a scam warning is playing, the volume keys set the warning's loudness
        // (remembered for next time) — they used to change only the call volume.
        if ((keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) &&
            io.vocaguard.alert.AlertVolume.adjust(this, raise = keyCode == KeyEvent.KEYCODE_VOLUME_UP)) {
            return true
        }
        if (!callActive && (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)) {
            // Ringing: step the ringtone volume (with Android's volume bar), like the
            // phone's own dialer. The ringing notification plays on the ring stream,
            // so the change is heard immediately.
            getSystemService(AudioManager::class.java).adjustStreamVolume(
                AudioManager.STREAM_RING,
                if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,
                AudioManager.FLAG_SHOW_UI)
            return true
        }
        if (callActive &&(keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)) {
            val am = getSystemService(AudioManager::class.java)
            val direction = if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
            am.adjustStreamVolume(AudioManager.STREAM_VOICE_CALL, direction, 0)
            val max = am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
            val current = am.getStreamVolume(AudioManager.STREAM_VOICE_CALL)
            volumeLevel = if (max > 0) current.toFloat() / max.toFloat() else 0f
            showVolumeMeter = true
            volumeHideJob?.cancel()
            volumeHideJob = lifecycleScope.launch {
                delay(2000)
                showVolumeMeter = false
            }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun hangUpAndFinish() {
        if (isRecording) {
            VocaGuardSipManager.stopRecording()
            isRecording = false
        }
        VocaGuardSipManager.hangupCurrentCall()
        VocaGuardFcmService.hangupCall(activeChannel)  // AMI hangup as fallback
        getSystemService(NotificationManager::class.java).cancel(ActiveCallReceiver.NOTIFICATION_ID)
        closeScreen()
    }

    private fun showActiveCallNotification(channel: String, callerNumber: String, contactName: String? = null) {
        val channelId = "active_call_channel"
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(channelId) == null) {
            nm.createNotificationChannel(
                NotificationChannel(channelId, getString(R.string.notif_ch_active), NotificationManager.IMPORTANCE_LOW)
            )
        }
        val hangUpPi = PendingIntent.getBroadcast(
            this, 0,
            Intent(ActiveCallReceiver.ACTION_HANG_UP, null, this, ActiveCallReceiver::class.java).apply {
                putExtra(ActiveCallReceiver.EXTRA_CHANNEL, channel)
                putExtra(ActiveCallReceiver.EXTRA_PHONE, ServerDetectionManager.getPhoneNumber() ?: "")
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        // Tapping the notification body brings the user back to VocaGuard's active call screen
        val openVocaGuardPi = PendingIntent.getActivity(
            this, 1,
            Intent(this, IncomingCallActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val displayNumber = if (callerNumber.isNotBlank()) callerNumber else getString(R.string.common_unknown)
        val displayCaller = if (contactName != null) "$contactName ($displayNumber)" else displayNumber
        val notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle(getString(R.string.notif_monitoring))
            .setContentText(getString(R.string.notif_tap_open_from, displayCaller))
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setOngoing(true)
            .setContentIntent(openVocaGuardPi)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.call_end), hangUpPi)
            .build()
        nm.notify(ActiveCallReceiver.NOTIFICATION_ID, notification)
    }

    /**
     * Answer [channel] — the Accept button, or the notification's Answer.
     * Guard against a double-tap on Accept: callActive flips to true synchronously,
     * before recomposition removes the button, so a near-simultaneous second tap
     * must no-op — otherwise it fires a second real AMI Originate on the same
     * channel, ringing the user again right after they just answered.
     */
    private fun answer(callerNumber: String, channel: String) {
        if (callActive || pendingAnswer != null) return
        ringtone?.stop()
        ringtone = null
        if (!micAsked && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            micAsked = true
            pendingAnswer = callerNumber to channel
            android.widget.Toast.makeText(this, R.string.call_mic_needed, android.widget.Toast.LENGTH_LONG).show()
            micPermLauncher.launch(android.Manifest.permission.RECORD_AUDIO)
            return
        }
        getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
        activeChannel = channel
        activeCallerNumber = callerNumber
        callActive = true
        volumeControlStream = AudioManager.STREAM_VOICE_CALL
        acquireProximityLock()
        showActiveCallNotification(channel, callerNumber, contactName)
        // Tell the embedded SIP SDK to auto-answer the incoming INVITE,
        // then trigger Asterisk to originate the call via AMI.
        VocaGuardSipManager.acceptCall()
        VocaGuardFcmService.acceptCall(this, channel, callerNumber)
        // Mic FGS now, while Accept was just tapped and this screen is surely in the
        // foreground — not ~1 s later at ACTIVE, when the proximity lock may already
        // have blanked the screen at the user's ear (Android then refuses the start
        // and silences the mic for the whole call). See InCallAudioService.
        InCallAudioService.start(this)
        maybeAskBluetooth()
    }

    private fun dismiss() {
        ringtone?.stop()
        ringtone = null
        declineCall(this, ringingChannel, ringingCaller)
        closeScreen()
    }

    private var proximityWakeLock: android.os.PowerManager.WakeLock? = null

    /** Turn the screen off (and ignore touches) while the proximity sensor is covered
     *  — i.e. the phone is at the ear — so accidental face touches can't press the
     *  in-call controls. Released in onDestroy. */
    /** Blank the screen while the phone is held to the ear so a cheek/ear touch can't
     *  hit End / speaker (2026-10-28: "mid-call disconnections" were accidental End
     *  taps). Standard dialer behaviour: only once the call is answered. */
    private fun acquireProximityLock() {
        if (proximityWakeLock?.isHeld == true) return
        try {
            val pm = getSystemService(android.os.PowerManager::class.java) ?: return
            if (pm.isWakeLockLevelSupported(android.os.PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) {
                proximityWakeLock = pm.newWakeLock(
                    android.os.PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK,
                    "vocaguard:incall_proximity"
                ).also { it.acquire(60 * 60 * 1000L) }
            }
        } catch (e: Exception) {
            android.util.Log.w("IncomingCallActivity", "proximity lock failed: ${e.message}")
        }
    }

    private fun releaseProximityLock() {
        try { proximityWakeLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        proximityWakeLock = null
    }

    /**
     * singleTop: a newer call's launch (or its notification tapped) lands here while
     * this screen is still up for an older call that never got answered — switch to
     * the new call rather than keep showing the old one.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (callActive || intent.getBooleanExtra(EXTRA_DEMO, false)) return
        val channel = intent.getStringExtra(EXTRA_CHANNEL) ?: return
        // Answer tapped on the notification while this screen is ringing for that call.
        if (channel == ringingChannel && intent.getStringExtra(EXTRA_ACTION) == ACTION_ANSWER) {
            answer(intent.getStringExtra(EXTRA_CALLER_NUMBER) ?: "", channel)
            return
        }
        if (channel.isBlank() || channel == ringingChannel || VocaGuardFcmService.isCallGone(channel)) return
        android.util.Log.i("IncomingCallActivity", "Switching ring screen from $ringingChannel to newer call $channel")
        setIntent(intent)
        staleLaunch = true   // this instance's teardown is not a call ending
        recreate()
    }

    override fun onDestroy() {
        super.onDestroy()
        releaseProximityLock()
        ringtone?.stop()
        demoAlertManager?.shutdown()
        demoAlertManager = null
        activityAlive = false
        if (staleLaunch) return
        // Stop the in-call mic FGS only when the call is really over (isFinishing).
        // On a config-change recreation the service must survive — the new activity
        // instance re-fires the ACTIVE branch and keeps it alive.
        if (isFinishing) {
            InCallAudioService.stop(this)
        }
        // Save a clean-call record when the call ends, so "calls analyzed" counts every
        // server-monitored call. Skip if a scam record was already saved by VocaGuardFcmService.
        if (callActive && VocaGuardFcmService.scamAlertFlow.value == null) {
            CoroutineScope(Dispatchers.IO + SupervisorJob()).launch {
                TranscriptRepository.getInstance(applicationContext).save(
                    CallTranscript(
                        text = "",
                        detectedScamTypes = emptyList(),
                        phoneNumber = activeCallerNumber
                    )
                )
            }
        }
        VocaGuardFcmService.scamAlertFlow.value = null
        VocaGuardFcmService.scamWarningFlow.value = null
        // Re-enable forwarding aggressively: immediate + 3s + 6s + 10s
        // The carrier disables *21* when a call ends; the first attempt that
        // lands after the carrier finishes processing the BYE wins.
        reEnableForwardingSilently()
        for ((i, delaySec) in longArrayOf(3, 6, 10).withIndex()) {
            WorkManager.getInstance(applicationContext).enqueueUniqueWork(
                "re_enable_forwarding_$i",
                ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<ReEnableForwardingWorker>()
                    .setInitialDelay(delaySec, TimeUnit.SECONDS)
                    .build()
            )
        }
    }

    /**
     * Try to silently re-enable *21* forwarding using the USSD/MMI API (no user interaction).
     * Falls back to a tap-to-call notification if the modem rejects the request.
     */
    @android.annotation.SuppressLint("MissingPermission")
    private fun reEnableForwardingSilently() {
        ServerDetectionManager.init(this)
        val code = ServerDetectionManager.getActivationCode()
        if (code.isEmpty()) return
        try {
            val tm = io.vocaguard.service.SimChoice.telephony(this)   // the SIM being protected
            tm.sendUssdRequest(code, object : android.telephony.TelephonyManager.UssdResponseCallback() {
                override fun onReceiveUssdResponse(
                    tm: android.telephony.TelephonyManager, request: String, response: CharSequence
                ) {
                    android.util.Log.i("VocaGuard", "Forwarding re-enabled silently: $response")
                }
                override fun onReceiveUssdResponseFailed(
                    tm: android.telephony.TelephonyManager, request: String, failureCode: Int
                ) {
                    // No user-facing notification: on persistent-CFU carriers the
                    // re-enable "failure" is a false alarm. See ReEnableForwardingWorker.
                    android.util.Log.w("VocaGuard", "Silent re-enable failed ($failureCode), suppressing notification")
                }
            }, android.os.Handler(mainLooper))
        } catch (e: Exception) {
            android.util.Log.w("VocaGuard", "sendUssdRequest error: $e")
        }
    }
}

@Composable
private fun ActiveCallScreen(
    callerNumber: String,
    contactName: String? = null,
    connected: Boolean,
    scamAlert: Pair<ScamType, Float>?,
    scamWarning: ScamType? = null,
    volumeLevel: Float,
    showVolumeMeter: Boolean,
    isRecording: Boolean = false,
    onToggleRecord: () -> Unit = {},
    onEndCall: () -> Unit,
    onCancelConnecting: () -> Unit,
    onDtmf: (Char) -> Unit = {}
) {
    val displayNumber = if (callerNumber.isNotBlank()) callerNumber else stringResource(R.string.common_unknown)
    var showKeypad by remember { mutableStateOf(false) }
    var dtmfDigits by remember { mutableStateOf("") }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF1A1A2E))
            .systemBarsPadding()
            // Scrollable so every control (Speaker / Record / Keypad / Hang up)
            // stays reachable even when the scam banner is shown and even in
            // landscape (e.g. phone mounted in a car dock), where the fixed
            // SpaceBetween layout used to push the controls off the bottom.
            .verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Early warning (amber): the fast check suspects a scam; replaced by the red
        // banner below if confirmed.
        if (scamAlert == null && scamWarning != null) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFFE65100))
                    .padding(vertical = 14.dp, horizontal = 12.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(stringResource(R.string.call_scam_warning), color = Color.White,
                        fontSize = 20.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
                    Text(stringResource(R.string.call_scam_warning_body), color = Color.White,
                        fontSize = 15.sp, textAlign = TextAlign.Center)
                }
            }
        }
        // Scam alert banner — shown prominently at the top when server detects a scam
        if (scamAlert != null) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFFB71C1C))
                    .padding(vertical = 16.dp, horizontal = 12.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        stringResource(R.string.call_scam_detected),
                        color = Color.White,
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center
                    )
                    Text(
                        stringResource(
                            R.string.call_confidence_fmt,
                            stringResource(scamAlert.first.labelRes()),
                            (scamAlert.second * 100).toInt()
                        ),
                        color = Color(0xFFFFCDD2),
                        fontSize = 15.sp,
                        textAlign = TextAlign.Center
                    )
                    Text(
                        stringResource(R.string.call_scam_hang_up),
                        color = Color.White,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center
                    )
                }
            }
        }

        // Silent mic (2026-12-28): the app already restarted the capture once and
        // the mic still delivers no sound — tell the user and offer a fix.
        val micProblem by VocaGuardSipManager.micProblem.collectAsState()
        if (connected && micProblem) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFFE65100))
                    .padding(vertical = 12.dp, horizontal = 12.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(stringResource(R.string.call_mic_problem_title), color = Color.White,
                        fontSize = 20.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
                    Text(stringResource(R.string.call_mic_problem_body), color = Color.White,
                        fontSize = 15.sp, textAlign = TextAlign.Center)
                    Spacer(Modifier.height(8.dp))
                    Button(
                        onClick = { VocaGuardSipManager.fixMicNow() },
                        colors = ButtonDefaults.buttonColors(containerColor = Color.White,
                            contentColor = Color(0xFFE65100))
                    ) {
                        Text(stringResource(R.string.call_mic_fix), fontSize = 17.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        Column(
            modifier = Modifier.padding(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Spacer(Modifier.height(if (scamAlert == null) 48.dp else 16.dp))
            if (connected) {
                Text(stringResource(R.string.call_active), color = Color(0xFF4CAF50), fontSize = 16.sp)
            } else {
                Text(stringResource(R.string.call_connecting), color = Color(0xFFFFB300), fontSize = 16.sp)
            }
            Spacer(Modifier.height(16.dp))
            if (contactName != null) {
                Text(contactName, color = Color.White, fontSize = 28.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(4.dp))
                Text(displayNumber, color = Color(0xFFAAAAAA), fontSize = 16.sp)
            } else {
                Text(displayNumber, color = Color.White, fontSize = 28.sp, fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.height(8.dp))
            Text(stringResource(R.string.call_monitoring), color = Color(0xFFAAAAAA), fontSize = 16.sp)
        }
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(bottom = 24.dp)
        ) {
            if (connected && showVolumeMeter) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 48.dp)
                ) {
                    Text(stringResource(R.string.call_volume), color = Color(0xFFAAAAAA), fontSize = 14.sp)
                    Spacer(Modifier.height(6.dp))
                    LinearProgressIndicator(
                        progress = { volumeLevel },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(10.dp),
                        color = Color(0xFF4CAF50),
                        trackColor = Color(0xFF333333)
                    )
                }
                Spacer(Modifier.height(16.dp))
            }
            if (connected) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(24.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    // Speaker button
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        var speakerOn by remember { mutableStateOf(false) }
                        Button(
                            onClick = {
                                speakerOn = !speakerOn
                                VocaGuardSipManager.setSpeaker(speakerOn)
                            },
                            modifier = Modifier.size(64.dp),
                            shape = CircleShape,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (speakerOn) Color(0xFF1565C0) else Color(0xFF444444)
                            )
                        ) {
                            Text("\uD83D\uDD0A", fontSize = 22.sp)
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            if (speakerOn) stringResource(R.string.call_speaker_on) else stringResource(R.string.call_speaker),
                            color = Color.White, fontSize = 15.sp, textAlign = TextAlign.Center, modifier = Modifier.widthIn(max = 100.dp)
                        )
                    }
                    // Record button
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Button(
                            onClick = onToggleRecord,
                            modifier = Modifier.size(64.dp),
                            shape = CircleShape,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (isRecording) Color(0xFFD32F2F) else Color(0xFF444444)
                            )
                        ) {
                            Text("\u23FA", fontSize = 22.sp)
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            if (isRecording) stringResource(R.string.call_recording) else stringResource(R.string.call_record),
                            color = if (isRecording) Color(0xFFEF5350) else Color.White,
                            fontSize = 15.sp, textAlign = TextAlign.Center, modifier = Modifier.widthIn(max = 100.dp)
                        )
                    }
                    // Keypad toggle — lets the user send DTMF tones (IVR menus,
                    // PINs, etc.) during a bridged call.
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Button(
                            onClick = { showKeypad = !showKeypad },
                            modifier = Modifier.size(64.dp),
                            shape = CircleShape,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (showKeypad) Color(0xFF1565C0) else Color(0xFF444444)
                            )
                        ) {
                            Text("⌗", fontSize = 24.sp, color = Color.White)
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(stringResource(R.string.call_keypad), color = Color.White, fontSize = 15.sp, textAlign = TextAlign.Center, modifier = Modifier.widthIn(max = 100.dp))
                    }
                }
                Spacer(Modifier.height(20.dp))
                if (showKeypad) {
                    DtmfKeypad(
                        entered = dtmfDigits,
                        onKey = { c ->
                            dtmfDigits += c
                            onDtmf(c)
                        }
                    )
                    Spacer(Modifier.height(20.dp))
                }
            }
            Button(
                onClick = if (connected) onEndCall else onCancelConnecting,
                modifier = Modifier.size(80.dp),
                shape = CircleShape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (connected) Color(0xFFD32F2F) else Color(0xFF555555)
                )
            ) {
                Text(stringResource(R.string.call_end_short), fontSize = 16.sp, color = Color.White)
            }
            Spacer(Modifier.height(8.dp))
            Text(
                if (connected) stringResource(R.string.call_end) else stringResource(R.string.call_cancel),
                color = Color.White, fontSize = 16.sp
            )
        }
    }
}

@Composable
private fun DtmfKeypad(entered: String, onKey: (Char) -> Unit) {
    val rows = listOf(
        listOf('1', '2', '3'),
        listOf('4', '5', '6'),
        listOf('7', '8', '9'),
        listOf('*', '0', '#')
    )
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp)
    ) {
        if (entered.isNotEmpty()) {
            Text(entered, color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
        }
        rows.forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                row.forEach { key ->
                    Button(
                        onClick = { onKey(key) },
                        modifier = Modifier.size(64.dp),
                        shape = CircleShape,
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF333333))
                    ) {
                        Text(key.toString(), fontSize = 24.sp, color = Color.White)
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}

@Composable
private fun ConnectFailedScreen(
    callerNumber: String,
    contactName: String? = null,
    onDismiss: () -> Unit
) {
    val displayNumber = if (callerNumber.isNotBlank()) callerNumber else stringResource(R.string.common_unknown)
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF1A1A2E))
            .systemBarsPadding(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        Column(
            modifier = Modifier.padding(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Spacer(Modifier.height(48.dp))
            Text(stringResource(R.string.call_failed_title), color = Color(0xFFEF5350), fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(16.dp))
            if (contactName != null) {
                Text(contactName, color = Color.White, fontSize = 28.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(4.dp))
                Text(displayNumber, color = Color(0xFFAAAAAA), fontSize = 16.sp)
            } else {
                Text(displayNumber, color = Color.White, fontSize = 28.sp, fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.height(8.dp))
            Text(
                stringResource(R.string.call_failed_desc),
                color = Color(0xFFAAAAAA), fontSize = 14.sp, textAlign = TextAlign.Center
            )
        }
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(bottom = 64.dp)
        ) {
            Button(
                onClick = onDismiss,
                modifier = Modifier.size(80.dp),
                shape = CircleShape,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFD32F2F))
            ) {
                Text(stringResource(R.string.common_ok), fontSize = 16.sp, color = Color.White)
            }
            Spacer(Modifier.height(8.dp))
            Text(stringResource(R.string.call_dismiss), color = Color.White, fontSize = 16.sp)
        }
    }
}

@Composable
private fun IncomingCallScreen(
    callerNumber: String,
    contactName: String? = null,
    suspicious: Boolean = false,
    onAccept: () -> Unit,
    onDecline: () -> Unit
) {
    val displayNumber = if (callerNumber.isNotBlank()) callerNumber else stringResource(R.string.common_unknown)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF1A1A2E))
            .systemBarsPadding()
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        Spacer(Modifier.height(48.dp))

        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(stringResource(R.string.call_incoming), color = Color.White, fontSize = 16.sp)
            Spacer(Modifier.height(16.dp))
            if (contactName != null) {
                Text(contactName, color = Color.White, fontSize = 28.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(4.dp))
                Text(displayNumber, color = Color(0xFFAAAAAA), fontSize = 16.sp)
            } else {
                Text(displayNumber, color = Color.White, fontSize = 28.sp, fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.height(8.dp))
            Text(stringResource(R.string.call_monitoring), color = Color(0xFFAAAAAA), fontSize = 16.sp)
            if (suspicious) {
                // Before answering: the server saw this number ring many people today.
                Spacer(Modifier.height(20.dp))
                Text(
                    stringResource(R.string.call_suspicious_spread),
                    color = Color(0xFFFFB300), fontSize = 18.sp, fontWeight = FontWeight.Bold,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    modifier = Modifier
                        .background(Color(0x33FFB300), shape = androidx.compose.foundation.shape.RoundedCornerShape(12.dp))
                        .padding(horizontal = 16.dp, vertical = 10.dp)
                )
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 64.dp),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Button(
                    onClick = onDecline,
                    modifier = Modifier.size(72.dp),
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFD32F2F))
                ) {
                    Text("X", fontSize = 24.sp, color = Color.White)
                }
                Spacer(Modifier.height(8.dp))
                Text(stringResource(R.string.call_decline), color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            }

            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Button(
                    onClick = onAccept,
                    modifier = Modifier.size(72.dp),
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF388E3C))
                ) {
                    Text("OK", fontSize = 20.sp, color = Color.White)
                }
                Spacer(Modifier.height(8.dp))
                Text(stringResource(R.string.call_accept), color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}
