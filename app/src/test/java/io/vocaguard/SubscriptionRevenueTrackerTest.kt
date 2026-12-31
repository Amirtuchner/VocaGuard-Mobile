package io.vocaguard

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.vocaguard.billing.SubscriptionRevenueTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SubscriptionRevenueTrackerTest {

    private val sent = mutableListOf<SubscriptionRevenueTracker.Event>()
    private lateinit var tracker: SubscriptionRevenueTracker
    private val prefs by lazy {
        ApplicationProvider.getApplicationContext<Context>()
            .getSharedPreferences("test_billing", Context.MODE_PRIVATE)
    }

    @Before
    fun setUp() {
        prefs.edit().clear().commit()
        sent.clear()
        tracker = SubscriptionRevenueTracker(prefs) { sent += it }
    }

    private fun track(token: String, fallback: Pair<Long, String>? = null) =
        tracker.track("vocaguard_monthly", token, 1_700_000_000_000L, "{json}", "sig", fallback)

    @Test
    fun `uses the selected offer price and currency`() {
        tracker.rememberSelectedOffer("vocaguard_monthly", 17_900_000L, "ILS")
        assertTrue(track("tok1", fallback = 4_990_000L to "USD"))
        assertEquals(1, sent.size)
        val e = sent[0]
        assertEquals(17.9, e.price, 1e-9)
        assertEquals("ILS", e.currency)
        assertEquals("tok1", e.purchaseToken)
        assertEquals("vocaguard_monthly", e.productId)
        assertEquals(1_700_000_000_000L, e.purchaseTimeMs)
        assertEquals("{json}", e.receipt)
        assertEquals("sig", e.signature)
    }

    @Test
    fun `same purchase token is sent only once`() {
        tracker.rememberSelectedOffer("vocaguard_monthly", 4_990_000L, "USD")
        assertTrue(track("tok1"))
        assertFalse(track("tok1", fallback = 4_990_000L to "USD"))
        // Survives a new tracker instance (app restart).
        val again = SubscriptionRevenueTracker(prefs) { sent += it }
        assertFalse(again.track("vocaguard_monthly", "tok1", 0L, "", "", 4_990_000L to "USD"))
        assertEquals(1, sent.size)
    }

    @Test
    fun `falls back to Play price when no offer was recorded`() {
        assertTrue(track("tok2", fallback = 4_990_000L to "USD"))
        assertEquals(4.99, sent.single().price, 1e-9)
        assertEquals("USD", sent.single().currency)
    }

    @Test
    fun `selected offer is cleared after use`() {
        tracker.rememberSelectedOffer("vocaguard_monthly", 17_900_000L, "ILS")
        track("tok1")
        track("tok2", fallback = 4_990_000L to "USD")
        assertEquals("USD", sent[1].currency)
    }

    @Test
    fun `offer for another product is ignored`() {
        tracker.rememberSelectedOffer("other_product", 9_990_000L, "EUR")
        assertFalse(track("tok1"))
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `no price - nothing sent and not marked, so a later retry can send`() {
        assertFalse(track("tok1"))
        assertFalse(tracker.isTracked("tok1"))
        assertTrue(track("tok1", fallback = 4_990_000L to "USD"))
    }

    @Test
    fun `send failure is not marked as tracked`() {
        val failing = SubscriptionRevenueTracker(prefs) { throw IllegalStateException("boom") }
        assertFalse(failing.track("vocaguard_monthly", "tok1", 0L, "", "", 4_990_000L to "USD"))
        assertFalse(failing.isTracked("tok1"))
    }

    @Test
    fun `empty token is never sent`() {
        assertFalse(track("", fallback = 4_990_000L to "USD"))
        assertTrue(sent.isEmpty())
    }
}
