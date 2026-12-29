package app.tenshu.photos

import app.tenshu.photos.data.MockPhotosRepository
import app.tenshu.photos.data.userCaptionHits
import app.tenshu.photos.model.Photo
import app.tenshu.photos.model.PhotoHitSource
import app.tenshu.photos.model.TextSearchStatus
import app.tenshu.photos.ui.screens.search.PhotoSearchCopy
import app.tenshu.photos.ui.screens.search.PhotoSearchViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.tenshu.viewmodel.test.vmTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Search finds the caption the user wrote (`photos-embedded-captions.md` CAP-6). */
class UserCaptionSearchTest {

    private val dispatcher = StandardTestDispatcher()

    // ⚠ The country table built before any search (PS-2): the view model's own load runs on another
    // thread, which `advanceUntilIdle` does not wait for.
    @BeforeTest fun setUp() {
        app.tenshu.photos.model.CountryTable.Bundled.loadNow()
        Dispatchers.setMain(dispatcher)
    }

    @AfterTest fun tearDown() = Dispatchers.resetMain()

    private fun photo(name: String, i: Int = 0) =
        Photo("/Backup/Phone/$name", 1_000L - i, isVideo = false, contentId = "c$name")

    // ── the matcher ───────────────────────────────────────────────────────────────────────────

    @Test
    fun everyWordMustBeThere_inAnyCase_andTheFirstIsMarked() {
        val hits = userCaptionHits(mapOf("a" to "Oma's 80th, Linz", "b" to "Linz at night"), "oma LINZ")
        assertEquals(mapOf("a" to "\u0002Oma\u0003's 80th, Linz"), hits)
    }

    @Test
    fun aBlankQueryOrCaption_findsNothing() {
        assertTrue(userCaptionHits(mapOf("a" to "Lake"), "   ").isEmpty())
        assertTrue(userCaptionHits(mapOf("a" to "  "), "lake").isEmpty())
    }

    // ── the search ────────────────────────────────────────────────────────────────────────────

    @Test
    fun aPhotoIsFoundByTheCaptionTheUserWrote_quotedInItsBadge_afterName() = vmTest(dispatcher) { vms ->
        val named = photo("lake.jpg")
        val captioned = photo("IMG_0042.jpg", 1)
        val repo = MockPhotosRepository(listOf(named, captioned)).apply {
            userCaptions[captioned.contentId] = "Swimming in the lake at dawn"
        }
        val vm = vms.own(PhotoSearchViewModel(repo))
        vm.onQueryChanged("lake")
        testScheduler.advanceUntilIdle()

        val hits = vm.state.value.hits
        assertEquals(listOf(named.path, captioned.path), hits.map { it.photo.path })
        assertEquals(setOf(PhotoHitSource.CAPTION), hits[1].sources)
        assertEquals("“Swimming in the lake at dawn”", PhotoSearchCopy.badge(hits[1]))
    }

    /** ⚠ No index needed: found where text search is not asked at all (iOS). */
    @Test
    fun foundWithoutTheTextIndex() = vmTest(dispatcher) { vms ->
        val captioned = photo("IMG_0042.jpg")
        val repo = MockPhotosRepository(listOf(captioned)).apply { userCaptions[captioned.contentId] = "Lake" }
        val vm = vms.own(PhotoSearchViewModel(repo, searchText = false))
        vm.onQueryChanged("lake")
        testScheduler.advanceUntilIdle()

        assertEquals(listOf(captioned.path), vm.state.value.hits.map { it.photo.path })
    }

    /** ⚠ The user's words, not the index's, lead the badge when both found the photo. */
    @Test
    fun foundByBoth_isOneRow_withTheUsersWords() = vmTest(dispatcher) { vms ->
        val p = photo("IMG_0042.jpg")
        val repo = MockPhotosRepository(listOf(p)).apply {
            userCaptions[p.contentId] = "My lake"
            textOutcome = listOf(p to "File says \u0002lake\u0003") to TextSearchStatus.Available
        }
        val vm = vms.own(PhotoSearchViewModel(repo))
        vm.onQueryChanged("lake")
        testScheduler.advanceUntilIdle()

        val hit = vm.state.value.hits.single()
        assertEquals(setOf(PhotoHitSource.CAPTION, PhotoHitSource.TEXT), hit.sources)
        assertEquals("“My lake”", PhotoSearchCopy.badge(hit))
    }

    @Test
    fun aTrashedPhoto_isNeverCited() = vmTest(dispatcher) { vms ->
        val p = photo("IMG_0042.jpg")
        val repo = MockPhotosRepository(listOf(p)).apply { userCaptions[p.contentId] = "Lake" }
        repo.trash(p)
        val vm = vms.own(PhotoSearchViewModel(repo))
        vm.onQueryChanged("lake")
        testScheduler.advanceUntilIdle()

        assertTrue(vm.state.value.hits.isEmpty())
    }

    /** ⚠⚠ A failed read is "could not look", with its own line, never "nothing matched". */
    @Test
    fun aFailedRead_isSaid() = vmTest(dispatcher) { vms ->
        val named = photo("lake.jpg")
        val repo = MockPhotosRepository(listOf(named)).apply { userCaptionSearchFails = true }
        val vm = vms.own(PhotoSearchViewModel(repo))
        vm.onQueryChanged("lake")
        testScheduler.advanceUntilIdle()

        val state = vm.state.value
        assertTrue(PhotoHitSource.CAPTION in state.couldNotLook)
        assertTrue(PhotoSearchCopy.CAPTION_FAILED in state.layout.notes, "${state.layout.notes}")
        assertFalse(state.hits.isEmpty(), "the other sources still answer")
    }
}
