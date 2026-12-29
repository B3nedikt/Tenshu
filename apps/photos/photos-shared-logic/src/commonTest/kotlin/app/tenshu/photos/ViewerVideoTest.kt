package app.tenshu.photos

import app.tenshu.photos.data.MockPhotosRepository
import app.tenshu.photos.data.PhotosRepository
import app.tenshu.photos.model.Photo
import app.tenshu.photos.ui.screens.viewer.PhotoViewerViewModel
import app.tenshu.photos.ui.screens.viewer.ViewerVideoFile
import app.tenshu.photos.ui.screens.viewer.ViewerVideoFiles
import app.tenshu.photos.ui.screens.viewer.ViewerVideoPhase
import app.tenshu.photos.ui.screens.viewer.ViewerVideoSupport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.tenshu.sync.StreamingContentHandle
import org.tenshu.viewmodel.test.vmTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Playing a video in the viewer (`photos-video-support.md` §18).
 *
 * ⚠⚠ A video's bytes are the largest thing Photos ever reads, so half of these are about what is NOT
 * read, and the other half about what is given back when the video stops.
 */
class ViewerVideoTest {

    private val dispatcher = StandardTestDispatcher()

    @BeforeTest fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterTest fun tearDown() = Dispatchers.resetMain()

    private fun clip(path: String = "/clip.mp4") = Photo(path, 1_000L, isVideo = true, contentId = "c$path")

    /** Private files held in memory: what was written, what is still there, and whether a write may fail. */
    private class Files(private val failAfterWrites: Int = Int.MAX_VALUE) : ViewerVideoFiles {
        val written = mutableMapOf<String, ByteArray>()
        val deleted = mutableListOf<String>()
        private var writes = 0

        override fun create(fileName: String): ViewerVideoFile = object : ViewerVideoFile {
            override val path = "/private/$fileName"
            override fun write(bytes: ByteArray): Boolean {
                if (++writes > failAfterWrites) return false
                written[path] = (written[path] ?: ByteArray(0)) + bytes
                return true
            }
            override fun close() = true
        }

        override fun delete(path: String) {
            deleted += path
            written -= path
        }
    }

    private fun repository(vararg videos: Pair<String, ByteArray>) =
        MockPhotosRepository().apply { originals += videos }

    private fun fileSupport(files: Files) =
        ViewerVideoSupport(plays = { true }, streams = false, files = files, ioContext = dispatcher)

    private val streamSupport = ViewerVideoSupport(plays = { true }, streams = true, ioContext = dispatcher)

    /** Longer than one read, so the copy is several. */
    private val bytes = ByteArray(600 * 1024) { (it % 251).toByte() }

    @Test
    fun noPlayer_offersNothing_andPlayReadsNothing() = vmTest(dispatcher) { vms ->
        val repo = repository("/clip.mp4" to bytes)
        val vm = vms.own(PhotoViewerViewModel(repo, clip()))
        vm.playVideo()
        testScheduler.advanceUntilIdle()

        assertFalse(vm.state.value.canPlayVideo)
        assertNull(vm.state.value.video)
    }

    @Test
    fun aPlayerThatNeedsAFile_withNowhereToPutOne_cannotPlay() = vmTest(dispatcher) { vms ->
        val support = ViewerVideoSupport(plays = { true }, streams = false, files = null)
        val vm = vms.own(PhotoViewerViewModel(repository(), clip(), support))

        assertFalse(vm.state.value.canPlayVideo)
    }

    @Test
    fun openingTheViewer_opensNoStream() = vmTest(dispatcher) { vms ->
        val files = Files()
        val vm = vms.own(PhotoViewerViewModel(repository("/clip.mp4" to bytes), clip(), fileSupport(files)))
        testScheduler.advanceUntilIdle()

        assertTrue(vm.state.value.canPlayVideo)
        assertNull(vm.state.value.video, "nothing is fetched until Play")
        assertTrue(files.written.isEmpty())
    }

    @Test
    fun play_copiesTheWholeVideoToAPrivateFile_andClosesTheStream() = vmTest(dispatcher) { vms ->
        val files = Files()
        val repo = repository("/clip.mp4" to bytes)
        val vm = vms.own(PhotoViewerViewModel(repo, clip(), fileSupport(files)))
        vm.playVideo()
        assertEquals(ViewerVideoPhase.LOADING, vm.state.value.video?.phase)
        testScheduler.advanceUntilIdle()

        val video = assertNotNull(vm.state.value.video)
        assertEquals(ViewerVideoPhase.READY, video.phase)
        assertEquals("/private/clip.mp4", video.localPath)
        assertNull(video.stream)
        assertContentEquals(bytes, files.written["/private/clip.mp4"])
        assertEquals(listOf("/clip.mp4"), repo.closedStreams, "the stream is not kept once the file is whole")
    }

