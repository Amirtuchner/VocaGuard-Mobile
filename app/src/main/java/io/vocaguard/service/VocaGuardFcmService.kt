package io.vocaguard.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import io.vocaguard.MainActivity
import io.vocaguard.R
import io.vocaguard.alert.ScamAlertManager
import io.vocaguard.data.CallTranscript
import io.vocaguard.data.ScamType
import io.vocaguard.data.TranscriptRepository
import io.vocaguard.ui.ScamOverlayManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

class VocaGuardFcmService : FirebaseMessagingService() {

    companion object {
        private const val TAG = "VocaGuardFCM"

        /** Emits the latest scam alert so IncomingCallActivity can show an in-screen banner. */
        val scamAlertFlow = MutableStateFlow<Pair<io.vocaguard.data.ScamType, Float>?>(null)
        /** Two-stage alert (2026-12-13): the fast check is fairly sure — amber "be
         *  careful" banner on the call screen until the red alert confirms (or not). */
        val scamWarningFlow = MutableStateFlow<io.vocaguard.data.ScamType?>(null)

        /** Set to true when every accept-call attempt failed — lets the in-call UI
         *  show the "Couldn't Connect" screen immediately instead of after the 35s timeout.
         *  Reset to false each time a new accept begins. */
        val acceptFailedFlow = MutableStateFlow(false)

        /** Emits the Asterisk channel of a call whose caller hung up before the user
         *  accepted (server call_cancelled push), OR whose accept was answered with
         *  410 call_gone. IncomingCallActivity collects this to stop ringing / bail
         *  out of "Connecting" instead of bridging into a dead call. */
        val callGoneFlow = MutableStateFlow<String?>(null)

        /** Channels of calls that are over before being answered (call_cancelled
         *  push or 410 call_gone). A ring screen must never ring for one of these:
         *  when Android blocks a background launch it can still keep that launch
         *  around and surface it later — e.g. when the user taps the NEXT call's
         *  notification (2026-12-07). Bounded; only recent channels matter. */
        private val goneChannels = java.util.Collections.synchronizedSet(LinkedHashSet<String>())

        fun markCallGone(channel: String) {
            if (channel.isBlank()) return
            synchronized(goneChannels) {
                goneChannels.add(channel)
                while (goneChannels.size > 20) goneChannels.remove(goneChannels.first())
            }
        }

        fun isCallGone(channel: String): Boolean = channel in goneChannels

        private const val RING_CHANNEL_ID = "incoming_call_ring"

        /** Ring pushes older than this are for calls that are already over. */
        private const val STALE_RING_PUSH_MS = 3 * 60_000L

        fun incomingCallIntent(context: Context, callerNumber: String, channel: String, action: String? = null) =
            Intent(context, io.vocaguard.ui.IncomingCallActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(io.vocaguard.ui.IncomingCallActivity.EXTRA_CALLER_NUMBER, callerNumber)
                putExtra(io.vocaguard.ui.IncomingCallActivity.EXTRA_CHANNEL, channel)
                if (action != null) putExtra(io.vocaguard.ui.IncomingCallActivity.EXTRA_ACTION, action)
            }

        /**
         * The incoming-call notification. With [ringing] it plays the ringtone on loop
         * (FLAG_INSISTENT) and shows Answer / Decline — this is what rings when the
         * phone is in use: Android then shows a full-screen intent only as a heads-up
         * and blocks our background launch of the ring screen, so the old notification
         * just dinged once (2026-12-07, S25). The ring screen does NOT ring on top of
         * it; it only plays a ringtone when this notification is missing.
         */
        fun postIncomingCallNotification(
            context: Context, callerNumber: String, channel: String,
            contactName: String?, ringing: Boolean,
        ) {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(RING_CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(RING_CHANNEL_ID, io.vocaguard.LocaleHelper.wrap(context).getString(R.string.notif_ch_incoming), NotificationManager.IMPORTANCE_HIGH).apply {
                        description = io.vocaguard.LocaleHelper.wrap(context).getString(R.string.notif_ch_incoming_desc)
                        setSound(
                            android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_RINGTONE),
                            android.media.AudioAttributes.Builder()
                                .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                .build()
                        )
                        enableVibration(true)
                        vibrationPattern = longArrayOf(0, 1000, 1000)
                        lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
                    }
                )
                // The old channel had a one-shot notification sound; retire it.
                nm.deleteNotificationChannel("incoming_call_channel")
            }
            val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            val open = PendingIntent.getActivity(context, 0,
                incomingCallIntent(context, callerNumber, channel), flags)
            val answer = PendingIntent.getActivity(context, 1,
                incomingCallIntent(context, callerNumber, channel,
                    io.vocaguard.ui.IncomingCallActivity.ACTION_ANSWER), flags)
            val decline = PendingIntent.getBroadcast(context, 2,
                Intent(context, io.vocaguard.receiver.IncomingCallDeclineReceiver::class.java)
                    .putExtra(io.vocaguard.ui.IncomingCallActivity.EXTRA_CHANNEL, channel)
                    .putExtra(io.vocaguard.ui.IncomingCallActivity.EXTRA_CALLER_NUMBER, callerNumber), flags)

