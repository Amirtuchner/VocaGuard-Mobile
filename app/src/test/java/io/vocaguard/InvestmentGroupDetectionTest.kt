package io.vocaguard

import io.vocaguard.data.ScamType
import io.vocaguard.detection.InvestmentGroupRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Fake WhatsApp/Telegram investment groups. Input = one conversation's recent
 * messages from non-contacts, joined, as MessagingScamDetectorService passes it.
 */
class InvestmentGroupDetectionTest {

    private fun assertScam(vararg messages: String) {
        val r = InvestmentGroupRules.analyze(messages.joinToString("\n"))
        assertTrue("expected scam: ${messages.toList()}", r.isScam)
        assertEquals(ScamType.INVESTMENT_SCAM, r.scamType)
    }

    private fun assertClean(vararg messages: String) {
        val r = InvestmentGroupRules.analyze(messages.joinToString("\n"))
        assertFalse("false positive: ${messages.toList()} -> ${r.keywords}", r.isScam)
    }

    // ── Scam groups, spread over several members' messages ───────────────────

    @Test fun `hebrew professor group with planted proof and assistant`() = assertScam(
        "בוקר טוב לכל חברי הקבוצה, היום אשלח את המלצות הקנייה של השבוע",
        "וואו המשיכה הגיעה! תודה לפרופסור 🙏",
        "גם אני הרווחתי 4,000 ש\"ח השבוע",
        "מי שרוצה להצטרף לקבוצת VIP עם תשואה מובטחת שיכתוב לעוזרת שלי בפרטי"
    )

    @Test fun `hebrew daily percent plus platform plus private`() = assertScam(
        "המערכת שלנו מייצרת 8% ביום על ההשקעה",
        "הפקדה מינימלית 1,000 ש\"ח בפלטפורמת המסחר",
        "לפרטים כתבו לי בפרטי"
    )

    @Test fun `english crypto signals group`() = assertScam(
        "Welcome to the group! Our trading signals have 95% accuracy",
        "Withdrawal received, thank you professor!",
        "Guaranteed returns, minimum deposit only $250. DM me to open an account"
    )

    @Test fun `russian investment group`() = assertScam(
        "Добрый день! Сегодня новый торговый сигнал по акциям",
        "Спасибо наставнику, вывела 3000 шекелей!",
        "Гарантированная прибыль без риска, минимальный депозит 500. Пишите мне в личку"
    )

    @Test fun `single pitch message from a stranger`() = assertScam(
        "הכנסה פסיבית ללא סיכון! פתחו חשבון בפלטפורמת השקעות שלנו ותכתבו לי בפרטי, מקומות מוגבלים"
    )

    // ── Legit ────────────────────────────────────────────────────────────────

    @Test fun `friends talking about bitcoin`() = assertClean(
        "קניתי עוד קצת ביטקוין היום",
        "תשלח לי בפרטי באיזו אפליקציה אתה משתמש",
        "אני מעדיף מניות, פחות תנודתי"
    )

    @Test fun `bank deposit ad`() = assertClean(
        "פיקדון בריבית קבועה ללא סיכון! פתחו חשבון באפליקציה ותהנו מריבית של 4% לשנה"
    )

    @Test fun `percent per year is not per day`() = assertClean(
        "הקרן הניבה 12% בשנה האחרונה",
        "להפקדה בקופת גמל כתבו לי בפרטי"
    )

    @Test fun `signal app is not trading signals`() = assertClean(
        "Let's move this chat to Signal, DM me there",
        "No risk of anyone reading it"
    )

    @Test fun `work group with deposit and private message`() = assertClean(
        "Reminder: deposit the event money by Thursday",
        "Send me a private message if you can't make it"
    )
}
