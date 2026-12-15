package io.vocaguard.detection

import io.vocaguard.data.ScamType

/**
 * WhatsApp / Telegram "investment group" scams (added 2026-12-15).
 *
 * The usual shape: a group run by a fake "mentor" or "professor" posts stock or
 * crypto tips; planted members post screenshots and thanks ("withdrawal received,
 * thank you professor!"); then people are told to open an account on a "trading
 * platform", make a minimum deposit, or write to the mentor's assistant in private.
 * Each message alone looks harmless, so this looks at one conversation's recent
 * messages together (see MessagingScamDetectorService), and only messages from
 * senders who are NOT saved contacts, so friends talking about stocks don't count.
 *
 * Fires only on a CONJUNCTION: an unrealistic promise (guaranteed / risk-free /
 * daily % returns) plus at least two of: fake proof, a push to private chat / VIP,
 * a platform or deposit, trading signals. A bank ad ("risk-free deposit, open an
 * account") has two groups and stays quiet.
 */
object InvestmentGroupRules {

    private const val CONFIDENCE = 0.85f
    private const val MIN_SUPPORTING_GROUPS = 2

    /** Unrealistic promise — required. */
    private val PROMISE = listOf(
        "תשואה מובטחת", "רווח מובטח", "רווחים מובטחים", "הכנסה מובטחת",
        "ללא סיכון", "בלי סיכון", "אפס סיכון", "סיכון אפסי",
        "רווח יומי", "רווחים יומיים", "תשואה יומית", "הכנסה יומית", "הכנסה פסיבית",
        "להכפיל את הכסף", "תכפילו את הכסף", "הכפלתי את ההשקעה", "להכפיל את ההשקעה",
        "guaranteed profit", "guaranteed profits", "guaranteed return", "guaranteed returns",
        "guaranteed income", "risk-free", "risk free", "no risk", "zero risk",
        "daily profit", "daily profits", "daily returns", "daily income", "passive income",
        "double your money", "double your investment",
        "гарантированн доход", "гарантированн прибыл", "без риска", "без рисков",
        "ежедневн доход", "ежедневн прибыл", "пассивн доход", "удвоить деньги", "удвоить вложени",
    )
    /** "10% a day", "5% בשבוע", "3% в день". */
    private val PERCENT_PER_PERIOD = Regex(
        "\\d{1,4}(?:[.,]\\d+)?\\s?%[^\\n]{0,20}?(?:ביום|ליום|בשבוע|לשבוע|יומי|שבועי|" +
            "daily|a day|per day|a week|per week|weekly|в день|в неделю|ежедневн|еженедельн)",
        RegexOption.IGNORE_CASE
    )

    /** Planted "it works" posts. */
    private val PROOF = listOf(
        "הרווחתי", "רווחתי היום", "המשיכה הגיעה", "המשיכה התקבלה", "קיבלתי את המשיכה",
        "תודה למנטור", "תודה לפרופסור", "תודה למורה", "תודה לאנליסט", "תודה למנהל הקבוצה",
        "הרווח של היום", "רווח של היום",
        "withdrawal received", "withdrawal successful", "my withdrawal", "just withdrew",
        "thanks to the mentor", "thank you mentor", "thank you professor", "thanks professor",
        "thank you teacher", "today's profit", "todays profit", "profit today",
        "заработал", "заработала", "вывел", "вывела", "вывод получ",
        "спасибо наставник", "спасибо профессор", "спасибо учител", "сегодняшн прибыл",
    )

    /** Move to private chat / VIP / scarcity. */
    private val PRIVATE = listOf(
        "בפרטי", "לפרטי", "בהודעה פרטית", "הודעה פרטית", "תכתבו לי", "כתבו לי",
        "קבוצת vip", "ערוץ vip", "קבוצה סגורה", "העוזרת שלי", "העוזר שלי",
        "העוזרת של המנטור", "העוזר של המנטור", "מקומות מוגבלים", "מספר המקומות מוגבל",
        "dm me", "pm me", "message me privately", "private message", "contact my assistant",
        "my assistant", "add my assistant", "vip group", "vip channel",
        "limited spots", "limited places", "only a few spots",
        "в личку", "в личн сообщени", "напишите мне", "пишите мне", "мой ассистент",
        "моему ассистент", "моя помощниц", "vip групп", "закрыт групп", "мест ограничен",
    )

    /** Where the money goes. */
    private val PLATFORM = listOf(
        "פתחו חשבון", "לפתוח חשבון", "תפתחו חשבון", "הורידו את האפליקציה", "תורידו את האפליקציה",
        "הפקדה מינימלית", "הפקדה ראשונית", "להפקיד", "הפקדה", "פלטפורמת מסחר", "פלטפורמת השקעות",
        "ארנק דיגיטלי", "קריפטו", "ביטקוין", "מטבעות דיגיטליים", "פורקס", "usdt",
        "open an account", "create an account", "download the app", "minimum deposit",
        "first deposit", "initial deposit", "deposit", "trading platform", "trading account",
        "crypto", "bitcoin", "forex",
        "открыть счет", "откройте счет", "скачайте приложени", "минимальн депозит", "депозит",
        "пополнить счет", "торгов платформ", "крипт", "биткоин", "форекс",
    )

    /** Stock / crypto tips and the "expert" running them. Not bare "signal" (the app). */
    private val SIGNALS = listOf(
        "סיגנל", "סיגנלים", "איתותים", "המלצת קנייה", "המלצות קנייה", "המניה תזנק",
        "מניה שתזנק", "המלצות מסחר", "מנטור השקעות", "מומחה השקעות", "קבוצת השקעות", "קבוצת מסחר",
        "signals", "buy signal", "trading signals", "stock tip", "stock tips", "stock pick",
        "stock picks", "will skyrocket", "investment mentor", "investment group", "trading group",
        "сигнал", "рекомендаци по покупк", "взлетит", "инвестиционн групп", "торгов групп",
        "наставник по инвестици",
    )

    /** [text]: one conversation's recent messages from non-contacts, joined. */
    fun analyze(text: String): DetectionResult {
        val t = normalizeYo(text.lowercase()).replace('’', '\'')
        val promise = firstPhraseHit(t, PROMISE) ?: PERCENT_PER_PERIOD.find(t)?.value
            ?: return clean()
        val supporting = listOfNotNull(
            firstPhraseHit(t, PROOF),
            firstPhraseHit(t, PRIVATE),
            firstPhraseHit(t, PLATFORM),
            firstPhraseHit(t, SIGNALS),
        )
        if (supporting.size < MIN_SUPPORTING_GROUPS) return clean()
        return DetectionResult(
            isScam = true,
            scamType = ScamType.INVESTMENT_SCAM,
            confidence = CONFIDENCE,
            reason = "Investment-group pattern: unrealistic promise plus " +
                supporting.joinToString(", "),
            keywords = listOf(promise) + supporting
        )
    }

    private fun clean() =
        DetectionResult(false, ScamType.UNKNOWN, 0f, "No investment-group pattern")
}
