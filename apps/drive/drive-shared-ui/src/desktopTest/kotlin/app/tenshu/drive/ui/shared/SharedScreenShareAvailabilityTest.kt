package app.tenshu.drive.ui.shared

import app.tenshu.drive.data.InboundSharedRealm
import app.tenshu.drive.data.RepositoryError
import app.tenshu.drive.data.RepositoryResult
import app.tenshu.drive.data.ShareAvailabilityModel
import app.tenshu.drive.ui.FakeContactsRepository
import app.tenshu.drive.ui.FakeFilesRepository
import app.tenshu.drive.ui.FakeMembershipRepository
import app.tenshu.drive.ui.screens.shared.SharedScreenViewModel
import app.tenshu.error.ErrorCopyKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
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
 * SL-7 (`shared-realm-lifecycle.md` §7.2) in *Shared with me*: a folder whose owner closed their account shows when it
 * stops being available, and once it is gone the app offers *Remove from this device*, behind a confirmation.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SharedScreenShareAvailabilityTest {

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private val trip = InboundSharedRealm("r1", name = "Trip")

    @Test
    fun aClosingFolder_carriesItsEndDate() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val membership = FakeMembershipRepository().apply {
            availabilityResult = RepositoryResult.Success(mapOf("r1" to ShareAvailabilityModel("r1", 5_000L, unavailable = false)))
        }
        val vm = vms.own(SharedScreenViewModel(FakeFilesRepository(sharedWithMeResult = listOf(trip)), FakeContactsRepository(), membership))
        advanceUntilIdle()
        assertEquals(5_000L, vm.uiState.value.shareAvailability["r1"]?.erasesAt)

        // ⚠ Still available: no removal is offered for it.
        vm.onRemoveFromDeviceRequested("r1")
        assertNull(vm.uiState.value.pendingRemoval)
    }

    @Test
    fun anUnavailableFolder_isRemovedOnlyAfterTheUserConfirms() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val membership = FakeMembershipRepository().apply {
            availabilityResult = RepositoryResult.Success(mapOf("r1" to ShareAvailabilityModel("r1", null, unavailable = true)))
        }
        val vm = vms.own(SharedScreenViewModel(FakeFilesRepository(sharedWithMeResult = listOf(trip)), FakeContactsRepository(), membership))
        advanceUntilIdle()
        assertTrue(vm.uiState.value.shareAvailability["r1"]?.unavailable == true)
        assertTrue(membership.removedUnavailable.isEmpty(), "nothing is removed by being unavailable")

        vm.onRemoveFromDeviceRequested("r1")
        assertEquals(trip, vm.uiState.value.pendingRemoval)
        vm.onRemoveFromDeviceDismissed()
        advanceUntilIdle()
        assertTrue(membership.removedUnavailable.isEmpty(), "cancelled")

        vm.onRemoveFromDeviceRequested("r1")
        vm.onRemoveFromDeviceConfirmed()
        advanceUntilIdle()
        assertEquals(listOf("r1"), membership.removedUnavailable)
        assertNull(vm.uiState.value.pendingRemoval)
    }

    /** A closure learnt while the screen is open shows without leaving it, and the re-read stops with the screen. */
    @Test
    fun anOpenScreen_picksUpAClosureLearntLater_andStopsWhenItGoes() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val membership = FakeMembershipRepository().apply { availabilityResult = RepositoryResult.Success(emptyMap()) }
        val vm = vms.own(SharedScreenViewModel(FakeFilesRepository(sharedWithMeResult = listOf(trip)), FakeContactsRepository(), membership))
        advanceUntilIdle()
        val screen = backgroundScope.launch { vm.watchShareAvailability() }
        membership.availabilityResult = RepositoryResult.Success(mapOf("r1" to ShareAvailabilityModel("r1", 9_000L, unavailable = false)))

        testScheduler.advanceTimeBy(60_000L + 1)
        testScheduler.runCurrent()
        assertEquals(9_000L, vm.uiState.value.shareAvailability["r1"]?.erasesAt)

        screen.cancel()
        membership.availabilityResult = RepositoryResult.Success(mapOf("r1" to ShareAvailabilityModel("r1", null, unavailable = true)))
        testScheduler.advanceTimeBy(5 * 60_000L)
        testScheduler.runCurrent()
        assertEquals(false, vm.uiState.value.shareAvailability["r1"]?.unavailable, "no re-read once the screen is gone")
    }

    /** An older Control has no such op: no notice, and a known state is never cleared by a failed read. */
    @Test
    fun anUnansweredRead_showsNothing_andKeepsTheLastAnswer() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val membership = FakeMembershipRepository().apply {
            availabilityResult = RepositoryResult.Error(RepositoryError.Unknown(ErrorCopyKey.UNEXPECTED))
        }
        val vm = vms.own(SharedScreenViewModel(FakeFilesRepository(sharedWithMeResult = listOf(trip)), FakeContactsRepository(), membership))
        advanceUntilIdle()
        assertTrue(vm.uiState.value.shareAvailability.isEmpty())

        membership.availabilityResult = RepositoryResult.Success(mapOf("r1" to ShareAvailabilityModel("r1", 7L, false)))
        vm.refreshSharedWithMe()
        advanceUntilIdle()
        membership.availabilityResult = RepositoryResult.Error(RepositoryError.Unknown(ErrorCopyKey.UNEXPECTED))
        vm.refreshSharedWithMe()
        advanceUntilIdle()
        assertEquals(7L, vm.uiState.value.shareAvailability["r1"]?.erasesAt)
    }

    /**
     * ⚠⚠ SL-8's D8: a grant posted while the Shared screen is open shows without leaving it. Before, the card appeared only
     * after Drive relaunched, since the screen polled the mailbox on init and on return alone.
     */
    @Test
    fun anOpenScreen_showsAGrantThatArrivesLater() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val membership = FakeMembershipRepository().apply { availabilityResult = RepositoryResult.Success(emptyMap()) }
        val vm = vms.own(SharedScreenViewModel(FakeFilesRepository(sharedWithMeResult = listOf(trip)), FakeContactsRepository(), membership))
        advanceUntilIdle()
        assertTrue(vm.uiState.value.pendingGrants.isEmpty())
        val screen = backgroundScope.launch { vm.watchShareAvailability() }
        membership.pollResult = RepositoryResult.Success(listOf(app.tenshu.drive.data.PendingGrantModel("fp-owner", 1L)))

        testScheduler.advanceTimeBy(SharedScreenViewModel.SCREEN_RECHECK_MS + 1)
        testScheduler.runCurrent()

        assertEquals(listOf("fp-owner"), vm.uiState.value.pendingGrants.map { it.fingerprint })
        screen.cancel()
    }
}
