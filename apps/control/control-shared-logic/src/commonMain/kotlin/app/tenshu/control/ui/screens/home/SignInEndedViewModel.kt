package app.tenshu.control.ui.screens.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.tenshu.control.data.EndedSignIn
import app.tenshu.control.data.PublisherClient
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * The "sign in again" notice on Control's home: shown while commerce no longer accepts this device's
 * sign-in ([PublisherClient.endedSignIn]), until the user signs in again or dismisses it.
 *
 * ⚠ It has to come to the user. The refusal reaches a background request, and without a sign-in the
 * realm's signed plan is not renewed: a paid plan falls back to the free limit within days.
 *
 * The navigation lives with the host (`App.kt`, iOS Home), like [QuotaSoftLimitViewModel]'s.
 */
class SignInEndedViewModel(
    private val publisherClient: PublisherClient,
) : ViewModel() {

    val uiState: StateFlow<SignInEndedUiState> = publisherClient.endedSignIn
        .map { it.toUiState() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, publisherClient.endedSignIn.value.toUiState())

    fun onDismiss() {
        viewModelScope.launch { publisherClient.dismissEndedSignInNotice() }
    }

    private fun EndedSignIn?.toUiState() =
        SignInEndedUiState(visible = this != null && !noticeDismissed, email = this?.email.orEmpty())
}

data class SignInEndedUiState(
    val visible: Boolean,
    /** The account to sign in with again; another address would open another account. */
    val email: String,
)
