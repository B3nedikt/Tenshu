package app.tenshu.drive.ui.shared

import app.tenshu.drive.data.RepositoryError
import app.tenshu.drive.data.RepositoryResult
import app.tenshu.drive.ui.FakeContactsRepository
import app.tenshu.drive.ui.FakeFilesRepository
import app.tenshu.drive.ui.FakeMembershipRepository
import app.tenshu.drive.ui.screens.shared.SharedScreenViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import app.tenshu.error.ErrorCopyKey
import org.tenshu.viewmodel.test.vmTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A revoke the relay did not confirm leaves a link that still opens, so the screen says so. */
@OptIn(ExperimentalCoroutinesApi::class)
class SharedScreenRevokeTest {

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun aFailedRevokeIsSaid_untilOneWorks() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val files = FakeFilesRepository()
        val vm = vms.own(SharedScreenViewModel(files, FakeContactsRepository(), FakeMembershipRepository()))
        advanceUntilIdle()

        files.revokeResult = RepositoryResult.Error(RepositoryError.Unknown(ErrorCopyKey("error_generic")))
        vm.onRevokeShareClicked("link")
        advanceUntilIdle()
        assertTrue(vm.uiState.value.revokeFailed)

        files.revokeResult = RepositoryResult.Success(Unit)
        vm.onRevokeShareClicked("link")
        advanceUntilIdle()
        assertFalse(vm.uiState.value.revokeFailed)
    }
}
