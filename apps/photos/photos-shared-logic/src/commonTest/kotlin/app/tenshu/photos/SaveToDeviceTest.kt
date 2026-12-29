package app.tenshu.photos

import app.tenshu.photos.data.MockPhotosRepository
import app.tenshu.photos.data.PhotosRepository
import app.tenshu.photos.export.DeviceGallery
import app.tenshu.photos.export.GalleryItem
import app.tenshu.photos.export.NoDeviceGallery
import app.tenshu.photos.export.SaveToDevice
import app.tenshu.photos.export.exportName
import app.tenshu.photos.model.Photo
import app.tenshu.photos.ui.screens.feed.BulkAction
import app.tenshu.photos.ui.screens.feed.BulkOutcome
import app.tenshu.photos.ui.screens.feed.PhotosFeedViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.tenshu.viewmodel.test.vmTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** *Save to device* (`photos-app.md` §45): what is handed out, under which name and date. */
class SaveToDeviceTest {

    @BeforeTest fun setUpMain() = Dispatchers.setMain(Dispatchers.Unconfined)

    @AfterTest fun tearDownMain() = Dispatchers.resetMain()

    private class RecordingGallery(
        override val available: Boolean = true,
        private val refusing: Set<String> = emptySet(),
    ) : DeviceGallery {
        val saved = mutableListOf<GalleryItem>()
        override suspend fun save(item: GalleryItem): Boolean {
            if (item.name in refusing) return false
            saved += item
            return true
        }
    }

    /** Serves bytes by path and records which paths were asked for. */
    private class BytesRepository(
        private val files: Map<String, ByteArray>,
        private val delegate: PhotosRepository = MockPhotosRepository(),
    ) : PhotosRepository by delegate {
        val asked = mutableListOf<String>()
        override suspend fun originalBytes(path: String): ByteArray? {
            asked += path
            return files[path]
        }
    }

    private val original = byteArrayOf(1, 2, 3)
    private val rendition = byteArrayOf(9, 9)

    @Test
    fun anUneditedPhotoIsSavedWholeUnderItsOwnNameAndCaptureDate() = runTest {
        val photo = Photo("/Camera/IMG_1.heic", capturedAtMs = 1_234L, isVideo = false)
        val gallery = RecordingGallery()

        assertTrue(SaveToDevice(BytesRepository(mapOf(photo.path to original)), gallery).save(photo))

        val item = gallery.saved.single()
        assertEquals("IMG_1.heic", item.name)
        assertContentEquals(original, item.bytes)
        assertEquals(1_234L, item.capturedAtMs, "the library is told the capture date; it has no other source for some files")
        assertFalse(item.isVideo)
    }

    @Test
    fun anEditedPhotoHandsOutItsRenditionAndNeverAsksForTheOriginal() = runTest {
        val photo = Photo(
            "/Camera/IMG_2.heic", capturedAtMs = 5L, isVideo = false,
            renditionPath = "/.trash/renditions/abc-17.jpg",
        )
        val repository = BytesRepository(mapOf(photo.path to original, photo.renditionPath!! to rendition))
        val gallery = RecordingGallery()

        assertTrue(SaveToDevice(repository, gallery).save(photo))

        assertEquals(listOf(photo.renditionPath), repository.asked, "a redaction hides the original")
        val item = gallery.saved.single()
        assertContentEquals(rendition, item.bytes)
        assertEquals("IMG_2.jpg", item.name, "the photo's name, the rendition's format")
        assertEquals(5L, item.capturedAtMs)
    }

    @Test
    fun anEditedPhotoWhoseRenditionIsNotHereIsNotSaved() = runTest {
        val photo = Photo("/a.jpg", 1L, isVideo = false, renditionPath = "/r/x.jpg")
        val repository = BytesRepository(mapOf(photo.path to original))
        val gallery = RecordingGallery()

        assertFalse(SaveToDevice(repository, gallery).save(photo), "no falling back to the original")
        assertTrue(gallery.saved.isEmpty())
    }

    @Test
    fun aDeviceWithoutALibraryFetchesNothing() = runTest {
        val photo = Photo("/a.jpg", 1L, isVideo = false)
        val repository = BytesRepository(mapOf(photo.path to original))

        assertFalse(SaveToDevice(repository, NoDeviceGallery).save(photo))
        assertTrue(repository.asked.isEmpty())
    }

    @Test
    fun aNameWithoutAnExtensionSurvives() {
        assertEquals("scan", exportName(Photo("/scan", 1L, isVideo = false)))
        assertEquals("scan.jpg", exportName(Photo("/scan", 1L, isVideo = false, renditionPath = "/r/c-1.jpg")))
    }

    @Test
    fun aBulkSaveReportsBothNumbersAndKeepsTheFailuresSelected() = vmTest { vms ->
        val photos = List(3) { Photo("/p$it.jpg", it.toLong(), isVideo = false) }
        val repository = BytesRepository(photos.associate { it.path to original })
        val gallery = RecordingGallery(refusing = setOf("p1.jpg"))
        val vm = vms.own(
            PhotosFeedViewModel(
                repository = repository,
                sectionStartOf = { _, ms -> ms },
                saveToDevice = SaveToDevice(repository, gallery),
            ),
        )
        photos.forEach(vm::toggleSelection)

        var outcome: BulkOutcome? = null
        vm.saveSelectedToDevice { outcome = it }

        assertEquals(BulkOutcome(BulkAction.SaveToDevice, succeeded = 2, failed = 1), outcome)
        assertEquals(setOf("/p1.jpg"), vm.selected.value.keys)
        assertEquals(listOf("p0.jpg", "p2.jpg"), gallery.saved.map { it.name })
        assertEquals("2 saved to this device. 1 could not be, and is still selected so you can try again.", outcome!!.message)
    }

    @Test
    fun aFeedWithoutALibraryOffersNoSaveAndDoesNothingWhenAsked() = vmTest { vms ->
        val photo = Photo("/p.jpg", 1L, isVideo = false)
        val vm = vms.own(PhotosFeedViewModel(repository = MockPhotosRepository(), sectionStartOf = { _, ms -> ms }))
        vm.toggleSelection(photo)

        var outcome: BulkOutcome? = null
        vm.saveSelectedToDevice { outcome = it }

        assertFalse(vm.canSaveToDevice)
        assertNull(outcome)
        assertFalse(vm.acting.value)
        assertEquals(setOf("/p.jpg"), vm.selected.value.keys)
    }
}
