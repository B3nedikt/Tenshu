package app.tenshu.photos

import app.tenshu.photos.data.MockPhotosRepository
import app.tenshu.photos.data.photoTextCandidates
import app.tenshu.photos.data.searchableByWords
import app.tenshu.photos.data.textHitsShown
import kotlinx.coroutines.test.runTest
import app.tenshu.photos.model.Photo
import app.tenshu.photos.model.PhotoHit
import app.tenshu.photos.model.PhotoHitSource
import app.tenshu.photos.model.SemanticSearchStatus
import app.tenshu.photos.model.TextSearchStatus
import app.tenshu.photos.ui.screens.search.PhotoSearchCopy
import app.tenshu.photos.ui.screens.search.PhotoSearchLayout
import app.tenshu.photos.ui.screens.search.PhotoSearchUiState
import app.tenshu.photos.ui.screens.search.PhotoSearchViewModel
import app.tenshu.photos.ui.screens.search.TextSwitchHome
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
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Search source 4: the words a photo carries, its caption or text in it
 * (`photos-embedded-captions.md` CAP-D4).
 */
class PhotoTextSearchTest {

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

    @Test
    fun aPhotoFoundByItsCaptionCarriesItsWords_andComesAfterTagsBeforeLooksLike() = vmTest(dispatcher) { vms ->
        val named = photo("wedding.jpg")
        val captioned = photo("IMG_0042.jpg", 1)
        val similar = photo("IMG_0099.jpg", 2)
        val repo = MockPhotosRepository(listOf(named, captioned, similar))
        repo.textOutcome = listOf(captioned to "Anna's \u0002wedding\u0003 in Lyon") to TextSearchStatus.Available
        repo.semanticOutcome = listOf(similar) to SemanticSearchStatus.Available

        val vm = vms.own(PhotoSearchViewModel(repo))
        vm.onQueryChanged("wedding")
        testScheduler.advanceUntilIdle()

        val state = vm.state.value
        assertEquals(listOf(named.path, captioned.path, similar.path), state.hits.map { it.photo.path })
        val hit = state.hits[1]
        assertEquals(setOf(PhotoHitSource.TEXT), hit.sources)
        assertEquals("“Anna's wedding in Lyon”", PhotoSearchCopy.badge(hit))
        assertEquals(TextSearchStatus.Available, state.textStatus)
    }

    /** ⚠⚠ A refusal is never "nothing matched": the line says the words were not searched, and why. */
    @Test
    fun searchInsideDocumentsOff_isSaidOverAnEmptyAnswer_andOnlyThere() = vmTest(dispatcher) { vms ->
        val repo = MockPhotosRepository(listOf(photo("cat.jpg")))
        repo.textOutcome = emptyList<Pair<Photo, String>>() to TextSearchStatus.Unavailable("noConsent")
        val vm = vms.own(PhotoSearchViewModel(repo))

        vm.onQueryChanged("wedding")
        testScheduler.advanceUntilIdle()
        val empty = vm.state.value
        assertTrue(empty.isEmpty)
        assertTrue(empty.layout.notes.any { "\"Search inside documents\"" in it }, "${empty.layout.notes}")

        // ⚠ Not under results: off by default, it would sit under every search.
        vm.onQueryChanged("cat")
        testScheduler.advanceUntilIdle()
        assertFalse(vm.state.value.layout.notes.any { "Search inside documents" in it }, "${vm.state.value.layout.notes}")
    }

    @Test
    fun aSourceThatFailed_isCouldNotLook_withItsOwnLine() = vmTest(dispatcher) { vms ->
        val repo = MockPhotosRepository(listOf(photo("wedding.jpg")))
        repo.textOutcome = emptyList<Pair<Photo, String>>() to TextSearchStatus.Failed
        val vm = vms.own(PhotoSearchViewModel(repo))

        vm.onQueryChanged("wedding")
        testScheduler.advanceUntilIdle()

        assertTrue(PhotoHitSource.TEXT in vm.state.value.couldNotLook)
        assertTrue(PhotoSearchCopy.TEXT_FAILED in vm.state.value.layout.notes)
    }

