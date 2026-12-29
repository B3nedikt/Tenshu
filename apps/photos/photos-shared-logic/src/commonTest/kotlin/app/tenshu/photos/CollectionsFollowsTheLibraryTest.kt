package app.tenshu.photos

import app.tenshu.photos.data.MockPhotosRepository
import app.tenshu.photos.data.PhotosRepository
import app.tenshu.photos.model.Photo
import app.tenshu.photos.ui.screens.collections.CollectionsViewModel
import app.tenshu.photos.ui.screens.collections.SectionLoad
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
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

/**
 * The Compose shells' Collections, whose repository has no `libraryWatch`: an open tab follows the
 * realm's changes (`photos-app.md` §36), and a closed one costs Control nothing.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CollectionsFollowsTheLibraryTest {

    @AfterTest fun tearDown() = Dispatchers.resetMain()

    /** A library that grows, and a count of its walks. */
    private class Library(private val inner: MockPhotosRepository) : PhotosRepository by inner {
        var photos = listOf(Photo("/a.jpg", 1_000L, isVideo = false, contentId = "a"))
        var walks = 0
        var hold: CompletableDeferred<Unit>? = null

        override suspend fun allPhotosRead(): List<Photo> {
            walks++
            hold?.await()
            return photos
        }
    }

    private class Fixture(
        val scope: TestScope,
        val library: Library,
        val changes: MutableSharedFlow<Unit>,
        val vm: CollectionsViewModel,
    ) {
        /** What Photos' nav item does: refresh, and the tab is on screen. */
        fun tapTab() {
            vm.refresh()
            vm.setShown("tab", true)
            scope.advanceUntilIdle()
        }

        fun arrive() {
            library.photos += Photo("/p${library.photos.size}.jpg", 1_000L, isVideo = false, contentId = "p${library.photos.size}")
            check(changes.tryEmit(Unit))
        }

        val shownPhotos get() = vm.state.value.years.sumOf { it.photos.size }
        val followers get() = changes.subscriptionCount.value
    }

    private fun tab(body: suspend Fixture.() -> Unit) {
        val main = StandardTestDispatcher()
        Dispatchers.setMain(main)
        vmTest(main) { vms ->
            val library = Library(MockPhotosRepository())
            val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 64)
            val vm = vms.own(CollectionsViewModel(library, libraryChanges = changes))
            advanceUntilIdle()
            Fixture(this, library, changes, vm).body()
        }
    }

    @Test
    fun aPhotographThatArrivesWhileTheTabIsOpenIsDrawn() = tab {
        tapTab()
        assertEquals(1, shownPhotos)
        val walks = library.walks

        arrive()
        scope.advanceUntilIdle()

        assertEquals(2, shownPhotos)
        assertEquals(walks + 1, library.walks)
    }

    @Test
    fun openingTheTabIsOneWalk() = tab {
        val walks = library.walks
        tapTab()
        assertEquals(walks + 1, library.walks)
    }

    /** ⚠ A first sync: thousands of arrivals over minutes, and every walk takes Control's time from it. */
    @Test
    fun aLongSyncIsAFewWalks_andItsLastPhotographIsDrawn() = tab {
        tapTab()
        val walks = library.walks

        repeat(300) {
            arrive()
            scope.advanceTimeBy(200)
        }
        val during = library.walks - walks
        scope.advanceUntilIdle()

        // 60 s of arrivals, a walk at most every 5 s.
        assertEquals(true, during in 5..12, "$during walks")
        assertEquals(301, shownPhotos)
    }

    @Test
    fun aClosedTabIsNotFollowed_andComingBackWalksOnce() = tab {
        tapTab()
        assertEquals(1, followers)
        vm.setShown("tab", false)
        scope.advanceUntilIdle()
        assertEquals(0, followers, "nobody is looking")
        val walks = library.walks

        arrive() // heard by nobody
        scope.advanceUntilIdle()
        assertEquals(walks, library.walks)

        vm.setShown("tab", true) // the app is back in front, with no tap
        scope.advanceUntilIdle()
        assertEquals(1, followers)
        assertEquals(walks + 1, library.walks)
        assertEquals(2, shownPhotos)
    }

    /** ⚠ The walk that is running began before the change nobody heard; it may not have seen it. */
    @Test
    fun comingBackWhileAnOldWalkStillRuns_walksAgain() = tab {
        tapTab()
        library.hold = CompletableDeferred()
        vm.refresh()
        vm.setShown("tab", false)
        scope.advanceTimeBy(CollectionsViewModel.UNFOLLOW_AFTER_MS + 1)
        scope.runCurrent()
        assertEquals(0, followers)
        val walks = library.walks

        vm.setShown("tab", true)
        scope.runCurrent()
        library.hold?.complete(Unit)
        scope.advanceUntilIdle()
        assertEquals(walks + 1, library.walks)
    }

    @Test
    fun turningThePhoneWalksNothing_andStaysFollowed() = tab {
        tapTab()
        val walks = library.walks
        vm.setShown("tab", false)
        scope.advanceTimeBy(500)
        vm.setShown("tab", true)
        scope.advanceUntilIdle()

        assertEquals(walks, library.walks)
        assertEquals(1, followers)
    }

    /** ⚠ Every section the user can read keeps its words: an empty People must not blink during a sync. */
    @Test
    fun aRefreshNobodyAskedForDoesNotBlankASection() = tab {
        tapTab()
        library.hold = CompletableDeferred()
        val walks = library.walks
        arrive()
        scope.advanceTimeBy(1_000)
        scope.runCurrent()
        assertEquals(walks + 1, library.walks, "the walk is running")

        val state = vm.state.value
        assertEquals(
            setOf(SectionLoad.LOADED),
            setOf(state.albumsLoad, state.libraryLoad, state.placesLoad, state.thingsLoad, state.peopleLoad),
        )
        library.hold?.complete(Unit)
        scope.advanceUntilIdle()
        assertEquals(2, shownPhotos)
    }
}
