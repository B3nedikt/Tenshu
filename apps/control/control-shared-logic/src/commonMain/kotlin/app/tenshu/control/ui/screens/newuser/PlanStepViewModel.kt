package app.tenshu.control.ui.screens.newuser

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.tenshu.control.data.BillingRail
import app.tenshu.control.data.PublisherClient
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** What onboarding's plan step shows (`onboarding-low-friction.md`, Screen 4.1b). */
sealed interface PlanStepState {
    /** Commerce is being asked what this account may buy. */
    data object Loading : PlanStepState

    /** Nobody is signed in: the step asks for the account first, since only an account has a plan. */
    data object SignedOut : PlanStepState

    /** The account's plan (null without one) and what it may buy on this build, lowest first. Never empty. */
    data class Offers(val currentProductId: String?, val offers: List<String>) : PlanStepState

    /** Nothing left to choose here: the step is passed. */
    data object Settled : PlanStepState
}

/**
 * Decides what the plan step shows, from the account outwards: the account comes first, and the plans shown are
 * the ones commerce says that account may still buy. So an account on Basic is offered Premium alone, and one on
 * the highest plan is not asked at all.
 *
 * ⚠ The step is passed, never stuck: a plan that changed while it was up (a purchase or a code, each on a screen
 * pushed over this one), an account with nothing to buy, and a commerce that cannot be asked all end in
 * [PlanStepState.Settled].
 */
class PlanStepViewModel(
    private val publisherClient: PublisherClient,
    private val rail: BillingRail,
) : ViewModel() {

    private val _state = MutableStateFlow<PlanStepState>(PlanStepState.Loading)
    val state: StateFlow<PlanStepState> = _state.asStateFlow()

    private val loading = Mutex()

    /** The plan the offers were first shown beside; a different one later means the user has chosen. */
    private var shownBeside: Shown? = null

    private class Shown(val productId: String?)

    /** The step is in front again, after a screen pushed over it was left. */
    fun onResumed() {
        viewModelScope.launch { load() }
    }

    private suspend fun load() = loading.withLock {
        if (_state.value == PlanStepState.Settled) return@withLock
        if (publisherClient.account.value == null) {
            _state.value = PlanStepState.SignedOut
            return@withLock
        }
        _state.value = when (val billing = publisherClient.billing(rail)) {
            is PublisherClient.BillingResult.Ready -> {
                val shown = shownBeside
                when {
                    shown != null && shown.productId != billing.productId -> PlanStepState.Settled
                    billing.offers.isEmpty() -> PlanStepState.Settled
                    else -> {
                        shownBeside = Shown(billing.productId)
                        PlanStepState.Offers(billing.productId, billing.offers)
                    }
                }
            }
            PublisherClient.BillingResult.SignInRequired -> PlanStepState.SignedOut
            PublisherClient.BillingResult.Unavailable, is PublisherClient.BillingResult.Error -> PlanStepState.Settled
        }
    }

    // ⚠ Last in the class on purpose: on Kotlin/Native `viewModelScope` is `Main.immediate`, so a launch in an
    // `init` above the fields it reads runs before they are assigned.
    init {
        viewModelScope.launch {
            publisherClient.account.map { it != null }.distinctUntilChanged().collect { load() }
        }
    }
}
