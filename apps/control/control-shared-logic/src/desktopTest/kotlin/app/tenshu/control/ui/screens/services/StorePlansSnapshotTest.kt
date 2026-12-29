package app.tenshu.control.ui.screens.services

import app.tenshu.control.data.BillingPeriod
import app.tenshu.control.data.BillingRail
import app.tenshu.control.data.MockPublisherClient
import app.tenshu.control.data.PublisherClient
import kotlinx.coroutines.test.runTest
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The keys Control-on-iOS switches on, and the App Store ids it asks StoreKit for. */
class StorePlansSnapshotTest {

    private fun ready(billedBy: String?, offers: List<String>, upgradeOn: String? = null, refusal: String? = null) =
        PublisherClient.BillingResult.Ready("acc-1", "tenshu.drive.free", billedBy, 9L, offers, upgradeOn, refusal)

    @Test
    fun offersCarryApplesProductIds_andThePlanKeysTheStatusUses() {
        val snapshot = storePlansSnapshot(ready("Free", listOf("tenshu.drive.basic", "tenshu.drive.premium")))
        assertEquals("ready", snapshot.stateKey)
        assertEquals("acc-1", snapshot.accountId)
        assertEquals(
            listOf("tenshu.drive.basic.monthly" to "basic", "tenshu.drive.premium.monthly" to "premium"),
            snapshot.offers.map { it.storeProductId to it.planKey },
        )
        assertEquals(false, snapshot.billedByApple)
    }

    @Test
    fun aPlanBilledByApple_saysSo_andOnlyThat() {
        assertTrue(storePlansSnapshot(ready("Apple", listOf("tenshu.drive.premium"))).billedByApple)
        listOf("Google", "Stripe", "Code", "Free", null).forEach {
            assertEquals(false, storePlansSnapshot(ready(it, emptyList())).billedByApple, "$it")
        }
    }

    @Test
    fun nothingToBuy_carriesItsReason() {
        val elsewhere = storePlansSnapshot(ready("Stripe", emptyList(), refusal = "subscribed_under_another_account"))
        assertEquals("subscribed_under_another_account", elsewhere.refusal)
        assertEquals("Stripe", elsewhere.billedBy)
    }

    @Test
    fun theOtherAnswers_haveTheirKeys_andOfferNothing() {
        val keys = listOf(
            PublisherClient.BillingResult.SignInRequired,
            PublisherClient.BillingResult.Unavailable,
            PublisherClient.BillingResult.Error("x"),
        ).map(::storePlansSnapshot)
        assertEquals(listOf("signInRequired", "unavailable", "error"), keys.map { it.stateKey })
        keys.forEach {
            assertTrue(it.offers.isEmpty())
            assertNull(it.accountId)
        }
    }

    @Test
    fun verifyKeys_coverEveryOutcome() {
        assertEquals(
            listOf("verified", "refused", "signInRequired", "retry"),
            listOf(
                PublisherClient.StoreVerifyResult.Verified("p", 1),
                PublisherClient.StoreVerifyResult.Refused("account_mismatch"),
                PublisherClient.StoreVerifyResult.SignInRequired,
                PublisherClient.StoreVerifyResult.Retry("x"),
            ).map(::storeVerifyKey),
        )
    }

    /** Without the plan sync a lapsed subscription stayed on the card beside an offer to buy it again. */
    @Test
    fun loadingThePlans_asksForTheCurrentPlan_beforeWhatMayBeBought() = runTest {
        val calls = mutableListOf<String>()
        val client = object : PublisherClient by MockPublisherClient(InMemorySecureStorageDelegate()) {
            override suspend fun syncPlan(): PublisherClient.PlanSyncResult {
                calls += "syncPlan"
                return PublisherClient.PlanSyncResult.Synced("tenshu.drive.free")
            }
            override suspend fun billing(rail: BillingRail): PublisherClient.BillingResult {
                calls += "billing:$rail"
                return ready("Free", listOf("tenshu.drive.basic"))
            }
        }

        val snapshot = loadStorePlans(client, BillingRail.APPLE)

        assertEquals(listOf("syncPlan", "billing:APPLE"), calls)
        assertEquals(listOf("basic"), snapshot.offers.map { it.planKey })
    }

    /** The offers do not wait on the plan: a failed sync still shows what can be bought. */
    @Test
    fun aFailedPlanSync_stillLoadsTheOffers() = runTest {
        val client = object : PublisherClient by MockPublisherClient(InMemorySecureStorageDelegate()) {
            override suspend fun syncPlan() = PublisherClient.PlanSyncResult.Error("unreachable")
            override suspend fun billing(rail: BillingRail) = ready("Free", listOf("tenshu.drive.basic"))
        }
        assertEquals("ready", loadStorePlans(client, BillingRail.APPLE).stateKey)
    }

    private fun periodClient(billedBy: String, period: BillingPeriod?, asked: MutableList<String> = mutableListOf()) =
        object : PublisherClient by MockPublisherClient(InMemorySecureStorageDelegate()) {
            override suspend fun syncPlan() = PublisherClient.PlanSyncResult.Synced("tenshu.drive.basic")
            override suspend fun billing(rail: BillingRail) =
                PublisherClient.BillingResult.Ready("account-1", "tenshu.drive.basic", billedBy, 9_000, emptyList(), null, null)
            override suspend fun billingPeriod(): BillingPeriod? {
                asked += "billingPeriod"
                return period
            }
        }

    /** An iPhone cannot ask StoreKit about a plan Stripe or Google bills: commerce says when it renews or ends. */
    @Test
    fun aPlanBilledElsewhere_carriesThePeriodCommerceGives() = runTest {
        for (billedBy in listOf("Stripe", "Google", "Code")) {
            val snapshot = loadStorePlans(
                periodClient(billedBy, BillingPeriod(billedBy, 5_000, renews = false, productId = "tenshu.drive.basic")),
                BillingRail.APPLE,
            )
            assertEquals(5_000L, snapshot.periodEndMs)
            assertEquals(false, snapshot.periodRenews)
        }
    }

    @Test
    fun aPlanBilledElsewhereThatRenews_carriesItsPrice() = runTest {
        val snapshot = loadStorePlans(
            periodClient("Stripe", BillingPeriod("Stripe", 5_000, true, "tenshu.drive.basic", 2_990_000, "EUR")),
            BillingRail.APPLE,
        )
        assertEquals(2_990_000L to "EUR", snapshot.periodPriceMicros to snapshot.periodCurrency)
    }

    /** Apple's period is read on the device, and Free has none: commerce is not asked for either. */
    @Test
    fun anApplePlanAndTheFreePlan_doNotAskCommerceForAPeriod() = runTest {
        for (billedBy in listOf("Apple", "Free")) {
            val asked = mutableListOf<String>()
            val snapshot = loadStorePlans(
                periodClient(billedBy, BillingPeriod(billedBy, 5_000, true, "tenshu.drive.basic"), asked),
                BillingRail.APPLE,
            )
            assertEquals(emptyList(), asked)
            assertNull(snapshot.periodEndMs)
        }
    }

    @Test
    fun aPeriodOfAnotherPlan_orNoAnswer_leavesTheSnapshotWithoutOne() = runTest {
        val other = loadStorePlans(
            periodClient("Stripe", BillingPeriod("Stripe", 5_000, true, productId = "tenshu.drive.premium")),
            BillingRail.APPLE,
        )
        assertNull(other.periodEndMs)
        assertNull(other.periodRenews)

        val none = loadStorePlans(periodClient("Stripe", null), BillingRail.APPLE)
        assertEquals("ready", none.stateKey)
        assertNull(none.periodEndMs)
    }
}
