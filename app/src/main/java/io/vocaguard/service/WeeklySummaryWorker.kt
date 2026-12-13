package io.vocaguard.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.vocaguard.R
import io.vocaguard.data.TranscriptRepository
import kotlinx.coroutines.flow.first
import java.util.concurrent.TimeUnit

/**
 * Weekly "here's what VocaGuard did" notification (2026-12-13). Scam calls are rare,
 * so most weeks users never see the app working and wonder why it's installed.
 *  - Calls checked: "This week VocaGuard checked N calls · M scam warnings".
 *  - None at all while forwarding is on: a nudge to check forwarding — a week with no
 *    forwarded call usually means forwarding is off (two real users went 3 weeks
 *    unprotected in Nov-Dec 2026 without anyone noticing).
 */
class WeeklySummaryWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    companion object {
        private const val TAG = "WeeklySummary"
        private const val WORK_NAME = "weekly_summary"
        private const val CHANNEL_ID = "weekly_summary_channel"
        private const val NOTIFICATION_ID = 2011
        private const val WEEK_MS = 7 * 24 * 3600_000L

        /** Once a week, first run a week from now. KEEP: rescheduling is a no-op. */
        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<WeeklySummaryWorker>(7, TimeUnit.DAYS)
                .setInitialDelay(7, TimeUnit.DAYS)
                .build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }

    override suspend fun doWork(): Result {
        val ctx = applicationContext
        ServerDetectionManager.init(ctx)
        if (!ServerDetectionManager.isRegistered()) return Result.success()
        val since = System.currentTimeMillis() - WEEK_MS
        val repo = TranscriptRepository.getInstance(ctx)
        val calls = repo.countAllCallsSince(since).first()
        val scams = repo.countScamCallsSince(since).first()
        val forwardingOn = io.vocaguard.data.DetectionSettings.getInstance(ctx).callForwardingEnabled
        Log.i(TAG, "week: calls=$calls scams=$scams forwarding=$forwardingOn")
        val ui = io.vocaguard.LocaleHelper.wrap(ctx)
        val (title, body) = when {
            calls > 0 -> ui.getString(R.string.weekly_title) to
                ui.getString(R.string.weekly_body, calls, scams)
            forwardingOn -> ui.getString(R.string.weekly_none_title) to
                ui.getString(R.string.weekly_none_body)
            else -> return Result.success()   // forwarding off on purpose: nothing to say
        }
        // The family sees the same summary by SMS (Family Guard on only).
        try {
            io.vocaguard.alert.FamilyAlertSender(ctx).sendWeeklySummary("$title. $body")
        } catch (e: Exception) {
            Log.w(TAG, "family summary failed: ${e.message}")
        }
        try {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(NotificationChannel(CHANNEL_ID,
                    ui.getString(R.string.notif_ch_weekly), NotificationManager.IMPORTANCE_DEFAULT))
            }
            val open = PendingIntent.getActivity(ctx, NOTIFICATION_ID,
                Intent(ctx, io.vocaguard.MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            nm.notify(NOTIFICATION_ID, NotificationCompat.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setContentIntent(open)
                .setAutoCancel(true)
                .build())
        } catch (e: Exception) {
            Log.w(TAG, "summary not shown: ${e.message}")
        }
        return Result.success()
    }
}
