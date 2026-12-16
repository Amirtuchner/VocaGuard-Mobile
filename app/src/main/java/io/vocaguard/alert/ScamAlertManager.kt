package io.vocaguard.alert

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.util.Log
import androidx.core.app.NotificationCompat
import io.vocaguard.MainActivity
import io.vocaguard.R
import io.vocaguard.data.DetectionSettings
import io.vocaguard.data.ScamType
import io.vocaguard.receiver.BlockCallerReceiver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import io.vocaguard.ui.labelRes

class ScamAlertManager(private val context: Context) {

    companion object {
        private const val TAG = "ScamAlertManager"
        private const val ALERT_CHANNEL_ID = "scam_alert_channel"
        private const val ALERT_NOTIFICATION_ID = 2000
    }

    private var textToSpeech: TextToSpeech? = null
    private var ttsInitialized = false
    private var pendingTtsScamType: ScamType? = null
    /** Resources for the spoken warning: the app's language when the TTS engine can
     *  speak it, else English (an English voice reading Hebrew would be gibberish). */
    private var ttsStrings: Context = context
    /** Resources in the app's chosen language (notification text). */
    private val ui: Context get() = io.vocaguard.LocaleHelper.wrap(context)
    private val vibrator: Vibrator? = context.getSystemService(Vibrator::class.java)
    private val alertScope = CoroutineScope(Dispatchers.IO + Job())
    private val familyAlertSender = FamilyAlertSender(context)

    init {
        createAlertNotificationChannel()
        initializeTextToSpeech()
    }

