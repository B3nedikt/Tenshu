package app.tenshu.control.ui.screens.shares

import app.tenshu.control.data.MockShareManager
import app.tenshu.control.data.ShareManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.tenshu.viewmodel.test.vmTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** A revoke that did not go through leaves a link that still opens, so the screen says so. */
@OptIn(ExperimentalCoroutinesApi::class)
class SharesViewModelRevokeTest {

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun aRefusedOrThrownRevokeIsSaid_untilOneWorks() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        var answer: () -> Boolean = { false }
        val manager = object : ShareManager by MockShareManager() {
            override suspend fun revoke(shareId: String): Boolean = answer()
        }
        val vm = vms.own(SharesViewModel(manager))

        suspend fun revoke(): Boolean {
            vm.onRevokeClicked("link")
            vm.onRevokeConfirmed()
            testScheduler.advanceUntilIdle()
            return !vm.uiState.value.revokeFailed
        }

        assertEquals(false, revoke(), "refused")
        answer = { true }
        assertEquals(true, revoke(), "done")
        answer = { throw IllegalStateException("not connected") }
        assertEquals(false, revoke(), "thrown")
    }
}
