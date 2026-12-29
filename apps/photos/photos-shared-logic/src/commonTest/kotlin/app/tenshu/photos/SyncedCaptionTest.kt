package app.tenshu.photos

import app.tenshu.photos.data.ExifReadResult
import app.tenshu.photos.data.MockPhotosRepository
import app.tenshu.photos.data.PhotosRepository
import kotlinx.coroutines.CompletableDeferred
import app.tenshu.photos.model.Photo
import app.tenshu.photos.ui.screens.viewer.AboutSheetContent
import app.tenshu.photos.ui.screens.viewer.PhotoViewerViewModel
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
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The About sheet's caption for a photo whose original is elsewhere: the one another device published
 * (`photos-embedded-captions.md` CAP-D3 step 1, §11).
 *
 * ⚠⚠ It fetches, so the tests that matter are about when it is NOT read.
 */
class SyncedCaptionTest {

    private val dispatcher = StandardTestDispatcher()

    @BeforeTest fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterTest fun tearDown() = Dispatchers.resetMain()

    private fun photo(path: String) = Photo(path, 1_000L, isVideo = false, contentId = "c$path")

    private fun caption(vm: PhotoViewerViewModel) = AboutSheetContent.of(vm.state.value) { it.toString() }.caption

    @Test
    fun anOriginalElsewhere_showsThePublishedCaption_onceTheSheetIsOpen() = vmTest(dispatcher) { vms ->
        val repo = MockPhotosRepository(exif = ExifReadResult.NotOnDevice).apply { syncedCaptions["/a.jpg"] = "Harbour at dusk" }
        val vm = vms.own(PhotoViewerViewModel(repo, photo("/a.jpg")))
        testScheduler.advanceUntilIdle()
        assertTrue(repo.syncedCaptionReads.isEmpty(), "never with the sheet closed")

        vm.toggleInfo()
        testScheduler.advanceUntilIdle()

        assertEquals("Harbour at dusk", caption(vm))
        assertEquals(listOf("/a.jpg"), repo.syncedCaptionReads)
    }

    /** ⚠⚠ The original here: its own read is the answer, and nothing is fetched. */
    @Test
    fun anOriginalHere_fetchesNothing() = vmTest(dispatcher) { vms ->
        val repo = MockPhotosRepository(exif = ExifReadResult.Read(MediaMetadata(isoSpeed = 100)))
            .apply { syncedCaptions["/a.jpg"] = "Stale" }
        val vm = vms.own(PhotoViewerViewModel(repo, photo("/a.jpg")))
        vm.toggleInfo()
        testScheduler.advanceUntilIdle()

        assertTrue(repo.syncedCaptionReads.isEmpty())
        assertNull(caption(vm))
    }

    /** ⚠⚠ Never another photograph's caption under this one: cleared with the page. */
    @Test
    fun swipingClearsIt_andReadsTheNewPhotosOwn() = vmTest(dispatcher) { vms ->
        val repo = MockPhotosRepository(exif = ExifReadResult.NotOnDevice).apply { syncedCaptions["/a.jpg"] = "Lake" }
        val vm = vms.own(PhotoViewerViewModel(repo, photo("/a.jpg")))
        vm.toggleInfo()
        testScheduler.advanceUntilIdle()
        assertEquals("Lake", caption(vm))

        vm.onPhotoShown(photo("/b.jpg"))
        assertNull(vm.state.value.syncedCaption, "cleared in the same emission as the page")
        testScheduler.advanceUntilIdle()

        assertNull(caption(vm), "b has none")
        assertEquals(listOf("/a.jpg", "/b.jpg"), repo.syncedCaptionReads)
    }

    /** A fetch that waits until [release] is completed, so "closed before it landed" can happen. */
    private class Gated(private val delegate: PhotosRepository) : PhotosRepository by delegate {
        var release = CompletableDeferred<Unit>()
        override suspend fun syncedCaption(path: String): String? {
            release.await()
            return delegate.syncedCaption(path)
        }
    }

    /** ⚠⚠ A sheet closed before the fetch landed is not left captionless when it opens again. */
    @Test
    fun closedBeforeTheFetchLanded_reopeningReadsAgain() = vmTest(dispatcher) { vms ->
        val mock = MockPhotosRepository(exif = ExifReadResult.NotOnDevice).apply { syncedCaptions["/a.jpg"] = "Lake" }
        val repo = Gated(mock)
        val vm = vms.own(PhotoViewerViewModel(repo, photo("/a.jpg")))
        vm.toggleInfo()
        testScheduler.advanceUntilIdle()
        vm.toggleInfo() // closed while the caption is still on its way
        repo.release.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertNull(vm.state.value.syncedCaption, "dropped: the sheet was closed")

        vm.toggleInfo()
        testScheduler.advanceUntilIdle()

        assertEquals("Lake", caption(vm))
    }

    /** A video has no caption to fetch. */
    @Test
    fun aVideoFetchesNothing() = vmTest(dispatcher) { vms ->
        val repo = MockPhotosRepository(exif = ExifReadResult.NotOnDevice)
        val vm = vms.own(PhotoViewerViewModel(repo, Photo("/clip.mp4", 1_000L, isVideo = true, contentId = "v")))
        vm.toggleInfo()
        testScheduler.advanceUntilIdle()
        assertTrue(repo.syncedCaptionReads.isEmpty())
    }
}
