package com.voiceagent.app.billing

import android.app.Activity
import android.content.Context
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams

/**
 * Official Google Play Billing 7.0 helper for Aura VoiceAgent subscriptions.
 * Product ID to create in Google Play Console → Monetize → Subscriptions:
 *   - aura_voiceagent_yearly  ($10/yr with 30-day free trial offer)
 */
class PlayBillingManager(
    context: Context,
    private val onStatusChange: (isSubscribed: Boolean, message: String?) -> Unit
) : PurchasesUpdatedListener {

    companion object {
        const val PRODUCT_YEARLY = "aura_voiceagent_yearly"
    }

    private val billingClient: BillingClient = BillingClient.newBuilder(context.applicationContext)
        .setListener(this)
        .enablePendingPurchases(
            PendingPurchasesParams.newBuilder().enableOneTimeProducts().build()
        )
        .build()

    @Volatile
    private var isConnected = false

    fun connect() {
        if (isConnected) {
            queryActiveSubscriptions()
            return
        }
        billingClient.startConnection(object : BillingClientStateListener {
            override fun onBillingSetupFinished(result: BillingResult) {
                if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                    isConnected = true
                    queryActiveSubscriptions()
                }
            }

            override fun onBillingServiceDisconnected() {
                isConnected = false
            }
        })
    }

    fun queryActiveSubscriptions() {
        if (!isConnected) return
        val params = QueryPurchasesParams.newBuilder()
            .setProductType(BillingClient.ProductType.SUBS)
            .build()
        billingClient.queryPurchasesAsync(params) { result, purchases ->
            if (result.responseCode != BillingClient.BillingResponseCode.OK) return@queryPurchasesAsync
            var active = false
            for (p in purchases) {
                if (p.purchaseState == Purchase.PurchaseState.PURCHASED &&
                    p.products.contains(PRODUCT_YEARLY)
                ) {
                    active = true
                    if (!p.isAcknowledged) {
                        acknowledge(p)
                    }
                }
            }
            if (active) {
                onStatusChange(true, null)
            }
        }
    }

    fun launchSubscription(activity: Activity) {
        if (!isConnected) {
            connect()
            onStatusChange(false, "Connecting to Google Play Billing... Please tap again in a second.")
            return
        }
        val productList = listOf(
            QueryProductDetailsParams.Product.newBuilder()
                .setProductId(PRODUCT_YEARLY)
                .setProductType(BillingClient.ProductType.SUBS)
                .build()
        )
        val queryParams = QueryProductDetailsParams.newBuilder()
            .setProductList(productList)
            .build()

        billingClient.queryProductDetailsAsync(queryParams) { result, list ->
            if (result.responseCode != BillingClient.BillingResponseCode.OK || list.isEmpty()) {
                onStatusChange(
                    false,
                    "Play Billing ready ($PRODUCT_YEARLY). Activate this product ID in Google Play Console to complete live purchases."
                )
                return@queryProductDetailsAsync
            }
            val details = list[0]
            val offerToken = details.subscriptionOfferDetails?.firstOrNull()?.offerToken
            if (offerToken.isNullOrBlank()) {
                onStatusChange(false, "No active base plan/offer found for $PRODUCT_YEARLY.")
                return@queryProductDetailsAsync
            }
            val flowParams = BillingFlowParams.newBuilder()
                .setProductDetailsParamsList(
                    listOf(
                        BillingFlowParams.ProductDetailsParams.newBuilder()
                            .setProductDetails(details)
                            .setOfferToken(offerToken)
                            .build()
                    )
                )
                .build()
            activity.runOnUiThread {
                billingClient.launchBillingFlow(activity, flowParams)
            }
        }
    }

    override fun onPurchasesUpdated(result: BillingResult, purchases: MutableList<Purchase>?) {
        when (result.responseCode) {
            BillingClient.BillingResponseCode.OK -> {
                purchases?.forEach { p ->
                    if (p.purchaseState == Purchase.PurchaseState.PURCHASED) {
                        acknowledge(p)
                        onStatusChange(true, "👑 Aura VoiceAgent Pro unlocked via Google Play!")
                    }
                }
            }
            BillingClient.BillingResponseCode.USER_CANCELED -> {
                // User cancelled checkout silently
            }
            else -> {
                onStatusChange(false, "Purchase failed: ${result.debugMessage.ifBlank { "Error ${result.responseCode}" }}")
            }
        }
    }

    private fun acknowledge(purchase: Purchase) {
        if (purchase.isAcknowledged) return
        val params = AcknowledgePurchaseParams.newBuilder()
            .setPurchaseToken(purchase.purchaseToken)
            .build()
        billingClient.acknowledgePurchase(params) { /* handled */ }
    }

    fun endConnection() {
        isConnected = false
        billingClient.endConnection()
    }
}
