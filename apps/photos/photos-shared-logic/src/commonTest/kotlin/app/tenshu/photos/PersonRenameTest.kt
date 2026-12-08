package app.tenshu.photos

import app.tenshu.photos.data.MockPhotosRepository
import app.tenshu.photos.model.FaceGroup
import app.tenshu.photos.model.NamingOutcome
import app.tenshu.photos.model.PeopleStatus
import app.tenshu.photos.model.Photo
import app.tenshu.photos.ui.screens.collections.CollectionsViewModel
import app.tenshu.photos.ui.screens.collections.MergeTarget
import app.tenshu.photos.ui.screens.collections.SmartPage
import app.tenshu.photos.ui.screens.collections.contactMatchFor
import app.tenshu.photos.ui.screens.collections.mergeTarget
import app.tenshu.photos.ui.screens.collections.personPage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.tenshu.inference.InferenceCapability
import org.tenshu.viewmodel.test.vmTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** People's rename, merge and contact question (IN-6 F6c-1, F6c.10). */
class PersonRenameTest {

    private val dispatcher = StandardTestDispatcher()

    @BeforeTest fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterTest fun tearDown() = Dispatchers.resetMain()

    private fun photo(id: String) = Photo("/$id.jpg", 1_000L, isVideo = false, contentId = id)

    private fun repo() = MockPhotosRepository(photos = listOf(photo("a"), photo("b"), photo("c"), photo("d"))).apply {
        peopleOutcome = listOf(FaceGroup("g1", listOf("/a.jpg", "/b.jpg")), FaceGroup("g2", listOf("/c.jpg"))) to PeopleStatus.Available
        label("/a.jpg", "Ana", capability = InferenceCapability.FACE_CLUSTERING.id)
        label("/b.jpg", "Ana", capability = InferenceCapability.FACE_CLUSTERING.id)
        label("/c.jpg", "Anne", capability = InferenceCapability.FACE_CLUSTERING.id)
    }

    @Test
    fun aRenameSendsTheOldAndNewNameAndRereads() = vmTest(dispatcher) { vms ->
        val repo = repo()
        val vm = vms.own(CollectionsViewModel(repo, yearOf = { 2026 }))
        testScheduler.advanceUntilIdle()

        vm.renamePerson("person:name:Ana", " Anna ")
        testScheduler.advanceUntilIdle()

        assertEquals(listOf("Ana" to "Anna"), repo.renames)
        assertNull(vm.state.value.nameFailure)
    }

    @Test
    fun aPageOpenOnTheRenamedPersonFollowsThemToTheNewName() = vmTest(dispatcher) { vms ->
        val repo = repo()
        val vm = vms.own(CollectionsViewModel(repo, yearOf = { 2026 }))
        testScheduler.advanceUntilIdle()
        val before = vm.state.value.smartAlbumFor("person:name:Ana")!!

        vm.renamePerson("person:name:Ana", "Anna")
        testScheduler.advanceUntilIdle()

        // ⚠⚠ The re-read drops "person:name:Ana"; the open page must not fall back to the old copy.
        val state = vm.state.value
        assertTrue(state.people.none { it.id == "person:name:Ana" }, "the old id is gone after the re-read")
        val after = state.smartAlbumFor("person:name:Ana")
        assertEquals("Anna", after?.title)
        assertEquals(before.photos.map { it.path }.toSet(), after?.photos?.map { it.path }?.toSet())
        // And the page still offers Rename, because it resolves to a person in the state.
        val page = state.personPage("person:name:Ana", state.smartPage("person:name:Ana"))
        assertEquals("Anna", page.renameFrom)
    }

