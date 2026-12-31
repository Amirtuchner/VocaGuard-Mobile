package io.vocaguard

import android.content.Context
import android.util.Log
import com.tenjin.android.TenjinSDK

/**
 * Thin wrapper for Tenjin custom events. No-ops when no API key is configured
 * (BuildConfig.TENJIN_API_KEY empty), and never lets an analytics failure crash
 * the app. Event names are the conversion funnel we track in Tenjin.
 */
object TenjinEvents {
    const val ONBOARDING_COMPLETE = "onboarding_complete"
    const val REGISTERED = "registered"
    const val CALL_FORWARDING_ENABLED = "call_forwarding_enabled"
    const val SUBSCRIBED = "subscribed"
    const val SCAM_DETECTED = "scam_detected"

    fun send(context: Context, name: String) {
        if (BuildConfig.TENJIN_API_KEY.isEmpty()) return
        try {
            TenjinSDK.getInstance(context.applicationContext, BuildConfig.TENJIN_API_KEY)
                .eventWithName(name)
        } catch (e: Exception) {
            Log.w("TenjinEvents", "event '$name' failed: ${e.message}")
        }
    }

    /**
     * Report a new Google Play SUBSCRIPTION to Tenjin (revenue for ROAS), per
     * tenjin-android-sdk SUBSCRIPTIONS_TRACKING.md (SDK ≥1.22, Billing ≥5). Uses the
     * manual-fields overload rather than subscription(Purchase, …), which reads the
     * Billing Purchase by reflection. Send once per subscription: Tenjin follows
     * renewals/trial/cancel itself from the purchase token via the Play Developer API
     * (credentials go in the Tenjin dashboard, never in the app). Replaces the
     * one-time-IAP transaction() call used before 2026-12-31.
     */
    fun sendSubscription(context: Context, e: io.vocaguard.billing.SubscriptionRevenueTracker.Event) {
        if (BuildConfig.TENJIN_API_KEY.isEmpty()) return
        TenjinSDK.getInstance(context.applicationContext, BuildConfig.TENJIN_API_KEY)
            .subscription(e.productId, e.purchaseToken, e.price, e.currency,
                e.purchaseTimeMs, e.receipt, e.signature)
    }
}
