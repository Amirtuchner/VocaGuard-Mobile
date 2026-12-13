package io.vocaguard.receiver

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import android.widget.Toast
import io.vocaguard.R
import io.vocaguard.service.ServerApi
import io.vocaguard.service.ServerDetectionManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * "Was this a scam?" answers from notification buttons (2026-12-13):
 *  - "It was a scam" on the post-call "✓ checked, no scam signs" notification (a scam
 *    VocaGuard missed), and
 *  - "Not a scam" on a scam-alert notification (a false alarm).
 * Sent to the server's /call-feedback, which keeps only the label — the labelled
 * real calls VocaGuard needs to measure and improve detection.
 */
class CallFeedbackReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION = "io.vocaguard.ACTION_CALL_FEEDBACK"
        const val EXTRA_LABEL = "label"            // "scam" | "not_scam"
        const val EXTRA_SOURCE = "source"          // "post_call" | "alert"
        const val EXTRA_CALLER = "caller"
        const val EXTRA_SCAM_TYPE = "scam_type"
        const val EXTRA_NOTIFICATION_ID = "notification_id"

        fun intent(ctx: Context, label: String, source: String, caller: String,
                   scamType: String?, notificationId: Int): Intent =
            Intent(ACTION).setClass(ctx, CallFeedbackReceiver::class.java)
                .putExtra(EXTRA_LABEL, label).putExtra(EXTRA_SOURCE, source)
                .putExtra(EXTRA_CALLER, caller).putExtra(EXTRA_SCAM_TYPE, scamType)
                .putExtra(EXTRA_NOTIFICATION_ID, notificationId)
    }

    override fun onReceive(context: Context, intent: Intent) {
        val label = intent.getStringExtra(EXTRA_LABEL) ?: return
        context.getSystemService(NotificationManager::class.java)
            ?.cancel(intent.getIntExtra(EXTRA_NOTIFICATION_ID, 0))
        Toast.makeText(context, io.vocaguard.LocaleHelper.text(context, R.string.feedback_thanks),
            Toast.LENGTH_SHORT).show()
        ServerDetectionManager.init(context)
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val body = JSONObject().apply {
                    put("phone_number", ServerDetectionManager.getPhoneNumber())
                    put("label", label)
                    put("source", intent.getStringExtra(EXTRA_SOURCE) ?: "")
                    put("caller", intent.getStringExtra(EXTRA_CALLER) ?: "")
                    intent.getStringExtra(EXTRA_SCAM_TYPE)?.let { put("scam_type", it) }
                }.toString().toRequestBody("application/json".toMediaType())
                ServerApi.client.newCall(ServerApi.request("/call-feedback").post(body).build())
                    .execute().use { Log.i("CallFeedback", "sent $label: ${it.code}") }
            } catch (e: Exception) {
                Log.w("CallFeedback", "send failed: ${e.message}")
            } finally {
                pending.finish()
            }
        }
    }
}
