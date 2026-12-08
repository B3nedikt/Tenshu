package app.tenshu.drive.ui.shared

import app.tenshu.drive.data.EndedShareModel
import app.tenshu.drive.data.EndedSharesMonitor
import app.tenshu.drive.data.RepositoryResult
import app.tenshu.drive.data.SharedFileStore
import app.tenshu.drive.data.SharedFileWriter
import app.tenshu.drive.ui.FakeContactsRepository
import app.tenshu.drive.ui.FakeFilesRepository
import app.tenshu.drive.ui.FakeMembershipRepository
import app.tenshu.drive.ui.screens.shared.SharedScreenViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.setMain
import org.tenshu.viewmodel.test.vmTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** The notice a member sees when access to a folder ended (`shared-realm-lifecycle.md` §5.4). */
@OptIn(ExperimentalCoroutinesApi::class)
class SharedScreenEndedShareTest {

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private object NoFiles : SharedFileStore {
        override fun create(fileName: String, realmId: String): SharedFileWriter? = null
        override fun delete(path: String) = Unit
        override fun deleteRealm(realmId: String, createdBefore: Long) = Unit
    }

    /** ⚠ The notice says the copy was removed, so a cleanup still running shows none. */
    @Test
    fun theNoticeWaitsForTheCleanup_andCanBeDismissed() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val running = EndedShareModel("r1", "Trip", cleanedUp = false)
        val membership = FakeMembershipRepository(endedResult = RepositoryResult.Success(listOf(running)))
        val monitor = EndedSharesMonitor(membership, NoFiles, intervalMs = 1_000L, scope = backgroundScope)
        val vm = vms.own(SharedScreenViewModel(FakeFilesRepository(), FakeContactsRepository(), membership, monitor))
        advanceTimeBy(1)
        runCurrent()
        assertEquals(emptyList(), vm.uiState.value.endedShares)

        val finished = running.copy(cleanedUp = true)
        membership.endedResult = RepositoryResult.Success(listOf(finished))
        advanceTimeBy(1_001)
        runCurrent()
        assertEquals(listOf(finished), vm.uiState.value.endedShares)

        vm.onEndedShareDismissed("r1")
        runCurrent()
        assertEquals(listOf("r1"), membership.dismissedEndedShares)
        assertEquals(emptyList(), vm.uiState.value.endedShares)
    }
}
