package app.tenshu.drive.ui.shared

import app.tenshu.drive.data.InboundSharedRealm
import app.tenshu.drive.ui.FakeContactsRepository
import app.tenshu.drive.ui.FakeFilesRepository
import app.tenshu.drive.ui.FakeMembershipRepository
import app.tenshu.drive.ui.screens.shared.SharedScreenViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.tenshu.viewmodel.test.vmTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * An accepted folder whose acceptance the relay refused for want of an account (`402`): the member is told to
 * create one, at accept time, instead of being left silently "Invited" — and the notice clears once the queued
 * acceptance goes through (maintainer decision 2026-11-12).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SharedScreenNeedsAccountTest {

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun anAcceptTheRelayRefusesForWantOfAnAccount_saysCreateAnAccount_andClearsOnceItGoesThrough() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val membership = FakeMembershipRepository()
        val vm = vms.own(SharedScreenViewModel(FakeFilesRepository(), FakeContactsRepository(), membership))
        advanceUntilIdle()
        assertFalse(vm.uiState.value.needsAccountToJoin)

        membership.awaitingAccount = setOf("realm-joined") // the acceptance drop answered 402
        vm.onAcceptPendingGrant("grantor-fp")
        advanceUntilIdle()
        assertTrue(vm.uiState.value.needsAccountToJoin, "told at accept time")

        membership.awaitingAccount = emptySet() // an account exists; the next poll delivered it
        vm.pollPendingGrants()
        advanceUntilIdle()
        assertFalse(vm.uiState.value.needsAccountToJoin, "the notice clears by itself")
    }

    @Test
    fun anAcceptedFolderGetsItsNameWithoutARestart() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val files = FakeFilesRepository(sharedWithMeResult = listOf(InboundSharedRealm("r1", name = null)))
        val vm = vms.own(SharedScreenViewModel(files, FakeContactsRepository(), FakeMembershipRepository()))
        runCurrent()
        assertEquals(null, vm.uiState.value.sharedWithMe.single().name)

        files.sharedWithMeResult = listOf(InboundSharedRealm("r1", name = "Holiday")) // the wrapper row synced
        advanceTimeBy(4_000L)
        runCurrent()
        assertEquals("Holiday", vm.uiState.value.sharedWithMe.single().name)

        val readsWhenNamed = files.sharedWithMeReads
        advanceTimeBy(60_000L)
        runCurrent()
        assertEquals(readsWhenNamed, files.sharedWithMeReads, "nothing is re-read once every folder has its name")
    }

    @Test
    fun aSlowNameReadCannotDropAFolderJustAccepted() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val files = FakeFilesRepository(sharedWithMeResult = listOf(InboundSharedRealm("r1", name = null)))
        val vm = vms.own(SharedScreenViewModel(files, FakeContactsRepository(), FakeMembershipRepository()))
        runCurrent()

        val slowRead = CompletableDeferred<Unit>()
        files.holdSharedWithMeRead = slowRead
        advanceTimeBy(4_000L)
        runCurrent() // the watch has read a list without the new folder, and its reply is on the way
        files.holdSharedWithMeRead = null
        files.sharedWithMeResult = listOf(
            InboundSharedRealm("r1", name = "Holiday"),
            InboundSharedRealm("r2", name = "Work"),
        )

        vm.onAcceptPendingGrant("grantor-fp")
        runCurrent()
        slowRead.complete(Unit)
        runCurrent()

        assertEquals(listOf("r1", "r2"), vm.uiState.value.sharedWithMe.map { it.sharedRealmId })
    }

    @Test
    fun waitingForAFolderNameIsBounded() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val files = FakeFilesRepository(sharedWithMeResult = listOf(InboundSharedRealm("r1", name = null)))
        vms.own(SharedScreenViewModel(files, FakeContactsRepository(), FakeMembershipRepository()))
        runCurrent()

        advanceTimeBy(24 * 60 * 60 * 1000L)
        runCurrent()
        val readsAfterADay = files.sharedWithMeReads
        advanceTimeBy(60 * 60 * 1000L)
        runCurrent()

        assertTrue(readsAfterADay in 2..200, "re-read a bounded number of times, was $readsAfterADay")
        assertEquals(readsAfterADay, files.sharedWithMeReads)
    }

    @Test
    fun aBackgroundDelivery_clearsTheNotice_onAnOpenScreen() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val membership = FakeMembershipRepository(awaitingAccount = setOf("realm-joined"))
        val vm = vms.own(SharedScreenViewModel(FakeFilesRepository(), FakeContactsRepository(), membership))
        runCurrent()
        assertTrue(vm.uiState.value.needsAccountToJoin)

        membership.awaitingAccount = emptySet() // Control's poll delivered it; this screen was told nothing
        advanceTimeBy(31_000L)
        runCurrent()

        assertFalse(vm.uiState.value.needsAccountToJoin, "the open screen re-checks while the notice shows")
    }
}