    /** ⚠ iOS: Photos' graph has no text index there, so the source is never asked and says nothing. */
    @Test
    fun whereThereIsNoIndex_theSourceIsNeverAsked() = vmTest(dispatcher) { vms ->
        val repo = MockPhotosRepository(listOf(photo("cat.jpg")))
        val vm = vms.own(PhotoSearchViewModel(repo, searchText = false))

        vm.onQueryChanged("wedding")
        testScheduler.advanceUntilIdle()

        assertTrue(repo.textQueries.isEmpty())
        assertNull(vm.state.value.textStatus)
        assertTrue(vm.state.value.layout.notes.none { "Captions" in it })
    }

    @Test
    fun onlyRefusalsWithACauseGetALine() {
        assertNull(PhotoSearchCopy.textOff(TextSearchStatus.Available))
        assertNull(PhotoSearchCopy.textOff(TextSearchStatus.Failed))
        assertNull(PhotoSearchCopy.textOff(TextSearchStatus.Unavailable("queryTooShort")))
        for (reason in listOf("noConsent", "notIndexed", "indexOutOfStep", "noIndex", "somethingNew")) {
            assertTrue(PhotoSearchCopy.textOff(TextSearchStatus.Unavailable(reason)) != null, reason)
        }
    }

    /**
     * `photos-ios-text-search.md` §6: on iOS the switch is Drive's, not Control's (Control-on-iOS has
     * none). ⚠ A line that names a screen which is not there is worse than none.
     */
    @Test
    fun theConsentLineNamesWhereTheSwitchIsOnThisPlatform() {
        val off = TextSearchStatus.Unavailable("noConsent")
        assertTrue("in Control, under Settings → Models" in PhotoSearchCopy.textOff(off).orEmpty())
        val ios = PhotoSearchCopy.textOff(off, TextSwitchHome.DRIVE).orEmpty()
        assertTrue("in Drive, under Settings → Search inside documents" in ios, ios)
        assertTrue("Control" !in ios, ios)
        // And through the layout, from the view model's fixed home.
        val state = PhotoSearchUiState(query = "receipt", settled = true, textStatus = off, textSwitch = TextSwitchHome.DRIVE)
        assertTrue(state.layout.notes.any { "in Drive" in it }, state.layout.notes.toString())
    }

    /** "Nothing was looked through" stays false while the words were searched. */
    @Test
    fun theWordsCountAsLooking() {
        val state = PhotoSearchUiState(
            query = "wedding",
            settled = true,
            semanticStatus = SemanticSearchStatus.Unavailable("noBackend"),
            couldNotLook = setOf(PhotoHitSource.NAME, PhotoHitSource.LABEL),
            textStatus = TextSearchStatus.Available,
        )
        assertEquals(
            PhotoSearchLayout.Body.CouldNotLook(PhotoSearchCopy.couldNotLook(nothingLooked = false)),
            state.layout.body,
        )
    }

    /**
     * ⚠⚠ A redacted photo is never a text hit: the index holds its original's words, and finding it
     * by a word the user blacked out shows what the edit hides. ⚠ Resolved only until the list is full.
     */
    @Test
    fun aRedactedPhotoIsNeverATextHit_andResolvingStopsAtTheLimit() = runTest {
        val paths = (1..10).map { "/Backup/Phone/IMG_$it.jpg" }
        val resolved = mutableListOf<String>()
        val hits = textHitsShown(
            candidates = paths.map { it to "words" },
            limit = 3,
            resolve = { path -> resolved += path; Photo(path, 0L, isVideo = false, contentId = "c-$path") },
            redacted = { contentId -> contentId == "c-/Backup/Phone/IMG_2.jpg" },
        )
        assertEquals(listOf(paths[0], paths[2], paths[3]), hits.map { it.first.path })
        assertEquals(paths.take(4), resolved, "nothing past the fourth is read")

        // A file gone or trashed resolves to nothing, and is skipped.
        assertEquals(listOf(paths[1]), textHitsShown(paths.take(2).map { it to "w" }, 5, { p -> if (p == paths[0]) null else Photo(p, 0L, isVideo = false, contentId = p) }, { false }).map { it.first.path })
    }

