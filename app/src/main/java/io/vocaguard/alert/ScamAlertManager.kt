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

class ScamAlertManager(private val context: Context) {

    companion object {
        private const val TAG = "ScamAlertManager"
        private const val ALERT_CHANNEL_ID = "scam_alert_channel"
        private const val ALERT_NOTIFICATION_ID = 2000
    }

    private var textToSpeech: TextToSpeech? = null
    private var ttsInitialized = false
    private var pendingTtsScamType: ScamType? = null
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
                }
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
            "Scam Alerts",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Critical alerts for detected scam calls"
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

        if (settings.enableSound) playWarningSound()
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

    private fun playWarningSound() {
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

        val alertMessage = when (scamType) {
            ScamType.IRS_SCAM -> "Warning! IRS scam detected. Be cautious with this call. The IRS never calls to demand immediate payment."
            ScamType.TECH_SUPPORT -> "Warning! Tech support scam detected. Be cautious with this call. Legitimate companies don't call unsolicited."
            ScamType.BANK_FRAUD -> "Warning! Banking scam detected. Be cautious with this call. Banks never ask for passwords over the phone."
            ScamType.LOTTERY_PRIZE -> "Warning! Lottery scam detected. Be cautious with this call. You cannot win a lottery you didn't enter."
            ScamType.SOCIAL_SECURITY -> "Warning! Social Security scam detected. Be cautious with this call."
            ScamType.ROBOCALL -> "Warning! Robocall scam detected. Be cautious with this call."
            ScamType.PHISHING -> "Warning! Phishing attempt detected. Be cautious with this call. Do not provide personal information."
            ScamType.INSURANCE -> "Warning! Insurance scam detected. Be cautious with this call."
            ScamType.INVESTMENT_SCAM -> "Warning! Investment scam detected. Be cautious with this call. Do not send money or share financial details."
            ScamType.DONATION_FRAUD -> "Warning! Donation scam detected. Be cautious with this call."
            ScamType.ROMANCE_SCAM -> "Warning! Romance scam detected. Be cautious with this call. Do not send money."
            ScamType.DELIVERY_SCAM -> "Warning! Delivery scam detected. Be cautious with this call."
            ScamType.JOB_SCAM -> "Warning! Job scam detected. Be cautious with this call. Legitimate employers never ask for upfront fees."
            ScamType.SOCIAL_ENGINEERING -> "Warning! Social engineering scam detected. Be cautious with this call. Hang up and call your bank directly."
            ScamType.FAMILY_EMERGENCY -> "Warning! Someone may be pretending to be your relative. Call them on their usual number before sending any money."
            ScamType.UNKNOWN -> "Warning! Suspicious activity detected. Be cautious with this call."
        }

        try {
            // Route TTS through STREAM_ALARM so it's audible during a SIP call
            val params = Bundle().apply {
                putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_ALARM)
            }
            // Ensure alarm stream volume is at max
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            am.setStreamVolume(AudioManager.STREAM_ALARM, maxVol, 0)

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

        val title = "⚠️ SCAM ALERT: ${formatScamType(scamType)}"
        val text = "Detected with ${(confidence * 100).toInt()}% confidence. Tap for details."

        val builder = NotificationCompat.Builder(context, ALERT_CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText("$text\n\nRecent transcript: ${transcript.take(100)}…")
            )
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(openIntent)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setAutoCancel(true)
            .setVibrate(longArrayOf(0, 500, 200, 500))
            .setColor(0xFFFF0000.toInt())
            .addAction(R.drawable.ic_launcher_foreground, "View Details", openIntent)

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
            builder.addAction(R.drawable.ic_launcher_foreground, "Block Caller", blockIntent)
        }

        notificationManager.notify(ALERT_NOTIFICATION_ID, builder.build())
    }

    private fun formatScamType(scamType: ScamType): String {
        return when (scamType) {
            ScamType.IRS_SCAM -> "IRS Scam"
            ScamType.TECH_SUPPORT -> "Tech Support Scam"
            ScamType.BANK_FRAUD -> "Bank Fraud"
            ScamType.LOTTERY_PRIZE -> "Lottery Scam"
            ScamType.SOCIAL_SECURITY -> "Social Security Scam"
            ScamType.ROBOCALL -> "Robocall Scam"
            ScamType.PHISHING -> "Phishing Attempt"
            ScamType.INSURANCE -> "Insurance Scam"
            ScamType.INVESTMENT_SCAM -> "Investment Scam"
            ScamType.DONATION_FRAUD -> "Donation Fraud"
            ScamType.ROMANCE_SCAM -> "Romance Scam"
            ScamType.DELIVERY_SCAM -> "Delivery Scam"
            ScamType.JOB_SCAM -> "Job Scam"
            ScamType.SOCIAL_ENGINEERING -> "Social Engineering Scam"
            ScamType.FAMILY_EMERGENCY -> "Family Emergency Scam"
            ScamType.UNKNOWN -> "Suspicious Call"
        }
    }

    fun shutdown() {
        alertScope.cancel()
        textToSpeech?.shutdown()
        textToSpeech = null
    }
}
