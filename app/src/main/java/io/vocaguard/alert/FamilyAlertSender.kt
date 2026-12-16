package io.vocaguard.alert

import android.content.Context
import android.util.Log
import io.vocaguard.data.FamilyContact
import io.vocaguard.data.FamilyGuardSettings
import io.vocaguard.data.ScamType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import io.vocaguard.service.ServerApi
import io.vocaguard.service.ServerDetectionManager
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Notifies family members / caregivers when a scam call is detected on the senior's device.
 *
 * Sends an SMS alert to every contact in [FamilyGuardSettings.contacts] — dispatched
 * via the VocaGuard server's Twilio number (POST /alert_caregiver), NOT the device's
 * own SEND_SMS. On-device SMS was removed to comply with Google Play's SMS policy
 * (SMS was an optional feature, not the app's core function). Failures are logged
 * but never crash the caller.
 */
class FamilyAlertSender(private val context: Context) {

    companion object {
        private const val TAG = "FamilyAlertSender"
    }

    private val settings = FamilyGuardSettings.getInstance(context)

    /**
     * Sends SMS and/or webhook notifications for a detected [scamType] with [confidence].
     * Call this from within a coroutine — network I/O runs on [Dispatchers.IO].
     *
     * @param callerNumber The phone number of the suspicious caller (may be empty if unknown).
     */
    suspend fun sendAlert(
        scamType: ScamType,
        confidence: Float,
        callerNumber: String = "",
        customMessage: String = ""
    ) {
        if (!settings.isEnabled) return
        val contacts = settings.contacts
        if (contacts.isEmpty()) return

        val senderName = settings.seniorName.ifBlank { "a family member" }
        val timeStr = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date())
        val confidencePct = (confidence * 100).toInt()
        val scamLabel = scamType.displayName()

        val message = if (customMessage.isNotBlank()) {
            "[VocaGuard] $customMessage"
        } else {
            "[VocaGuard] SCAM ALERT\n$senderName's phone detected a $scamLabel at $timeStr ($confidencePct% confidence)."
        }

        contacts.forEach { contact ->
            sendServerSms(contact, message)
        }
    }

    /** Weekly summary to the family contacts (2026-12-13): the family is often who
     *  set VocaGuard up and who keeps it installed, so they see it working too. Only
     *  when Family Guard is on; [text] is the plain summary (no links, server rule). */
    suspend fun sendWeeklySummary(text: String) {
        if (!settings.isEnabled) return
        val name = settings.seniorName.ifBlank { null }
        val message = "[VocaGuard] " + (if (name != null) "$name: " else "") + text
        settings.contacts.forEach { sendServerSms(it, message) }
    }

    // ── SMS via server (Twilio) — no on-device SEND_SMS permission ──────────────

    private suspend fun sendServerSms(
        contact: FamilyContact,
        message: String
    ) = withContext(Dispatchers.IO) {
        try {
            val payload = JSONObject().apply {
                put("caregiver_number", contact.phoneNumber)
                put("message", message)
                // Whose alert this is: the server checks our auth token against it.
                put("phone_number", ServerDetectionManager.getPhoneNumber())
            }.toString()
            val request = ServerApi.request("/alert_caregiver")
                .post(payload.toRequestBody("application/json".toMediaType()))
                .build()
            ServerApi.client.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    Log.i(TAG, "Server SMS alert queued for ${contact.name} (${contact.phoneNumber})")
                } else {
                    Log.e(TAG, "Server SMS alert failed: HTTP ${response.code}")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to request server SMS alert to ${contact.name}", e)
        }
    }

    // ── Phone call alert (server-originated) ──────────────────────────────────

    /**
     * Asks the VocaGuard server to originate an outbound call to the primary family contact.
     * The server generates a TTS message and plays it when the caregiver answers —
     * so the audio is heard on the caregiver's device, not the senior's.
     *
     * Requires [FamilyGuardSettings.callAlertEnabled] = true.
     *
     * @param scamType  The type of scam that was detected.
     * @param confidence  Detection confidence (0.0–1.0).
     * @param delayBeforeCallMs  How long to wait before dialling (default 5 s).
     */
    suspend fun makeCallAlert(
        scamType: ScamType,
        confidence: Float,
        delayBeforeCallMs: Long = 5_000L,
        ignoreCallAlertEnabled: Boolean = false
    ) {
        if (!ignoreCallAlertEnabled && !settings.callAlertEnabled) return
        val contact = settings.contacts.firstOrNull() ?: return

        delay(delayBeforeCallMs)

        withContext(Dispatchers.IO) {
            try {
                val payload = JSONObject().apply {
                    put("caregiver_number", contact.phoneNumber)
                    put("scam_type", scamType.displayName())
                    put("confidence_pct", (confidence * 100).toInt())
                    put("senior_name", settings.seniorName.ifBlank { "your family member" })
                    val seniorPhone = settings.seniorPhoneNumber
                    if (seniorPhone.isNotBlank()) put("senior_number", seniorPhone)
                    put("phone_number", ServerDetectionManager.getPhoneNumber())
                }.toString()

                val body = payload.toRequestBody("application/json".toMediaType())
                val request = ServerApi.request("/call_caregiver")
                    .post(body)
                    .build()

                ServerApi.client.newCall(request).execute().use { response ->
                    if (response.isSuccessful) {
                        Log.i(TAG, "Server call alert initiated to ${contact.name} (${contact.phoneNumber})")
                    } else {
                        Log.e(TAG, "Server call alert failed: HTTP ${response.code}")
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to request server call alert", e)
            }
        }
    }

    private fun ScamType.displayName(): String = when (this) {
        ScamType.UNKNOWN -> "Suspicious Call"
        ScamType.IRS_SCAM -> "IRS / Tax Scam"
        ScamType.TECH_SUPPORT -> "Tech Support Scam"
        ScamType.BANK_FRAUD -> "Bank Fraud"
        ScamType.LOTTERY_PRIZE -> "Lottery Scam"
        ScamType.SOCIAL_SECURITY -> "Social Security Scam"
        ScamType.ROBOCALL -> "Robocall"
        ScamType.PHISHING -> "Phishing Attempt"
        ScamType.INSURANCE -> "Insurance Scam"
        ScamType.INVESTMENT_SCAM -> "Investment Scam"
        ScamType.DONATION_FRAUD -> "Donation Fraud"
        ScamType.ROMANCE_SCAM -> "Romance / Pig-Butchering Scam"
        ScamType.DELIVERY_SCAM -> "Delivery / Package Scam"
        ScamType.JOB_SCAM -> "Job / Recruitment Scam"
        ScamType.SOCIAL_ENGINEERING -> "Social Engineering Scam"
        ScamType.FAMILY_EMERGENCY -> "Family Emergency Scam (fake relative asking for money)"
        ScamType.RECOVERY_SCAM -> "Recovery Scam (fake offer to get lost money back)"
    }
}
