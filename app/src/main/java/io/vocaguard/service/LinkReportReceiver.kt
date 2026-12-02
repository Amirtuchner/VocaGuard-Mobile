package io.vocaguard.service

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * "Report as scam" on a suspicious-link notification. Sends the link to the server,
 * where reports from several different users make the domain dangerous for everyone.
 * Not exported: only our own notification's PendingIntent can trigger it.
 */
class LinkReportReceiver : BroadcastReceiver() {

    companion object {
        const val EXTRA_URL = "url"
        const val EXTRA_NOTIFICATION_ID = "notification_id"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val url = intent.getStringExtra(EXTRA_URL) ?: return
        val notificationId = intent.getIntExtra(EXTRA_NOTIFICATION_ID, 0)
        context.getSystemService(NotificationManager::class.java)?.cancel(notificationId)
        ServerDetectionManager.init(context)
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val ok = ServerDetectionManager.reportLink(url)
                Log.i("LinkReport", "reported link ok=$ok")
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        context,
                        if (ok) "Thanks — reported. This helps protect other VocaGuard users."
                        else "Couldn't send the report. Please try again later.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            } finally {
                pending.finish()
            }
        }
    }
}
