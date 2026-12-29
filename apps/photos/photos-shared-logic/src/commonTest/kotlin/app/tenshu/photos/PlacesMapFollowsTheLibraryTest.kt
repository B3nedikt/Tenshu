package app.tenshu.photos

import app.tenshu.photos.data.MockPhotosRepository
import app.tenshu.photos.data.PhotosRepository
import app.tenshu.photos.model.Photo
import app.tenshu.photos.ui.screens.collections.CollectionsViewModel
import app.tenshu.photos.ui.screens.places.PlacesMapArea
import app.tenshu.photos.ui.screens.places.PlacesMapCopy
import app.tenshu.photos.ui.screens.places.PlacesMapViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.setMain
import org.tenshu.viewmodel.test.vmTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** An open places map fills in as photographs arrive, and never takes the map from under the user. */
@OptIn(ExperimentalCoroutinesApi::class)
class PlacesMapFollowsTheLibraryTest {

    @AfterTest fun tearDown() = Dispatchers.resetMain()

    private class Library(private val inner: MockPhotosRepository = MockPhotosRepository(emptyList())) : PhotosRepository by inner {
        var photos: List<Photo>? = emptyList()
        var reads = 0
        var hold: CompletableDeferred<Unit>? = null
        override suspend fun allMediaRead(): List<Photo>? {
            reads++
            val answer = photos
            hold?.await()
            return answer
        }
    }

    private class Fixture(
        val scope: TestScope,
        val library: Library,
        val revision: MutableStateFlow<Long>,
        val syncing: MutableStateFlow<Boolean>,
        val vm: PlacesMapViewModel,
    ) {
        private var screen: Job? = null
        val state get() = vm.state.value

        fun show() {
            screen = scope.backgroundScope.launch { vm.state.collect { } }
            scope.runCurrent()
        }

        fun hide() {
            screen?.cancel()
            scope.runCurrent()
        }

        fun arrive(vararg photos: Photo) {
            library.photos = library.photos.orEmpty() + photos
            revision.update { it + 1 }
            scope.runCurrent()
        }

        fun settle() {
            scope.advanceTimeBy(PlacesMapViewModel.SYNC_OVER_MS + 1)
            scope.runCurrent()
        }

        fun nextRead() {
            scope.advanceTimeBy(CollectionsViewModel.FOLLOW_SPACING_MIN_MS + 1)
            scope.runCurrent()
        }
    }

    private fun map(vararg photos: Photo, syncing: Boolean = false, body: suspend Fixture.() -> Unit) {
        val main = StandardTestDispatcher()
        Dispatchers.setMain(main)
        vmTest(main) { vms ->
            val library = Library().also { it.photos = photos.toList() }
            val revision = MutableStateFlow(0L)
            val pulling = MutableStateFlow(syncing)
            val vm = vms.own(PlacesMapViewModel(library, { 0L }, revision = revision, syncing = pulling))
            Fixture(this, library, revision, pulling, vm).body()
        }
    }

    private val munich = photo("munich", 5, 481_371_000L, 115_754_000L)
    private val nearby = photo("nearby", 4, 481_371_000L, 115_754_000L)
    private val rome = photo("rome", 3, 419_028_000L, 124_964_000L)
    private val bavaria = PlacesMapArea.ofDegrees(south = 47.0, west = 9.0, north = 50.5, east = 13.9)

    private fun photo(name: String, at: Long, lat: Long?, lng: Long?) =
        Photo("/$name.jpg", at, isVideo = false, contentId = name, latE7 = lat, lngE7 = lng)

    @Test
    fun aMapOpenedBeforeItsPhotographsArriveSaysSo_andThenDrawsThem() = map(syncing = true) {
        show()
        assertEquals(PlacesMapCopy.SYNCING, state.statusText)

        arrive(munich)
        nextRead()

        assertEquals(listOf(munich), state.photos)
        assertEquals(null, state.statusText)
    }

    @Test
    fun theEndOfASyncIsReadBeforeTheMapSaysThereIsNothing() = map(syncing = true) {
        show()
        // The rows are here, and nothing has said so yet.
        library.photos = listOf(munich)
        val seen = mutableListOf<String?>()
        scope.backgroundScope.launch { vm.state.collect { seen += it.statusText } }
        syncing.value = false
        settle()

        assertEquals(listOf(munich), state.photos)
        assertFalse(PlacesMapCopy.EMPTY in seen)
    }

