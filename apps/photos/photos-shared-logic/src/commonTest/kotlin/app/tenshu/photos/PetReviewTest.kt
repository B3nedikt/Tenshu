package app.tenshu.photos

import app.tenshu.photos.data.MockPhotosRepository
import app.tenshu.photos.model.FaceGroup
import app.tenshu.photos.model.FaceRegion
import app.tenshu.photos.model.GroupFace
import app.tenshu.photos.model.NamingOutcome
import app.tenshu.photos.model.PeopleStatus
import app.tenshu.photos.model.Photo
import app.tenshu.photos.ui.screens.collections.CollectionsLayout
import app.tenshu.photos.ui.screens.collections.CollectionsViewModel
import app.tenshu.photos.ui.screens.collections.PetReviewCopy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.tenshu.inference.FaceGroupsUnavailable
import org.tenshu.viewmodel.test.vmTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * *"Are these the same pet?"* in Collections (`photos-pets.md` PT-5a, §11.4–§11.5): one quiet line, one
 * card at a time, a Yes is a name over the ticked photographs and a No a device-local cannot-link.
 */
class PetReviewTest {

    private val dispatcher = StandardTestDispatcher()

    @BeforeTest fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterTest fun tearDown() = Dispatchers.resetMain()

    private fun photo(id: String, edited: Boolean = false) =
        Photo("/$id.jpg", 1_000L, isVideo = false, contentId = id, renditionPath = if (edited) "/Trash/$id-edit.jpg" else null)

    private val region = FaceRegion(0.1f, 0.1f, 0.4f, 0.4f)

    private fun card(id: String, vararg paths: String) =
        FaceGroup(id, paths.toList(), paths.mapIndexed { i, p -> GroupFace(p, 0, region, facesInPhoto = 1) })

    /** §11.1: four photos of one dog, no automatic group — the row has no pet card, only the question. */
    private fun repo(edited: Set<String> = emptySet()) = MockPhotosRepository(
        photos = listOf("a", "b", "c", "d", "e").map { photo(it, edited = it in edited) },
    ).apply {
        peopleOutcome = emptyList<FaceGroup>() to PeopleStatus.Unavailable(FaceGroupsUnavailable.Reasons.NO_CONSENT)
        petsOutcome = emptyList<FaceGroup>() to PeopleStatus.Available
        candidatesOutcome = listOf(card("/a.jpg#0", "/a.jpg", "/b.jpg", "/c.jpg", "/d.jpg")) to PeopleStatus.Available
    }

    @Test
    fun theRowSaysHowManyCardsWait_evenWithNoPetCardYet() = vmTest(dispatcher) { vms ->
        val vm = vms.own(CollectionsViewModel(repo(), yearOf = { 2026 }))
        testScheduler.advanceUntilIdle()

        val layout = CollectionsLayout.of(vm.state.value, groupingRunsHere = true) as CollectionsLayout.Content
        assertEquals("1 possible pet to review", layout.people?.petReviewLine)
        assertTrue(vm.state.value.people.isEmpty(), "⚠⚠ a question is never drawn as a pet")
        assertEquals("3 possible pets to review", PetReviewCopy.reviewLine(3))
    }

    @Test
    fun withPetsOffNothingIsAsked() = vmTest(dispatcher) { vms ->
        val repo = repo().apply { petsOutcome = emptyList<FaceGroup>() to PeopleStatus.Unavailable(FaceGroupsUnavailable.Reasons.NO_CONSENT) }
        val vm = vms.own(CollectionsViewModel(repo, yearOf = { 2026 }))
        testScheduler.advanceUntilIdle()
        assertTrue(vm.state.value.petCandidates.isEmpty())
    }

    @Test
    fun openingACardReadsTheCandidatesAgainFirst() = vmTest(dispatcher) { vms ->
        val repo = repo()
        val vm = vms.own(CollectionsViewModel(repo, yearOf = { 2026 }))
        testScheduler.advanceUntilIdle()
        val reads = repo.candidateReads

        // Named on another device meanwhile: the next read has no card.
        repo.candidatesOutcome = emptyList<FaceGroup>() to PeopleStatus.Available
        vm.openPetReview()
        testScheduler.advanceUntilIdle()

        assertEquals(reads + 1, repo.candidateReads)
        assertNull(vm.state.value.petReview, "a card settled elsewhere is not asked about")
        assertTrue(vm.state.value.petCandidates.isEmpty())
    }

    @Test
    fun aYesNamesTheTickedPhotographs_andAnUntickedOneGetsItsNo() = vmTest(dispatcher) { vms ->
        val repo = repo()
        val vm = vms.own(CollectionsViewModel(repo, yearOf = { 2026 }))
        testScheduler.advanceUntilIdle()
        vm.openPetReview()
        testScheduler.advanceUntilIdle()

        val review = vm.state.value.petReview!!
        assertEquals(listOf("/a.jpg", "/b.jpg", "/c.jpg", "/d.jpg"), review.faces.map { it.path })
        assertTrue(review.faces.all { review.isTicked(it.path) }, "all ticked when it opens")

        vm.togglePetReviewPhoto("/d.jpg")
        vm.samePet()
        assertTrue(vm.state.value.petReview!!.naming)
        repo.candidatesOutcome = emptyList<FaceGroup>() to PeopleStatus.Available
        vm.namePetReview("  Rex ")
        testScheduler.advanceUntilIdle()

        assertEquals(listOf(listOf("/a.jpg", "/b.jpg", "/c.jpg") to "Rex"), repo.namedPets)
        assertTrue(repo.namedGroups.isEmpty(), "⚠⚠ never a person's name")
        assertEquals(setOf("/d.jpg" to "/a.jpg", "/d.jpg" to "/b.jpg", "/d.jpg" to "/c.jpg"), repo.rejectedPetPairs.toSet())
        assertNull(vm.state.value.petReview, "no card left: closed")
    }

