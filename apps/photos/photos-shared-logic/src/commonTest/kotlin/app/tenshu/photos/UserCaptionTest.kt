package app.tenshu.photos

import app.tenshu.photos.data.ExifReadResult
import app.tenshu.photos.data.MockPhotosRepository
import app.tenshu.photos.data.PhotosRepository
import app.tenshu.photos.model.Photo
import app.tenshu.photos.model.UserCaption
import app.tenshu.photos.ui.screens.viewer.AboutSheetContent
import app.tenshu.photos.ui.screens.viewer.PhotoViewerUiState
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
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The caption the user writes (`photos-embedded-captions.md` CAP-5a) and the display rule (CAP-D6). */
class UserCaptionTest {

    private val dispatcher = StandardTestDispatcher()

    @BeforeTest fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterTest fun tearDown() = Dispatchers.resetMain()

    private val photo = Photo("/a.jpg", 1_000L, isVideo = false, contentId = "c-a")

    private fun about(state: PhotoViewerUiState) = AboutSheetContent.of(state) { it.toString() }

    private fun fileSays(text: String?) = ExifReadResult.Read(MediaMetadata(description = text))

    // ── the display rule (CAP-D6) ──────────────────────────────────────────────────────────────

    @Test
    fun theUsersCaptionWins_andTheFilesIsShownUnderIt_whenTheyDiffer() {
        val about = about(PhotoViewerUiState(photo, exif = fileSays("IMG_0042"), userCaption = UserCaption.Written("Lake Bled")))
        assertEquals("Lake Bled", about.caption)
        assertEquals("IMG_0042", about.fileCaption)
    }

    @Test
    fun theFilesLineIsOmitted_whenTheyAgree_orTheFileSaysNothing_orTheUserWroteNothing() {
        assertNull(about(PhotoViewerUiState(photo, exif = fileSays(" Lake "), userCaption = UserCaption.Written("Lake"))).fileCaption)
        assertNull(about(PhotoViewerUiState(photo, exif = fileSays(null), userCaption = UserCaption.Written("Lake"))).fileCaption)
        val none = about(PhotoViewerUiState(photo, exif = fileSays("IMG_0042"), userCaption = UserCaption.None))
        assertEquals("IMG_0042", none.caption, "the file's, as before")
        assertNull(none.fileCaption)
    }

    /** ⚠⚠ Editing only once the user's caption was read: a save over an unread one would replace it unseen. */
    @Test
    fun theEditorIsOffered_onlyOverACaptionThatWasRead() {
        fun draft(user: UserCaption?, p: Photo = photo) = about(PhotoViewerUiState(p, userCaption = user)).captionDraft
        assertEquals("", draft(UserCaption.None))
        assertEquals("Lake", draft(UserCaption.Written("Lake")))
        assertNull(draft(UserCaption.Unreadable))
        assertNull(draft(null), "unread")
        assertNull(draft(UserCaption.None, photo.copy(contentId = "")), "nothing to key a row on")
    }

    // ── the view model ─────────────────────────────────────────────────────────────────────────

    @Test
    fun readWithTheSheet_neverWithItClosed() = vmTest(dispatcher) { vms ->
        val repo = MockPhotosRepository().apply { userCaptions["c-a"] = "Lake" }
        val vm = vms.own(PhotoViewerViewModel(repo, photo))
        testScheduler.advanceUntilIdle()
        assertNull(vm.state.value.userCaption)

        vm.toggleInfo()
        testScheduler.advanceUntilIdle()
        assertEquals(UserCaption.Written("Lake"), vm.state.value.userCaption)
    }

    @Test
    fun savingWritesIt_andBlankRemovesIt() = vmTest(dispatcher) { vms ->
        val repo = MockPhotosRepository()
        val vm = vms.own(PhotoViewerViewModel(repo, photo))
        vm.toggleInfo()
        testScheduler.advanceUntilIdle()

        var landed: Boolean? = null
        vm.saveCaption(photo, "  Harbour  ") { landed = it }
        testScheduler.advanceUntilIdle()
        assertEquals(true, landed)
        assertEquals("Harbour", repo.userCaptions["c-a"])
        assertEquals(UserCaption.Written("Harbour"), vm.state.value.userCaption)

        vm.saveCaption(photo, " ") { landed = it }
        testScheduler.advanceUntilIdle()
        assertFalse("c-a" in repo.userCaptions)
        assertEquals(UserCaption.None, vm.state.value.userCaption)
    }

