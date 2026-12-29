package app.tenshu.control.ui.screens.services

import app.tenshu.control.data.BillingPeriod
import app.tenshu.control.data.CommerceProducts
import kotlinx.coroutines.CompletableDeferred
import app.tenshu.control.data.EndedSignIn
import app.tenshu.control.data.PublisherAccount
import app.tenshu.control.data.PublisherClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.tenshu.viewmodel.test.vmTest

/**
 * The pure [activeSyncedStorage] decision (storage-entitlement-sync.md) plus the
 * [ServicesViewModel.openBillingPortal] result mapping (§6 manage-subscription).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ServicesViewModelTest {

    @Before fun setUp() { Dispatchers.setMain(StandardTestDispatcher()) }

    @After fun tearDown() { Dispatchers.resetMain() }

    private fun freeAccount() = PublisherAccount(
        plan = PublisherAccount.Plan.Free,
        identityMethod = PublisherAccount.IdentityMethod.Email("a@b.c"),
        displayName = null,
    )

    @Test
    fun signingInDoesNotChangeTheFigures() {
        // ⚠⚠ The CE-4 regression, stated as a test. The card used to have two rival sources and
        // the synced one was suppressed whenever a local account existed, so signing in REPLACED
        // live figures with hardcoded literals. Same status in, same numbers out — whether or not
        // this device holds a session.
        val status = StorageStatusModel(
            hasStorage = true,
            usedBytes = 3L * 1024 * 1024 * 1024,
            limitBytes = CommerceProducts.PREMIUM_LIMIT_BYTES,
        )
        val signedOut = servicesCardState(account = null, status = status)
        val signedIn = servicesCardState(account = freeAccount(), status = status)

        assertEquals(signedOut.storage, signedIn.storage)
        assertEquals(SyncedPlanTier.Premium, signedIn.storage?.plan)
        assertEquals(3L * 1024 * 1024 * 1024, signedIn.storage?.usedBytes)
    }

    @Test
    fun identityIsPresentOnlyWhenSignedInHere() {
        val status = StorageStatusModel(hasStorage = true, usedBytes = 0L, limitBytes = 1_000L)
        assertNull(servicesCardState(account = null, status = status).identity)
        assertEquals(false, servicesCardState(account = null, status = status).signedInHere)

        val signedIn = servicesCardState(account = freeAccount(), status = status)
        assertEquals(PublisherAccount.IdentityMethod.Email("a@b.c"), signedIn.identity)
        assertEquals(true, signedIn.signedInHere)
    }

    @Test
    fun signedInBeforeTheEntitlementSyncs_hasIdentityButNoFigures() {
        // The seconds after a successful signup or purchase. The card must say "setting up"
        // rather than render a 0-byte gauge, which reads as "you have no storage".
        val state = servicesCardState(account = freeAccount(), status = null)
        assertNull(state.storage)
        assertEquals(true, state.signedInHere)
    }

    @Test
    fun noAccountAndNoStatus_isTheEmptyState() {
        val state = servicesCardState(account = null, status = null)
        assertNull(state.storage)
        assertNull(state.identity)
    }

    @Test
    fun inactiveStorageCountsAsNoStorage() {
        assertNull(fundedStorage(StorageStatusModel(hasStorage = false, usedBytes = 0L, limitBytes = 0L)))
    }

    @Test
    fun activeStorageProjectsFiguresAndTier() {
        // A 2 KiB limit isn't a real tier constant → falls back to Free (never over-claims).
        assertEquals(
            SyncedStorage(usedBytes = 512L, limitBytes = 2_048L, plan = SyncedPlanTier.Free),
            fundedStorage(StorageStatusModel(hasStorage = true, usedBytes = 512L, limitBytes = 2_048L)),
        )
    }

    @Test
    fun planTierForLimit_mapsEachTierAndFallsBackToFree() {
        assertEquals(SyncedPlanTier.Premium, planTierForLimit(CommerceProducts.PREMIUM_LIMIT_BYTES))
        assertEquals(SyncedPlanTier.Basic, planTierForLimit(CommerceProducts.BASIC_LIMIT_BYTES))
        // The Free quota + any unrecognised value both resolve to Free.
        assertEquals(SyncedPlanTier.Free, planTierForLimit(5L * 1024 * 1024 * 1024))
        assertEquals(SyncedPlanTier.Free, planTierForLimit(0L))
        assertEquals(SyncedPlanTier.Free, planTierForLimit(123L))
    }

    @Test
    fun paidTierIsReportedFromTheQuota() {
        val synced = fundedStorage(
            StorageStatusModel(
                hasStorage = true,
                usedBytes = 0L,
                limitBytes = CommerceProducts.PREMIUM_LIMIT_BYTES,
            ),
        )
        assertEquals(SyncedPlanTier.Premium, synced?.plan)
    }

    // ── openBillingPortal ─────────────────────────────────────────────────────

    @Test
    fun openBillingPortal_ready_setsPortalUrl_thenClears() = vmTest { vms ->
        val vm = vms.own(ServicesViewModel(
            FakePublisherClient(PublisherClient.PortalResult.Ready("https://stripe.test/portal/abc")),
            flowOf(null),
        ))
        vm.openBillingPortal()
        advanceUntilIdle()

        assertEquals("https://stripe.test/portal/abc", vm.portalUrl.value)
        assertNull(vm.portalNotice.value)
        assertEquals(false, vm.portalBusy.value)

        vm.onPortalUrlOpened()
        assertNull(vm.portalUrl.value)
    }

    @Test
    fun openBillingPortal_noSubscription_showsNotice_noUrl() = vmTest { vms ->
        val vm = vms.own(ServicesViewModel(
            FakePublisherClient(PublisherClient.PortalResult.NoSubscription),
            flowOf(null),
        ))
        vm.openBillingPortal()
        advanceUntilIdle()

        assertNull(vm.portalUrl.value)
        assertNotNull(vm.portalNotice.value)
    }

    @Test
    fun openBillingPortal_error_surfacesMessageAsNotice() = vmTest { vms ->
        val vm = vms.own(ServicesViewModel(
            FakePublisherClient(PublisherClient.PortalResult.Error("boom")),
            flowOf(null),
        ))
        vm.openBillingPortal()
        advanceUntilIdle()

        assertEquals("boom", vm.portalNotice.value)
        assertNull(vm.portalUrl.value)
    }

    // ── the plan is fetched when the screen opens ─────────────────────────────

    /**
     * ⚠⚠ Nothing else brings a purchase to the device: the webhook writes commerce's ledger, and
     * the account-driven writer skips a record that already says Free. A buyer who closed the
     * browser sees their plan because opening Services asks for it.
     */
    @Test
    fun aSignedInDevice_asksCommerceForItsPlan_whenTheScreenOpens() = vmTest { vms ->
        val client = FakePublisherClient(PublisherClient.PortalResult.Unavailable, account = freeAccount())
        val vm = vms.own(ServicesViewModel(client, MutableStateFlow(null)))
        vm.onResumed()
        advanceUntilIdle()

        assertEquals(1, client.syncPlanCalls)
    }

    /**
     * The billing portal changes the plan while this view model stays alive and the account stays
     * signed in — so "once per sign-in" would show the old plan until its record expired.
     */
    @Test
    fun comingBackFromTheBrowser_asksAgain() = vmTest { vms ->
        val client = FakePublisherClient(PublisherClient.PortalResult.Unavailable, account = freeAccount())
        val vm = vms.own(ServicesViewModel(client, MutableStateFlow(null)))
        vm.onResumed()
        advanceUntilIdle()
        vm.onResumed()
        advanceUntilIdle()

        assertEquals(2, client.syncPlanCalls)
    }

    @Test
    fun aSignedOutDevice_asksNothing_untilItSignsIn() = vmTest { vms ->
        val client = FakePublisherClient(PublisherClient.PortalResult.Unavailable)
        val vm = vms.own(ServicesViewModel(client, MutableStateFlow(null)))
        vm.onResumed()
        advanceUntilIdle()
        assertEquals(0, client.syncPlanCalls)

        client.accountState.value = freeAccount()
        advanceUntilIdle()
        assertEquals(1, client.syncPlanCalls)
    }

    // ── when the paid period ends ─────────────────────────────────────────────

    /** ⚠ After the sync: a cancellation made in the browser arrives with it, and the date belongs to that plan. */
    @Test
    fun theScreenOpening_asksWhenThePlanRenews_afterThePlanItself() = vmTest { vms ->
        val client = FakePublisherClient(PublisherClient.PortalResult.Unavailable, account = freeAccount())
        client.period = BillingPeriod("Stripe", periodEnd = 5_000, renews = true)
        val vm = vms.own(ServicesViewModel(client, MutableStateFlow(null)))
        assertNull(vm.planPeriod.value)

        vm.onResumed()
        advanceUntilIdle()

        assertEquals(BillingPeriod("Stripe", 5_000, true), vm.planPeriod.value)
        assertEquals(listOf("syncPlan", "billingPeriod"), client.calls)
    }

    @Test
    fun aCancellationMadeInTheBrowser_showsOnComingBack() = vmTest { vms ->
        val client = FakePublisherClient(PublisherClient.PortalResult.Unavailable, account = freeAccount())
        client.period = BillingPeriod("Stripe", periodEnd = 5_000, renews = true)
        val vm = vms.own(ServicesViewModel(client, MutableStateFlow(null)))
        vm.onResumed()
        advanceUntilIdle()

        client.period = BillingPeriod("Stripe", periodEnd = 5_000, renews = false)
        vm.onResumed()
        advanceUntilIdle()

        assertEquals(false, vm.planPeriod.value?.renews)
    }

    @Test
    fun commerceOutOfReach_keepsTheDateShown_andAPlanWithoutAnEndShowsNone() = vmTest { vms ->
        val client = FakePublisherClient(PublisherClient.PortalResult.Unavailable, account = freeAccount())
        client.period = BillingPeriod("Stripe", periodEnd = 5_000, renews = true)
        val vm = vms.own(ServicesViewModel(client, MutableStateFlow(null)))
        vm.onResumed()
        advanceUntilIdle()

        client.period = null
        vm.onResumed()
        advanceUntilIdle()
        assertEquals(BillingPeriod("Stripe", 5_000, true), vm.planPeriod.value)

        // The paid plan lapsed: Free has no end, and the old date must not stay.
        client.period = BillingPeriod("Free", periodEnd = null, renews = null)
        vm.onResumed()
        advanceUntilIdle()
        assertNull(vm.planPeriod.value)
    }

    /** ⚠ Unknown until commerce answers, and known for a Free plan too, which has no period at all. */
    @Test
    fun whoBills_isUnknownUntilCommerceAnswers_andClearedOnSigningOut() = vmTest { vms ->
        val client = FakePublisherClient(PublisherClient.PortalResult.Unavailable, account = freeAccount())
        client.period = BillingPeriod("Free", periodEnd = null, renews = null)
        val vm = vms.own(ServicesViewModel(client, MutableStateFlow(null)))
        assertNull(vm.billedBy.value)

        vm.onResumed()
        advanceUntilIdle()
        assertEquals("Free", vm.billedBy.value)
        assertNull(vm.planPeriod.value)

        // A failed ask keeps what was known a moment ago.
        client.period = null
        vm.onResumed()
        advanceUntilIdle()
        assertEquals("Free", vm.billedBy.value)

        client.sessionToken = null
        client.accountState.value = null
        advanceUntilIdle()
        assertNull(vm.billedBy.value)
    }

    /** ⚠ The signed-out card still shows the realm's plan, so a late answer would put a date under it. */
    @Test
    fun anAnswerArrivingAfterSigningOut_isDropped() = vmTest { vms ->
        val client = FakePublisherClient(PublisherClient.PortalResult.Unavailable, account = freeAccount())
        client.period = BillingPeriod("Stripe", periodEnd = 5_000, renews = true)
        val gate = CompletableDeferred<Unit>().also { client.periodGate = it }
        val vm = vms.own(ServicesViewModel(client, MutableStateFlow(null)))
        vm.onResumed()
        advanceUntilIdle()

        client.sessionToken = null
        client.accountState.value = null
        advanceUntilIdle()
        gate.complete(Unit)
        advanceUntilIdle()

        assertNull(vm.planPeriod.value)
    }

    /** Signed out and in again as someone else while the ask ran: the answer is the first account's. */
    @Test
    fun anAnswerForThePreviousSignIn_isNotShownUnderTheNextOne() = vmTest { vms ->
        val client = FakePublisherClient(PublisherClient.PortalResult.Unavailable, account = freeAccount())
        client.period = BillingPeriod("Stripe", periodEnd = 5_000, renews = true)
        val gate = CompletableDeferred<Unit>().also { client.periodGate = it }
        val vm = vms.own(ServicesViewModel(client, MutableStateFlow(null)))
        vm.onResumed()
        advanceUntilIdle()

        client.sessionToken = "session-2"
        gate.complete(Unit)
        advanceUntilIdle()

        assertNull(vm.planPeriod.value)
    }

    @Test
    fun aDateIsOnlyForThePlanItBelongsTo() {
        val basic = BillingPeriod("Stripe", 5_000, true, productId = CommerceProducts.BASIC)
        assertEquals(true, basic.isFor(SyncedPlanTier.Basic))
        assertEquals(false, basic.isFor(SyncedPlanTier.Premium))
        assertEquals(false, BillingPeriod("Stripe", 5_000, true, productId = null).isFor(SyncedPlanTier.Basic))
    }

    @Test
    fun signingOut_clearsTheDate() = vmTest { vms ->
        val client = FakePublisherClient(PublisherClient.PortalResult.Unavailable, account = freeAccount())
        client.period = BillingPeriod("Stripe", periodEnd = 5_000, renews = true)
        val vm = vms.own(ServicesViewModel(client, MutableStateFlow(null)))
        vm.onResumed()
        advanceUntilIdle()

        client.accountState.value = null
        advanceUntilIdle()

        assertNull(vm.planPeriod.value)
    }

    private class FakePublisherClient(
        private val portalResult: PublisherClient.PortalResult,
        account: PublisherAccount? = null,
    ) : PublisherClient {
        val accountState = MutableStateFlow(account)
        var syncPlanCalls = 0
            private set
        override val account: StateFlow<PublisherAccount?> = accountState
        /** What commerce answers about the period; null = it could not be asked. */
        var period: BillingPeriod? = null
        val calls = mutableListOf<String>()
        override suspend fun syncPlan(): PublisherClient.PlanSyncResult {
            syncPlanCalls += 1
            calls += "syncPlan"
            return PublisherClient.PlanSyncResult.Unavailable
        }
        /** Completed by a test to let an ask that is under way finish. */
        var periodGate: CompletableDeferred<Unit>? = null
        override suspend fun billingPeriod(): BillingPeriod? {
            calls += "billingPeriod"
            val answer = period
            periodGate?.await()
            return answer
        }
        /** One session per sign-in, as the real client holds it. */
        var sessionToken: String? = account?.let { "session-1" }
        override fun currentSessionToken(): String? = sessionToken
        override suspend fun register(email: String, displayName: String?) =
            PublisherClient.RegisterResult.OtpSent
        override suspend fun verifyOtp(code: String) = PublisherClient.VerifyResult.Verified
        override suspend fun redeem(code: String) = PublisherClient.RedeemResult.Redeemed
        override suspend fun startCheckout(productId: String, withdrawalAcknowledged: Boolean) =
            PublisherClient.CheckoutResult.CompletedLocally
        override suspend fun openBillingPortal() = portalResult
        override suspend fun disconnect() {}
    }

    @Test
    fun anEndedSignInIsSaidSo_untilSignedInAgain() {
        val ended = EndedSignIn("b@example.com", noticeDismissed = true)
        assertEquals(true, servicesCardState(account = null, status = null, endedSignIn = ended).signInEnded)
        assertEquals(false, servicesCardState(account = null, status = null).signInEnded)
        assertEquals(false, servicesCardState(account = freeAccount(), status = null, endedSignIn = ended).signInEnded)
    }
}
