package app.tenshu.control.ui.screens.home

import app.tenshu.control.data.EndedSignIn
import app.tenshu.control.data.MockPublisherClient
import app.tenshu.control.data.PublisherClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Home's "sign in again" notice follows the account client: from a refusal until dismissed or signed in again. */
@OptIn(ExperimentalCoroutinesApi::class)
class SignInEndedViewModelTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() = Dispatchers.setMain(testDispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    private class FakeClient(
        override val endedSignIn: MutableStateFlow<EndedSignIn?> = MutableStateFlow(null),
    ) : PublisherClient by MockPublisherClient(InMemorySecureStorageDelegate()) {
        override suspend fun dismissEndedSignInNotice() {
            endedSignIn.value = endedSignIn.value?.copy(noticeDismissed = true)
        }
    }

    @Test
    fun shownOnceTheSignInIsRefused_namingTheAccount_untilDismissed() = vmTest(testDispatcher) { vms ->
        val client = FakeClient()
        val vm = vms.own(SignInEndedViewModel(client))
        advanceUntilIdle()
        assertFalse(vm.uiState.value.visible, "signed in")

        client.endedSignIn.value = EndedSignIn("ada@example.com")
        advanceUntilIdle()
        assertEquals(SignInEndedUiState(visible = true, email = "ada@example.com"), vm.uiState.value)

        vm.onDismiss()
        advanceUntilIdle()
        assertFalse(vm.uiState.value.visible)

        client.endedSignIn.value = EndedSignIn("ada@example.com")
        advanceUntilIdle()
        assertTrue(vm.uiState.value.visible, "a later refusal is a new one")
        client.endedSignIn.value = null
        advanceUntilIdle()
        assertFalse(vm.uiState.value.visible, "signed in again")
    }

    @Test
    fun neverShownWhereThereWasNoSignIn() = vmTest(testDispatcher) { vms ->
        val vm = vms.own(SignInEndedViewModel(MockPublisherClient(InMemorySecureStorageDelegate())))
        advanceUntilIdle()
        assertFalse(vm.uiState.value.visible)
    }
}