    @Test
    fun theExcerptAtTheEdges_withNoMarker_andEmpty() {
        val long = "\u0002Harbour\u0003 " + "y".repeat(80)
        assertTrue(PhotoSearchCopy.excerpt(long).startsWith("Harbour") && PhotoSearchCopy.excerpt(long).endsWith("…"))
        val end = "x".repeat(80) + " the \u0002end\u0003"
        assertTrue(PhotoSearchCopy.excerpt(end).startsWith("…") && PhotoSearchCopy.excerpt(end).endsWith("end"), PhotoSearchCopy.excerpt(end))
        assertTrue(PhotoSearchCopy.excerpt("z".repeat(80)).endsWith("…"))
        assertEquals("", PhotoSearchCopy.excerpt(""))
        // ⚠ Never half an emoji at a cut.
        val emoji = "😀".repeat(40)
        val cut = PhotoSearchCopy.excerpt(emoji).removePrefix("…").removeSuffix("…")
        assertTrue(cut.isNotEmpty() && !cut.first().isLowSurrogate() && !cut.last().isHighSurrogate(), cut)
        // An empty snippet is no quote at all.
        assertEquals("words in it", PhotoSearchCopy.badge(PhotoHit(photo("a.jpg"), setOf(PhotoHitSource.TEXT), matchedText = "")))
    }

    /** ⚠ A query too short to ask counts as NOT looking: "Nothing turned up in what was looked through" would lie. */
    @Test
    fun aQueryTooShortToAsk_isNotLooking() {
        val state = PhotoSearchUiState(
            query = "do",
            settled = true,
            semanticStatus = SemanticSearchStatus.Unavailable("noBackend"),
            couldNotLook = setOf(PhotoHitSource.NAME, PhotoHitSource.CAPTION, PhotoHitSource.LABEL),
            textStatus = TextSearchStatus.Unavailable("queryTooShort"),
        )
        assertEquals(
            PhotoSearchLayout.Body.CouldNotLook(PhotoSearchCopy.couldNotLook(nothingLooked = true)),
            state.layout.body,
        )
        assertTrue(state.layout.notes.none { "Captions" in it }, "and says nothing about it")
    }

    @Test
    fun theExcerptCentresOnTheMatch_andShowsNoMarkup() {
        assertEquals("a short caption", PhotoSearchCopy.excerpt("a \u0002short\u0003 caption"))
        val long = "x".repeat(60) + " the \u0002harbour\u0003 at dusk " + "y".repeat(60)
        val excerpt = PhotoSearchCopy.excerpt(long)
        assertTrue("harbour" in excerpt && excerpt.startsWith("…") && excerpt.endsWith("…"), excerpt)
        assertFalse('\u0002' in excerpt || '\u0003' in excerpt)
        assertTrue(excerpt.length <= PhotoSearchCopy.EXCERPT_CHARS + 2, excerpt)
    }

    @Test
    fun aBadgeLeadsWithATagOverTheWords_andTheWordsOverLooksLike() {
        val p = photo("a.jpg")
        assertEquals(PhotoHitSource.LABEL, PhotoHit(p, setOf(PhotoHitSource.TEXT, PhotoHitSource.LABEL)).primarySource)
        assertEquals(PhotoHitSource.TEXT, PhotoHit(p, setOf(PhotoHitSource.TEXT, PhotoHitSource.SEMANTIC)).primarySource)
    }

    /** ⚠ Narrowed to photos by name before any row read, one per path, in rank order. */
    @Test
    fun onlyImagesAreCandidates_oncePerPath() {
        val matches = listOf(
            "/Docs/wedding-plan.pdf" to "a",
            "/Backup/Phone/IMG_1.HEIC" to "b",
            "/Backup/Phone/notes.txt" to "c",
            "/Backup/Phone/IMG_2.jpg" to "d",
            "/Backup/Phone/IMG_1.HEIC" to "e",
            "/Backup/Phone/clip.mp4" to "f",
        )
        assertEquals(
            listOf("/Backup/Phone/IMG_1.HEIC" to "b", "/Backup/Phone/IMG_2.jpg" to "d"),
            photoTextCandidates(matches),
        )
    }

    @Test
    fun aQueryOfOnlyShortWordsIsNotAsked() {
        assertFalse(searchableByWords("do"))
        assertFalse(searchableByWords("a to be"))
        assertTrue(searchableByWords("dog"))
        assertTrue(searchableByWords("a dog"))
    }
}
