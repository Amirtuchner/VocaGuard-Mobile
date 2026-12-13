package io.vocaguard.service

import kotlinx.coroutines.flow.first
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.core.app.NotificationCompat
import io.vocaguard.R
import io.vocaguard.billing.BillingManager
import io.vocaguard.data.DetectionSettings
import io.vocaguard.data.FamilyGuardSettings
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * End of the free trial with no subscription: the user must choose, subscribe or
 * leave. They can't keep free protection by ignoring it (2026-12-09, user decision).
 *
 * Daily, from [DidSyncWorker], once the SERVER says the trial is over (never the
 * phone's clock) and Play CONFIRMS there is no subscription (a Play error never
 * counts as "not paid"), VocaGuard leaves on the user's behalf:
 *  1. Cancel call forwarding with a silent USSD (##21#). Only the carrier's own
 *     answer counts: deleting the account while forwarding stays on would drop
 *     every call they get (seen 2026-12-07..09 with a deleted account).
 *  2. Confirmed → delete the account on the server, clear the app's data, and post
 *     "VocaGuard turned off … download again any time from Google Play"; tapping it
 *     opens Android's uninstall prompt (an app can't remove itself silently).
 *  3. Not confirmed (most Israeli carriers refuse silent forwarding codes) → change
 *     nothing; post a notification the user can't swipe away. After every call the
 *     app opens the Subscribe/Leave screen ([isChoiceRequired]), where Leave runs
 *     the same steps with the dialer, which works while the app is on screen.
 */
object TrialEndLeave {
    private const val TAG = "TrialEndLeave"
    private const val PREFS = "trial_end_leave"
    private const val KEY_CHOICE_REQUIRED = "choice_required"
    private const val CHANNEL_ID = "subscription_channel"
    private const val NOTIFICATION_ID = 4711
    private const val KEY_WARNED_FOR = "warned_for_trial_start"
    /** Int extra (days left): MainActivity shows the subscription offer. */
    const val EXTRA_SUBSCRIBE_OFFER = "subscribe_offer_days_left"

    /** Trial over, not subscribed, and the automatic leave couldn't finish: the app
     *  shows the Subscribe/Leave screen after every call. */
    fun isChoiceRequired(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_CHOICE_REQUIRED, false)

