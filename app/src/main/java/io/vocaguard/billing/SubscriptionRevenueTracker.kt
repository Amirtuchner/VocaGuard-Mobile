package io.vocaguard.billing

import android.content.SharedPreferences
import android.util.Log

/**
 * Reports each NEW Play subscription purchase to Tenjin exactly once (2026-12-31).
 *
 * - Price/currency come from the offer the user actually bought: [rememberSelectedOffer]
 *   is called when the billing flow is launched with that offer, and is kept in prefs so
 *   it survives the process being killed while Play's purchase sheet is open.
 * - Duplicates are blocked by purchase token: the same purchase can reach us from both
 *   onPurchasesUpdated and the next queryPurchasesAsync (before it is acknowledged), and
 *   again after a reinstall-free restart. Tenjin also de-duplicates server-side by token,
 *   but we don't rely on it.
 * - Renewals, trial conversions and cancellations are NOT sent from the app: Tenjin
 *   resolves them itself from the purchase token via the Google Play Developer API.
 *
 * Pure of Play/Tenjin classes so it can be unit-tested; [send] does the Tenjin call.
 */
class SubscriptionRevenueTracker(
    private val prefs: SharedPreferences,
    private val send: (Event) -> Unit,
) {
    data class Event(
        val productId: String,
        val purchaseToken: String,
        val price: Double,
        val currency: String,
        val purchaseTimeMs: Long,
        val receipt: String,
        val signature: String,
    )

    /** The billing flow was launched for [productId] at this recurring price. */
    fun rememberSelectedOffer(productId: String, priceMicros: Long, currency: String) {
        prefs.edit()
            .putString(KEY_OFFER_PRODUCT, productId)
            .putLong(KEY_OFFER_MICROS, priceMicros)
            .putString(KEY_OFFER_CURRENCY, currency)
            .apply()
    }

    /** Price of the offer chosen in this purchase flow, or null if none was recorded. */
    fun selectedOfferPrice(productId: String): Pair<Long, String>? {
        if (prefs.getString(KEY_OFFER_PRODUCT, null) != productId) return null
        val micros = prefs.getLong(KEY_OFFER_MICROS, 0L)
        val currency = prefs.getString(KEY_OFFER_CURRENCY, null)
        if (micros <= 0L || currency.isNullOrEmpty()) return null
        return micros to currency
    }

    fun isTracked(purchaseToken: String): Boolean =
        purchaseToken in prefs.getStringSet(KEY_TRACKED, emptySet()).orEmpty()

    /**
     * Send [productId]'s purchase once. [fallbackPrice] (micros, currency) is used only when
     * no selected offer was recorded (e.g. the purchase finished in an older app version).
     * Returns true if an event was sent now.
     */
    @Synchronized
    fun track(
        productId: String,
        purchaseToken: String,
        purchaseTimeMs: Long,
        receipt: String,
        signature: String,
        fallbackPrice: Pair<Long, String>?,
    ): Boolean {
        if (purchaseToken.isEmpty() || isTracked(purchaseToken)) return false
        val (micros, currency) = selectedOfferPrice(productId) ?: fallbackPrice ?: run {
            Log.w(TAG, "no price for $productId; subscription not reported yet")
            return false
        }
        try {
            send(Event(productId, purchaseToken, micros / 1_000_000.0, currency,
                purchaseTimeMs, receipt, signature))
        } catch (e: Exception) {
            Log.w(TAG, "subscription event failed: ${e.message}")
            return false
        }
        val tracked = prefs.getStringSet(KEY_TRACKED, emptySet()).orEmpty().toMutableList()
        tracked += purchaseToken
        prefs.edit()
            .putStringSet(KEY_TRACKED, tracked.takeLast(MAX_TOKENS).toSet())
            .remove(KEY_OFFER_PRODUCT).remove(KEY_OFFER_MICROS).remove(KEY_OFFER_CURRENCY)
            .apply()
        return true
    }

    companion object {
        private const val TAG = "SubscriptionRevenue"
        private const val KEY_TRACKED = "tenjin_tracked_purchase_tokens"
        private const val KEY_OFFER_PRODUCT = "tenjin_offer_product"
        private const val KEY_OFFER_MICROS = "tenjin_offer_price_micros"
        private const val KEY_OFFER_CURRENCY = "tenjin_offer_currency"
        /** A user has one subscription; a few tokens covers resubscribes. */
        private const val MAX_TOKENS = 20
    }
}
