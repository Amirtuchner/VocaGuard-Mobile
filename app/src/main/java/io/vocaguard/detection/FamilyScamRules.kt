package io.vocaguard.detection

import io.vocaguard.data.ScamType

/**
 * "Family emergency" message scams (added 2026-12-03). Two shapes:
 *
 *  1. Impersonation ("Hi Mum" scam): an unknown number claims to be a child or
 *     grandchild with a NEW number ("היי אמא, זה המספר החדש שלי, הטלפון נפל לי למים")
 *     and soon asks for money ("תוכלי להעביר לי 2,400? האפליקציה של הבנק לא עובדת").
 *  2. Third party: "הבת שלך תקועה בחו״ל בלי כסף, תעבירי לי ואני אעביר לה".
 *
 * No single phrase is suspicious, so these only fire on a CONJUNCTION of signal
 * groups. The scam usually spans several messages, so callers pass the recent
 * messages of one unknown sender joined together (see MessagingScamDetectorService).
 * The server call engine has the same third-party rule (server/scam_detector.py,
 * detect_family_emergency).
 *
 * Hebrew/English: whole word or phrase, with one optional Hebrew prefix letter
 * ("שתעבירי לי", "בביט"). Russian: word stems, as in [keywordRegex].
 */
object FamilyScamRules {

    private const val CONFIDENCE = 0.9f

    // ── 1. Impersonation ─────────────────────────────────────────────────────
    private val NEW_NUMBER = listOf(
        "המספר החדש שלי", "מספר חדש", "החלפתי מספר", "החלפתי טלפון",
        "הטלפון שלי נשבר", "הטלפון נשבר", "הטלפון נפל", "הטלפון שלי נפל",
        "הטלפון התקלקל", "הטלפון נגנב", "איבדתי את הטלפון", "הטלפון הישן",
        "שמרי את המספר", "שמור את המספר", "תשמרי את המספר", "תשמור את המספר",
        "תמחקי את המספר הישן", "תמחק את המספר הישן", "טלפון זמני", "מספר זמני",
        "my new number", "new number", "changed my number", "my phone broke",
        "my phone is broken", "dropped my phone", "lost my phone", "phone was stolen",
        "my old phone", "save this number", "save my new number", "delete my old number",
        "temporary phone", "temporary number",
        "мой нов номер", "нов номер", "сменил номер", "сменила номер", "телефон разбил",
        "телефон слома", "потерял телефон", "потеряла телефон", "украли телефон",
        "сохрани номер", "сохрани этот номер", "временн номер",
    )
    private val FAMILY_ADDRESS = listOf(
        // not "אמי": also the name Ami
        "אמא", "אמאל'ה", "אמא'לה", "אבא", "אבאל'ה", "סבתא", "סבא",
        "זה אני", "זאת אני",
        "mum", "mom", "mummy", "mommy", "dad", "daddy", "grandma", "granny", "grandpa",
        "nana", "it's me", "its me",
        "мам", "пап", "бабушк", "бабул", "дедушк", "дедул", "это я",
    )

    // ── 2. Third party ───────────────────────────────────────────────────────
    private val RELATIVE = listOf(
        "הבת שלך", "הבן שלך", "הנכד שלך", "הנכדה שלך", "הבת שלכם", "הבן שלכם",
        "הנכד שלכם", "הנכדה שלכם", "בתך", "בנך", "נכדך", "נכדתך",
        "your daughter", "your son", "your grandson", "your granddaughter", "your grandchild",
        "ваша дочь", "ваша дочк", "вашей дочер", "ваш сын", "вашего сын", "ваш внук",
        "ваша внучк", "твоя дочь", "твой сын",
    )
    /** Money or serious trouble. Not "needs money" (class-trip collections) and not
     *  bare "stuck" (traffic). */
    private val DISTRESS = listOf(
        "בלי כסף", "אין לה כסף", "אין לו כסף", "בלי שקל", "אין לה שקל", "אין לו שקל",
        "תקוע בחו\"ל", "תקועה בחו\"ל", "תקוע בחו״ל", "תקועה בחו״ל", "תקוע בחול", "תקועה בחול",
        "נעצר", "נעצרה", "עצרו אותו", "עצרו אותה", "במעצר", "ערבות",
        "תאונה", "עשה תאונה", "עשתה תאונה", "בית חולים", "בית החולים",
        "גנבו לה", "גנבו לו", "שדדו אותה", "שדדו אותו",
        "איבדה את הארנק", "איבד את הארנק", "בצרות", "בצרה",
        "stranded", "no money", "without money", "in jail", "arrested", "bail",
        "accident", "in hospital", "in the hospital", "lost her wallet", "lost his wallet",
        "got robbed", "was robbed", "in trouble", "stuck abroad",
        "без денег", "застрял", "застряла", "авари", "арестов", "задержа", "в больниц",
        "залог", "в беде", "попал в беду", "попала в беду", "украли", "ограбил",
    )