    private fun setChoiceRequired(context: Context, value: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_CHOICE_REQUIRED, value).apply()
        if (!value) context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
    }

    /** They subscribed (or restored / used a staff code): stop asking. */
    fun clear(context: Context) = setChoiceRequired(context, false)

    /** @param serverTrialActive the server's `trial_active` from today's /register;
     *  null (no answer / older server) → do nothing. */
    suspend fun runIfDue(context: Context, serverTrialActive: Boolean?) {
        if (serverTrialActive != false) { setChoiceRequired(context, false); return }
        val billing = BillingManager.getInstance(context)
        if (!billing.confirmedNoSubscription()) { setChoiceRequired(context, false); return }

        val code = ServerDetectionManager.getDeactivationCode(context)
        val off = code.isNotEmpty() &&
            (kotlinx.coroutines.withTimeoutOrNull(12_000) { sendSilentUssd(context, code) } ?: false)
        Log.i(TAG, "trial over, not subscribed: silent forwarding-off confirmed=$off")
        if (!off) {
            setChoiceRequired(context, true)
            notifyChoose(context)
            return
        }
        DetectionSettings.getInstance(context).callForwardingEnabled = false
        if (!ServerDetectionManager.deleteFromServer()) {
            // Forwarding is off, the account isn't deleted yet: still ask them to
            // choose; the next daily run (or Leave) deletes it.
            Log.w(TAG, "server delete failed; will retry")
            setChoiceRequired(context, true)
            notifyChoose(context)
            return
        }
        wipeLocalData(context)
        setChoiceRequired(context, false)
        notifyTurnedOff(context)
    }

    /** Fair warning before the automatic leave: once per trial, when the server says
     *  3 days or fewer are left and Play confirms they haven't subscribed. Tap → the
     *  subscription offer (MainActivity [EXTRA_SUBSCRIBE_OFFER]). */
    suspend fun warnIfEnding(context: Context, trialActive: Boolean?, daysLeft: Int?) {
        if (trialActive != true || daysLeft == null || daysLeft !in 1..3) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val trialStart = ServerDetectionManager.getTrialStartEpoch()
        if (prefs.getLong(KEY_WARNED_FOR, 0L) == trialStart) return
        if (!BillingManager.getInstance(context).confirmedNoSubscription()) return
        try {
            val open = PendingIntent.getActivity(
                context, 9,
                Intent(context, io.vocaguard.MainActivity::class.java)
                    .putExtra(EXTRA_SUBSCRIBE_OFFER, daysLeft)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val title = context.resources.getQuantityString(R.plurals.trial_warn_title, daysLeft, daysLeft)
            // Lead with what VocaGuard did during the trial (2026-12-13): the paywall
            // should arrive with evidence, not just a deadline.
            val repo = io.vocaguard.data.TranscriptRepository.getInstance(context)
            val checked = repo.countAllCallsLifetime().first()
            val warned = repo.countScamCallsLifetime().first()
            val body = (if (checked > 0) context.getString(R.string.trial_warn_value, checked, warned) + " " else "") +
                context.getString(R.string.trial_warn_body)
            channel(context).notify(NOTIFICATION_ID, NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setContentIntent(open)
                .setAutoCancel(true)
                .build())
            prefs.edit().putLong(KEY_WARNED_FOR, trialStart).apply()
        } catch (e: Exception) {
            Log.w(TAG, "trial warning not shown: ${e.message}")
        }
    }

    /** Silent USSD; true only if the carrier answered and the answer isn't a refusal. */
    suspend fun sendSilentUssd(context: Context, code: String): Boolean {
        // USSD needs CALL_PHONE (granted in onboarding, but the user can revoke it).
        if (androidx.core.content.ContextCompat.checkSelfPermission(
                context, android.Manifest.permission.CALL_PHONE
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED) return false
        return suspendCancellableCoroutine { cont ->
            try {
                val tm = SimChoice.telephony(context)   // the SIM being protected
                tm.sendUssdRequest(code, object : android.telephony.TelephonyManager.UssdResponseCallback() {
                    override fun onReceiveUssdResponse(
                        t: android.telephony.TelephonyManager, request: String, response: CharSequence
                    ) {
                        // A reply isn't a yes: carriers answer "Erasure unsuccessful" too.
                        val failed = Regex("unsuccess|fail|error|not |denied|נכשל|שגיאה|не ",
                            RegexOption.IGNORE_CASE).containsMatchIn(response)
                        Log.i(TAG, "USSD $request reply='$response' failed=$failed")
                        if (cont.isActive) cont.resume(!failed)
                    }
                    override fun onReceiveUssdResponseFailed(
                        t: android.telephony.TelephonyManager, request: String, failureCode: Int
                    ) { if (cont.isActive) cont.resume(false) }
                }, android.os.Handler(android.os.Looper.getMainLooper()))
            } catch (e: SecurityException) {
                if (cont.isActive) cont.resume(false)
            } catch (e: Exception) {
                if (cont.isActive) cont.resume(false)
            }
        }
    }

    /** Everything the app stores about the account (after it's deleted on the server). */
    suspend fun wipeLocalData(context: Context) {
        io.vocaguard.data.db.VocaGuardDatabase.getInstance(context).transcriptDao().clearAll()
        ServerDetectionManager.clear()
        DetectionSettings.getInstance(context).reset()
        FamilyGuardSettings.getInstance(context).reset()
        VocaGuardSipManager.reinitialize(context)
    }

    private fun channel(context: Context): NotificationManager {
        val nm = context.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(NotificationChannel(
                CHANNEL_ID, context.getString(R.string.notif_ch_subscription),
                NotificationManager.IMPORTANCE_HIGH))
        }
        return nm
    }

    /** Can't be swiped away; opens the app on the Subscribe/Leave screen. */
    private fun notifyChoose(context: Context) {
        try {
            val open = PendingIntent.getActivity(
                context, 7,
                Intent(context, io.vocaguard.MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val body = context.getString(R.string.trial_end_notif_body)
            channel(context).notify(NOTIFICATION_ID, NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(context.getString(R.string.trial_end_notif_title))
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setContentIntent(open)
                .setOngoing(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build())
        } catch (e: Exception) {   // no notification permission etc.
            Log.w(TAG, "choose notification not shown: ${e.message}")
        }
    }

    /** Done: forwarding off, account deleted. Tap → Android's uninstall prompt. */
    private fun notifyTurnedOff(context: Context) {
        try {
            val uninstall = PendingIntent.getActivity(
                context, 8,
                Intent(Intent.ACTION_DELETE, Uri.fromParts("package", context.packageName, null))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val body = context.getString(R.string.trial_off_notif_body)
            channel(context).notify(NOTIFICATION_ID, NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(context.getString(R.string.trial_off_notif_title))
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setContentIntent(uninstall)
                .setAutoCancel(true)
                .build())
        } catch (e: Exception) {
            Log.w(TAG, "turned-off notification not shown: ${e.message}")
        }
    }
}
