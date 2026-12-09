package app.tenshu.drive.ui.shared

import app.tenshu.drive.data.InboundSharedRealm
import app.tenshu.drive.data.RepositoryError
import app.tenshu.drive.data.RepositoryResult
import app.tenshu.drive.data.SharedFolderModel
import app.tenshu.drive.ui.FakeContactsRepository
import app.tenshu.drive.ui.FakeFilesRepository
import app.tenshu.drive.ui.FakeMembershipRepository
import app.tenshu.drive.ui.screens.shared.AddToDriveOffer
import app.tenshu.drive.ui.screens.shared.SharedScreenViewModel
import app.tenshu.error.ErrorCopyKey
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
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `drive-shared-placements.md` §4.2: accepting asks whether the share goes in the user's Files, *Not now* leaves the
 * same choice on its row, and a share's name is fixed when it is added, so *Add* waits for it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SharedScreenAddToDriveTest {

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun accepting_offersTheSheet_andAddPlacesItAtTheTopUnderItsName() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val files = FakeFilesRepository(sharedWithMeResult = listOf(InboundSharedRealm("r1", "Trip")))
        val membership = FakeMembershipRepository(acceptResult = RepositoryResult.Success("r1"))
        val vm = vms.own(SharedScreenViewModel(files, FakeContactsRepository(), membership))
        advanceUntilIdle()

        vm.onAcceptPendingGrant("fp")
        advanceUntilIdle()
        assertEquals(AddToDriveOffer("r1", "Trip"), vm.uiState.value.addToDriveOffer)

        vm.onAddToMyDrive("r1")
        advanceUntilIdle()
        assertEquals(listOf(FakeFilesRepository.PlaceCall("r1", "/", "Trip")), files.placeCalls)
        assertNull(vm.uiState.value.addToDriveOffer)
        assertTrue(vm.uiState.value.placingRealmIds.isEmpty())
    }

    @Test
    fun notNow_placesNothing_andTheRowStillOffersIt() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val files = FakeFilesRepository(sharedWithMeResult = listOf(InboundSharedRealm("r1", "Trip")))
        val membership = FakeMembershipRepository(acceptResult = RepositoryResult.Success("r1"))
        val vm = vms.own(SharedScreenViewModel(files, FakeContactsRepository(), membership))
        advanceUntilIdle()
        vm.onAcceptPendingGrant("fp")
        advanceUntilIdle()

        vm.onAddToDriveOfferDismissed()
        advanceUntilIdle()
        assertNull(vm.uiState.value.addToDriveOffer)
        assertTrue(files.placeCalls.isEmpty())
        // Later, from the row.
        vm.onAddToMyDrive("r1")
        advanceUntilIdle()
        assertEquals(1, files.placeCalls.size)
    }

    @Test
    fun aShareAlreadyInFiles_isNotOfferedAgain() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val placed = InboundSharedRealm("r1", "Trip", placement = SharedFolderModel("r1", "Trip", "/"))
        val files = FakeFilesRepository(sharedWithMeResult = listOf(placed))
        val membership = FakeMembershipRepository(acceptResult = RepositoryResult.Success("r1"))
        val vm = vms.own(SharedScreenViewModel(files, FakeContactsRepository(), membership))
        advanceUntilIdle()

        vm.onAcceptPendingGrant("fp")
        advanceUntilIdle()
        assertNull(vm.uiState.value.addToDriveOffer)
    }

    @Test
    fun aNameInUse_getsANumber() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val files = FakeFilesRepository(
            sharedWithMeResult = listOf(
                InboundSharedRealm("r0", "Trip", placement = SharedFolderModel("r0", "Trip", "/")),
                InboundSharedRealm("r1", "Trip"),
            ),
        )
        val membership = FakeMembershipRepository()
        val vm = vms.own(SharedScreenViewModel(files, FakeContactsRepository(), membership))
        advanceUntilIdle()

        vm.onAddToMyDrive("r1")
        advanceUntilIdle()
        assertEquals("Trip (2)", files.placeCalls.single().name)
    }

    @Test
    fun aPersonalFolderOfThatName_getsTheNextNumber() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val files = FakeFilesRepository(sharedWithMeResult = listOf(InboundSharedRealm("r1", "Trip"))).apply {
            filesByFolder = mapOf(
                "/" to listOf(
                    app.tenshu.drive.data.FileModel.Folder("/Trip", "Trip", "", app.tenshu.drive.data.FileIcon.Folder),
                    app.tenshu.drive.data.FileModel.Folder("/Trip (2)", "Trip (2)", "", app.tenshu.drive.data.FileIcon.Folder),
                ),
            )
        }
        val membership = FakeMembershipRepository()
        val vm = vms.own(SharedScreenViewModel(files, FakeContactsRepository(), membership))
        advanceUntilIdle()

        vm.onAddToMyDrive("r1")
        advanceUntilIdle()
        assertEquals("Trip (3)", files.placeCalls.single().name)
    }

    @Test
    fun anUnreadableTopLevel_placesNothing_andSaysSo() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val files = FakeFilesRepository(sharedWithMeResult = listOf(InboundSharedRealm("r1", "Trip"))).apply {
            filesAtReadable = false
        }
        val membership = FakeMembershipRepository()
        val vm = vms.own(SharedScreenViewModel(files, FakeContactsRepository(), membership))
        advanceUntilIdle()

        vm.onAddToMyDrive("r1")
        advanceUntilIdle()
        assertTrue(files.placeCalls.isEmpty())
        assertEquals(ErrorCopyKey.UNEXPECTED.value, vm.uiState.value.placementError)
    }

    @Test
    fun twoSharesOfOneName_addedTogether_getDifferentNames() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val files = FakeFilesRepository(
            sharedWithMeResult = listOf(InboundSharedRealm("r1", "Trip"), InboundSharedRealm("r2", "Trip")),
        )
        // The fake reflects each placement as Control would, so the second one sees the first.
        val membership = FakeMembershipRepository()
        val vm = vms.own(SharedScreenViewModel(files, FakeContactsRepository(), membership))
        advanceUntilIdle()

        vm.onAddToMyDrive("r1")
        vm.onAddToMyDrive("r2")
        advanceUntilIdle()
        assertEquals(listOf("Trip", "Trip (2)"), files.placeCalls.map { it.name })
    }

    @Test
    fun beforeItsNameArrives_addWaits_thenPlacesUnderTheName() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val files = FakeFilesRepository(sharedWithMeResult = listOf(InboundSharedRealm("r1", name = null)))
        val membership = FakeMembershipRepository()
        val vm = vms.own(SharedScreenViewModel(files, FakeContactsRepository(), membership))
        advanceUntilIdle()

        vm.onAddToMyDrive("r1")
        testScheduler.runCurrent()
        assertTrue(files.placeCalls.isEmpty(), "no name yet: nothing saved")
        assertEquals(setOf("r1"), vm.uiState.value.addWhenNamed)

        files.sharedWithMeResult = listOf(InboundSharedRealm("r1", "Trip"))
        advanceUntilIdle()
        assertEquals(listOf(FakeFilesRepository.PlaceCall("r1", "/", "Trip")), files.placeCalls)
        assertTrue(vm.uiState.value.addWhenNamed.isEmpty())
    }

    @Test
    fun aFailedAdd_saysWhy_withControlsOwnCopyKey() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val files = FakeFilesRepository(sharedWithMeResult = listOf(InboundSharedRealm("r1", "Trip")))
        val unsupported = ErrorCopyKey("error_unsupported_operation")
        files.placeResult = RepositoryResult.Error(RepositoryError.Unknown(unsupported))
        val membership = FakeMembershipRepository()
        val vm = vms.own(SharedScreenViewModel(files, FakeContactsRepository(), membership))
        advanceUntilIdle()

        vm.onAddToMyDrive("r1")
        advanceUntilIdle()
        assertEquals(unsupported.value, vm.uiState.value.placementError)
    }

    @Test
    fun removeFromFiles_takesThePlacementAway() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val placed = InboundSharedRealm("r1", "Trip", placement = SharedFolderModel("r1", "Trip", "/"))
        val files = FakeFilesRepository(sharedWithMeResult = listOf(placed))
        val vm = vms.own(SharedScreenViewModel(files, FakeContactsRepository(), FakeMembershipRepository()))
        advanceUntilIdle()

        vm.onRemoveFromMyDrive("r1")
        advanceUntilIdle()
        assertEquals(listOf("r1"), files.removedPlacements)
    }
}
