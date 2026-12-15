package io.vocaguard.service

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import androidx.core.app.NotificationCompat
import io.vocaguard.MainActivity
import io.vocaguard.R
import io.vocaguard.alert.ScamAlertManager
import io.vocaguard.data.ContactsHelper
import io.vocaguard.data.DetectionSettings
import io.vocaguard.data.ScamType
import io.vocaguard.detection.HybridScamDetector
import io.vocaguard.detection.LinkChecker
import io.vocaguard.ui.ScamOverlayManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Monitors WhatsApp and Telegram notifications for scam message patterns.
 *
 * When a notification from a watched app arrives, the message text is extracted
 * and analysed by [HybridScamDetector]. On a positive detection the existing
 * alert pipeline is fired (sound / vibration / TTS / family alert) and an overlay
 * warning is shown if SYSTEM_ALERT_WINDOW is granted.
 *
 * Limitation: notification text is only available when the user has "Show
 * notifications" / "Show message preview" enabled in WhatsApp / Telegram. If
 * previews are off the notification body will be blank and scanning is skipped.
 *
 * The service must be granted Notification Access by the user via
 * Settings → Apps → Special app access → Notification access.
 */
class MessagingScamDetectorService : NotificationListenerService() {

    companion object {
        private const val TAG = "MessagingScamDetector"

        /**
         * Minimum confidence required to fire an alert for a scanned message, regardless of
         * the user's sensitivity setting. Messages are scanned far more frequently than calls
         * (every incoming WhatsApp/Telegram notification), so we apply a stricter floor to
         * prevent low-confidence ensemble results from causing false-positive alerts.
         */
        private const val MIN_MESSAGE_CONFIDENCE = 0.65f

        /**
         * Minimum message text length to bother analysing. Very short messages (greetings,
         * emoji, one-word replies) cannot contain enough signal to reliably detect a scam.
         */
        private const val MIN_TEXT_LENGTH = 30

        /** Family-emergency check: an unknown sender's messages from the last hour
         *  (at most this many) are judged together. */
        private const val FAMILY_WINDOW_MS = 60 * 60 * 1000L
        private const val FAMILY_MAX_MESSAGES = 10

        /** Investment-group check: one conversation's non-contact messages from the
         *  last day (at most this many) are judged together. */
        private const val INVESTMENT_WINDOW_MS = 24 * 60 * 60 * 1000L
        private const val INVESTMENT_MAX_MESSAGES = 40
        /** "Group name (5 messages)" / "(5 הודעות)" — WhatsApp's count suffix. */
        private val MESSAGE_COUNT_SUFFIX = Regex("\\s*\\(\\d+[^)]*\\)\\s*$")

        private val WATCHED_PACKAGES = setOf(
            "com.whatsapp",
            "com.whatsapp.w4b",               // WhatsApp Business
            "org.telegram.messenger",
            "org.telegram.messenger.web",
            "org.telegram.messenger.beta",
            "com.facebook.orca",              // Facebook Messenger
            "com.facebook.mlite",             // Messenger Lite
            "com.instagram.android",          // Instagram DMs
            "com.google.android.apps.messaging", // Google Messages (SMS)
            "com.samsung.android.messaging",     // Samsung Messages (SMS)
            "com.android.mms",                   // Stock Android MMS
            "com.android.messaging",             // AOSP Messaging
        )

        /**
         * Returns true if VocaGuard has been granted Notification Access and this
         * service is currently listed as an enabled notification listener.
         */
        fun isEnabled(context: Context): Boolean {
            val flat = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners"
            ) ?: return false
            val cn = ComponentName(context, MessagingScamDetectorService::class.java)
            return flat.contains(cn.flattenToString())
        }