    /** ⚠ A save that did not land leaves the sheet as it was, and says so to the caller. */
    @Test
    fun aFailedSave_changesNothing() = vmTest(dispatcher) { vms ->
        val mock = MockPhotosRepository().apply { userCaptions["c-a"] = "Lake" }
        val repo = object : PhotosRepository by mock {
            override suspend fun setUserCaption(contentId: String, text: String) = false
        }
        val vm = vms.own(PhotoViewerViewModel(repo, photo))
        vm.toggleInfo()
        testScheduler.advanceUntilIdle()

        var landed: Boolean? = null
        vm.saveCaption(photo, "Other") { landed = it }
        testScheduler.advanceUntilIdle()
        assertEquals(false, landed)
        assertEquals(UserCaption.Written("Lake"), vm.state.value.userCaption)
    }

    /** ⚠ An unreadable caption is read again when the sheet reopens, rather than leaving editing off. */
    @Test
    fun anUnreadableCaption_isReadAgainOnReopening() = vmTest(dispatcher) { vms ->
        val repo = MockPhotosRepository().apply { userCaptions["c-a"] = "Lake"; userCaptionsUnreadable = true }
        val vm = vms.own(PhotoViewerViewModel(repo, photo))
        vm.toggleInfo()
        testScheduler.advanceUntilIdle()
        assertEquals(UserCaption.Unreadable, vm.state.value.userCaption)

        repo.userCaptionsUnreadable = false
        vm.toggleInfo()
        vm.toggleInfo()
        testScheduler.advanceUntilIdle()
        assertEquals(UserCaption.Written("Lake"), vm.state.value.userCaption)
    }

    @Test
    fun swipingClearsIt() = vmTest(dispatcher) { vms ->
        val repo = MockPhotosRepository().apply { userCaptions["c-a"] = "Lake" }
        val vm = vms.own(PhotoViewerViewModel(repo, photo))
        vm.toggleInfo()
        testScheduler.advanceUntilIdle()

        vm.onPhotoShown(Photo("/b.jpg", 2_000L, isVideo = false, contentId = "c-b"))
        assertNull(vm.state.value.userCaption, "cleared in the same emission as the page")
        testScheduler.advanceUntilIdle()
        assertEquals(UserCaption.None, vm.state.value.userCaption)
    }

    // ── over the photo (CAP-4) ─────────────────────────────────────────────────────────────────

    /** ⚠ The user's caption wins over the photo too, and then the file is not read at all. */
    @Test
    fun theOverlayShowsTheUsersCaption_withoutReadingTheFile() = vmTest(dispatcher) { vms ->
        var fileReads = 0
        val mock = MockPhotosRepository(exif = fileSays("IMG_0042")).apply { userCaptions["c-a"] = "Lake"; captionsInViewer = true }
        val repo = object : PhotosRepository by mock {
            override suspend fun photographicSettings(path: String): ExifReadResult { fileReads++; return mock.photographicSettings(path) }
        }
        val vm = vms.own(PhotoViewerViewModel(repo, photo))
        testScheduler.advanceUntilIdle()

        assertEquals("Lake", vm.state.value.pageCaption)
        assertEquals(0, fileReads)
    }

    @Test
    fun savingUpdatesTheOverlay_andRemovingFallsBackToTheFile() = vmTest(dispatcher) { vms ->
        val repo = MockPhotosRepository(exif = fileSays("IMG_0042")).apply { captionsInViewer = true }
        val vm = vms.own(PhotoViewerViewModel(repo, photo))
        testScheduler.advanceUntilIdle()
        assertEquals("IMG_0042", vm.state.value.pageCaption)

        vm.saveCaption(photo, "Lake") {}
        testScheduler.advanceUntilIdle()
        assertEquals("Lake", vm.state.value.pageCaption)

        vm.saveCaption(photo, "") {}
        testScheduler.advanceUntilIdle()
        assertEquals("IMG_0042", vm.state.value.pageCaption)
        assertTrue(vm.state.value.captionsShown)
    }

