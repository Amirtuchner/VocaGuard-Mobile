package io.vocaguard

import io.vocaguard.data.ScamType
import io.vocaguard.detection.FamilyScamRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * "Hi Mom, new number" and "your daughter is stuck abroad" message scams.
 * Input = one unknown sender's recent messages joined, as the service passes it.
 */
class FamilyMessageDetectionTest {

    private fun assertScam(vararg messages: String) {
        val r = FamilyScamRules.analyze(messages.joinToString("\n"))
        assertTrue("expected scam: ${messages.toList()}", r.isScam)
        assertEquals(ScamType.FAMILY_EMERGENCY, r.scamType)
    }

    private fun assertClean(vararg messages: String) {
        val r = FamilyScamRules.analyze(messages.joinToString("\n"))
        assertFalse("false positive: ${messages.toList()} -> ${r.keywords}", r.isScam)
    }

    // ── Impersonation, split over several messages ───────────────────────────

    @Test fun `hi mom new number then bank app transfer`() = assertScam(
        "היי אמא, זה המספר החדש שלי. הטלפון נפל לי למים",
        "תשמרי את המספר הזה",
        "את יכולה להעביר לי 2,400 ש\"ח? אני לא מצליחה להיכנס לאפליקציה של הבנק, אחזיר לך מחר"
    )

    @Test fun `grandma new number bit with prefix`() = assertScam(
        "סבתא זה אני, החלפתי מספר",
        "אפשר שתעבירי לי 500 בביט? דחוף"
    )

    @Test fun `english hi mum`() = assertScam(
        "Hi Mum, it's me. I dropped my phone, this is my new number",
        "Can you pay a bill for me? My banking app is locked, I'll pay you back tomorrow"
    )

    @Test fun `russian mama new number`() = assertScam(
        "Мама, привет, это мой новый номер, старый телефон разбился",
        "Можешь перевести мне 2000 шекелей? Верну завтра"
    )

    // ── Third party ──────────────────────────────────────────────────────────

    @Test fun `daughter stuck abroad without money`() = assertScam(
        "הבת שלך התקשרה אליי, היא תקועה בחו\"ל בלי כסף. תעבירי לי ואני אעביר לה"
    )

    @Test fun `son arrested bail`() = assertScam(
        "שלום, הבן שלך נעצר ומחכה לשחרור בערבות. צריך להעביר לי 3000 שקל עכשיו"
    )

    @Test fun `russian son accident`() = assertScam(
        "Ваш сын попал в аварию, он в больнице, срочно переведите деньги на этот номер"
    )

    // ── Legit ────────────────────────────────────────────────────────────────

    @Test fun `new number without money`() =
        assertClean("היי אמא, זה המספר החדש שלי, תשמרי אותו", "נדבר בערב")

    @Test fun `mom asking for money without new number`() =
        assertClean("אמא תעבירי לי 50 בביט על הפיצה")

    @Test fun `class parent collecting for trip`() =
        assertClean("שלום, הבת שלך צריכה כסף לטיול השנתי, אפשר להעביר לי בביט 120 שקל")

    @Test fun `daughter stuck in traffic`() =
        assertClean("הבת שלך תקועה בפקק, היא ביקשה שתעבירי לה הודעה שהיא תאחר")

    @Test fun `new phone number business message`() =
        assertClean("לקוחות יקרים, יש לנו מספר חדש לשירות לקוחות. לתשלום חשבון היכנסו לאתר")

    @Test fun `ami is a name not mother`() =
        assertClean("היי זה עמי, זה המספר החדש שלי, תעביר לי את הקובץ")

    @Test fun `english son left jacket`() =
        assertClean("Hi, your son left his jacket at school, can you pick it up tomorrow")

    @Test fun `bituach is not bit`() =
        assertClean("היי אמא זה המספר החדש שלי, ביטוח לאומי שלחו מכתב")
}
