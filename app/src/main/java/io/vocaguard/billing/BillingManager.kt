package io.vocaguard.billing

import android.app.Activity
import android.content.Context
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import com.android.billingclient.api.acknowledgePurchase
import com.android.billingclient.api.queryProductDetails
import com.android.billingclient.api.queryPurchasesAsync
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

sealed class SubscriptionStatus {
    /** Subscription is active (including free trial). */
    object Active : SubscriptionStatus()
    /** No active subscription — show paywall. */
    object Expired : SubscriptionStatus()
    /** Billing client not yet connected; grant access to avoid blocking on slow networks. */
    object Unknown : SubscriptionStatus()
}

class BillingManager private constructor(private val context: Context) :
    PurchasesUpdatedListener {

    companion object {
        const val PRODUCT_ID = "vocaguard_monthly"
        /** App-managed free-trial length (days). The first month is free with no
         *  card; the Play subscription (card) is only invoked once this ends. */
        const val TRIAL_DAYS = 30
        /** Code that unlocks premium for app review / testing (provided to Google in
         *  Play Console → App access). Entered via the hidden tap on the paywall
         *  title. Not secret-grade — it only grants the trial feature set so a
         *  reviewer can evaluate the paid functionality without a live subscription. */
        const val REVIEWER_CODE = "vocaguard-review-2026"

        /** Admin/employee key: VocaGuard staff enter this during onboarding to use the
         *  app for free (no payment details). Same effect as a redeemed subscription.
         *  Compiled into the app, so treat as semi-public (extractable from the APK) —
         *  fine for internal free access; rotate by changing this constant. */
        const val ADMIN_KEY = "vocaguard-team-2026"

        @Volatile private var instance: BillingManager? = null
        fun getInstance(context: Context): BillingManager =
            instance ?: synchronized(this) {
                instance ?: BillingManager(context.applicationContext).also { instance = it }
            }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _status = MutableStateFlow<SubscriptionStatus>(SubscriptionStatus.Unknown)
    val status: StateFlow<SubscriptionStatus> = _status.asStateFlow()

    private val prefs = context.getSharedPreferences("vocaguard_billing", Context.MODE_PRIVATE)

    /** Tenjin subscription revenue: once per purchase token, at the bought offer's price. */
    private val revenueTracker = SubscriptionRevenueTracker(prefs) { e ->
        io.vocaguard.TenjinEvents.sendSubscription(context, e)
    }

    private fun isReviewerUnlocked(): Boolean = prefs.getBoolean("reviewer_unlocked", false)

    /** An organization pays for this user (2026-12-14): treated like a subscription,
     *  so no paywall, no trial-end prompts and never the automatic leave. */
    private fun hasOrgSeat(): Boolean = io.vocaguard.service.ServerDetectionManager.hasOrgSeat()

    /** True while the user is within their app-managed free trial — or hasn't
     *  registered yet (grace, so they can complete onboarding before the clock
     *  starts). Trial start comes from the server (ServerDetectionManager),
     *  which never resets it, so reinstalling can't grant a fresh month. */
    private fun trialActive(): Boolean {
        val start = io.vocaguard.service.ServerDetectionManager.getTrialStartEpoch()
        if (start <= 0L) return true  // not registered yet → let them onboard
        val elapsedDays = (System.currentTimeMillis() / 1000.0 - start) / 86400.0
        return elapsedDays < TRIAL_DAYS
    }

    /** Setup (onboarding), right after the number is registered: is this user's free
     *  trial already used up, with no subscription? Then setup stops on the payment
     *  screen BEFORE turning on call forwarding, and continues once they pay
     *  (returning users, 2026-12-09). Trial start is the server's, which survives
     *  reinstalls. If Play billing can't be reached, don't block setup. */
    suspend fun needsPaymentNow(): Boolean {
        if (isReviewerUnlocked() || hasOrgSeat() || io.vocaguard.BuildConfig.DEBUG) return false
        if (trialActive()) return false
        if (!billingClient.isReady) {
            connect()
            kotlinx.coroutines.withTimeoutOrNull(10_000) {
                while (!billingClient.isReady) kotlinx.coroutines.delay(200)
            }
            if (!billingClient.isReady) return false
        }
        refreshStatus()
        return _status.value == SubscriptionStatus.Expired
    }

    /** Strict "not paying" for the automatic leave (TrialEndLeave), which deletes the
     *  account: true ONLY when Play answered OK and lists no active subscription.
     *  Staff/reviewer unlock, debug builds, Play unreachable or any Play error →
     *  false, so a paying user can never be removed by a billing hiccup. */
    suspend fun confirmedNoSubscription(): Boolean {
        if (isReviewerUnlocked() || hasOrgSeat() || io.vocaguard.BuildConfig.DEBUG) return false
        if (!billingClient.isReady) {
            connect()
            kotlinx.coroutines.withTimeoutOrNull(10_000) {
                while (!billingClient.isReady) kotlinx.coroutines.delay(200)
            }
            if (!billingClient.isReady) return false
        }
        val result = billingClient.queryPurchasesAsync(
            QueryPurchasesParams.newBuilder().setProductType(BillingClient.ProductType.SUBS).build())
        if (result.billingResult.responseCode != BillingClient.BillingResponseCode.OK) return false
        return result.purchasesList.none { p ->
            p.products.contains(PRODUCT_ID) && p.purchaseState != Purchase.PurchaseState.UNSPECIFIED_STATE
        }
    }

    /** Redeem an access code — the Google-review code OR the admin/employee key.
     *  Either grants free premium (persisted). Returns true if the code matched. */
    fun redeemReviewerCode(code: String): Boolean {
        val c = code.trim()
        if (c.equals(REVIEWER_CODE, ignoreCase = true) || c.equals(ADMIN_KEY, ignoreCase = true)) {
            prefs.edit().putBoolean("reviewer_unlocked", true).apply()
            _status.value = SubscriptionStatus.Active
            return true
        }
        return false
    }

    /** Fires when a purchase completes (status alone can't tell during the trial). */
    private val _purchased = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val purchased: SharedFlow<Unit> = _purchased.asSharedFlow()

    private val _billingError = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val billingError: SharedFlow<String> = _billingError.asSharedFlow()

    /** Localized pricing line for the paywall (e.g. "1 month free · then $4.99/month"),
     *  built from Play's ProductDetails so it always matches Play Console config. */
    private val _priceLine = MutableStateFlow<String?>(null)
    val priceLine: StateFlow<String?> = _priceLine.asStateFlow()

    private val billingClient: BillingClient = BillingClient.newBuilder(context)
        .setListener(this)
        .enablePendingPurchases(
            PendingPurchasesParams.newBuilder().enableOneTimeProducts().build()
        )
        .build()

    init {
        connect()
        // Paid (or unlocked): stop the end-of-trial "subscribe or leave" prompts.
        scope.launch {
            status.collect { st ->
                if (st == SubscriptionStatus.Active) io.vocaguard.service.TrialEndLeave.clear(context)
            }
        }
    }

    private fun connect() {
        billingClient.startConnection(object : BillingClientStateListener {
            override fun onBillingSetupFinished(result: BillingResult) {
                if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                    scope.launch { refreshStatus() }
                }
            }
            override fun onBillingServiceDisconnected() {
                // Will reconnect on next refresh() call
            }
        })
    }

    private suspend fun refreshStatus() {
        // Reviewer/testing unlock (Play "App access"): grants premium so a Google
        // reviewer can evaluate the paid features without a live subscription.
        if (isReviewerUnlocked() || hasOrgSeat()) {
            _status.value = SubscriptionStatus.Active
            queryProductDetails()?.let { _priceLine.value = formatPriceLine(it) }
            return
        }
        // Debug builds can't purchase (Play only sells to Play-installed builds),
        // so the paywall would permanently lock developers out — skip it.
        if (io.vocaguard.BuildConfig.DEBUG) {
            _status.value = SubscriptionStatus.Active
            queryProductDetails()?.let { _priceLine.value = formatPriceLine(it) }
            return
        }
        val params = QueryPurchasesParams.newBuilder()
            .setProductType(BillingClient.ProductType.SUBS)
            .build()
        val result = billingClient.queryPurchasesAsync(params)
        val active = result.purchasesList.any { purchase ->
            purchase.products.contains(PRODUCT_ID) &&
                purchase.purchaseState == Purchase.PurchaseState.PURCHASED
        }
        if (active) {
            _status.value = SubscriptionStatus.Active
        } else if (trialActive()) {
            // App-managed free trial: the first 30 days after the user registers are
            // free with NO payment method required. Only after it ends do we show the
            // paywall (and ask for a card). Reinstall-proof — the trial start is the
            // server's created_at, which it never resets.
            _status.value = SubscriptionStatus.Active
            queryProductDetails()?.let { _priceLine.value = formatPriceLine(it) }
        } else {
            // Trial ended and no active subscription → paywall, but only if the
            // product actually exists in Play Console (else stay Unknown, don't block).
            val details = queryProductDetails()
            details?.let { _priceLine.value = formatPriceLine(it) }
            _status.value = if (details != null) SubscriptionStatus.Expired else SubscriptionStatus.Unknown
        }

        // Acknowledge any unacknowledged purchases so Play doesn't revoke them.
        // Unacknowledged = a purchase that just completed but whose onPurchasesUpdated
        // was missed (app killed during the Play sheet) → report it to Tenjin first.
        result.purchasesList
            .filter { !it.isAcknowledged && it.purchaseState == Purchase.PurchaseState.PURCHASED }
            .forEach { reportNewSubscription(it); acknowledge(it) }
    }

    private suspend fun acknowledge(purchase: Purchase) {
        val params = AcknowledgePurchaseParams.newBuilder()
            .setPurchaseToken(purchase.purchaseToken)
            .build()
        billingClient.acknowledgePurchase(params)
    }

    override fun onPurchasesUpdated(result: BillingResult, purchases: List<Purchase>?) {
        if (result.responseCode == BillingClient.BillingResponseCode.OK && purchases != null) {
            val active = purchases.any { purchase ->
                purchase.products.contains(PRODUCT_ID) &&
                    purchase.purchaseState == Purchase.PurchaseState.PURCHASED
            }
            if (active) {
                _status.value = SubscriptionStatus.Active
                _purchased.tryEmit(Unit)
            }
            scope.launch {
                // Tenjin first (sends the `subscribed` conversion + revenue, once per
                // purchase token), then acknowledge exactly as before.
                purchases
                    .filter { it.purchaseState == Purchase.PurchaseState.PURCHASED }
                    .forEach { reportNewSubscription(it) }
                purchases
                    .filter { !it.isAcknowledged && it.purchaseState == Purchase.PurchaseState.PURCHASED }
                    .forEach { acknowledge(it) }
            }
        }
    }

    private suspend fun queryProductDetails() =
        billingClient.queryProductDetails(
            QueryProductDetailsParams.newBuilder().setProductList(
                listOf(
                    QueryProductDetailsParams.Product.newBuilder()
                        .setProductId(PRODUCT_ID)
                        .setProductType(BillingClient.ProductType.SUBS)
                        .build()
                )
            ).build()
        ).productDetailsList?.firstOrNull()

    /** Prefer an offer with a free phase (free trial) when the user is eligible;
     *  Play only returns offers the user qualifies for, so returning users
     *  simply fall back to the base plan. */
    private fun bestOffer(details: ProductDetails): ProductDetails.SubscriptionOfferDetails? {
        val offers = details.subscriptionOfferDetails ?: return null
        return offers.firstOrNull { offer ->
            offer.pricingPhases.pricingPhaseList.any { it.priceAmountMicros == 0L }
        } ?: offers.firstOrNull()
    }

    /** (priceMicros, currencyCode) of an offer's recurring paid phase (after any
     *  free trial) — the subscription price reported to Tenjin. */
    private fun paidPrice(offer: ProductDetails.SubscriptionOfferDetails?): Pair<Long, String>? {
        val paid = offer?.pricingPhases?.pricingPhaseList
            ?.lastOrNull { it.priceAmountMicros > 0 } ?: return null
        return paid.priceAmountMicros to paid.priceCurrencyCode
    }

    /** A PURCHASED subscription that completed in this app: report it to Tenjin once
     *  (conversion event + revenue). Only PURCHASED state — pending/failed never count.
     *  Price = the offer launched in [startSubscriptionFlow]; if that wasn't recorded,
     *  the current best offer from Play. Never throws. */
    private suspend fun reportNewSubscription(purchase: Purchase) {
        try {
            if (purchase.purchaseState != Purchase.PurchaseState.PURCHASED) return
            if (!purchase.products.contains(PRODUCT_ID)) return
            if (revenueTracker.isTracked(purchase.purchaseToken)) return
            val fallback = if (revenueTracker.selectedOfferPrice(PRODUCT_ID) == null)
                queryProductDetails()?.let { paidPrice(bestOffer(it)) } else null
            val sent = revenueTracker.track(
                PRODUCT_ID, purchase.purchaseToken, purchase.purchaseTime,
                purchase.originalJson, purchase.signature, fallback)
            if (sent) io.vocaguard.TenjinEvents.send(context, io.vocaguard.TenjinEvents.SUBSCRIBED)
        } catch (e: Exception) {
            android.util.Log.w("BillingManager", "Tenjin subscription report failed: ${e.message}")
        }
    }

    private fun formatPriceLine(details: ProductDetails): String? {
        val phases = bestOffer(details)?.pricingPhases?.pricingPhaseList ?: return null
        val paid = phases.lastOrNull { it.priceAmountMicros > 0 } ?: return null
        val trial = phases.firstOrNull { it.priceAmountMicros == 0L }
        val perMonth = "${paid.formattedPrice}/month"
        return if (trial != null) {
            val trialLength = when (trial.billingPeriod) {
                "P1M" -> "1 month"
                "P1W" -> "1 week"
                "P3D" -> "3 days"
                "P7D" -> "7 days"
                else -> trial.billingPeriod.removePrefix("P").lowercase()
            }
            "$trialLength free · then $perMonth · cancel any time"
        } else {
            "$perMonth · cancel any time"
        }
    }

    fun startSubscriptionFlow(activity: Activity) {
        scope.launch(Dispatchers.Main) {
            val productDetails = queryProductDetails()
            if (productDetails == null) {
                _billingError.tryEmit("Subscription product not available yet. Please try again later.")
                return@launch
            }
            val offer = bestOffer(productDetails)
            val offerToken = offer?.offerToken
            paidPrice(offer)?.let { (micros, currency) ->
                revenueTracker.rememberSelectedOffer(PRODUCT_ID, micros, currency)
            }
            if (offerToken == null) {
                _billingError.tryEmit("No subscription offer available. Please try again later.")
                return@launch
            }

            val flowParams = BillingFlowParams.newBuilder()
                .setProductDetailsParamsList(
                    listOf(
                        BillingFlowParams.ProductDetailsParams.newBuilder()
                            .setProductDetails(productDetails)
                            .setOfferToken(offerToken)
                            .build()
                    )
                )
                .build()
            billingClient.launchBillingFlow(activity, flowParams)
        }
    }

    /** "Restore purchase": ask Play again and ALWAYS tell the user the result (it
     *  used to re-check silently, so with no subscription found it looked broken). */
    fun restore(ctx: Context) {
        scope.launch {
            val msg = try {
                if (!billingClient.isReady) {
                    connect()
                    kotlinx.coroutines.withTimeoutOrNull(10_000) {
                        while (!billingClient.isReady) kotlinx.coroutines.delay(200)
                    }
                }
                if (!billingClient.isReady) io.vocaguard.R.string.paywall_restore_error
                else {
                    val r = billingClient.queryPurchasesAsync(
                        QueryPurchasesParams.newBuilder().setProductType(BillingClient.ProductType.SUBS).build())
                    if (r.billingResult.responseCode != BillingClient.BillingResponseCode.OK) {
                        io.vocaguard.R.string.paywall_restore_error
                    } else {
                        refreshStatus()
                        if (_status.value == SubscriptionStatus.Active) io.vocaguard.R.string.paywall_restore_found
                        else io.vocaguard.R.string.paywall_restore_none
                    }
                }
            } catch (e: Exception) {
                io.vocaguard.R.string.paywall_restore_error
            }
            kotlinx.coroutines.withContext(Dispatchers.Main) {
                android.widget.Toast.makeText(ctx, io.vocaguard.LocaleHelper.text(ctx, msg),
                    android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    /** Joined or left an organization: a seat unlocks at once (even before Play
     *  billing connects), then the normal re-check runs. */
    fun onMembershipChanged() {
        if (hasOrgSeat()) _status.value = SubscriptionStatus.Active
        refresh()
    }

    /** Re-query subscription state — call from onResume to catch external cancellations. */
    fun refresh() {
        if (billingClient.isReady) {
            scope.launch { refreshStatus() }
        } else {
            connect()
        }
    }
}