    // ── review fixes ───────────────────────────────────────────────────────────────────────────

    /** ⚠⚠ An unreadable user caption lets the file's stand in for that visit only, never the session. */
    @Test
    fun anUnreadableUserCaption_isNotRemembered_overTheFiles() = vmTest(dispatcher) { vms ->
        val repo = MockPhotosRepository(exif = fileSays("IMG_0042")).apply {
            userCaptions["c-a"] = "Lake"; userCaptionsUnreadable = true; captionsInViewer = true
        }
        val vm = vms.own(PhotoViewerViewModel(repo, photo))
        testScheduler.advanceUntilIdle()
        assertEquals("IMG_0042", vm.state.value.pageCaption, "the file's, for now")

        repo.userCaptionsUnreadable = false
        vm.onPhotoShown(Photo("/b.jpg", 2_000L, isVideo = false, contentId = "c-b"))
        testScheduler.advanceUntilIdle()
        vm.onPhotoShown(photo)
        testScheduler.advanceUntilIdle()
        assertEquals("Lake", vm.state.value.pageCaption)
    }

    /** ⚠ A save while another write runs is refused out loud, not dropped without a word. */
    @Test
    fun aSaveDuringAnotherWrite_isRefused_andSaysSo() = vmTest(dispatcher) { vms ->
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val mock = MockPhotosRepository()
        val repo = object : PhotosRepository by mock {
            override suspend fun setUserCaption(contentId: String, text: String): Boolean {
                gate.await(); return mock.setUserCaption(contentId, text)
            }
        }
        val vm = vms.own(PhotoViewerViewModel(repo, photo))
        vm.toggleInfo()
        testScheduler.advanceUntilIdle()

        var first: Boolean? = null
        var second: Boolean? = null
        vm.saveCaption(photo, "One") { first = it }
        testScheduler.runCurrent()
        vm.saveCaption(photo, "Two") { second = it }
        assertEquals(false, second, "told at once")
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals(true, first)
        assertEquals("One", mock.userCaptions["c-a"])
    }

    /** ⚠⚠ Save writes to the photo the editor was opened for, even after the pager moved. */
    @Test
    fun aSaveLandsOnThePhotoItWasOpenedFor() = vmTest(dispatcher) { vms ->
        val repo = MockPhotosRepository()
        val vm = vms.own(PhotoViewerViewModel(repo, photo))
        vm.toggleInfo()
        testScheduler.advanceUntilIdle()
        val other = Photo("/b.jpg", 2_000L, isVideo = false, contentId = "c-b")
        vm.onPhotoShown(other)
        testScheduler.advanceUntilIdle()

        vm.saveCaption(photo, "Lake") {}
        testScheduler.advanceUntilIdle()
        assertEquals("Lake", repo.userCaptions["c-a"])
        assertFalse("c-b" in repo.userCaptions)
        assertEquals(UserCaption.None, vm.state.value.userCaption, "the page on screen is untouched")
    }

    /** ⚠⚠ Reopening the sheet reads again, so a caption a peer wrote meanwhile is the one edited. */
    @Test
    fun reopeningTheSheet_readsAPeersNewCaption() = vmTest(dispatcher) { vms ->
        val repo = MockPhotosRepository()
        val vm = vms.own(PhotoViewerViewModel(repo, photo))
        vm.toggleInfo()
        testScheduler.advanceUntilIdle()
        assertEquals(UserCaption.None, vm.state.value.userCaption)

        repo.userCaptions["c-a"] = "Written elsewhere"
        vm.toggleInfo()
        vm.toggleInfo()
        testScheduler.advanceUntilIdle()
        assertEquals(UserCaption.Written("Written elsewhere"), vm.state.value.userCaption)
    }
}