    @Test
    fun sameNeedsTwoTickedPhotographs() = vmTest(dispatcher) { vms ->
        val repo = repo().apply { candidatesOutcome = listOf(card("/a.jpg#0", "/a.jpg", "/b.jpg")) to PeopleStatus.Available }
        val vm = vms.own(CollectionsViewModel(repo, yearOf = { 2026 }))
        testScheduler.advanceUntilIdle()
        vm.openPetReview()
        testScheduler.advanceUntilIdle()

        vm.togglePetReviewPhoto("/b.jpg")
        assertFalse(vm.state.value.petReview!!.canSayYes)
        vm.samePet()
        assertFalse(vm.state.value.petReview!!.naming)
    }

    @Test
    fun aNoIsEveryPairOnTheCard_thenTheNextCard() = vmTest(dispatcher) { vms ->
        val repo = repo().apply {
            candidatesOutcome = listOf(card("/a.jpg#0", "/a.jpg", "/b.jpg", "/c.jpg"), card("/d.jpg#0", "/d.jpg", "/e.jpg")) to PeopleStatus.Available
        }
        val vm = vms.own(CollectionsViewModel(repo, yearOf = { 2026 }))
        testScheduler.advanceUntilIdle()
        vm.openPetReview()
        testScheduler.advanceUntilIdle()

        vm.togglePetReviewPhoto("/c.jpg") // ⚠ unticked or not, every pair is the No
        repo.candidatesOutcome = listOf(card("/d.jpg#0", "/d.jpg", "/e.jpg")) to PeopleStatus.Available
        vm.notSamePet()
        testScheduler.advanceUntilIdle()

        assertEquals(setOf("/a.jpg" to "/b.jpg", "/a.jpg" to "/c.jpg", "/b.jpg" to "/c.jpg"), repo.rejectedPetPairs.toSet())
        assertTrue(repo.namedPets.isEmpty())
        assertEquals("/d.jpg#0", vm.state.value.petReview?.candidateId, "one card at a time: the next")
    }

    @Test
    fun aReReadThatFailsAfterANoLeavesNoStaleCount() = vmTest(dispatcher) { vms ->
        val repo = repo()
        val vm = vms.own(CollectionsViewModel(repo, yearOf = { 2026 }))
        testScheduler.advanceUntilIdle()
        vm.openPetReview()
        testScheduler.advanceUntilIdle()
        assertEquals(1, vm.state.value.petCandidates.size)

        repo.candidatesOutcome = null // the read after the No fails
        vm.notSamePet()
        testScheduler.advanceUntilIdle()

        assertNull(vm.state.value.petReview)
        assertTrue(vm.state.value.petCandidates.isEmpty(), "the answered card is never still counted")
    }

    @Test
    fun aNoThatDidNotSaveKeepsTheCardAndSaysSo() = vmTest(dispatcher) { vms ->
        val repo = repo().apply { rejectPetGroupingSaves = false }
        val vm = vms.own(CollectionsViewModel(repo, yearOf = { 2026 }))
        testScheduler.advanceUntilIdle()
        vm.openPetReview()
        testScheduler.advanceUntilIdle()

        vm.notSamePet()
        testScheduler.advanceUntilIdle()
        assertEquals(PetReviewCopy.NO_NOT_SAVED, vm.state.value.petReview?.failure)
        assertFalse(vm.state.value.petReview!!.busy)
    }

    @Test
    fun aNameThatDidNotSaveKeepsTheCardAndSaysSo() = vmTest(dispatcher) { vms ->
        val repo = repo().apply { namingOutcome = NamingOutcome.NoConsent }
        val vm = vms.own(CollectionsViewModel(repo, yearOf = { 2026 }))
        testScheduler.advanceUntilIdle()
        vm.openPetReview()
        testScheduler.advanceUntilIdle()

        vm.samePet()
        vm.namePetReview("Rex")
        testScheduler.advanceUntilIdle()
        assertEquals(PetReviewCopy.SWITCHED_OFF, vm.state.value.petReview?.failure)
        assertTrue(repo.rejectedPetPairs.isEmpty())
    }

    @Test
    fun anEditedPhotographIsNeverCroppedOnACard() = vmTest(dispatcher) { vms ->
        // ⚠⚠ A crop is cut from the original, which may hold what Redact covered.
        val vm = vms.own(CollectionsViewModel(repo(edited = setOf("b")), yearOf = { 2026 }))
        testScheduler.advanceUntilIdle()
        vm.openPetReview()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("/a.jpg", "/c.jpg", "/d.jpg"), vm.state.value.petReview!!.faces.map { it.path })
    }

    @Test
    fun notNowRecordsNothing() = vmTest(dispatcher) { vms ->
        val repo = repo()
        val vm = vms.own(CollectionsViewModel(repo, yearOf = { 2026 }))
        testScheduler.advanceUntilIdle()
        vm.openPetReview()
        testScheduler.advanceUntilIdle()
        vm.closePetReview()
        assertNull(vm.state.value.petReview)
        assertTrue(repo.rejectedPetPairs.isEmpty() && repo.namedPets.isEmpty())
        assertEquals(1, vm.state.value.petCandidates.size, "asked again next time")
    }
}