            val who = contactName ?: callerNumber.ifBlank { io.vocaguard.LocaleHelper.wrap(context).getString(R.string.notif_unknown_caller) }
            val builder = NotificationCompat.Builder(context, RING_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(who)
                .setContentText(io.vocaguard.LocaleHelper.wrap(context).getString(R.string.notif_incoming_text))
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setContentIntent(open)
                .setFullScreenIntent(open, true)
                .setOngoing(true)
                .setSilent(!ringing)
                .setOnlyAlertOnce(!ringing)
                // Safety net if the call_cancelled push is lost: stop ringing after the
                // server's 60 s ring window.
                .setTimeoutAfter(65_000)
            val styled = try {
                builder.setStyle(NotificationCompat.CallStyle.forIncomingCall(
                    androidx.core.app.Person.Builder().setName(who).setImportant(true).build(),
                    decline, answer))
                builder.build()
            } catch (e: Exception) {
                Log.w(TAG, "CallStyle unavailable, using plain actions: ${e.message}")
                builder.setStyle(null)
                    .addAction(0, io.vocaguard.LocaleHelper.wrap(context).getString(R.string.call_decline), decline)
                    .addAction(0, io.vocaguard.LocaleHelper.wrap(context).getString(R.string.call_answer), answer)
                    .build()
            }
            if (ringing) styled.flags = styled.flags or android.app.Notification.FLAG_INSISTENT
            nm.notify(io.vocaguard.ui.IncomingCallActivity.NOTIFICATION_ID, styled)
        }

        /** The newest incoming call pushed to this phone (caller, channel, elapsed-
         *  realtime ms). A stale ring screen switches to it instead of a dead call. */
        @Volatile var latestCall: Triple<String, String, Long>? = null
            private set

        /** (channel, users) when the server flagged the caller as ringing many
         *  VocaGuard users today; read by the ring screen for that channel only. */
        @Volatile var callerSpread: Pair<String, Int>? = null
        fun spreadFor(channel: String): Int =
            callerSpread?.takeIf { it.first == channel }?.second ?: 0

        /** The newest call if it's recent and still ringing, else null. */
        fun liveLatestCall(): Pair<String, String>? {
            val c = latestCall ?: return null
            val age = android.os.SystemClock.elapsedRealtime() - c.third
            return if (age < 90_000 && !isCallGone(c.second)) c.first to c.second else null
        }

        /** The device's own number as verified by the server through the onboarding
         *  CLI-capture call (a brief call that reveals the ANI), plus the ticket that
         *  proves it to /register. SettingsViewModel collects this to register without
         *  typing. */
        data class VerifiedNumber(val phone: String, val ticket: String)
        val numberVerifiedFlow = MutableStateFlow<VerifiedNumber?>(null)

        /** "Tap to finish setup" notification shown after the detection call. */
        private const val SETUP_NOTIFICATION_ID = 2007

        fun cancelSetupNotification(context: android.content.Context) {
            context.getSystemService(NotificationManager::class.java)?.cancel(SETUP_NOTIFICATION_ID)
        }