    @Test
    fun play_onAStreamingPlayer_handsOverTheOpenStream_andWritesNoFile() = vmTest(dispatcher) { vms ->
        val repo = repository("/clip.mp4" to bytes)
        val vm = vms.own(PhotoViewerViewModel(repo, clip(), streamSupport))
        vm.playVideo()
        testScheduler.advanceUntilIdle()

        val video = assertNotNull(vm.state.value.video)
        assertEquals(ViewerVideoPhase.READY, video.phase)
        assertEquals(bytes.size.toLong(), video.stream?.totalSize)
        assertNull(video.localPath)
        assertTrue(repo.closedStreams.isEmpty(), "the player is reading it")
    }

    @Test
    fun leavingThePage_deletesTheFile() = vmTest(dispatcher) { vms ->
        val files = Files()
        val vm = vms.own(PhotoViewerViewModel(repository("/clip.mp4" to bytes), clip(), fileSupport(files)))
        vm.playVideo()
        testScheduler.advanceUntilIdle()
        vm.onPhotoShown(Photo("/next.jpg", 2_000L, isVideo = false, contentId = "n"))

        assertNull(vm.state.value.video)
        assertEquals(listOf("/private/clip.mp4"), files.deleted)
    }

    @Test
    fun leavingThePage_closesAStreamThePlayerHeld() = vmTest(dispatcher) { vms ->
        val repo = repository("/clip.mp4" to bytes)
        val vm = vms.own(PhotoViewerViewModel(repo, clip(), streamSupport))
        vm.playVideo()
        testScheduler.advanceUntilIdle()
        vm.stopVideo()
        // The close runs on a scope that outlives the view model, on a real dispatcher.
        withContext(Dispatchers.Default) { repeat(200) { if (repo.closedStreams.isEmpty()) delay(10) } }

        assertEquals(listOf("/clip.mp4"), repo.closedStreams)
    }

    /**
     * A library whose stream can be held: at the open, and after its first range. ⚠ The mock's own
     * stream never suspends, so with it a copy is over before a test can stop it.
     */
    private class Held(
        val mock: MockPhotosRepository,
        private val bytes: ByteArray,
        val opened: CompletableDeferred<Unit>? = null,
        val afterFirstRange: CompletableDeferred<Unit>? = null,
    ) : PhotosRepository by mock {
        var opens = 0
        val closed = mutableListOf<String>()

        override suspend fun openOriginalStream(path: String): StreamingContentHandle {
            val handle = "$path#${++opens}"
            opened?.await()
            return StreamingContentHandle(
                handle = handle,
                totalSize = bytes.size.toLong(),
                readRangeFn = { _, offset, length ->
                    if (offset > 0L) afterFirstRange?.await()
                    bytes.copyOfRange(offset.toInt(), minOf(bytes.size.toLong(), offset + length).toInt())
                },
                closeFn = { closed += it },
            )
        }
    }

    @Test
    fun leavingMidCopy_leavesNoFileBehind() = vmTest(dispatcher) { vms ->
        val files = Files()
        val gate = CompletableDeferred<Unit>()
        val repo = Held(MockPhotosRepository(), bytes, afterFirstRange = gate)
        val vm = vms.own(PhotoViewerViewModel(repo, clip(), fileSupport(files)))
        vm.playVideo()
        testScheduler.advanceUntilIdle()
        val loading = assertNotNull(vm.state.value.video)
        assertEquals(ViewerVideoPhase.LOADING, loading.phase, "held after its first range")
        assertTrue(loading.bytesRead in 1 until bytes.size, "the copy is part way")
        assertTrue(files.written.isNotEmpty())

        vm.stopVideo()
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()

        assertNull(vm.state.value.video)
        assertTrue(files.written.isEmpty(), "a part-written video is deleted")
        assertEquals(listOf("/clip.mp4#1"), repo.closed)
    }