        /**
         * Extracts the most informative text string from a notification, trying
         * several extras in priority order. Exposed as internal so it can be
         * unit-tested without a live service instance.
         *
         * For MessagingStyle (WhatsApp / Telegram), only the **last** (most recent)
         * message is returned. Joining all messages in the bundle risks accumulating
         * keywords across the entire conversation history and inflating the scam score.
         */
        internal fun extractText(notification: Notification): String? {
            val extras: Bundle = notification.extras

            // MessagingStyle — used by WhatsApp and Telegram for individual/group chats.
            // Each message is a Bundle with a "text" key; the last entry is the newest message.
            val messages = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                extras.getParcelableArray(Notification.EXTRA_MESSAGES, Bundle::class.java)
            } else {
                @Suppress("DEPRECATION")
                extras.getParcelableArray(Notification.EXTRA_MESSAGES)
            }
            if (messages != null) {
                // Only analyse the most recent message to avoid keyword accumulation across history.
                val lastText = messages.lastOrNull()?.let { msg ->
                    (msg as? Bundle)?.getCharSequence("text")?.toString()
                }
                if (!lastText.isNullOrBlank()) return lastText
            }

            // BigTextStyle fallback (long single message).
            val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            if (!bigText.isNullOrBlank()) return bigText.toString()

