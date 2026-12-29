package app.tenshu.control.ui.screens.services

import app.tenshu.control.data.BillingRail
import app.tenshu.control.data.PublisherClient

/** A plan this device may buy from the App Store. */
data class StorePlanOffer(
    /** Commerce's id for the plan. */
    val productId: String,
    /** The App Store's id for it, which StoreKit is asked for. */
    val storeProductId: String,
    /** "basic" | "premium", the keys [ServicesStatusSnapshot.planKey] uses; "other" for a plan this build does not know. */
    val planKey: String,
)

/**
 * What Control-on-iOS shows under "Plans": a flat reading of commerce's `/billing` answer for the Apple rail
 * (`commerce-store-link-out.md` P5), in the manner of [ServicesStatusSnapshot].
 */
data class StorePlansSnapshot(
    /**
     * "ready" | "signInRequired" | "unavailable" | "error". ⚠ Swift switches on these with a `default:` arm, so a
     * renamed key compiles and shows nothing: `StorePlansSnapshotTest` pins them.
     */
    val stateKey: String,
    /** The account a purchase must name (StoreKit's `appAccountToken`); null unless ready. */
    val accountId: String?,
    /** What may be bought, lowest first. Empty is "nothing here", for the reason [upgradeOn] or [refusal] gives. */
    val offers: List<StorePlanOffer>,
    /** True when Apple bills the current plan, so Apple's own page manages it. */
    val billedByApple: Boolean,
    /** "Apple" | "Google" | "Stripe" | "Code" | "Free", or null without a plan. */
    val billedBy: String?,
    /** Set when the plan can only be changed on that rail's devices. */
    val upgradeOn: String?,
    /** Why nothing is offered when another account of the realm is the reason. */
    val refusal: String?,
    /**
     * When what is paid for ends (epoch ms), for a plan **not** billed by Apple; null when unknown, and always for an
     * Apple plan, whose period the app reads from StoreKit on the device.
     */
    val periodEndMs: Long? = null,
    /** True: billed again then. False: it ends then. Null: not known, so only "paid until". */
    val periodRenews: Boolean? = null,
    /** What the next period costs, in millionths of a unit of [periodCurrency]; only for a plan that renews. */
    val periodPriceMicros: Long? = null,
    /** ISO 4217 code of [periodPriceMicros]. */
    val periodCurrency: String? = null,
) {
    companion object {
        fun notReady(stateKey: String) = StorePlansSnapshot(stateKey, null, emptyList(), false, null, null, null)
    }
}

fun storePlansSnapshot(result: PublisherClient.BillingResult): StorePlansSnapshot = when (result) {
    is PublisherClient.BillingResult.Ready -> StorePlansSnapshot(
        stateKey = "ready",
        accountId = result.accountId,
        offers = result.offers.map { StorePlanOffer(it, appleStoreProductId(it), applePlanKey(it)) },
        billedByApple = result.billedBy == "Apple",
        billedBy = result.billedBy,
        upgradeOn = result.upgradeOn,
        refusal = result.refusal,
    )
    PublisherClient.BillingResult.SignInRequired -> StorePlansSnapshot.notReady("signInRequired")
    PublisherClient.BillingResult.Unavailable -> StorePlansSnapshot.notReady("unavailable")
    is PublisherClient.BillingResult.Error -> StorePlansSnapshot.notReady("error")
}

/**
 * What the Storage screen asks commerce when it comes up: the plan this account holds now, then what it may buy.
 *
 * ⚠⚠ The plan is asked for here because nothing else on iOS does: a renewal, an upgrade and above all a lapse reach
 * the device only as a newly minted entitlement, and without this the card went on showing a plan that had ended
 * beside an offer to buy it again. Android's Services screen asks on every resume (`ServicesViewModel.onResumed`).
 */
suspend fun loadStorePlans(client: PublisherClient, rail: BillingRail): StorePlansSnapshot {
    client.syncPlan()
    val billing = client.billing(rail)
    val snapshot = storePlansSnapshot(billing)
    if (billing !is PublisherClient.BillingResult.Ready || billing.billedBy !in PERIOD_FROM_COMMERCE) return snapshot
    // ⚠ Only a period of the plan just read: commerce answers the two calls one after the other, and a purchase
    // between them would otherwise put the new plan's date beside the old plan.
    val period = client.billingPeriod()?.takeIf { it.productId == billing.productId } ?: return snapshot
    return snapshot.copy(
        periodEndMs = period.periodEnd,
        periodRenews = period.renews,
        periodPriceMicros = period.renewalPriceMicros,
        periodCurrency = period.renewalCurrency,
    )
}

/** Who bills a plan whose period only commerce can tell an iPhone: Apple's is on the device, Free has none. */
private val PERIOD_FROM_COMMERCE = setOf("Stripe", "Google", "Code")

/**
 * What became of a purchase handed to commerce: "verified" | "refused" | "signInRequired" | "retry".
 * ⚠ Only the first two are commerce's last word, after which the App Store transaction may be finished.
 */
fun storeVerifyKey(result: PublisherClient.StoreVerifyResult): String = when (result) {
    is PublisherClient.StoreVerifyResult.Verified -> "verified"
    is PublisherClient.StoreVerifyResult.Refused -> "refused"
    PublisherClient.StoreVerifyResult.SignInRequired -> "signInRequired"
    is PublisherClient.StoreVerifyResult.Retry -> "retry"
}

/**
 * The App Store's id for a plan. ⚠ Not ours: a product id is permanent on Apple, and these are the ones that were
 * created there. Commerce holds the reverse mapping (`AppleIapConfig.DEFAULT_PRODUCTS`).
 */
fun appleStoreProductId(productId: String): String = "$productId.monthly"

private fun applePlanKey(productId: String): String = when (productId) {
    "tenshu.drive.basic" -> "basic"
    "tenshu.drive.premium" -> "premium"
    else -> "other"
}