    // ── Money ask (both shapes) ──────────────────────────────────────────────
    private val MONEY_ASK = listOf(
        "תעבירי לי", "תעביר לי", "תעבירו לי", "להעביר לי", "תעבירי לה", "תעביר לה",
        "תעבירי לו", "תעביר לו", "להעביר לה", "להעביר לו",
        "תוכלי להעביר", "תוכל להעביר", "אפשר להעביר", "תשלחי לי כסף", "תשלח לי כסף",
        "תשלמי לי", "תשלמי בשבילי", "לשלם חשבון", "לשלם את החשבון",
        "ביט", "פייבוקס", "העברה בנקאית", "מספר חשבון", "מספר החשבון",
        "פרטי חשבון", "פרטי החשבון", "אחזיר לך", "האפליקציה של הבנק", "אפליקציית הבנק",
        "כרטיס אשראי", "מספר הכרטיס",
        "transfer", "send me money", "send me some money", "can you send", "can you pay",
        "pay a bill", "pay this bill", "pay for", "bank details", "account number",
        "sort code", "pay you back", "banking app", "lend me", "card number", "credit card",
        "перевед", "перевест", "скинь", "скинуть", "оплат", "номер счет", "номер карт",
        "реквизит", "верну", "одолж", "займи", "банковск приложен",
    )

    private fun firstHit(text: String, phrases: List<String>): String? =
        firstPhraseHit(text, phrases)

    /** [text]: recent messages of ONE sender who is not a saved contact, joined. */
    fun analyze(text: String): DetectionResult {
        val t = normalizeYo(text.lowercase()).replace('’', '\'')
        val ask = firstHit(t, MONEY_ASK)
        if (ask != null) {
            val newNumber = firstHit(t, NEW_NUMBER)
            val family = newNumber?.let { firstHit(t, FAMILY_ADDRESS) }
            if (newNumber != null && family != null) {
                return hit(listOf(family, newNumber, ask), "Someone claiming to be family from a new number is asking for money")
            }
            val relative = firstHit(t, RELATIVE)
            val distress = relative?.let { firstHit(t, DISTRESS) }
            if (relative != null && distress != null) {
                return hit(listOf(relative, distress, ask), "A stranger says your relative is in trouble and asks for money")
            }
        }
        return DetectionResult(false, ScamType.UNKNOWN, 0f, "No family-emergency pattern")
    }

    private fun hit(signals: List<String>, reason: String) =
        DetectionResult(true, ScamType.FAMILY_EMERGENCY, CONFIDENCE, reason, signals)
}

// ── Phrase matching shared by the multi-message rules ─────────────────────────

private const val PHRASE_WORD = "[\\p{L}\\p{N}_]"
private val PHRASE_CYRILLIC = Regex("[\\u0400-\\u04FF]")
private val PHRASE_HEBREW_START = Regex("^[\\u05D0-\\u05EA]")
private val phraseCache = java.util.concurrent.ConcurrentHashMap<String, Regex>()

/** Hebrew/English: whole word or phrase; one Hebrew prefix letter (ב מ ל ה ו כ ש ד)
 *  may be glued on. Russian: word stems, as in [keywordRegex]. */
internal fun phraseRegex(kw: String): Regex = phraseCache.getOrPut(kw) {
    val k = kw.lowercase()
    when {
        PHRASE_CYRILLIC.containsMatchIn(k) -> keywordRegex(k)
        PHRASE_HEBREW_START.containsMatchIn(k) ->
            Regex("(?<!$PHRASE_WORD)[במלהוכשד]?${Regex.escape(k)}(?!$PHRASE_WORD)")
        else -> Regex("(?<!$PHRASE_WORD)${Regex.escape(k)}(?!$PHRASE_WORD)", RegexOption.IGNORE_CASE)
    }
}

/** First of [phrases] found in [text] (already lowercased), or null. */
internal fun firstPhraseHit(text: String, phrases: List<String>): String? =
    phrases.firstOrNull { phraseRegex(it).containsMatchIn(text) }
