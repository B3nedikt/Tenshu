package app.tenshu.photos

import app.tenshu.photos.data.ExifReadResult
import app.tenshu.photos.data.MockPhotosRepository
import app.tenshu.photos.data.PhotosRepository
import app.tenshu.photos.model.Photo
import app.tenshu.photos.ui.screens.viewer.PhotoViewerViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.tenshu.core.file.MediaMetadata
import org.tenshu.viewmodel.test.vmTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * *Show captions* in the viewer (`photos-embedded-captions.md` CAP-D5, §12).
 *
 * ⚠⚠ Each page's read can be a read of the file, so most of these are about when it does NOT happen.
 */
class ViewerCaptionsTest {

    private val dispatcher = StandardTestDispatcher()

    @BeforeTest fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterTest fun tearDown() = Dispatchers.resetMain()

    private fun photo(path: String, video: Boolean = false) = Photo(path, 1_000L, isVideo = video, contentId = "c$path")

    /** Originals here for [local] (their caption, or none), elsewhere for every other path. */
    private class Library(
        val mock: MockPhotosRepository = MockPhotosRepository(),
        private val local: Map<String, String?> = emptyMap(),
    ) : PhotosRepository by mock {
        val exifReads = mutableListOf<String>()

        override suspend fun photographicSettings(path: String): ExifReadResult {
            exifReads += path
            if (path !in local) return ExifReadResult.NotOnDevice
            return ExifReadResult.Read(MediaMetadata(description = local[path]))
        }
    }

    private fun library(on: Boolean, local: Map<String, String?> = emptyMap()) =
        Library(MockPhotosRepository().apply { captionsInViewer = on }, local)

    @Test
    fun offByDefault_readsNothing_onAnyPage() = vmTest(dispatcher) { vms ->
        val repo = library(on = false, local = mapOf("/a.jpg" to "Lake", "/b.jpg" to "Hill"))
        val vm = vms.own(PhotoViewerViewModel(repo, photo("/a.jpg")))
        testScheduler.advanceUntilIdle()
        vm.onPhotoShown(photo("/b.jpg"))
        testScheduler.advanceUntilIdle()

        assertFalse(vm.state.value.captionsShown)
        assertNull(vm.state.value.pageCaption)
        assertTrue(repo.exifReads.isEmpty())
        assertTrue(repo.mock.syncedCaptionReads.isEmpty())
    }

    @Test
    fun switchedOn_showsTheFilesCaption_whereTheOriginalIsHere() = vmTest(dispatcher) { vms ->
        val repo = library(on = true, local = mapOf("/a.jpg" to "Harbour at dusk"))
        val vm = vms.own(PhotoViewerViewModel(repo, photo("/a.jpg")))
        testScheduler.advanceUntilIdle()

        assertTrue(vm.state.value.captionsShown)
        assertEquals("Harbour at dusk", vm.state.value.pageCaption)
        assertTrue(repo.mock.syncedCaptionReads.isEmpty(), "the file answered; nothing fetched")
    }

    @Test
    fun anOriginalElsewhere_showsThePublishedCaption() = vmTest(dispatcher) { vms ->
        val repo = library(on = true).apply { mock.syncedCaptions["/a.jpg"] = "Published" }
        val vm = vms.own(PhotoViewerViewModel(repo, photo("/a.jpg")))
        testScheduler.advanceUntilIdle()

        assertEquals("Published", vm.state.value.pageCaption)
    }

    /** ⚠⚠ A fling reads only the page it comes to rest on. */
    @Test
    fun aFlingReadsOnlyThePageItStopsOn() = vmTest(dispatcher) { vms ->
        val repo = library(on = true, local = mapOf("/a.jpg" to "A", "/b.jpg" to "B", "/c.jpg" to "C", "/d.jpg" to "D"))
        val vm = vms.own(PhotoViewerViewModel(repo, photo("/a.jpg")))
        testScheduler.runCurrent()
        vm.onPhotoShown(photo("/b.jpg"))
        testScheduler.runCurrent()
        vm.onPhotoShown(photo("/c.jpg"))
        testScheduler.runCurrent()
        vm.onPhotoShown(photo("/d.jpg"))
        testScheduler.advanceUntilIdle()

        assertEquals(listOf("/d.jpg"), repo.exifReads)
        assertEquals("D", vm.state.value.pageCaption)
    }

