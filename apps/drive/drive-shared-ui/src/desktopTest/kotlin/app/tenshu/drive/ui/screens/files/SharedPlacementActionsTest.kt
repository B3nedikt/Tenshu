package app.tenshu.drive.ui.screens.files

import app.tenshu.drive.data.DriveErrorKeys
import app.tenshu.drive.data.FileIcon
import app.tenshu.drive.data.FileModel
import app.tenshu.drive.data.NoopSyncRulesPreferences
import app.tenshu.drive.data.OfflinePreferences
import app.tenshu.drive.data.PlacementRefusal
import app.tenshu.drive.data.RepositoryError
import app.tenshu.drive.data.RepositoryResult
import app.tenshu.drive.data.SharedFolderModel
import app.tenshu.drive.ui.FakeFilesRepository
import app.tenshu.drive.ui.common.rename.RenameFileDialogViewModel
import app.tenshu.drive.ui.screens.movepicker.MovePickerViewModel
import app.tenshu.drive.ui.selection.SelectionViewModel
import app.tenshu.error.ErrorCopyKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.tenshu.viewmodel.test.vmTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `drive-shared-placements.md` §4.5: a folder shared with this user that they put in Files is renamed, moved and
 * removed there like a folder, and each of those changes only their placement, never the share.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SharedPlacementActionsTest {

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private val trip = SharedFolderModel("r1", "Trip", "/")

    private object NoOffline : OfflinePreferences {
        override fun observe() = flowOf(emptyList<String>())
        override suspend fun setOffline(paths: List<String>) = Unit
    }

    private fun TestScope.filesVm(vms: org.tenshu.viewmodel.test.OwnedViewModels, repo: FakeFilesRepository) =
        vms.own(FilesScreenViewModel(repo, vms.own(SelectionViewModel(repo, NoOffline, NoopSyncRulesPreferences)), "/"))

    @Test
    fun rename_placesItAgainAtTheSameParentUnderTheNewName() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val repo = FakeFilesRepository().apply { memberPlacementsResult = listOf(trip) }
        val vm = filesVm(vms, repo)
        vm.refreshSharedPlacements()
        advanceUntilIdle()

        vm.onRenamePlacement(trip)
        vm.onPlacementNameChanged("Holiday")
        vm.onConfirmPlacementRename()
        advanceUntilIdle()

        assertEquals(listOf(FakeFilesRepository.PlaceCall("r1", "/", "Holiday")), repo.placeCalls)
        assertNull(vm.placementRename.value, "a committed rename closes the dialog")
        assertEquals(listOf("Holiday"), vm.sharedPlacements.value.map { it.name })
    }

    @Test
    fun rename_toATakenName_saysSo_andPlacesNothing() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val repo = FakeFilesRepository().apply {
            memberPlacementsResult = listOf(trip, SharedFolderModel("r2", "Work", "/"))
            filesByFolder = mapOf("/" to listOf(FileModel.Folder("/Photos", "Photos", "", FileIcon.Folder)))
        }
        val vm = filesVm(vms, repo)

        vm.onRenamePlacement(trip)
        vm.onPlacementNameChanged("Photos")
        vm.onConfirmPlacementRename()
        advanceUntilIdle()
        assertEquals(RenameFileDialogViewModel.ERROR_ALREADY_EXISTS, vm.placementRename.value?.state?.errorMessage)

        vm.onPlacementNameChanged("Work")
        vm.onConfirmPlacementRename()
        advanceUntilIdle()
        assertEquals(RenameFileDialogViewModel.ERROR_ALREADY_EXISTS, vm.placementRename.value?.state?.errorMessage)
        assertTrue(repo.placeCalls.isEmpty())
    }

    @Test
    fun rename_refusesASeparatorAndAnUnchangedName() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val vm = filesVm(vms, FakeFilesRepository())

        vm.onRenamePlacement(trip)
        assertEquals(false, vm.placementRename.value?.state?.canRename, "unchanged")
        vm.onPlacementNameChanged("a/b")
        assertEquals(RenameFileDialogViewModel.ERROR_NAME_HAS_SEPARATOR, vm.placementRename.value?.state?.errorMessage)
        assertEquals(false, vm.placementRename.value?.state?.canRename)
    }

    @Test
    fun aFileAtADeletedFoldersPath_isNoParent_soTheOrphanStaysAtTheTopLevel() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val orphan = SharedFolderModel("r3", "Old", "/Work")
        val repo = FakeFilesRepository().apply {
            memberPlacementsResult = listOf(orphan)
            filesByFolder = mapOf("/" to listOf(FileModel.File("/Work", "Work", "", FileIcon.Image)))
        }
        val vm = filesVm(vms, repo)
        vm.refreshSharedPlacements()
        advanceUntilIdle()

        assertEquals(listOf("r3"), vm.sharedPlacements.value.map { it.sharedRealmId })
    }

    @Test
    fun remove_takesItOutOfThisFolder() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val repo = FakeFilesRepository().apply { memberPlacementsResult = listOf(trip) }
        val vm = filesVm(vms, repo)
        vm.refreshSharedPlacements()
        advanceUntilIdle()
        assertEquals(1, vm.sharedPlacements.value.size)

        vm.onRemovePlacement(trip)
        advanceUntilIdle()
        assertEquals(listOf("r1"), repo.removedPlacements)
        assertTrue(vm.sharedPlacements.value.isEmpty())
    }

    @Test
    fun aFailedRemove_saysWhy_andKeepsTheRow() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val unsupported = ErrorCopyKey("error_unsupported_operation")
        val repo = FakeFilesRepository().apply {
            memberPlacementsResult = listOf(trip)
            placeResult = RepositoryResult.Error(RepositoryError.Unknown(unsupported))
        }
        val vm = filesVm(vms, repo)
        vm.refreshSharedPlacements()
        advanceUntilIdle()

        vm.onRemovePlacement(trip)
        advanceUntilIdle()
        assertEquals(unsupported.value, vm.placementError.value)
        assertEquals(1, vm.sharedPlacements.value.size)
    }

    @Test
    fun theMovePicker_movesAPlacementByItsRealm_neverByMoveFile() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val repo = FakeFilesRepository().apply { memberPlacementsResult = listOf(trip) }
        val vm = vms.own(MovePickerViewModel(repo, listOf("/Trip"), "/Archive", placementRealmId = "r1"))

        vm.move()
        advanceUntilIdle()

        assertEquals(listOf(FakeFilesRepository.PlaceCall("r1", "/Archive", "Trip")), repo.placeCalls)
        assertTrue(repo.moveCalls.isEmpty(), "there is no personal file at a placement's path")
        assertTrue(vm.uiState.value.moved)
        assertNull(vm.uiState.value.movedBatch, "a placement move offers no undo")
    }

    @Test
    fun theMovePicker_aPlacementMovedOntoATakenName_saysItExists() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val repo = FakeFilesRepository().apply {
            memberPlacementsResult = listOf(trip)
            filesByFolder = mapOf("/Archive" to listOf(FileModel.Folder("/Archive/Trip", "Trip", "", FileIcon.Folder)))
        }
        val vm = vms.own(MovePickerViewModel(repo, listOf("/Trip"), "/Archive", placementRealmId = "r1"))

        vm.move()
        advanceUntilIdle()
        assertTrue(repo.placeCalls.isEmpty())
        assertEquals(MovePickerViewModel.ERROR_ALREADY_EXISTS, vm.uiState.value.errorMessage)
    }

    @Test
    fun remove_tappedTwice_sendsOneRemove() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val repo = FakeFilesRepository().apply { memberPlacementsResult = listOf(trip) }
        val vm = filesVm(vms, repo)

        vm.onRemovePlacement(trip)
        vm.onRemovePlacement(trip)
        advanceUntilIdle()
        assertEquals(listOf("r1"), repo.removedPlacements)
        assertNull(vm.placementError.value)
    }

    @Test
    fun theMovePicker_aRefusedPlacementMove_staysOpenWithTheError() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val repo = FakeFilesRepository().apply {
            placeResult = RepositoryResult.Error(RepositoryError.Unknown(ErrorCopyKey.UNEXPECTED))
        }
        val vm = vms.own(MovePickerViewModel(repo, listOf("/Trip"), "/Archive", placementRealmId = "r1"))

        vm.move()
        advanceUntilIdle()
        assertEquals(false, vm.uiState.value.moved)
        assertEquals(MovePickerViewModel.ERROR_FAILED, vm.uiState.value.errorMessage)
    }

    @Test
    fun theMovePicker_eachRefusalSaysWhy() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val expected = mapOf(
            PlacementRefusal.TRASH to MovePickerViewModel.ERROR_PLACEMENT_TRASH,
            PlacementRefusal.INSIDE_SHARE to MovePickerViewModel.ERROR_PLACEMENT_INSIDE_SHARE,
            PlacementRefusal.PARENT_GONE to MovePickerViewModel.ERROR_PLACEMENT_PARENT_GONE,
            PlacementRefusal.ENDED to MovePickerViewModel.ERROR_PLACEMENT_ENDED,
        )
        expected.forEach { (reason, token) ->
            val repo = FakeFilesRepository().apply {
                placeResult = RepositoryResult.Error(RepositoryError.PlacementRefused(reason))
            }
            val vm = vms.own(MovePickerViewModel(repo, listOf("/Trip"), "/Archive", placementRealmId = "r1"))
            vm.move()
            advanceUntilIdle()
            assertEquals(token, vm.uiState.value.errorMessage, "$reason")
        }
    }

    @Test
    fun rename_refusedBecauseTheShareEnded_closesTheDialog_andTheRowSaysWhy() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val repo = FakeFilesRepository().apply {
            memberPlacementsResult = listOf(trip)
            placeResult = RepositoryResult.Error(RepositoryError.PlacementRefused(PlacementRefusal.ENDED))
        }
        val vm = filesVm(vms, repo)
        vm.onRenamePlacement(trip)
        vm.onPlacementNameChanged("Holiday")
        vm.onConfirmPlacementRename()
        advanceUntilIdle()
        assertNull(vm.placementRename.value)
        assertEquals(DriveErrorKeys.PLACEMENT_ENDED.value, vm.placementError.value)
    }

    @Test
    fun rename_aNameControlFindsTaken_saysItExists_inTheDialog() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val repo = FakeFilesRepository().apply {
            memberPlacementsResult = listOf(trip)
            placeResult = RepositoryResult.Error(RepositoryError.AlreadyExists)
        }
        val vm = filesVm(vms, repo)
        vm.onRenamePlacement(trip)
        vm.onPlacementNameChanged("Holiday")
        vm.onConfirmPlacementRename()
        advanceUntilIdle()
        assertEquals(RenameFileDialogViewModel.ERROR_ALREADY_EXISTS, vm.placementRename.value?.state?.errorMessage)
        assertNull(vm.placementError.value)
    }

    @Test
    fun theFoldersThisAccountShares_areKnownByPath_withThePlacements() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val repo = FakeFilesRepository(
            sharedFoldersResult = listOf(SharedFolderModel("o1", "Holiday", "/Travel"), SharedFolderModel("o2", "Work", "/")),
        )
        val vm = filesVm(vms, repo)
        assertTrue(vm.ownerSharedPaths.value.isEmpty())
        vm.refreshSharedPlacements()
        advanceUntilIdle()
        assertEquals(setOf("/Travel/Holiday", "/Work"), vm.ownerSharedPaths.value)
        // A read that fails keeps the last answer: the badge does not flicker off.
        repo.sharedFoldersFailures = 1
        vm.refreshSharedPlacements()
        advanceUntilIdle()
        assertEquals(setOf("/Travel/Holiday", "/Work"), vm.ownerSharedPaths.value)
    }
}