    @Test
    fun clearedMidCopy_leavesNoFileBehind() = vmTest(dispatcher) { vms ->
        val files = Files()
        val gate = CompletableDeferred<Unit>()
        val repo = Held(MockPhotosRepository(), bytes, afterFirstRange = gate)
        val vm = vms.own(PhotoViewerViewModel(repo, clip(), fileSupport(files)))
        vm.playVideo()
        testScheduler.advanceUntilIdle()
        assertTrue(files.written.isNotEmpty())

        // What `onCleared` does; the copy's own cleanup then runs after its scope is gone.
        vm.stopVideo()
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()

        assertTrue(files.written.isEmpty())
    }

    @Test
    fun leavingWhileTheStreamOpens_closesTheStreamThatThenArrives() = vmTest(dispatcher) { vms ->
        val opened = CompletableDeferred<Unit>()
        val repo = Held(MockPhotosRepository(), bytes, opened = opened)
        val vm = vms.own(PhotoViewerViewModel(repo, clip(), streamSupport))
        vm.playVideo()
        testScheduler.advanceUntilIdle()
        assertEquals(1, repo.opens, "the open is in flight")

        vm.stopVideo()
        opened.complete(Unit)
        testScheduler.advanceUntilIdle()

        assertNull(vm.state.value.video)
        assertEquals(listOf("/clip.mp4#1"), repo.closed, "Control's session is not left open")
    }

    @Test
    fun aStoppedPlay_neverOverwritesTheNextOne() = vmTest(dispatcher) { vms ->
        val files = Files()
        val gate = CompletableDeferred<Unit>()
        val repo = Held(MockPhotosRepository(), bytes, afterFirstRange = gate)
        val vm = vms.own(PhotoViewerViewModel(repo, clip(), fileSupport(files)))
        vm.playVideo()
        testScheduler.advanceUntilIdle()
        vm.stopVideo()
        vm.playVideo()
        testScheduler.advanceUntilIdle()
        assertEquals(2, repo.opens)

        gate.complete(Unit)
        testScheduler.advanceUntilIdle()

        val video = assertNotNull(vm.state.value.video)
        assertEquals(ViewerVideoPhase.READY, video.phase)
        assertContentEquals(bytes, files.written[video.localPath], "the file it names is there and whole")
        assertEquals(1, files.written.size, "the stopped play's file is gone")
    }

    @Test
    fun aFailedVideo_canBePlayedAgain() = vmTest(dispatcher) { vms ->
        val repo = repository()
        val vm = vms.own(PhotoViewerViewModel(repo, clip(), fileSupport(Files())))
        vm.playVideo()
        testScheduler.advanceUntilIdle()
        assertEquals(ViewerVideoPhase.FAILED, vm.state.value.video?.phase)
        assertFalse(vm.state.value.videoCoversBar, "a failed page keeps its bottom bar")

        repo.originals["/clip.mp4"] = bytes
        vm.playVideo()
        testScheduler.advanceUntilIdle()

        assertEquals(ViewerVideoPhase.READY, vm.state.value.video?.phase)
        assertTrue(vm.state.value.videoCoversBar)
    }

    @Test
    fun aWriteThatFails_reportsFailure_andLeavesNoFile() = vmTest(dispatcher) { vms ->
        val files = Files(failAfterWrites = 1)
        val vm = vms.own(PhotoViewerViewModel(repository("/clip.mp4" to bytes), clip(), fileSupport(files)))
        vm.playVideo()
        testScheduler.advanceUntilIdle()

        assertEquals(ViewerVideoPhase.FAILED, vm.state.value.video?.phase)
        assertTrue(files.written.isEmpty())
    }

    @Test
    fun aVideoThatCannotBeOpened_reportsFailure() = vmTest(dispatcher) { vms ->
        val vm = vms.own(PhotoViewerViewModel(repository(), clip(), fileSupport(Files())))
        vm.playVideo()
        testScheduler.advanceUntilIdle()

        assertEquals(ViewerVideoPhase.FAILED, vm.state.value.video?.phase)
    }

    @Test
    fun aStill_isNeverPlayed() = vmTest(dispatcher) { vms ->
        val still = Photo("/a.jpg", 1_000L, isVideo = false, contentId = "a")
        val vm = vms.own(PhotoViewerViewModel(repository("/a.jpg" to bytes), still, fileSupport(Files())))
        vm.playVideo()
        testScheduler.advanceUntilIdle()

        assertNull(vm.state.value.video)
    }
}
