package app.tenshu.drive.ui.access

import app.tenshu.drive.data.ContactModel
import app.tenshu.drive.data.InvitationModel
import app.tenshu.drive.data.MemberModel
import app.tenshu.drive.data.RepositoryResult
import app.tenshu.drive.data.SharedFolderModel
import app.tenshu.drive.ui.FakeContactsRepository
import app.tenshu.drive.ui.FakeFilesRepository
import app.tenshu.drive.ui.FakeMembershipRepository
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
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * `drive-manage-access-ux.md` §10.4: the Share screen draws a person with the photo on the user's own Contacts card for
 * them, resolved from a member's or invitee's key and from a picker row's `personId`, and everyone else with initials.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ManageAccessPhotosTest {

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private val bobsPhoto = byteArrayOf(1, 2, 3)
    private val carolsPhoto = byteArrayOf(4, 5, 6)

    private fun backedFiles() = FakeFilesRepository(
        sharedFoldersResult = listOf(SharedFolderModel("r1", "Holiday", "/")),
    )

    private fun contacts(photos: Map<String, ByteArray>? = mapOf("p-bob" to bobsPhoto)) = FakeContactsRepository(
        connectedContactsResult = RepositoryResult.Success(
            listOf(
                ContactModel("p-bob", "Bob Baker", "fp-bob", grantable = true),
                ContactModel("p-carol", "Carol", "fp-carol", grantable = true),
                ContactModel("p-dan", "Dan", "fp-dan", grantable = true),
            ),
        ),
        photos = photos,
    )

    private fun membership() = FakeMembershipRepository(
        membersResult = RepositoryResult.Success(
            listOf(
                MemberModel("m-bob", "", "fp-bob", role = "member"),
                MemberModel("m-carol", "", "fp-carol", role = "member"),
                // Joined, but not one of my contacts: no card, so no photo and no personId.
                MemberModel("m-eve", "Eve", "fp-eve", role = "member"),
            ),
        ),
    )

    @Test
    fun aMemberWhoseCardHasAPhoto_showsIt_andEveryoneElseFallsBack() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val vm = vms.own(ManageAccessViewModel(backedFiles(), contacts(), membership(), "/Holiday"))
        advanceUntilIdle()
        val state = vm.uiState.value

        assertContentEquals(bobsPhoto, state.photoForKey("fp-bob"), "Bob's card has a photo")
        assertNull(state.photoForKey("fp-carol"), "Carol is a contact without a photo: a monogram")
        assertNull(state.photoForKey("fp-eve"), "Eve is no contact of mine: a monogram")
        assertNull(state.photoForKey(""), "an unknown key resolves to nobody")
    }

    @Test
    fun aGrantPickerRow_resolvesByPersonId_onceThePickerIsOpen() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val contacts = contacts(mapOf("p-bob" to bobsPhoto, "p-dan" to carolsPhoto))
        val vm = vms.own(ManageAccessViewModel(backedFiles(), contacts, FakeMembershipRepository(), "/Holiday"))
        advanceUntilIdle()
        // Nobody is shown yet (no members), so no photo is held for a picker nobody opened.
        assertTrue(vm.uiState.value.contactPhotos.isEmpty())

        vm.onGrantAccessClicked()
        advanceUntilIdle()

        assertEquals(setOf("p-bob", "p-carol", "p-dan"), contacts.photoReads.last())
        assertContentEquals(carolsPhoto, vm.uiState.value.photoForPerson("p-dan"))
        assertNull(vm.uiState.value.photoForPerson("p-carol"))
    }

    @Test
    fun anInvitee_resolvesTheirPhotoByTheirKey() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val membership = FakeMembershipRepository()
        membership.invitationsResult = RepositoryResult.Success(listOf(InvitationModel("m-carol", "fp-carol")))
        val vm = vms.own(
            ManageAccessViewModel(backedFiles(), contacts(mapOf("p-carol" to carolsPhoto)), membership, "/Holiday"),
        )
        advanceUntilIdle()

        assertContentEquals(carolsPhoto, vm.uiState.value.photoForKey("fp-carol"))
    }

    @Test
    fun theMonogramTint_followsThePerson_notTheKey_whenTheyAreAContact() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val vm = vms.own(ManageAccessViewModel(backedFiles(), contacts(), membership(), "/Holiday"))
        advanceUntilIdle()
        val state = vm.uiState.value

        // The colour Contacts gives Bob, so he looks the same in both apps.
        assertEquals("p-bob", state.colorKeyForKey("fp-bob"))
        assertEquals("fp-eve", state.colorKeyForKey("fp-eve"))
    }

    @Test
    fun onlyThePeopleShown_areRead_notEveryConnectedContact() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val contacts = contacts()
        val vm = vms.own(ManageAccessViewModel(backedFiles(), contacts, membership(), "/Holiday"))
        advanceUntilIdle()

        // Bob and Carol are members; Dan is a contact nobody sees, and Eve is no contact of mine.
        assertEquals(setOf("p-bob", "p-carol"), contacts.photoReads.last())
        assertTrue(contacts.photoReads.none { "p-dan" in it })
    }

    @Test
    fun aPhotoChangedWhileTheScreenIsOpen_showsOnTheNextRecheck_andAnUnchangedOneChangesNoState() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val contacts = contacts()
        val vm = vms.own(ManageAccessViewModel(backedFiles(), contacts, membership(), "/Holiday"))
        advanceUntilIdle()
        val before = vm.uiState.value
        val screen = backgroundScope.launch { vm.watchWhileShown() }

        // Same bytes, new array: an unchanged re-read keeps the old instance, so nothing recomposes or re-decodes.
        contacts.photos = mapOf("p-bob" to bobsPhoto.copyOf())
        testScheduler.advanceTimeBy(ManageAccessViewModel.SCREEN_RECHECK_MS + 1)
        testScheduler.runCurrent()
        assertSame(before.contactPhotos.getValue("p-bob"), vm.uiState.value.contactPhotos.getValue("p-bob"))
        assertEquals(before.contactPhotosVersion, vm.uiState.value.contactPhotosVersion)

        // Carol's card gains a photo and Bob's is replaced, by the user or by sync: no set of people changed.
        contacts.photos = mapOf("p-bob" to carolsPhoto, "p-carol" to bobsPhoto)
        testScheduler.advanceTimeBy(ManageAccessViewModel.SCREEN_RECHECK_MS + 1)
        testScheduler.runCurrent()
        assertContentEquals(carolsPhoto, vm.uiState.value.photoForKey("fp-bob"))
        assertContentEquals(bobsPhoto, vm.uiState.value.photoForKey("fp-carol"))
        assertTrue(vm.uiState.value.contactPhotosVersion > before.contactPhotosVersion)

        // And a cleared one goes back to the monogram.
        contacts.photos = emptyMap()
        testScheduler.advanceTimeBy(ManageAccessViewModel.SCREEN_RECHECK_MS + 1)
        testScheduler.runCurrent()
        assertNull(vm.uiState.value.photoForKey("fp-bob"))
        screen.cancel()
    }

    @Test
    fun aMemberWhoJoinedWithAMergedContactsSecondKey_isThatContact() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val contacts = FakeContactsRepository(
            connectedContactsResult = RepositoryResult.Success(
                listOf(
                    ContactModel(
                        "p-hannah", "Hannah", "fp-grantable", grantable = true,
                        keys = setOf("fp-grantable", "fp-imported"),
                    ),
                ),
            ),
            photos = mapOf("p-hannah" to bobsPhoto),
        )
        val membership = FakeMembershipRepository(
            membersResult = RepositoryResult.Success(listOf(MemberModel("m-h", "", "fp-imported", role = "member"))),
        )
        val vm = vms.own(ManageAccessViewModel(backedFiles(), contacts, membership, "/Holiday"))
        advanceUntilIdle()

        assertEquals("Hannah", vm.uiState.value.contactNames["fp-imported"])
        assertContentEquals(bobsPhoto, vm.uiState.value.photoForKey("fp-imported"))
    }

    @Test
    fun aFailedPhotoRead_isNotTakenAsNoPhotos_andIsRetried() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val contacts = contacts(photos = null)
        val vm = vms.own(ManageAccessViewModel(backedFiles(), contacts, membership(), "/Holiday"))
        advanceUntilIdle()
        assertTrue(vm.uiState.value.contactPhotos.isEmpty())
        assertTrue(contacts.photoReads.isNotEmpty())

        contacts.photos = mapOf("p-bob" to bobsPhoto)
        val screen = backgroundScope.launch { vm.watchWhileShown() }
        testScheduler.advanceTimeBy(ManageAccessViewModel.SCREEN_RECHECK_MS + 1)
        testScheduler.runCurrent()

        assertContentEquals(bobsPhoto, vm.uiState.value.photoForKey("fp-bob"))
        screen.cancel()
    }
}
