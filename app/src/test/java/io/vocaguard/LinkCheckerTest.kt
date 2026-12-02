package io.vocaguard

import io.vocaguard.detection.LinkChecker
import io.vocaguard.detection.LinkChecker.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkCheckerTest {

    private fun verdict(url: String, server: String? = null, textScore: Float = 0f, contact: Boolean = false) =
        LinkChecker.decide(LinkChecker.localCheck(url), server, "", textScore, contact).verdict

    // ── Extraction ───────────────────────────────────────────────────────────

    @Test fun `finds links with and without http, in Hebrew text`() {
        val text = "דואר ישראל: החבילה שלך מעוכבת, לתשלום היכנס ל israelpost-il.top/pay או https://bit.ly/3xYz."
        assertEquals(listOf("israelpost-il.top/pay", "https://bit.ly/3xYz"), LinkChecker.extractLinks(text))
    }

    @Test fun `ignores emails, abbreviations and file names`() {
        assertEquals(emptyList<String>(),
            LinkChecker.extractLinks("Write to dana@gmail.com, see Mr.Cohen and report.pdf, e.g. tomorrow"))
    }

    @Test fun `host ignores www, port and the user-at trick`() {
        assertEquals("evil.top", LinkChecker.hostOf("http://israelpost.co.il@evil.top/x"))
        assertEquals("bankhapoalim.co.il", LinkChecker.hostOf("https://www.bankhapoalim.co.il:443/login"))
    }

    // ── Official sites ───────────────────────────────────────────────────────

    @Test fun `official domains and their subdomains are safe`() {
        assertEquals(Verdict.SAFE, verdict("https://www.gov.il/he/service/x"))
        assertEquals(Verdict.SAFE, verdict("https://www.btl.gov.il/benefits"))
        assertEquals(Verdict.SAFE, verdict("login.bankhapoalim.co.il/ng-portals"))
        // Even with scam-like text: the link itself is the real site.
        assertEquals(Verdict.SAFE, verdict("https://israelpost.co.il/track", textScore = 0.9f))
    }

    // ── Scam links ───────────────────────────────────────────────────────────

    @Test fun `brand look-alike on a throwaway domain is dangerous`() {
        assertEquals(Verdict.DANGEROUS, verdict("israelpost-il.top/pay"))
        assertEquals(Verdict.DANGEROUS, verdict("https://israe1post.xyz/fee"))      // 1 for l
        assertEquals(Verdict.DANGEROUS, verdict("https://gov-il.refund.click/btl")) // "gov il"
    }

    @Test fun `user-at trick imitating a bank is dangerous`() {
        assertEquals(Verdict.DANGEROUS, verdict("http://bankleumi.co.il@login-secure.com/"))
    }

    @Test fun `brand look-alike alone is suspicious, with scam text dangerous`() {
        assertEquals(Verdict.SUSPICIOUS, verdict("https://isracard-points.com/redeem"))
        assertEquals(Verdict.DANGEROUS, verdict("https://isracard-points.com/redeem", textScore = 0.5f))
    }

    @Test fun `server dangerous wins`() {
        assertEquals(Verdict.DANGEROUS, verdict("https://some-shop.com/deal", server = "dangerous"))
    }

    @Test fun `disguised letters plus a short link are suspicious`() {
        assertEquals(Verdict.SUSPICIOUS, verdict("https://xn--pypal-4ve.top/"))  // punycode + throwaway
    }

    // ── False-alarm traps ────────────────────────────────────────────────────

    @Test fun `ordinary links stay quiet`() {
        assertEquals(Verdict.UNKNOWN, verdict("https://www.ynet.co.il/news/article/abc"))
        assertEquals(Verdict.UNKNOWN, verdict("https://shufersal.co.il/online", server = "not_listed"))
        assertEquals(Verdict.UNKNOWN, verdict("https://bestdiscount.shop/sale"))  // "discount" alone isn't a bank
        assertEquals(Verdict.UNKNOWN, verdict("https://mizrahi-law.co.il"))      // a surname, not the bank
    }

    @Test fun `a short link alone is not a warning, with scam text it is`() {
        assertEquals(Verdict.UNKNOWN, verdict("https://bit.ly/abc"))
        assertEquals(Verdict.SUSPICIOUS, verdict("https://bit.ly/abc", textScore = 0.4f))
    }

    @Test fun `contacts only get warned on hard evidence`() {
        assertEquals(Verdict.UNKNOWN, verdict("https://isracard-points.com/redeem", contact = true))
        assertEquals(Verdict.DANGEROUS, verdict("https://some-shop.com/x", server = "dangerous", contact = true))
        assertEquals(Verdict.DANGEROUS, verdict("israelpost-il.top/pay", contact = true))
    }

    @Test fun `reasons are readable`() {
        val f = LinkChecker.decide(LinkChecker.localCheck("israelpost-il.top/pay"), null)
        assertTrue(f.reason, f.reason.contains("Israel Post"))
    }
}