    @Test
    fun aLibraryWithNoLocationsSaysSoOnceTheSyncIsOver() = map(photo("x", 1, null, null), syncing = true) {
        show()
        syncing.value = false
        settle()
        assertEquals(PlacesMapCopy.EMPTY, state.statusText)
    }

    /** The smoothed signal says "no" first, whatever is going on, and "yes" 700 ms later. */
    @Test
    fun beforeTheSyncSignalHasSettledTheMapDoesNotSayThereIsNothing() = map(syncing = false) {
        show()
        assertEquals(PlacesMapCopy.LOADING, state.statusText)
        assertTrue(state.busy)
        scope.advanceTimeBy(700)
        syncing.value = true
        scope.runCurrent()
        assertEquals(PlacesMapCopy.SYNCING, state.statusText)
    }

    @Test
    fun aSyncWhoseLastReadFailsIsStillSyncing_untilARetrySucceeds() = map(syncing = true) {
        show()
        library.photos = null
        syncing.value = false
        settle()
        assertEquals(PlacesMapCopy.SYNCING, state.statusText)
        library.photos = listOf(munich)
        scope.advanceTimeBy(CollectionsViewModel.FOLLOW_SPACING_MAX_MS + 1)
        scope.runCurrent()
        assertEquals(listOf(munich), state.photos)
    }

    /** The map frames a grown library itself; an opening from here would do it under a user mid-gesture. */
    @Test
    fun onlyShowAllMakesANewOpening() = map(munich) {
        show()
        arrive(rome)
        nextRead()
        assertEquals(2, state.libraryCount)
        assertEquals(0, state.opening)
        vm.showAll()
        assertEquals(1, state.opening)
    }

    /** ⚠⚠ PM-D5. */
    @Test
    fun aMapTheUserMovedKeepsItsAreaWhilePhotographsArrive() = map(munich) {
        show()
        vm.onVisibleArea(bavaria)
        arrive(rome)
        nextRead()

        assertEquals(2, state.libraryCount)
        assertEquals(2, state.points.size, "the heat map has it")
        assertEquals(listOf(munich), state.photos, "the list still follows the area")
        assertEquals(0, state.opening)
    }

    /** A first sync changes the library for minutes, and every read takes Control's time from it. */
    @Test
    fun aBurstIsOneReadPerSpacing_andItsLastChangeIsRead() = map(munich) {
        show()
        val before = library.reads
        repeat(50) { arrive(photo("p$it", 1, 481_371_000L, 115_754_000L)) }
        assertEquals(before + 1, library.reads)
        nextRead()
        assertEquals(before + 2, library.reads)
        assertEquals(51, state.libraryCount)
        scope.advanceTimeBy(120_000)
        assertEquals(before + 2, library.reads, "nothing changed since")
    }

    @Test
    fun aChangeDuringAReadIsOwedAnother() = map(munich) {
        library.hold = CompletableDeferred()
        show()
        arrive(rome)
        library.hold!!.complete(Unit)
        scope.runCurrent()
        nextRead()
        assertEquals(2, state.libraryCount)
    }

    @Test
    fun aChangeThatIsNoNewPhotographKeepsTheMapsLists() = map(munich) {
        show()
        val points = state.points
        val photos = state.mapPhotos
        arrive()
        nextRead()
        assertSame(points, state.points)
        assertSame(photos, state.mapPhotos)
    }

    @Test
    fun aReadThatFailsKeepsWhatTheMapShows_andIsTriedAgain() = map(munich) {
        show()
        library.photos = null
        revision.value = 1
        scope.runCurrent()
        assertFalse(state.failed)
        assertEquals(listOf(munich), state.photos)

        library.photos = listOf(munich, rome)
        scope.advanceTimeBy(CollectionsViewModel.FOLLOW_SPACING_MAX_MS + 1)
        scope.runCurrent()
        assertEquals(2, state.libraryCount)
    }

    @Test
    fun aHiddenMapReadsNothing_andCatchesUpWhenItIsBack() = map(munich) {
        show()
        hide()
        scope.advanceUntilIdle()
        val reads = library.reads
        arrive(rome)
        scope.advanceTimeBy(60_000)
        assertEquals(reads, library.reads)
        assertTrue(syncing.subscriptionCount.value == 0)

        show()
        assertEquals(2, state.libraryCount)
    }
}