    private fun initializeTextToSpeech() {
        textToSpeech = TextToSpeech(context) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val localeTag = DetectionSettings.getInstance(context).locale
                val locale = Locale.forLanguageTag(localeTag)
                val result = textToSpeech?.setLanguage(locale)
                if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
                    Log.w(TAG, "TTS locale $localeTag not supported, falling back to en-US")
                    textToSpeech?.setLanguage(Locale.US)
                    ttsStrings = context.createConfigurationContext(
                        android.content.res.Configuration(context.resources.configuration).apply { setLocale(Locale.US) })
                } else {
                    ttsStrings = io.vocaguard.LocaleHelper.wrap(context)
                }
                // Put the user's alarm volume back once the warning has been spoken.
                textToSpeech?.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) { AlertVolume.end() }
                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) { AlertVolume.end() }
                    override fun onStop(utteranceId: String?, interrupted: Boolean) { AlertVolume.end() }
                })
                ttsInitialized = true
                Log.d(TAG, "TTS initialized with locale $localeTag")
                pendingTtsScamType?.let { speakAlert(it) }
                pendingTtsScamType = null
            } else {
                Log.e(TAG, "TTS initialization failed")
                ttsInitialized = false
            }
        }
    }

    private fun createAlertNotificationChannel() {
        val channel = NotificationChannel(
            ALERT_CHANNEL_ID,
            text(ui, io.vocaguard.R.string.alert_ch_name),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = text(ui, io.vocaguard.R.string.alert_ch_desc)
            enableVibration(true)
            vibrationPattern = longArrayOf(0, 500, 200, 500)
            setShowBadge(true)
        }

        val notificationManager = context.getSystemService(NotificationManager::class.java)
        notificationManager.createNotificationChannel(channel)
    }

    fun triggerScamAlert(
        scamType: ScamType,
        transcript: String,
        confidence: Float,
        phoneNumber: String = "",
        placeCaregiverCall: Boolean = true
    ) {
        val settings = DetectionSettings.getInstance(context)

        // Respect per-scam-type suppression before doing anything.
        if (!settings.isAlertEnabledFor(scamType)) {
            Log.d(TAG, "Alert suppressed for $scamType (disabled in settings)")
            return
        }

        Log.w(TAG, "Triggering scam alert: $scamType (confidence: ${confidence * 100}%)")

        if (settings.enableSound || settings.enableTts) AlertVolume.begin(context)
        if (settings.enableSound) playWarningSound(endAfter = !settings.enableTts)
        if (settings.enableVibration) vibrateWarning()
        if (settings.enableTts) speakAlert(scamType)
        showAlertNotification(scamType, transcript, confidence, phoneNumber)

        // Notify family members / caregivers via SMS + phone call (fire-and-forget).
        // Callers that dial the caregiver themselves after ending the scam call
        // (CallMonitoringService) pass placeCaregiverCall = false to avoid double-calling.
        alertScope.launch {
            familyAlertSender.sendAlert(
                scamType = scamType,
                confidence = confidence,
                callerNumber = phoneNumber
            )
            if (placeCaregiverCall) {
                familyAlertSender.makeCallAlert(
                    scamType = scamType,
                    confidence = confidence
                )
            }
        }
    }

    /**
     * The demo scam call's alert: the same warning tones, vibration and spoken
     * warning (in the app's language) as a real alert — but no notification, no
     * history entry and NO family/caregiver SMS or call. Always speaks, even if
     * spoken alerts are off, so the demo shows what the voice warning sounds like.
     */
    fun playDemoAlert(scamType: ScamType) {
        val settings = DetectionSettings.getInstance(context)
        AlertVolume.begin(context)
        if (settings.enableSound) playWarningSound(endAfter = false)
        if (settings.enableVibration) vibrateWarning()
        speakAlert(scamType)
    }

    /** [endAfter]: no spoken warning follows, so the alert ends with the tones. */
    private fun playWarningSound(endAfter: Boolean) {
        alertScope.launch {
            try {
                val toneGen = ToneGenerator(AudioManager.STREAM_ALARM, 100)
                repeat(3) {
                    toneGen.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 300)
                    delay(400)
                }
                toneGen.release()
            } catch (e: Exception) {
                Log.e(TAG, "Error playing warning sound", e)
            } finally {
                if (endAfter) AlertVolume.end()
            }
        }
    }

    private fun vibrateWarning() {
        try {
            if (vibrator?.hasVibrator() == true) {
                // Pattern: wait, vibrate, wait, vibrate, wait, vibrate
                val pattern = longArrayOf(0, 500, 200, 500, 200, 500)
                vibrator.vibrate(VibrationEffect.createWaveform(pattern, -1))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error vibrating", e)
        }
    }

    private fun speakAlert(scamType: ScamType) {
        if (!ttsInitialized) {
            Log.d(TAG, "TTS not ready yet, queuing speech for $scamType")
            pendingTtsScamType = scamType
            return
        }

        val alertMessage = text(ttsStrings, when (scamType) {
            ScamType.IRS_SCAM -> io.vocaguard.R.string.tts_irs
            ScamType.TECH_SUPPORT -> io.vocaguard.R.string.tts_tech
            ScamType.BANK_FRAUD -> io.vocaguard.R.string.tts_bank
            ScamType.LOTTERY_PRIZE -> io.vocaguard.R.string.tts_lottery
            ScamType.SOCIAL_SECURITY -> io.vocaguard.R.string.tts_social_security
            ScamType.ROBOCALL -> io.vocaguard.R.string.tts_robocall
            ScamType.PHISHING -> io.vocaguard.R.string.tts_phishing
            ScamType.INSURANCE -> io.vocaguard.R.string.tts_insurance
            ScamType.INVESTMENT_SCAM -> io.vocaguard.R.string.tts_investment
            ScamType.DONATION_FRAUD -> io.vocaguard.R.string.tts_donation
            ScamType.ROMANCE_SCAM -> io.vocaguard.R.string.tts_romance
            ScamType.DELIVERY_SCAM -> io.vocaguard.R.string.tts_delivery
            ScamType.JOB_SCAM -> io.vocaguard.R.string.tts_job
            ScamType.SOCIAL_ENGINEERING -> io.vocaguard.R.string.tts_social_eng
            ScamType.FAMILY_EMERGENCY -> io.vocaguard.R.string.tts_family
            ScamType.RECOVERY_SCAM -> io.vocaguard.R.string.tts_recovery
            ScamType.UNKNOWN -> io.vocaguard.R.string.tts_unknown
        })

        try {
            // Route TTS through STREAM_ALARM so it's audible during a SIP call. Its
            // level is AlertVolume's (no longer forced to max, 2026-12-15).
            val params = Bundle().apply {
                putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_ALARM)
            }

            textToSpeech?.speak(alertMessage, TextToSpeech.QUEUE_FLUSH, params, "scamAlert")
        } catch (e: Exception) {
            Log.e(TAG, "Error speaking alert", e)
        }
    }

    private fun showAlertNotification(
        scamType: ScamType,
        transcript: String,
        confidence: Float,
        phoneNumber: String
    ) {
        val notificationManager = context.getSystemService(NotificationManager::class.java)

        val openIntent = PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                putExtra("scam_type", scamType.name)
                putExtra("transcript", transcript)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val title = text(ui, io.vocaguard.R.string.alert_title, formatScamType(scamType))
        val text = text(ui, io.vocaguard.R.string.alert_text, (confidence * 100).toInt())

        val builder = NotificationCompat.Builder(context, ALERT_CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText(text(ui, io.vocaguard.R.string.alert_recent, text, transcript.take(100)))
            )
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(openIntent)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setAutoCancel(true)
            .setVibrate(longArrayOf(0, 500, 200, 500))
            .setColor(0xFFFF0000.toInt())
            .addAction(R.drawable.ic_launcher_foreground, text(ui, io.vocaguard.R.string.alert_view_details), openIntent)

        // Add "Block Caller" action if phone number is known
        if (phoneNumber.isNotBlank()) {
            val blockIntent = PendingIntent.getBroadcast(
                context, phoneNumber.hashCode(),
                Intent(BlockCallerReceiver.ACTION_BLOCK_CALLER).apply {
                    setClass(context, BlockCallerReceiver::class.java)
                    putExtra(BlockCallerReceiver.EXTRA_PHONE_NUMBER, phoneNumber)
                    putExtra(BlockCallerReceiver.EXTRA_SCAM_TYPE, scamType.name)
                },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.addAction(R.drawable.ic_launcher_foreground, text(ui, io.vocaguard.R.string.alert_block_caller), blockIntent)
        }

        // "Not a scam": a false alarm, reported for the accuracy measurement.
        builder.addAction(R.drawable.ic_launcher_foreground, text(ui, io.vocaguard.R.string.feedback_not_scam),
            PendingIntent.getBroadcast(context, ALERT_NOTIFICATION_ID,
                io.vocaguard.receiver.CallFeedbackReceiver.intent(context, "not_scam", "alert",
                    phoneNumber, scamType.name, ALERT_NOTIFICATION_ID),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        notificationManager.notify(ALERT_NOTIFICATION_ID, builder.build())
    }

    /** Scam type in the app's language (shared labels, ui/ScamTypeLabels.kt). */
    private fun formatScamType(scamType: ScamType): String =
        text(ui, scamType.labelRes())

    /** A string in [ctx]'s language. Unit tests run without app resources (Robolectric
     *  here doesn't include them), so a missing one yields a neutral placeholder rather
     *  than failing; on a device every string exists. */
    private fun text(ctx: Context, @androidx.annotation.StringRes id: Int, vararg args: Any?): String =
        try { ctx.getString(id, *args) } catch (e: android.content.res.Resources.NotFoundException) { "VocaGuard" }

    fun shutdown() {
        alertScope.cancel()
        textToSpeech?.shutdown()
        textToSpeech = null
    }
}
