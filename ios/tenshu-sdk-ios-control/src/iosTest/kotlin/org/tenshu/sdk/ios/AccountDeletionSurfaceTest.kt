package org.tenshu.sdk.ios

import app.tenshu.control.ui.screens.services.AccountDeletionError
import app.tenshu.control.ui.screens.services.AccountDeletionStep
import app.tenshu.control.ui.screens.services.AccountDeletionUiState
import app.tenshu.control.ui.screens.services.SharedFolderExit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.tenshu.viewmodel.test.vmTest

/**
 * What the iOS bridge adds to the shared Delete account flow: the keys SwiftUI switches on, and the
 * not-connected default. The state machine itself is `AccountDeletionViewModelTest`'s.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AccountDeletionSurfaceTest {

    private val dispatcher = StandardTestDispatcher()

    @BeforeTest fun setUp() = Dispatchers.setMain(dispatcher)
    @AfterTest fun tearDown() = Dispatchers.resetMain()

    /** ⚠ Swift's `switch` has a `default:` arm, so a missing key compiles and draws an empty screen. */
    @Test
    fun everyStep_hasItsOwnKey() {
        assertEquals(
            listOf("explain", "code", "deleted"),
            AccountDeletionStep.entries.map { ControlSurface.accountDeletionStepKey(AccountDeletionUiState(step = it)) },
        )
    }

    @Test
    fun everyError_hasItsOwnKey_andOnlyAMessageCarriesText() {
        fun key(error: AccountDeletionError?) = ControlSurface.accountDeletionErrorKey(AccountDeletionUiState(error = error))
        assertNull(key(null))
        assertEquals("code", key(AccountDeletionError.InvalidCode))
        assertEquals("signIn", key(AccountDeletionError.SignInRequired))
        assertEquals("signedOut", key(AccountDeletionError.SignedOut))
        assertEquals("unavailable", key(AccountDeletionError.Unavailable))
        assertEquals("message", key(AccountDeletionError.Message("Too many attempts")))
        assertEquals(
            "Too many attempts",
            ControlSurface.accountDeletionErrorText(AccountDeletionUiState(error = AccountDeletionError.Message("Too many attempts"))),
        )
        assertNull(ControlSurface.accountDeletionErrorText(AccountDeletionUiState(error = AccountDeletionError.InvalidCode)))
    }

    @Test
    fun everySharedFolderOutcome_hasItsOwnKey() {
        assertEquals(
            listOf("left", "someNotLeft", "notChecked"),
            SharedFolderExit.entries.map {
                ControlSurface.accountDeletionSharedFoldersKey(AccountDeletionUiState(sharedFolders = it))
            },
        )
    }

    /** ⚠⚠ With no runtime installed nothing reports success: no "code sent" for a mail nobody sent. */
    @Test
    fun notConnected_sendsNoCode_andSaysSo() = vmTest(dispatcher) { vms ->
        val vm = vms.own(ControlSurface.accountDeletionViewModel())
        vm.onSendCode()
        advanceUntilIdle()
        assertEquals("explain", ControlSurface.accountDeletionStepKey(vm.uiState.value))
        assertEquals("unavailable", ControlSurface.accountDeletionErrorKey(vm.uiState.value))
    }
}
