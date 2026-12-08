package app.tenshu.drive.ui

import app.tenshu.drive.data.NoopSyncRulesPreferences
import app.tenshu.drive.data.OfflinePreferences
import app.tenshu.drive.ui.common.details.FileActionsViewModel
import app.tenshu.drive.ui.selection.SelectionViewModel
import app.tenshu.ingest.backup.BackupDestination
import org.tenshu.viewmodel.test.OwnedViewModels
import org.tenshu.viewmodel.test.vmTest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Every Compose delete asks first: Drive has no trash and no undo, so without the dialog one
 * mis-tap on a folder takes the whole tree.
 *
 * ⚠ As with the backup warning, the load-bearing assertion is that **nothing is deleted** while
 * the confirmation is pending: a dialog drawn over a delete that already ran looks the same in a
 * screenshot. Every case asserts on `deleteFileCalls`, not only on the state.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DeleteConfirmationViewModelTest {

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private object NoopOfflinePreferences : OfflinePreferences {
        override fun observe(): Flow<List<String>> = flowOf(emptyList())
        override suspend fun setOffline(paths: List<String>) = Unit
    }

    private fun OwnedViewModels.actions(repo: FakeFilesRepository, path: String, isFolder: Boolean) =
        own(FileActionsViewModel(repo, NoopOfflinePreferences, NoopSyncRulesPreferences, path, isFolder))

    private fun OwnedViewModels.selection(repo: FakeFilesRepository) =
        own(SelectionViewModel(repo, NoopOfflinePreferences, NoopSyncRulesPreferences))

    // --- Single item: the file-actions sheet -------------------------------------------------

    @Test
    fun requestingAFileDeleteAsksAndDeletesNothingYet() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val repo = FakeFilesRepository()
        val vm = vms.actions(repo, "/Documents/report.pdf", isFolder = false)
        advanceUntilIdle()

        vm.onDeleteRequested()
        advanceUntilIdle()

        val pending = assertNotNull(vm.uiState.value.deleteConfirmation)
        assertEquals(listOf("/Documents/report.pdf"), pending.paths)
        assertEquals("report.pdf", pending.singleName, "The dialog names what goes")
        assertEquals(0, pending.folderCount)
        assertNull(vm.uiState.value.backupDeleteWarning)
        assertTrue(repo.deleteFileCalls.isEmpty(), "Nothing may be deleted while the dialog is up")
    }

    @Test
    fun requestingAFolderDeleteMarksItAFolder() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val repo = FakeFilesRepository()
        val vm = vms.actions(repo, "/Projects", isFolder = true)
        advanceUntilIdle()

        vm.onDeleteRequested()
        advanceUntilIdle()

        assertEquals(
            1,
            vm.uiState.value.deleteConfirmation?.folderCount,
            "A folder takes its contents with it, and the copy has to say so",
        )
        assertTrue(repo.deleteFileCalls.isEmpty())
    }

    @Test
    fun confirmingASingleDeleteRunsItOnceAndClears() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val repo = FakeFilesRepository()
        val vm = vms.actions(repo, "/Projects", isFolder = true)
        advanceUntilIdle()

        vm.onDeleteRequested()
        vm.onDeleteConfirmed()
        vm.onDeleteConfirmed() // a double tap must not delete twice
        advanceUntilIdle()

        assertEquals(listOf("/Projects"), repo.deleteFileCalls)
        assertNull(vm.uiState.value.deleteConfirmation)
    }

    @Test
    fun dismissingASingleDeleteDeletesNothing() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val repo = FakeFilesRepository()
        val vm = vms.actions(repo, "/Projects", isFolder = true)
        advanceUntilIdle()

        vm.onDeleteRequested()
        vm.onDeleteDismissed()
        advanceUntilIdle()

        assertTrue(repo.deleteFileCalls.isEmpty(), "Cancel must mean cancel")
        assertNull(vm.uiState.value.deleteConfirmation)
    }

    @Test
    fun confirmingWithNothingPendingDeletesNothing() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val repo = FakeFilesRepository()
        val vm = vms.actions(repo, "/Documents/report.pdf", isFolder = false)
        advanceUntilIdle()

        vm.onDeleteConfirmed()
        advanceUntilIdle()

        assertTrue(repo.deleteFileCalls.isEmpty())
    }

    @Test
    fun aBackupDestinationGetsTheBackupWarningInsteadOfASecondDialog() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val repo = FakeFilesRepository()
        val vm = vms.actions(repo, "/Backup/Pixel 9/Camera", isFolder = true)
        advanceUntilIdle()

        vm.onDeleteRequested()
        advanceUntilIdle()

        assertEquals(
            BackupDestination.Bucket(deviceLabel = "Pixel 9", bucketLabel = "Camera"),
            vm.uiState.value.backupDeleteWarning,
        )
        assertNull(
            vm.uiState.value.deleteConfirmation,
            "The backup warning is the confirmation; two dialogs in a row get clicked through",
        )
        assertTrue(repo.deleteFileCalls.isEmpty())

        vm.onBackupDeleteConfirmed()
        advanceUntilIdle()
        assertEquals(listOf("/Backup/Pixel 9/Camera"), repo.deleteFileCalls)
    }

    // --- Multi-select ------------------------------------------------------------------------

    @Test
    fun deletingASelectionAsksAndKeepsTheSelection() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val repo = FakeFilesRepository()
        val vm = vms.selection(repo)
        advanceUntilIdle()
        vm.toggleSelection("/a.txt")
        vm.toggleSelection("/b.txt")
        vm.toggleSelection("/Projects", isFolder = true)

        vm.onDeleteClicked()
        advanceUntilIdle()

        val pending = assertNotNull(vm.deleteConfirmation.value)
        assertEquals(3, pending.count, "The dialog says how many go")
        assertNull(pending.singleName)
        assertEquals(1, pending.folderCount)
        assertTrue(pending.backupDestinations.isEmpty())
        assertTrue(repo.deleteFileCalls.isEmpty(), "Nothing may be deleted while the dialog is up")
        assertEquals(setOf("/a.txt", "/b.txt", "/Projects"), vm.selectedPaths.value)
    }

    @Test
    fun confirmingASelectionDeletesItAllAndClearsTheSelection() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val repo = FakeFilesRepository()
        val vm = vms.selection(repo)
        advanceUntilIdle()
        vm.toggleSelection("/a.txt")
        vm.toggleSelection("/Projects", isFolder = true)

        vm.onDeleteClicked()
        vm.onDeleteConfirmed()
        vm.onDeleteConfirmed()
        advanceUntilIdle()

        assertEquals(setOf("/a.txt", "/Projects"), repo.deleteFileCalls.toSet())
        assertEquals(2, repo.deleteFileCalls.size, "A double tap must not delete twice")
        assertNull(vm.deleteConfirmation.value)
        assertTrue(vm.selectedPaths.value.isEmpty())
    }

    @Test
    fun dismissingASelectionDeleteDeletesNothingAndKeepsTheSelection() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val repo = FakeFilesRepository()
        val vm = vms.selection(repo)
        advanceUntilIdle()
        vm.toggleSelection("/a.txt")

        vm.onDeleteClicked()
        vm.onDeleteDismissed()
        advanceUntilIdle()

        assertTrue(repo.deleteFileCalls.isEmpty(), "Cancel must mean cancel")
        assertNull(vm.deleteConfirmation.value)
        assertEquals(setOf("/a.txt"), vm.selectedPaths.value)
    }

    @Test
    fun confirmingDeletesWhatTheDialogNamedNotTheCurrentSelection() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val repo = FakeFilesRepository()
        val vm = vms.selection(repo)
        advanceUntilIdle()
        vm.toggleSelection("/a.txt")

        vm.onDeleteClicked()
        vm.toggleSelection("/b.txt")
        vm.onDeleteConfirmed()
        advanceUntilIdle()

        assertEquals(listOf("/a.txt"), repo.deleteFileCalls)
    }

    @Test
    fun aBackupDestinationInTheSelectionIsNamedForTheDialog() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val repo = FakeFilesRepository()
        val vm = vms.selection(repo)
        advanceUntilIdle()
        vm.toggleSelection("/Backup/Pixel 9/Camera", isFolder = true)

        vm.onDeleteClicked()
        advanceUntilIdle()

        assertEquals(
            listOf(BackupDestination.Bucket(deviceLabel = "Pixel 9", bucketLabel = "Camera")),
            vm.deleteConfirmation.value?.backupDestinations,
        )
        assertTrue(repo.deleteFileCalls.isEmpty())
    }

    @Test
    fun anEmptySelectionAsksNothing() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val vm = vms.selection(FakeFilesRepository())
        advanceUntilIdle()

        vm.onDeleteClicked()

        assertNull(vm.deleteConfirmation.value)
    }
}