        // Upload the current device token to the server once registered (the server
        // only accepts tokens for known users, authenticated by our auth token).
        fun uploadToken(token: String) {
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    val phoneNumber = ServerDetectionManager.getPhoneNumber()
                    if (phoneNumber.isEmpty()) return@launch   // registration sends it
                    val body = JSONObject().apply {
                        put("phone_number", phoneNumber)
                        put("fcm_token", token)
                        put("language", ServerDetectionManager.appLanguage())
                    }.toString().toRequestBody("application/json".toMediaType())
                    val request = ServerApi.request("/register-token")
                        .post(body)
                        .build()
                    ServerApi.client.newCall(request).execute().use { response ->
                        Log.i(TAG, "Token uploaded: ${response.code}")
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to upload FCM token", e)
                }
            }
        }

        fun refreshToken() {
            FirebaseMessaging.getInstance().token.addOnSuccessListener { token ->
                Log.i(TAG, "FCM token: $token")
                uploadToken(token)
            }
        }

        /**
         * Call-delivery tracking: tell the server this call reached the app
         * ("received"), its ring screen came up ("shown"), the user declined it
         * ("declined"), or it was dropped because another call was in progress
         * ("busy"). Lets the server spot calls that never rang. Fire-and-forget:
         * one attempt, failures ignored, never delays the call.
         */
        fun reportCallEvent(channel: String, event: String, diag: String? = null) {
            if (channel.isBlank() || channel == "DEMO") return
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    val body = JSONObject().apply {
                        put("channel", channel)
                        put("event", event)
                        put("app", io.vocaguard.BuildConfig.VERSION_CODE)
                        if (diag != null) put("diag", diag)
                        val phone = ServerDetectionManager.getPhoneNumber()
                        if (phone.isNotEmpty()) put("phone_number", phone)
                    }.toString().toRequestBody("application/json".toMediaType())
                    val request = ServerApi.request("/call-event").post(body).build()
                    ServerApi.client.newCall(request).execute().close()
                } catch (e: Exception) {
                    Log.w(TAG, "call-event $event not sent: ${e.message}")
                }
            }
        }

        // Signal Asterisk to hang up the bridged call
        fun hangupCall(channel: String) {
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    val body = JSONObject().apply {
                        put("channel", channel)
                        val phone = ServerDetectionManager.getPhoneNumber()
                        if (phone.isNotEmpty()) put("phone_number", phone)
                    }.toString().toRequestBody("application/json".toMediaType())
                    val request = ServerApi.request("/hangup")
                        .post(body)
                        .build()
                    ServerApi.client.newCall(request).execute().use { response ->
                        Log.i(TAG, "Hangup signalled: ${response.code}")
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to signal hangup", e)
                }
            }
        }

        // Signal Asterisk to bridge the waiting incoming call to the user's SIP phone.
        fun acceptCall(context: Context, channel: String, callerNumber: String) {
            val appContext = context.applicationContext
            CoroutineScope(Dispatchers.IO).launch {
                // Tells the server whether to use paid live (streaming) transcription:
                // only unknown callers get it. Old builds omit the field = unknown.
                val callerIsContact = io.vocaguard.data.ContactsHelper.isKnownContact(appContext, callerNumber)
                val client = ServerApi.client.newBuilder()
                    .connectTimeout(12, java.util.concurrent.TimeUnit.SECONDS)
                    .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
                    .build()
                val jsonBody = JSONObject().apply {
                    put("channel", channel)
                    put("caller", callerNumber)
                    val phone = ServerDetectionManager.getPhoneNumber()
                    if (phone.isNotEmpty()) put("phone_number", phone)
                    put("caller_is_contact", callerIsContact)
                }.toString()
                val request = ServerApi.request("/accept-call")
                    .post(jsonBody.toRequestBody("application/json".toMediaType()))
                    .build()

                // The server's /accept-call is idempotent (token_server.py keeps an
                // _accepted_channels set — a duplicate request for an already-accepted
                // channel no-ops instead of firing a second AMI Originate, verified live
                // 2026-07-23). So retrying on ANY failure is safe and cannot double-ring.
                // A lost accept leaves the user staring at "Connecting" until the caller
                // gives up (happened 2026-07-28: accept never reached the server), so be
                // persistent: 4 attempts with short backoff, then tell the UI we failed.
                acceptFailedFlow.value = false
                val maxAttempts = 4
                for (attempt in 1..maxAttempts) {
                    try {
                        client.newCall(request).execute().use { response ->
                            Log.i(TAG, "Accept call signalled: ${response.code} (attempt $attempt)")
                            if (response.code == 410) {
                                // Caller hung up while we were still ringing — no
                                // bridge is coming, tell the UI the call is gone.
                                markCallGone(channel)
                                callGoneFlow.value = channel
                            } else if (response.code == 401 || response.code == 403) {
                                // Not authorized for this call (no retry will help).
                                acceptFailedFlow.value = true
                            }
                        }
                        return@launch
                    } catch (e: Exception) {
                        if (attempt == maxAttempts) {
                            Log.e(TAG, "Accept call failed after $maxAttempts attempts", e)
                            acceptFailedFlow.value = true
                        } else {
                            Log.w(TAG, "Accept call attempt $attempt failed, retrying", e)
                            kotlinx.coroutines.delay(attempt * 1000L)
                        }
                    }
                }
            }
        }
    }

    override fun onNewToken(token: String) {
        Log.i(TAG, "New FCM token: $token")
        uploadToken(token)
    }

    override fun onMessageReceived(message: RemoteMessage) {
        Log.i(TAG, "FCM message received: ${message.data.filterKeys { it != "ticket" }}")

        when (message.data["type"]) {
            "incoming_call" -> {
                // A ring push that arrives minutes late is for a call that's already
                // over: the phone was asleep or offline and FCM delivered the queue on
                // wake. 12-29 (Xiaomi …9799) it rang a call that had ended 28 min
                // before; Accept then failed. The caller's hangup still arrives as
                // call_cancelled → missed-call notification + History row. The server
                // also sets a 90 s TTL; this catches older servers and queued pushes.
                // 3 min of slack so a phone clock that's a bit off can't drop real calls.
                val pushAgeMs = if (message.sentTime > 0) System.currentTimeMillis() - message.sentTime else 0L
                if (pushAgeMs > STALE_RING_PUSH_MS) {
                    Log.w(TAG, "Ignoring stale incoming_call push: ${pushAgeMs / 1000}s old")
                    return
                }
                // Start the short-lived call-protection foreground service so the app
                // stays alive through call setup even when launched from the background.
                // High-priority FCM grants the FGS-start exemption; it's a shortService
                // (exempt from Play's FGS declaration) and self-stops via onTimeout.
                try {
                    startForegroundService(Intent(this, PhoneMonitorService::class.java))
                } catch (e: Exception) {
                    Log.w(TAG, "Could not start call-protection service: ${e.message}")
                }
                // Reopen the SIP NAT pinhole right now, before the user accepts. On
                // cellular CGNAT the UDP binding Asterisk has for our contact goes
                // stale between re-registrations, so the accept-bridge INVITE can't
                // reach the app and the call hangs on "Connecting". Forcing a REGISTER
                // on the push pushes a fresh contact/port seconds ahead of accept.
                VocaGuardSipManager.refreshRegistrationNow()
                val callerNumber    = message.data["caller_number"] ?: ""
                val asteriskChannel = message.data["asterisk_channel"] ?: ""
                // Server: this caller rang several VocaGuard users today (likely a
                // robocall / scam campaign). The ring screen shows a warning.
                message.data["caller_spread"]?.toIntOrNull()?.let { callerSpread = asteriskChannel to it }
                reportCallEvent(asteriskChannel, "received")
                showIncomingCallNotification(callerNumber, asteriskChannel)
                return
            }
            "call_cancelled" -> {
                // Caller hung up before the user accepted (gave up ringing, or the
                // dialplan's 60s window expired). Stop ringing NOW — without this the
                // app rings into the void and a late Accept bridges to a dead channel.
                val callerNumber    = message.data["caller_number"] ?: ""
                val asteriskChannel = message.data["asterisk_channel"] ?: ""
                Log.i(TAG, "Call cancelled by server: caller=$callerNumber channel=$asteriskChannel")
                markCallGone(asteriskChannel)
                // Dismiss the full-screen/heads-up incoming notification either way
                getSystemService(NotificationManager::class.java)
                    .cancel(io.vocaguard.ui.IncomingCallActivity.NOTIFICATION_ID)
                // If the ring screen never came up, don't let that pending launch
                // block the next call.
                io.vocaguard.ui.IncomingCallActivity.clearPendingLaunch()
                // Raise a "missed call" UNLESS the user deliberately declined — a
                // decline isn't a missed call (declineCall already saved a DECLINED
                // History row). (An accepted call can't reach here:
                // the dialplan's h extension skips the cancel push when VG_ACCEPTED=1.)
                Log.i(TAG, "call_cancelled: userDeclined=${io.vocaguard.ui.IncomingCallActivity.userDeclined}")
                if (!io.vocaguard.ui.IncomingCallActivity.userDeclined) {
                    try {
                        showMissedCallNotification(callerNumber, asteriskChannel)
                    } catch (e: Exception) {
                        Log.e(TAG, "showMissedCallNotification failed", e)
                    }
                    // Record the miss in call history so it appears in the History tab.
                    CoroutineScope(Dispatchers.IO + SupervisorJob()).launch {
                        TranscriptRepository.getInstance(applicationContext).save(
                            CallTranscript(
                                text = "",
                                detectedScamTypes = emptyList(),
                                phoneNumber = callerNumber,
                                direction = io.vocaguard.data.CallDirection.MISSED
                            )
                        )
                    }
                }
                callGoneFlow.value = asteriskChannel
                return
            }
            "number_verified" -> {
                // Onboarding CLI-capture: the server detected this device's own number
                // from the verification call's ANI. Hand it to the ViewModel to register.
                val phone = message.data["phone_number"] ?: ""
                val ticket = message.data["ticket"] ?: ""
                Log.i(TAG, "Number verified by server: $phone (ticket=${ticket.isNotEmpty()})")
                if (phone.isNotBlank()) {
                    numberVerifiedFlow.value = VerifiedNumber(phone, ticket)
                    // The user is on the phone's call screen (or wherever it left them):
                    // bring them back so setup can finish in front of them.
                    returnToAppAfterDetection()
                }
                return
            }
            "error_report" -> {
                showErrorReportNotification(
                    phone = message.data["phone"] ?: "",
                    error = message.data["error"] ?: "",
                    timestamp = message.data["timestamp"] ?: ""
                )
                return
            }
            "call_transcript" -> {
                val callerNumber = message.data["caller_number"] ?: ""
                val transcript   = message.data["transcript"] ?: ""
                // No alert on this call: show that VocaGuard checked it (users otherwise
                // never see it working) and let them say "It was a scam" if we missed one.
                if (message.data["alerted"] == "0" && callerNumber.isNotBlank() &&
                    io.vocaguard.data.ContactsHelper.getContactName(this, callerNumber) == null) {
                    showCallCheckedNotification(callerNumber)
                }
                if (callerNumber.isNotBlank() && transcript.isNotBlank()) {
                    Log.i(TAG, "Server transcript received for $callerNumber (${transcript.length} chars)")
                    CoroutineScope(Dispatchers.IO + SupervisorJob()).launch {
                        TranscriptRepository.getInstance(applicationContext)
                            .updateRecentTranscript(callerNumber, transcript)
                    }
                }
                return
            }
            "scam_warning" -> {
                val type = message.data["scam_type"]
                    ?.let { runCatching { io.vocaguard.data.ScamType.valueOf(it) }.getOrNull() }
                    ?: io.vocaguard.data.ScamType.UNKNOWN
                Log.w(TAG, "Early scam warning: $type")
                if (scamAlertFlow.value == null) {
                    scamWarningFlow.value = type
                    // One short vibration: noticeable mid-call without the full alarm.
                    try {
                        getSystemService(android.os.Vibrator::class.java)?.vibrate(
                            android.os.VibrationEffect.createOneShot(400, android.os.VibrationEffect.DEFAULT_AMPLITUDE))
                    } catch (_: Exception) { }
                }
                return
            }
            "scam_alert" -> { /* handled below */ }
            else -> return
        }

        val keywords = message.data["keywords"] ?: "unknown"
        val transcript = message.data["transcript"] ?: ""
        val callerNumber = message.data["caller_number"] ?: ""
        val confidence = message.data["confidence"]?.toFloatOrNull() ?: 0.9f
        // Server v2 sends scam_type directly; fall back to keyword inference for v1 payloads
        val scamType = message.data["scam_type"]
            ?.let { runCatching { ScamType.valueOf(it) }.getOrNull() }
            ?: inferScamType(keywords)

        Log.w(TAG, "Scam alert from server! Keywords: $keywords, caller: $callerNumber, confidence: $confidence")

        // Notify IncomingCallActivity to show an in-screen banner immediately
        scamAlertFlow.value = Pair(scamType, confidence)
        io.vocaguard.TenjinEvents.send(applicationContext, io.vocaguard.TenjinEvents.SCAM_DETECTED)

        // Notification + TTS + vibration
        val alertManager = ScamAlertManager(applicationContext)
        alertManager.triggerScamAlert(
            scamType = scamType,
            transcript = transcript,
            confidence = confidence,
            phoneNumber = callerNumber
        )

        // In-call overlay (requires SYSTEM_ALERT_WINDOW)
        val overlayManager = ScamOverlayManager(applicationContext)
        overlayManager.show(scamType, confidence)

        // Persist to history so the History tab shows server-detected scams
        CoroutineScope(Dispatchers.IO + SupervisorJob()).launch {
            TranscriptRepository.getInstance(applicationContext).save(
                CallTranscript(
                    text = "[Server] $transcript",
                    detectedScamTypes = listOf(scamType.name),
                    phoneNumber = callerNumber
                )
            )
            // Add to the local scam DB with a 7-day expiry. A non-zero expiresAt also
            // means this is NOT submitted to the community blocklist — automated
            // detections can be false positives (2026-07-27: a Hebrew job interview
            // was flagged BANK_FRAUD off STT garbage, permanently blacklisting a
            // legitimate number for every user). Only explicit user reports from the
            // History tab go to the community list.
            if (callerNumber.isNotEmpty()) {
                val scamDb = io.vocaguard.data.ScamDatabaseManager.getInstance(applicationContext)
                scamDb.reportScamNumber(
                    callerNumber, scamType,
                    expiresAt = System.currentTimeMillis() + io.vocaguard.data.ScamDatabaseManager.NETWORK_TTL_MS
                )
            }
        }
    }

    private fun showIncomingCallNotification(callerNumber: String, asteriskChannel: String) {
        // Ignore duplicate FCM "incoming_call" messages while ANY call is already active
        // (SIP bridge call, or regular PSTN call like an outgoing call to a contact).
        val sipState = VocaGuardSipManager.callState.value
        val telecomInCall = try {
            val tm = getSystemService(android.telecom.TelecomManager::class.java)
            tm.isInCall
        } catch (_: SecurityException) { false }

        if (io.vocaguard.ui.IncomingCallActivity.isShowing ||
            sipState == VocaGuardSipManager.CallState.ACTIVE ||
            sipState == VocaGuardSipManager.CallState.INCOMING ||
            telecomInCall) {
            Log.i(TAG, "Ignoring incoming_call FCM — call already in progress (sip=$sipState, pstn=$telecomInCall, isShowing=${io.vocaguard.ui.IncomingCallActivity.isShowing})")
            reportCallEvent(asteriskChannel, "busy")
            return
        }
        // A real call beats the in-app sound test: end the test so the line is free.
        VocaGuardSipManager.stopSoundTest()
        // Reset stale ENDED state from previous call
        if (sipState == VocaGuardSipManager.CallState.ENDED) {
            VocaGuardSipManager.resetState()
        }
        // Set the flag here — before launching the activity — so any duplicate FCM that
        // arrives in the milliseconds before onCreate() fires is already blocked.
        // Expires after a few seconds, so a launch Android blocks can't wedge it.
        io.vocaguard.ui.IncomingCallActivity.markLaunchRequested()
        latestCall = Triple(callerNumber, asteriskChannel, android.os.SystemClock.elapsedRealtime())
        // Fresh call — clear any decline flag left over from a previous call so a
        // genuine miss on THIS call still raises a missed-call notification.
        io.vocaguard.ui.IncomingCallActivity.userDeclined = false
        val contactName = try {
            if (callerNumber.isNotBlank()) io.vocaguard.data.ContactsHelper.getContactName(this, callerNumber) else null
        } catch (_: Exception) { null }
        postIncomingCallNotification(this, callerNumber, asteriskChannel, contactName, ringing = true)
        fun callIntent() = incomingCallIntent(this, callerNumber, asteriskChannel)

        // Also start the activity directly so the ringtone plays immediately,
        // regardless of whether Android fires the full-screen intent.
        // singleTop launch mode prevents a duplicate instance if the activity
        // is already on top (full-screen intent + startActivity → one instance).
        startActivity(callIntent())
        Log.i(TAG, "Incoming call screen launched for $callerNumber channel=$asteriskChannel")
    }

    /**
     * After the onboarding detection call, return the user to VocaGuard. Android
     * usually blocks activity starts from the background, so the direct launch is
     * best-effort; the notification is the path that always works. MainActivity
     * cancels the notification as soon as it is on screen again.
     */
    private fun returnToAppAfterDetection() {
        val mainIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
        }
        try {
            startActivity(mainIntent)
        } catch (e: Exception) {
            Log.w(TAG, "Direct return to app failed: ${e.message}")
        }
        if (MainActivity.isInForeground.value) return

        val channelId = "setup_channel"
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(channelId) == null) {
            nm.createNotificationChannel(
                NotificationChannel(channelId, io.vocaguard.LocaleHelper.wrap(this@VocaGuardFcmService).getString(R.string.notif_ch_setup), NotificationManager.IMPORTANCE_HIGH)
            )
        }
        val pending = PendingIntent.getActivity(
            this, SETUP_NOTIFICATION_ID, mainIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        nm.notify(SETUP_NOTIFICATION_ID, NotificationCompat.Builder(this, channelId)
            .setContentTitle(io.vocaguard.LocaleHelper.wrap(this@VocaGuardFcmService).getString(R.string.notif_number_detected))
            .setContentText(io.vocaguard.LocaleHelper.wrap(this@VocaGuardFcmService).getString(R.string.notif_tap_finish))
            // Expandable, so the whole sentence can be read when it doesn't fit one line.
            .setStyle(NotificationCompat.BigTextStyle().bigText(
                io.vocaguard.LocaleHelper.wrap(this@VocaGuardFcmService).getString(R.string.notif_tap_finish)))
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(pending)
            .setAutoCancel(true)
            .setTimeoutAfter(10 * 60_000L)
            .build())
    }

    /** "✓ Call checked — no scam signs" after an unknown caller's call (2026-12-13),
     *  with an "It was a scam" button that reports a missed scam. */
    private fun showCallCheckedNotification(callerNumber: String) {
        val channelId = "call_checked_channel"
        val nm = getSystemService(NotificationManager::class.java)
        val ui = io.vocaguard.LocaleHelper.wrap(this)
        if (nm.getNotificationChannel(channelId) == null) {
            nm.createNotificationChannel(NotificationChannel(channelId,
                ui.getString(R.string.notif_ch_checked), NotificationManager.IMPORTANCE_DEFAULT))
        }
        val id = 2010
        val open = PendingIntent.getActivity(this, id,
            Intent(this, io.vocaguard.MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val wasScam = PendingIntent.getBroadcast(this, id,
            io.vocaguard.receiver.CallFeedbackReceiver.intent(this, "scam", "post_call", callerNumber, null, id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val body = ui.getString(R.string.call_checked_body, androidx.core.text.BidiFormatter.getInstance().unicodeWrap(callerNumber, androidx.core.text.TextDirectionHeuristicsCompat.LTR))
        nm.notify(id, NotificationCompat.Builder(this, channelId)
            .setContentTitle(ui.getString(R.string.call_checked_title))
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setTimeoutAfter(24 * 3600_000L)
            .addAction(R.drawable.ic_launcher_foreground, ui.getString(R.string.feedback_was_scam), wasScam)
            .build())
    }

    /**
     * Missed-call notification (reworked 2026-12-16). VocaGuard calls can't appear in
     * the phone's own call log (Android 16.1 / Samsung only let allow-listed apps in),
     * so this notification is where users find their missed calls:
     *  - who called: contact name, else the number in local form (054-…);
     *  - "Call back" button that really dials (server numbers are bare "972…");
     *  - known scammer / mass-calling number: a warning and NO call-back button;
     *  - one notification per caller (a second call from the same number updates it),
     *    so missed calls from different people no longer overwrite each other;
     *  - tapping opens VocaGuard on the History tab.
     */
    private fun showMissedCallNotification(callerNumber: String, channel: String) {
        Log.i(TAG, "showMissedCallNotification called for $callerNumber")
        val ui = io.vocaguard.LocaleHelper.wrap(this)
        val channelId = "missed_call_channel_v2"
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(channelId) == null) {
            nm.createNotificationChannel(
                NotificationChannel(channelId, ui.getString(R.string.notif_ch_missed), NotificationManager.IMPORTANCE_HIGH)
            )
        }
        val hidden = io.vocaguard.data.PhoneFormat.isHidden(callerNumber)
        val shownNumber = if (hidden) ui.getString(R.string.common_unknown)
            else androidx.core.text.BidiFormatter.getInstance().unicodeWrap(
                io.vocaguard.data.PhoneFormat.display(callerNumber),
                androidx.core.text.TextDirectionHeuristicsCompat.LTR)
        val contactName = if (hidden) null else try {
            io.vocaguard.data.ContactsHelper.getContactName(this, callerNumber)
        } catch (_: Exception) { null }
        // Contacts are never treated as scammers.
        val suspectedScam = !hidden && contactName == null && (
            spreadFor(channel) > 0 ||
            try {
                io.vocaguard.data.ScamDatabaseManager.getInstance(applicationContext)
                    .checkNumber(callerNumber).isKnownScammer
            } catch (_: Exception) { false })

        // One notification per caller. Ids 3000–3999; must NOT collide with the
        // fixed ids (2001 ring, 2002 active call — cancelled by the call-gone
        // cleanup, which once wiped this notification the instant it posted).
        val id = 3000 + Math.floorMod(callerNumber.filter { it.isDigit() }.hashCode(), 1000)

        val open = PendingIntent.getActivity(this, id,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(MainActivity.EXTRA_OPEN_HISTORY, true)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        val title: String
        val body: String
        if (suspectedScam) {
            title = ui.getString(R.string.notif_missed_scam_title)
            body = ui.getString(R.string.notif_missed_scam_text, shownNumber)
        } else {
            title = ui.getString(R.string.notif_missed_from, contactName ?: shownNumber)
            body = if (contactName != null) shownNumber else ui.getString(R.string.notif_missed_tap)
        }

        val builder = NotificationCompat.Builder(this, channelId)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MISSED_CALL)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setGroup("vocaguard_missed_calls")
            .setContentIntent(open)
            .setAutoCancel(true)

        if (!hidden && !suspectedScam) {
            // ACTION_DIAL needs no permission and lets the user see who they're
            // calling before pressing call (no accidental calls from the shade).
            val dial = PendingIntent.getActivity(this, id,
                Intent(Intent.ACTION_DIAL, android.net.Uri.fromParts("tel",
                    io.vocaguard.data.PhoneFormat.dialable(callerNumber), null))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            builder.addAction(android.R.drawable.ic_menu_call, ui.getString(R.string.notif_call_back), dial)
        }
        nm.notify(id, builder.build())
    }

    private fun showErrorReportNotification(phone: String, error: String, timestamp: String) {
        val channelId = "error_report_channel"
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(channelId) == null) {
            val channel = NotificationChannel(channelId, "Error Reports", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "User error reports from VocaGuard"
            }
            nm.createNotificationChannel(channel)
        }
        val intent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("Error: $phone")
            .setContentText(error)
            .setSubText(timestamp)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(intent)
            .setAutoCancel(true)
            .setStyle(NotificationCompat.BigTextStyle().bigText("$error\n\nPhone: $phone\nTime: $timestamp"))
            .build()
        nm.notify(System.currentTimeMillis().toInt(), notification)
    }

    private fun inferScamType(keywords: String): ScamType {
        val k = keywords.lowercase()
        return when {
            k.contains("irs") || k.contains("tax") || k.contains("arrest") -> ScamType.IRS_SCAM
            k.contains("virus") || k.contains("microsoft") || k.contains("computer") -> ScamType.TECH_SUPPORT
            k.contains("bank") || k.contains("account") || k.contains("transfer") -> ScamType.BANK_FRAUD
            k.contains("won") || k.contains("lottery") || k.contains("prize") -> ScamType.LOTTERY_PRIZE
            k.contains("social security") || k.contains("ssn") -> ScamType.SOCIAL_SECURITY
            k.contains("press") || k.contains("do not hang") -> ScamType.ROBOCALL
            k.contains("password") || k.contains("verify") -> ScamType.PHISHING
            k.contains("love") || k.contains("bail") || k.contains("grandma") -> ScamType.ROMANCE_SCAM
            k.contains("package") || k.contains("customs") || k.contains("fedex") -> ScamType.DELIVERY_SCAM
            k.contains("job") || k.contains("hiring") || k.contains("work from home") -> ScamType.JOB_SCAM
            k.contains("donate") || k.contains("donation") -> ScamType.DONATION_FRAUD
            else -> ScamType.UNKNOWN
        }
    }
}
