package app.tenshu.drive.ui.screens.files

import app.tenshu.drive.data.ChangeLostModel
import app.tenshu.drive.data.NoopSyncRulesPreferences
import app.tenshu.drive.data.OfflinePreferences
import app.tenshu.drive.ui.FakeFilesRepository
import app.tenshu.drive.ui.selection.SelectionViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.cancel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.tenshu.viewmodel.test.OwnedViewModels
import org.tenshu.viewmodel.test.vmTest
import kotlinx.coroutines.test.TestScope
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * **Dismiss all** on the folded change-lost message reaches the synced per-notice record for every
 * notice it rendered (`control-central-notifications.md` §10 D1) — not only the in-memory hide, which
 * a restart forgets — and for none it did not render.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChangeLostDismissAllTest {

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private object NoOffline : OfflinePreferences {
        override fun observe() = flowOf(emptyList<String>())
        override suspend fun setOffline(paths: List<String>) = Unit
    }

    // ⚠ `ChangeLostDismissals` is process-wide, so ids are unique to this test class.
    private fun notice(n: Int) = ChangeLostModel(id = "dismiss-all-$n", fileName = "IMG_$n.HEIC", path = "/Photos/IMG_$n.HEIC")

    private fun TestScope.filesVm(vms: OwnedViewModels, repo: FakeFilesRepository) =
        vms.own(FilesScreenViewModel(repo, vms.own(SelectionViewModel(repo, NoOffline, NoopSyncRulesPreferences)), "/"))

    @Test
    fun dismissAll_reachesTheRepositoryForEveryRenderedId_andANewerNoticeSurvives() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val repo = FakeFilesRepository()
        repo.changesLostFlow.value = (12 downTo 1).map(::notice)
        val vm = filesVm(vms, repo)
        backgroundScope.launch { vm.changeLost.collect {} }
        advanceUntilIdle()

        val rendered = vm.changeLost.value!!
        assertEquals(12, rendered.ids.size)

        // A notice lands between render and tap.
        repo.changesLostFlow.value = listOf(notice(13)) + repo.changesLostFlow.value
        vm.dismissChangeLost(rendered.ids)
        advanceUntilIdle()

        assertEquals(rendered.ids, repo.dismissedChangeLost, "every rendered id, through the synced record")
        assertEquals(listOf(notice(13).id), vm.changeLost.value?.ids, "the unrendered notice is still shown")
    }

    @Test
    fun dismissAll_stillReachesTheRepositoryForEveryId_whenTheScreenIsLeftMidLoop() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val repo = FakeFilesRepository().apply { dismissChangeLostDelayMs = 100 }
        repo.changesLostFlow.value = (32 downTo 21).map(::notice)
        val vm = filesVm(vms, repo)
        backgroundScope.launch { vm.changeLost.collect {} }
        advanceUntilIdle()
        val rendered = vm.changeLost.value!!

        vm.dismissChangeLost(rendered.ids)
        advanceTimeBy(250) // two writes in, ten to go
        vm.viewModelScope.cancel() // the screen is left
        advanceUntilIdle()

        assertEquals(rendered.ids, repo.dismissedChangeLost, "the writes outlive the screen")
    }
}