    @Test
    fun aSecondRenameFromTheSamePageStillFindsThePerson() = vmTest(dispatcher) { vms ->
        val vm = vms.own(CollectionsViewModel(repo(), yearOf = { 2026 }))
        testScheduler.advanceUntilIdle()

        vm.renamePerson("person:name:Ana", "Anna")
        testScheduler.advanceUntilIdle()
        // The page still holds its original route; the second rename starts from the resolved person.
        val resolved = vm.state.value.smartAlbumFor("person:name:Ana")!!.id
        vm.renamePerson(resolved, "Annie")
        testScheduler.advanceUntilIdle()

        assertEquals("Annie", vm.state.value.smartAlbumFor("person:name:Ana")?.title)
        assertEquals("Annie", vm.state.value.smartAlbumFor("person:name:Anna")?.title)
    }

    @Test
    fun anUnchangedNameOrAPetIsNotRenamed() = vmTest(dispatcher) { vms ->
        val repo = repo()
        val vm = vms.own(CollectionsViewModel(repo, yearOf = { 2026 }))
        testScheduler.advanceUntilIdle()

        vm.renamePerson("person:name:Ana", "Ana")
        vm.renamePerson("pet:name:Mochi", "Momo")
        testScheduler.advanceUntilIdle()

        assertTrue(repo.renames.isEmpty())
    }

    @Test
    fun aTornRenameSaysRenamedNotNamed() = vmTest(dispatcher) { vms ->
        val repo = repo().apply { renameOutcome = NamingOutcome.PartiallySaved }
        val vm = vms.own(CollectionsViewModel(repo, yearOf = { 2026 }))
        testScheduler.advanceUntilIdle()

        vm.renamePerson("person:name:Ana", "Anna")
        testScheduler.advanceUntilIdle()

        val state = vm.state.value
        assertEquals(NamingOutcome.PartiallySaved, state.nameFailure)
        assertTrue(state.nameFailureWasRename)
        val page = state.personPage("person:name:Ana", SmartPage(album = state.people.first { it.id == "person:name:Ana" }, loading = false, failed = false))
        assertTrue(page.renameFailed)
    }

    @Test
    fun renamingOntoSomeoneElsesNameIsAMergeTheScreenAsksAbout() = vmTest(dispatcher) { vms ->
        val vm = vms.own(CollectionsViewModel(repo(), yearOf = { 2026 }))
        testScheduler.advanceUntilIdle()

        assertEquals(MergeTarget("Ana", 2, "Anne", 1), vm.state.value.mergeTarget("person:name:Ana", "anne"))
        assertNull(vm.state.value.mergeTarget("person:name:Ana", "Anna"), "a new name is a plain rename")
        assertNull(vm.state.value.mergeTarget("person:name:Ana", "ANA"), "its own name in other case is not a merge")
    }

    @Test
    fun aNamedPersonIsAskedAboutTheContactTheirNameLooksLike_andNoStopsIt() = vmTest(dispatcher) { vms ->
        val repo = repo().apply { contacts = listOf("Ana Lopez", "Ben Weber") }
        val vm = vms.own(CollectionsViewModel(repo, yearOf = { 2026 }))
        testScheduler.advanceUntilIdle()

        assertEquals("Ana Lopez", vm.state.value.contactMatchFor("person:name:Ana"))
        assertNull(vm.state.value.contactMatchFor("person:name:Anne"))

        vm.declineContactMatch("person:name:Ana")
        assertNull(vm.state.value.contactMatchFor("person:name:Ana"), "an answered No does not come back")
    }

    @Test
    fun yesToTheContactRenamesToTheContactsName() = vmTest(dispatcher) { vms ->
        val repo = repo().apply { contacts = listOf("Ana Lopez") }
        val vm = vms.own(CollectionsViewModel(repo, yearOf = { 2026 }))
        testScheduler.advanceUntilIdle()

        vm.acceptContactMatch("person:name:Ana")
        testScheduler.advanceUntilIdle()

        assertEquals(listOf("Ana" to "Ana Lopez"), repo.renames)
    }

    @Test
    fun unreadableContactsAskNothing() = vmTest(dispatcher) { vms ->
        val repo = repo().apply { contacts = null }
        val vm = vms.own(CollectionsViewModel(repo, yearOf = { 2026 }))
        testScheduler.advanceUntilIdle()

        assertNull(vm.state.value.contactMatchFor("person:name:Ana"))
    }
}