            // Standard title + body (most common for simple notifications).
            val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
            val body  = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
            return "$title $body".trim().takeIf { it.isNotBlank() }
        }
    }

    private lateinit var detector: HybridScamDetector
    private lateinit var alertManager: ScamAlertManager
    /** The app's chosen language for alert and notification text. */
    private val ui: android.content.Context get() = io.vocaguard.LocaleHelper.wrap(this)
    private lateinit var overlayManager: ScamOverlayManager

    override fun onCreate() {
        super.onCreate()
        detector = HybridScamDetector(this)
        alertManager = ScamAlertManager(this)
        overlayManager = ScamOverlayManager(this)
    }

    override fun onDestroy() {
        scope.cancel()
        detector.release()
        alertManager.shutdown()
        super.onDestroy()
    }

    /**
     * Extracts the sender's display name from a MessagingStyle notification.
     * Returns the last message's sender name if available, otherwise the notification title.
     * For group chats where the title is the group name, this returns the group name —
     * group-chat messages are still scanned since the individual sender is unknown.
     */
    private fun extractSender(sbn: StatusBarNotification): String {
        val extras = sbn.notification.extras
        val messages = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            extras.getParcelableArray(Notification.EXTRA_MESSAGES, Bundle::class.java)
        } else {
            @Suppress("DEPRECATION")
            extras.getParcelableArray(Notification.EXTRA_MESSAGES)
        }
        if (messages != null && messages.isNotEmpty()) {
            val lastMsg = (messages.last() as? Bundle)
            val senderName = lastMsg?.getCharSequence("sender")?.toString()
            if (!senderName.isNullOrBlank()) return senderName
        }
        return extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val settings = DetectionSettings.getInstance(this)
        if (!settings.messageScanEnabled) return
        if (sbn.packageName !in WATCHED_PACKAGES) return

        settings.incrementMessagesScanned()

        val sender = extractSender(sbn)
        val fromContact = sender.isNotBlank() &&
            (ContactsHelper.isKnownContactByName(this, sender) ||
             ContactsHelper.isKnownContact(this, sender))

        val text = extractText(sbn.notification) ?: return

        // Fake investment groups: a whole conversation's recent messages from
        // non-contacts are judged together (planted members, the "mentor", the pitch).
        if (checkInvestmentConversation(sbn, sender, fromContact, text)) return

        // "Hi Mom, new number… can you transfer me…" arrives as several short
        // messages, so for unknown senders this one check looks at their recent
        // messages together (the other rules still look at one message at a time).
        if (!fromContact && sender.isNotBlank() && checkFamilyScam(sbn.packageName, sender, text)) return

        // Messages with links: check the links (needs the network, so off the main
        // thread). Contacts are included — hacked WhatsApp accounts send scam links
        // to their friends — but for them only hard evidence raises a warning.
        val links = LinkChecker.extractLinks(text)
        if (links.isNotEmpty()) {
            // Messaging apps re-post a chat's notification as messages arrive; check
            // (and warn about) each message once.
            if (!markSeen(sbn.packageName + "\u0000" + text)) return
            scope.launch { checkLinksAndWarn(text, links, sender, fromContact) }
            return
        }

        // Skip known contacts — scammers are never saved in the victim's contact list.
        if (fromContact) {
            Log.d(TAG, "Skipping scam check — sender '$sender' is a known contact")
            return
        }
        if (text.length < MIN_TEXT_LENGTH) return

        val result = detector.analyzeMessage(text)

        // Require isScam AND a confidence above the message-scanning floor.
        // The ensemble threshold (user sensitivity) may be as low as 0.40; for messages we
        // enforce a stricter minimum to avoid false-positive alerts on normal chat.
        if (!result.isScam || result.confidence < MIN_MESSAGE_CONFIDENCE) return

        settings.incrementMessagesFlagged()

        Log.w(
            TAG,
            "Scam message detected from ${sbn.packageName}: " +
                "${result.scamType} (confidence=${result.confidence})"
        )

        // Fire the existing alert pipeline (sound, vibration, TTS, VocaGuard
        // notification, family alert).
        alertManager.triggerScamAlert(
            scamType   = result.scamType,
            transcript = text.take(500),
            confidence = result.confidence,
            phoneNumber = ""
        )

        // Overlay warning on top of whatever app is in the foreground.
        overlayManager.show(result.scamType, result.confidence)

        // No auto-reply to the sender (removed 2026-11-24): it messaged real people on
        // false positives, tipped off scammers, and acted on the user's behalf unasked.
    }

    // ── Family-emergency scam (multi-message) ─────────────────────────────────

    /** Recent messages per unknown sender: key = package + sender. Bounded. */
    private val recentBySender = object : LinkedHashMap<String, ArrayDeque<Pair<Long, String>>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ArrayDeque<Pair<Long, String>>>?) =
            size > 50
    }
    /** Senders already warned about, so later messages don't re-alert. */
    private val familyAlerted = HashSet<String>()

    /** True if an alert was raised (the caller then skips its other checks). */
    private fun checkFamilyScam(pkg: String, sender: String, text: String): Boolean {
        val key = pkg + "\u0000" + sender
        val now = System.currentTimeMillis()
        val joined = synchronized(recentBySender) {
            if (key in familyAlerted) return false
            val q = recentBySender.getOrPut(key) { ArrayDeque() }
            q.removeAll { now - it.first > FAMILY_WINDOW_MS }
            // Apps re-post the chat notification as messages arrive; keep each text once.
            if (q.none { it.second == text }) q.addLast(now to text)
            while (q.size > FAMILY_MAX_MESSAGES) q.removeFirst()
            q.joinToString("\n") { it.second }
        }
        val result = detector.analyzeFamilyMessages(joined)
        if (!result.isScam) return false
        synchronized(recentBySender) {
            if (!familyAlerted.add(key)) return false
            if (familyAlerted.size > 200) familyAlerted.clear()
        }

        val settings = DetectionSettings.getInstance(this)
        settings.incrementMessagesFlagged()
        Log.w(TAG, "Family-emergency scam from $pkg: ${result.keywords}")
        alertManager.triggerScamAlert(
            scamType   = ScamType.FAMILY_EMERGENCY,
            transcript = ui.getString(R.string.msg_from, sender, joined.take(450)),
            confidence = result.confidence,
            phoneNumber = ""
        )
        overlayManager.show(ScamType.FAMILY_EMERGENCY, result.confidence)
        return true
    }

    // ── Investment group (multi-message, multi-sender) ────────────────────────

    /** Recent non-contact messages per conversation: key = package + chat title. Bounded. */
    private val recentByConversation = object : LinkedHashMap<String, ArrayDeque<Pair<Long, String>>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ArrayDeque<Pair<Long, String>>>?) =
            size > 50
    }
    /** Conversations already warned about, so later messages don't re-alert. */
    private val investmentAlerted = HashSet<String>()
    /** Sender name → is a saved contact (contacts lookups per message add up). */
    private val contactBySender = HashMap<String, Boolean>()

    private fun isContactName(sender: String): Boolean = synchronized(contactBySender) {
        if (contactBySender.size > 300) contactBySender.clear()
        contactBySender.getOrPut(sender) {
            ContactsHelper.isKnownContactByName(this, sender) || ContactsHelper.isKnownContact(this, sender)
        }
    }

    /** Chat name: the group's title, else the notification title (sender of a private chat).
     *  Strips "(3 messages)" and a trailing ": <sender>" so one group keeps one key. */
    private fun conversationTitle(sbn: StatusBarNotification, sender: String): String {
        val extras = sbn.notification.extras
        var title = (extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)
            ?: extras.getCharSequence(Notification.EXTRA_TITLE))?.toString().orEmpty()
        title = title.replace(MESSAGE_COUNT_SUFFIX, "").trim()
        if (sender.isNotBlank() && title.endsWith(": $sender")) title = title.removeSuffix(": $sender").trim()
        return title
    }

    /** (time, text) of every message in the notification whose sender is not a contact.
     *  A null sender in MessagingStyle = the user's own message: skipped. */
    private fun nonContactMessages(
        sbn: StatusBarNotification, sender: String, fromContact: Boolean, text: String
    ): List<Pair<Long, String>> {
        val now = System.currentTimeMillis()
        val extras = sbn.notification.extras
        val bundles = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            extras.getParcelableArray(Notification.EXTRA_MESSAGES, Bundle::class.java)
        } else {
            @Suppress("DEPRECATION")
            extras.getParcelableArray(Notification.EXTRA_MESSAGES)
        }
        if (bundles.isNullOrEmpty()) return if (fromContact) emptyList() else listOf(now to text)
        return bundles.mapNotNull { b ->
            val msg = b as? Bundle ?: return@mapNotNull null
            val body = msg.getCharSequence("text")?.toString()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val from = msg.getCharSequence("sender")?.toString()
                ?: msgSenderPerson(msg)?.name?.toString()
                ?: return@mapNotNull null
            if (from.isNotBlank() && isContactName(from)) return@mapNotNull null
            val time = msg.getLong("time", now).takeIf { it > 0 } ?: now
            time to body
        }
    }

    private fun msgSenderPerson(msg: Bundle): android.app.Person? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            msg.getParcelable("sender_person", android.app.Person::class.java)
        } else {
            @Suppress("DEPRECATION")
            msg.getParcelable("sender_person")
        }

    /** True if an alert was raised (the caller then skips its other checks). */
    private fun checkInvestmentConversation(
        sbn: StatusBarNotification, sender: String, fromContact: Boolean, text: String
    ): Boolean {
        val title = conversationTitle(sbn, sender)
        if (title.isBlank()) return false
        val key = sbn.packageName + "\u0000" + title
        val incoming = nonContactMessages(sbn, sender, fromContact, text)
        if (incoming.isEmpty()) return false
        val now = System.currentTimeMillis()
        val joined = synchronized(recentByConversation) {
            if (key in investmentAlerted) return false
            val q = recentByConversation.getOrPut(key) { ArrayDeque() }
            // Apps re-post the chat notification as messages arrive; keep each text once.
            for (m in incoming) if (q.none { it.second == m.second }) q.addLast(m)
            q.removeAll { now - it.first > INVESTMENT_WINDOW_MS }
            while (q.size > INVESTMENT_MAX_MESSAGES) q.removeFirst()
            q.joinToString("\n") { it.second }
        }
        if (joined.isBlank()) return false
        val result = detector.analyzeInvestmentGroup(joined)
        if (!result.isScam) return false
        synchronized(recentByConversation) {
            if (!investmentAlerted.add(key)) return false
            if (investmentAlerted.size > 200) investmentAlerted.clear()
        }

        DetectionSettings.getInstance(this).incrementMessagesFlagged()
        Log.w(TAG, "Investment-group scam in ${sbn.packageName}: ${result.keywords}")
        alertManager.triggerScamAlert(
            scamType   = ScamType.INVESTMENT_SCAM,
            transcript = ui.getString(R.string.msg_investment_group, title, result.keywords.joinToString(", ")),
            confidence = result.confidence,
            phoneNumber = ""
        )
        overlayManager.show(ScamType.INVESTMENT_SCAM, result.confidence)
        return true
    }

    // ── Link checking ─────────────────────────────────────────────────────────

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Recently checked messages (bounded), so a re-posted notification isn't re-warned. */
    private val seen = object : LinkedHashMap<Int, Unit>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, Unit>?) = size > 200
    }

    /** True the first time [key] is seen. */
    private fun markSeen(key: String): Boolean = synchronized(seen) {
        seen.put(key.hashCode(), Unit) == null
    }

    private suspend fun checkLinksAndWarn(
        text: String, links: List<String>, sender: String, fromContact: Boolean
    ) {
        val textResult = detector.analyzeMessage(text)
        val textScore = if (textResult.isScam) textResult.confidence else 0f

        val locals = links.map { LinkChecker.localCheck(it) }
        val toAsk = locals.filter { !it.official }.map { it.url }
        val server = ServerDetectionManager.checkLinks(toAsk)

        val findings = locals.map { local ->
            val s = server[local.url]
            // A short link is judged by where it really leads (the server expanded it).
            val judged = s?.expandedTo?.let { LinkChecker.localCheck(it) } ?: local
            LinkChecker.decide(judged, s?.verdict, s?.reason ?: "", textScore, fromContact,
                domainAgeDays = s?.domainAgeDays)
        }
        Log.i(TAG, "Links checked: " + findings.joinToString { "${it.host}=${it.verdict}" })

        val who = sender.ifBlank { ui.getString(R.string.msg_unknown_sender) }
        val dangerous = findings.firstOrNull { it.verdict == LinkChecker.Verdict.DANGEROUS }
        val suspicious = findings.firstOrNull { it.verdict == LinkChecker.Verdict.SUSPICIOUS }
        when {
            dangerous != null -> {
                DetectionSettings.getInstance(this).incrementMessagesFlagged()
                // The full alert, as for a scam message — but no phone call to the
                // caregiver over a link (the family SMS alert still goes out).
                alertManager.triggerScamAlert(
                    scamType   = ScamType.PHISHING,
                    transcript = ui.getString(R.string.msg_dangerous_link, who, dangerous.host, dangerous.reason),
                    confidence = 0.95f,
                    phoneNumber = "",
                    placeCaregiverCall = false
                )
                overlayManager.show(ScamType.PHISHING, 0.95f)
            }
            // The text alone is a scam: same alert the text-only path would raise.
            !fromContact && textResult.isScam && textResult.confidence >= MIN_MESSAGE_CONFIDENCE -> {
                DetectionSettings.getInstance(this).incrementMessagesFlagged()
                alertManager.triggerScamAlert(
                    scamType   = textResult.scamType,
                    transcript = text.take(500),
                    confidence = textResult.confidence,
                    phoneNumber = ""
                )
                overlayManager.show(textResult.scamType, textResult.confidence)
            }
            suspicious != null -> showSuspiciousLinkNotification(who, suspicious)
        }
    }

    /** A quiet heads-up (no sound, no family alert) for a link that looks off. */
    private fun showSuspiciousLinkNotification(who: String, f: LinkChecker.Finding) {
        val channelId = "suspicious_links"
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(channelId) == null) {
            nm.createNotificationChannel(
                NotificationChannel(channelId, ui.getString(R.string.msg_ch_suspicious), NotificationManager.IMPORTANCE_DEFAULT)
            )
        }
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE
        )
        val body = ui.getString(R.string.msg_suspicious_body, f.host, f.reason)
        val id = f.host.hashCode()
        // "Report as scam": counts toward the community verdict that protects others.
        val report = PendingIntent.getBroadcast(
            this, id,
            Intent(this, LinkReportReceiver::class.java)
                .putExtra(LinkReportReceiver.EXTRA_URL, f.url)
                .putExtra(LinkReportReceiver.EXTRA_NOTIFICATION_ID, id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        nm.notify(id, NotificationCompat.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(ui.getString(R.string.msg_suspicious_title, who))
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(open)
            .addAction(0, ui.getString(R.string.hist_report_scam), report)
            .setAutoCancel(true)
            .build())
    }
}
