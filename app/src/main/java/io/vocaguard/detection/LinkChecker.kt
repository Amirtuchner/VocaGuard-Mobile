package io.vocaguard.detection

/**
 * Judges links found in incoming messages (phase 1 of link checking, 2026-12-02).
 *
 * Pure Kotlin, no Android types, so it is unit-tested on the JVM. The flow:
 *  1. [extractLinks] pulls links out of the message text, with or without "http".
 *  2. [localCheck] decides instantly on the phone: an official domain is SAFE;
 *     otherwise it collects red flags (brand look-alike, shortener, raw IP,
 *     disguised characters, throwaway domain ending, "user@host" trick).
 *  3. The server ( /check-link → Google Web Risk) is asked about every link that
 *     isn't SAFE; [decide] combines its answer, the red flags, the message's own
 *     scam-text score and whether the sender is a saved contact into one verdict.
 */
object LinkChecker {

    enum class Verdict { SAFE, UNKNOWN, SUSPICIOUS, DANGEROUS }

    data class Finding(
        val url: String,
        val host: String,
        val verdict: Verdict,
        val reason: String = "",
    )

    /** What the phone alone found about one link. */
    data class Local(
        val url: String,
        val host: String,
        val official: Boolean,
        /** Brand this host imitates (e.g. "Israel Post"), or null. */
        val imitates: String?,
        /** Weak red flags, as short human-readable reasons. */
        val flags: List<String>,
    )

    // Organisations scammers imitate, with the domains that really belong to them.
    // A host that is (a subdomain of) one of these domains is SAFE and never leaves
    // the phone. Keep this list to domains we are sure of: a wrong entry would make
    // a scam look-alike "official".
    private val OFFICIAL_DOMAINS = listOf(
        "gov.il",                                   // all ministries, Bituah Leumi, Tax Authority
        "israelpost.co.il",
        "bankhapoalim.co.il", "leumi.co.il", "bankleumi.co.il", "leumicard.co.il",
        "discountbank.co.il", "mizrahi-tefahot.co.il", "fibi.co.il",
        "isracard.co.il", "max.co.il", "cal-online.co.il",
        "clalit.co.il", "maccabi4u.co.il", "meuhedet.co.il", "leumit.co.il",
        "whatsapp.com", "wa.me", "youtube.com", "youtu.be", "waze.com",
        "apple.com", "paypal.com", "microsoft.com",
    )

    // Name fragments → the brand they stand for. Matched against the host with
    // look-alike digits undone (0→o, 1→l, …) and hyphens/dots removed, so
    // "israe1-post.top" and "gov-il.pay.xyz" match. Only distinctive fragments: a
    // generic word ("discount", "apple") would flag ordinary shops.
    private val BRAND_FRAGMENTS = listOf(
        "israelpost" to "Israel Post", "doarisrael" to "Israel Post",
        "govil" to "a government website", "bituachleumi" to "Bituah Leumi",
        "hapoalim" to "Bank Hapoalim", "bankleumi" to "Bank Leumi", "leumi" to "Bank Leumi",
        "discountbank" to "Discount Bank", "tefahot" to "Mizrahi-Tefahot",
        "isracard" to "Isracard", "calonline" to "Cal", "ravkav" to "Rav-Kav",
        "clalit" to "Clalit",
        "paypal" to "PayPal", "appleid" to "Apple", "icloud" to "Apple", "netflix" to "Netflix",
    )

    private val SHORTENERS = setOf(
        "bit.ly", "tinyurl.com", "t.co", "cutt.ly", "rb.gy", "is.gd", "s.id", "tiny.cc",
        "shorturl.at", "ow.ly", "t.ly", "did.li", "rebrand.ly", "shorturl.com", "short.gy",
        "v.gd", "lnkd.in", "qrco.de", "tiny.one",
    )

    // Endings that cost cents and dominate phishing feeds; ordinary businesses
    // rarely use them.
    private val THROWAWAY_TLDS = setOf(
        "top", "xyz", "icu", "click", "buzz", "cfd", "sbs", "cyou", "monster", "quest",
        "bond", "rest", "lat", "mom", "tk", "ml", "ga", "cf", "gq", "zip", "mov",
    )

    // A bare "name.tld" in text only counts as a link with one of these endings —
    // otherwise "Mr.Cohen" or "file.txt" would be treated as links.
    private val BARE_LINK_TLDS = setOf(
        "com", "net", "org", "info", "co", "il", "io", "me", "ly", "app", "site", "online",
        "shop", "store", "link", "live", "life", "club", "vip", "pro", "biz", "us", "uk",
        "ru", "cc", "to", "gd", "ws", "page", "cloud", "website", "space", "fun", "in", "at",
        "de", "eu",
    ) + THROWAWAY_TLDS

    private val EMAIL = Regex("""[\w.+-]+@[\w-]+(\.[\w-]+)+""")
    private val LINK = Regex(
        """(?i)\b(?:https?://[^\s<>"']+|www\.[^\s<>"']+|(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,24}(?:/[^\s<>"']*)?)"""
    )
    private const val TRAILING = ".,;:!?)]}\"'»”’"
    private val IPV4 = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")