    /** ⚠ Never another page's caption: cleared with the page, and back again without a read. */
    @Test
    fun swipingAwayClearsIt_andSwipingBackReadsNothingAgain() = vmTest(dispatcher) { vms ->
        val repo = library(on = true, local = mapOf("/a.jpg" to "A", "/b.jpg" to null))
        val vm = vms.own(PhotoViewerViewModel(repo, photo("/a.jpg")))
        testScheduler.advanceUntilIdle()

        vm.onPhotoShown(photo("/b.jpg"))
        assertNull(vm.state.value.pageCaption, "cleared in the same emission as the page")
        testScheduler.advanceUntilIdle()
        assertNull(vm.state.value.pageCaption, "b has none")

        vm.onPhotoShown(photo("/a.jpg"))
        assertEquals("A", vm.state.value.pageCaption, "known, so shown at once")
        vm.onPhotoShown(photo("/b.jpg"))
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("/a.jpg", "/b.jpg"), repo.exifReads, "none read twice, including the one with none")
    }

    @Test
    fun theToggle_isStoredForThisDevice_andReadsTheCurrentPage() = vmTest(dispatcher) { vms ->
        val repo = library(on = false, local = mapOf("/a.jpg" to "A"))
        val vm = vms.own(PhotoViewerViewModel(repo, photo("/a.jpg")))
        testScheduler.advanceUntilIdle()

        vm.toggleCaptions()
        testScheduler.advanceUntilIdle()
        assertTrue(repo.mock.captionsInViewer)
        assertEquals("A", vm.state.value.pageCaption)

        vm.toggleCaptions()
        testScheduler.advanceUntilIdle()
        assertFalse(repo.mock.captionsInViewer)
        assertNull(vm.state.value.pageCaption)
    }

    @Test
    fun aVideoReadsNothing() = vmTest(dispatcher) { vms ->
        val repo = library(on = true)
        val vm = vms.own(PhotoViewerViewModel(repo, photo("/clip.mp4", video = true)))
        testScheduler.advanceUntilIdle()

        assertTrue(repo.exifReads.isEmpty())
        assertTrue(repo.mock.syncedCaptionReads.isEmpty())
    }

    /** A stored switch whose read waits until [release] completes, and a store that refuses. */
    private class SlowSwitch(private val delegate: PhotosRepository) : PhotosRepository by delegate {
        val release = CompletableDeferred<Unit>()
        /** ⚠ What was stored when the read began: the user's later writes must not answer it. */
        override suspend fun showsCaptionsInViewer(): Boolean {
            val stored = delegate.showsCaptionsInViewer()
            release.await()
            return stored
        }
    }

    /** ⚠⚠ A slow read of the stored switch never overrules what the user chose meanwhile. */
    @Test
    fun theUsersChoice_beatsAStoredSwitchThatLandsLater() = vmTest(dispatcher) { vms ->
        val lib = library(on = true, local = mapOf("/a.jpg" to "A"))
        val repo = SlowSwitch(lib)
        val vm = vms.own(PhotoViewerViewModel(repo, photo("/a.jpg")))
        testScheduler.advanceUntilIdle()

        vm.toggleCaptions() // on
        vm.toggleCaptions() // and off again, before the stored "on" was read
        repo.release.complete(Unit)
        testScheduler.advanceUntilIdle()

        assertFalse(vm.state.value.captionsShown)
        assertNull(vm.state.value.pageCaption)
    }

    /** ⚠ Switched off, a swipe back to a page read earlier does not carry its caption into state. */
    @Test
    fun switchedOff_aKnownPageCarriesNoCaption() = vmTest(dispatcher) { vms ->
        val repo = library(on = true, local = mapOf("/a.jpg" to "A", "/b.jpg" to "B"))
        val vm = vms.own(PhotoViewerViewModel(repo, photo("/a.jpg")))
        testScheduler.advanceUntilIdle()
        vm.toggleCaptions()
        vm.onPhotoShown(photo("/b.jpg"))
        vm.onPhotoShown(photo("/a.jpg"))
        testScheduler.advanceUntilIdle()

        assertNull(vm.state.value.pageCaption)
    }
}
