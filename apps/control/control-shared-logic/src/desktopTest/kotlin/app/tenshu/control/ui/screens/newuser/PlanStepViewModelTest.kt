package app.tenshu.control.ui.screens.newuser

import app.tenshu.control.data.BillingRail
import app.tenshu.control.data.MockPublisherClient
import app.tenshu.control.data.PublisherAccount
import app.tenshu.control.data.PublisherClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.viewmodel.test.vmTest
import kotlin.test.assertEquals

/** The plan step asks for the account first, then offers only what that account may still buy. */
@OptIn(ExperimentalCoroutinesApi::class)
class PlanStepViewModelTest {

    @Before
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private val free = "tenshu.drive.free"
    private val basic = "tenshu.drive.basic"
    private val premium = "tenshu.drive.premium"

    private class Commerce(signedIn: Boolean) : PublisherClient by MockPublisherClient(InMemorySecureStorageDelegate()) {
        val accountState = MutableStateFlow(if (signedIn) anAccount() else null)
        override val account: StateFlow<PublisherAccount?> = accountState
        var answer: PublisherClient.BillingResult = PublisherClient.BillingResult.Unavailable
        val asked = mutableListOf<BillingRail>()
        override suspend fun billing(rail: BillingRail): PublisherClient.BillingResult {
            asked += rail
            return answer
        }

        fun holds(productId: String?, vararg offers: String) {
            answer = PublisherClient.BillingResult.Ready("acc-1", productId, null, null, offers.toList(), null)
        }
    }

    @Test
    fun nobodySignedIn_isAskedForTheAccount_andCommerceIsNotAsked() = vmTest { vms ->
        val commerce = Commerce(signedIn = false)
        val vm = vms.own(PlanStepViewModel(commerce, BillingRail.STRIPE))
        advanceUntilIdle()

        assertEquals(PlanStepState.SignedOut, vm.state.value)
        assertEquals(emptyList(), commerce.asked)
    }

    @Test
    fun signingIn_showsWhatTheNewAccountMayBuy_besideItsFreePlan() = vmTest { vms ->
        val commerce = Commerce(signedIn = false)
        val vm = vms.own(PlanStepViewModel(commerce, BillingRail.GOOGLE_PLAY))
        advanceUntilIdle()

        commerce.holds(free, basic, premium)
        commerce.accountState.value = anAccount()
        advanceUntilIdle()

        assertEquals(PlanStepState.Offers(free, listOf(basic, premium)), vm.state.value)
        assertEquals(listOf(BillingRail.GOOGLE_PLAY), commerce.asked)
    }

    @Test
    fun anAccountOnBasic_isOfferedOnlyTheUpgrade() = vmTest { vms ->
        val commerce = Commerce(signedIn = true).apply { holds(basic, premium) }
        val vm = vms.own(PlanStepViewModel(commerce, BillingRail.STRIPE))
        advanceUntilIdle()

        assertEquals(PlanStepState.Offers(basic, listOf(premium)), vm.state.value)
    }

    @Test
    fun anAccountWithNothingToBuy_isNotAsked() = vmTest { vms ->
        val commerce = Commerce(signedIn = true).apply { holds(premium) }
        val vm = vms.own(PlanStepViewModel(commerce, BillingRail.STRIPE))
        advanceUntilIdle()

        assertEquals(PlanStepState.Settled, vm.state.value)
    }

    @Test
    fun aPlanThatChangedWhileTheStepWasUp_passesIt() = vmTest { vms ->
        val commerce = Commerce(signedIn = true).apply { holds(free, basic, premium) }
        val vm = vms.own(PlanStepViewModel(commerce, BillingRail.STRIPE))
        advanceUntilIdle()

        commerce.holds(basic, premium) // bought Basic on the checkout pushed over the step
        vm.onResumed()
        advanceUntilIdle()

        assertEquals(PlanStepState.Settled, vm.state.value)
    }

    @Test
    fun comingBackHavingBoughtNothing_showsTheSameOffers() = vmTest { vms ->
        val commerce = Commerce(signedIn = true).apply { holds(free, basic, premium) }
        val vm = vms.own(PlanStepViewModel(commerce, BillingRail.STRIPE))
        advanceUntilIdle()

        vm.onResumed()
        advanceUntilIdle()

        assertEquals(PlanStepState.Offers(free, listOf(basic, premium)), vm.state.value)
    }

    @Test
    fun aCommerceThatCannotBeAsked_passesTheStep_ratherThanStrandingIt() = vmTest { vms ->
        val commerce = Commerce(signedIn = true).apply { answer = PublisherClient.BillingResult.Error("unreachable") }
        val vm = vms.own(PlanStepViewModel(commerce, BillingRail.STRIPE))
        advanceUntilIdle()

        assertEquals(PlanStepState.Settled, vm.state.value)
    }

    @Test
    fun aSessionCommerceNoLongerKnows_isAskedToSignInAgain() = vmTest { vms ->
        val commerce = Commerce(signedIn = true).apply { answer = PublisherClient.BillingResult.SignInRequired }
        val vm = vms.own(PlanStepViewModel(commerce, BillingRail.STRIPE))
        advanceUntilIdle()

        assertEquals(PlanStepState.SignedOut, vm.state.value)
    }
}

private fun anAccount() = PublisherAccount(
    plan = PublisherAccount.Plan.Free,
    identityMethod = PublisherAccount.IdentityMethod.Email("a@b.c"),
    displayName = null,
)