    /** Links in [text], in order, without duplicates (at most [max]). */
    fun extractLinks(text: String, max: Int = 5): List<String> {
        val withoutEmails = EMAIL.replace(text, " ")
        val out = LinkedHashSet<String>()
        for (m in LINK.findAll(withoutEmails)) {
            val raw = m.value.trimEnd { it in TRAILING }
            val explicit = raw.startsWith("http", ignoreCase = true) ||
                raw.startsWith("www.", ignoreCase = true)
            val host = hostOf(raw) ?: continue
            if (!explicit && host.substringAfterLast('.') !in BARE_LINK_TLDS) continue
            out += raw
            if (out.size >= max) break
        }
        return out.toList()
    }

    /** Lower-case host of [url] without "www." (the part after any "user@"). */
    fun hostOf(url: String): String? {
        var rest = url.trim().replace(Regex("(?i)^https?://"), "")
        rest = rest.split('/', '?', '#').first()
        if ('@' in rest) rest = rest.substringAfterLast('@')
        rest = rest.substringBefore(':').trimEnd('.').lowercase()
        if (rest.startsWith("www.")) rest = rest.removePrefix("www.")
        return rest.takeIf { it.contains('.') && it.length <= 253 }
    }

    private fun isUnder(host: String, domain: String) = host == domain || host.endsWith(".$domain")

    /** Everything the phone can tell about [url] without the network. */
    fun localCheck(url: String): Local {
        val host = hostOf(url) ?: return Local(url, "", false, null, emptyList())
        val official = OFFICIAL_DOMAINS.any { isUnder(host, it) }
        if (official) return Local(url, host, true, null, emptyList())

        val flags = mutableListOf<String>()
        val nonAscii = host.any { it.code > 127 } || host.split('.').any { it.startsWith("xn--") }
        if (nonAscii) flags += "the address uses disguised look-alike letters"
        if (IPV4.matches(host)) flags += "the link is a bare number address, not a website name"
        if (host in SHORTENERS) flags += "a short link hides where it really leads"
        if (host.substringAfterLast('.') in THROWAWAY_TLDS) flags += "the site uses a cheap throwaway address"
        val beforeHost = url.replace(Regex("(?i)^https?://"), "").split('/', '?', '#').first()
        if ('@' in beforeHost) flags += "the address is written to look like a different site"

        // Undo look-alike digits and separators, then look for a brand name.
        // With the "user@host" trick the brand sits before the '@', so search there too.
        val searchIn = if ('@' in beforeHost) beforeHost.lowercase() else host
        val squashed = searchIn.map { c ->
            when (c) { '0' -> 'o'; '1' -> 'l'; '3' -> 'e'; '4' -> 'a'; '5' -> 's'; '7' -> 't'; else -> c }
        }.joinToString("").replace("-", "").replace(".", "")
        val imitates = BRAND_FRAGMENTS.firstOrNull { (frag, _) -> frag in squashed }?.second
        return Local(url, host, false, imitates, flags)
    }

    /**
     * One verdict for a link.
     *
     * @param server        the server's verdict ("dangerous", "not_listed", "unknown") or null if not asked
     * @param serverReason  the server's reason when dangerous
     * @param textScore     the message text's own scam confidence (0 when not scam-like)
     * @param fromContact   sender is a saved contact: only hard evidence counts
     *                      (hacked WhatsApp accounts do send scam links to friends)
     */
    fun decide(
        local: Local,
        server: String?,
        serverReason: String = "",
        textScore: Float = 0f,
        fromContact: Boolean = false,
        domainAgeDays: Int? = null,
    ): Finding {
        val scamText = textScore >= SCAM_TEXT_SCORE
        // A site registered days ago is a scam hallmark: real businesses' links
        // point at domains that have existed for years.
        val brandNew = domainAgeDays != null && domainAgeDays <= BRAND_NEW_DAYS
        val flags = local.flags + listOfNotNull(
            if (domainAgeDays != null && domainAgeDays <= NEW_DOMAIN_DAYS)
                "the site was created only ${ageText(domainAgeDays)}" else null
        )
        val verdict: Verdict
        val reason: String
        when {
            local.official ->
                { verdict = Verdict.SAFE; reason = "" }
            server == "dangerous" ->
                { verdict = Verdict.DANGEROUS; reason = serverReason.ifBlank { "Google lists this site as dangerous" } }
            local.imitates != null && (flags.isNotEmpty() || scamText) ->
                { verdict = Verdict.DANGEROUS; reason = "it pretends to be ${local.imitates} but isn't its official site" }
            brandNew && scamText ->
                { verdict = Verdict.DANGEROUS; reason = flags.joinToString("; ") }
            local.imitates != null ->
                { verdict = Verdict.SUSPICIOUS; reason = "it looks like ${local.imitates} but isn't its official site" }
            brandNew || flags.size >= 2 || (flags.size == 1 && scamText) ->
                { verdict = Verdict.SUSPICIOUS; reason = flags.joinToString("; ") }
            else ->
                { verdict = Verdict.UNKNOWN; reason = "" }
        }
        val shown = if (fromContact && verdict == Verdict.SUSPICIOUS) Verdict.UNKNOWN else verdict
        return Finding(local.url, local.host, shown, if (shown == verdict) reason else "")
    }

    /** Message-text confidence above which the text itself counts as scam-like. */
    const val SCAM_TEXT_SCORE = 0.3f

    /** Domain younger than this (days) is a red flag... */
    const val NEW_DOMAIN_DAYS = 30
    /** ...and younger than this is suspicious on its own. */
    const val BRAND_NEW_DAYS = 7

    private fun ageText(days: Int) = when (days) {
        0 -> "today"
        1 -> "yesterday"
        else -> "$days days ago"
    }
}
