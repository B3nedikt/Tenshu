package app.tenshu.drive.ui.preview

import androidx.lifecycle.ViewModelStore
import app.tenshu.drive.data.MAX_SHARED_IMAGE_PREVIEW_BYTES
import app.tenshu.drive.data.MAX_SHARED_TEXT_PREVIEW_BYTES
import app.tenshu.drive.data.RepositoryError
import app.tenshu.drive.data.RepositoryResult
import app.tenshu.error.ErrorCopyKey
import app.tenshu.drive.data.SHARED_FILE_READ_BYTES
import app.tenshu.drive.data.SharedFileKind
import app.tenshu.drive.data.SharedFileStore
import app.tenshu.drive.data.SharedFileWriter
import org.tenshu.sync.StreamingContentHandle
import app.tenshu.drive.data.isInertSharedFile
import app.tenshu.drive.data.safeSharedFileName
import app.tenshu.drive.data.sharedFileKindFor
import app.tenshu.drive.ui.FakeFilesRepository
import app.tenshu.drive.ui.screens.preview.FilePreviewPhase
import app.tenshu.drive.ui.screens.preview.FilePreviewResult
import app.tenshu.drive.ui.screens.preview.FilePreviewSupport
import app.tenshu.drive.ui.screens.preview.FilePreviewViewModel
import app.tenshu.drive.ui.screens.preview.FileRole
import app.tenshu.drive.ui.screens.preview.FileSource
import app.tenshu.drive.data.RemoteFetchProgress
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import app.tenshu.drive.ui.screens.preview.SLOW_LOAD_MS
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.tenshu.viewmodel.test.OwnedViewModels
import org.tenshu.viewmodel.test.vmTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A member opens and saves a shared file through bounded range reads into a private temp file:
 * no whole-file read, no partial file presented as complete, and an untrusted name never chooses
 * where anything is written.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FilePreviewViewModelTest {

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private class MemoryStore(private val failWrites: Boolean = false) : SharedFileStore {
        val files = linkedMapOf<String, ByteArray>()
        val requestedNames = mutableListOf<String>()
        val deleted = mutableListOf<String>()
        val deletedRealms = mutableListOf<String>()
        val realmsCreatedFor = mutableListOf<String>()

        override fun deleteRealm(realmId: String, createdBefore: Long) {
            deletedRealms += realmId
        }

        override fun create(fileName: String, realmId: String): SharedFileWriter {
            realmsCreatedFor += realmId
            requestedNames += fileName
            val path = "/private/${files.size}/$fileName"
            files[path] = ByteArray(0)
            return object : SharedFileWriter {
                override val path = path
                override fun write(bytes: ByteArray): Boolean {
                    if (failWrites) return false
                    files[path] = files.getValue(path) + bytes
                    return true
                }
                override fun close() = true
            }
        }

        override fun delete(path: String) {
            deleted += path
            files.remove(path)
        }
    }

    private class Streams(
        val content: ByteArray,
        private val declaredSize: Long = content.size.toLong(),
        private val failAtOffset: Long? = null,
    ) {
        val reads = mutableListOf<Pair<Long, Int>>()
        var opened = 0
        var closed = 0

        fun open() = StreamingContentHandle(
            handle = "stream-${opened++}",
            totalSize = declaredSize,
            readRangeFn = { _, offset, length ->
                reads += offset to length
                if (failAtOffset != null && offset >= failAtOffset) {
                    null
                } else if (offset >= content.size) {
                    ByteArray(0)
                } else {
                    content.copyOfRange(offset.toInt(), minOf(content.size.toLong(), offset + length).toInt())
                }
            },
            closeFn = { closed++ },
        )
    }

    private fun TestScope.viewModel(
        vms: OwnedViewModels,
        name: String,
        streams: Streams?,
        store: MemoryStore = MemoryStore(),
        support: FilePreviewSupport = FilePreviewSupport(),
        endedShares: kotlinx.coroutines.flow.Flow<List<app.tenshu.drive.data.EndedShareModel>> =
            kotlinx.coroutines.flow.emptyFlow(),
        isEndedNow: suspend (String) -> Boolean? = { true },
    ): FilePreviewViewModel {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val repository = FakeFilesRepository(sharedFileStream = streams?.let { it::open })
        return vms.own(
            FilePreviewViewModel(FileSource.Shared("realm", "file", name), repository, store, support, dispatcher, endedShares, isEndedNow)
        )
    }

    private fun bytes(size: Int) = ByteArray(size) { (it * 31 + 7).toByte() }

    @Test
    fun whenAccessEnds_theViewerClosesAndItsPrivateFileGoes() = vmTest { vms ->
        val store = MemoryStore()
        val ended = kotlinx.coroutines.flow.MutableStateFlow(emptyList<app.tenshu.drive.data.EndedShareModel>())
        val vm = viewModel(vms, "beach.jpg", Streams(bytes(100)), store, endedShares = ended)
        advanceUntilIdle()
        val path = assertNotNull(vm.uiState.value.localPath)

        ended.value = listOf(app.tenshu.drive.data.EndedShareModel("another-realm", "Other", cleanedUp = true))
        advanceUntilIdle()
        assertFalse(vm.uiState.value.accessEnded, "another folder ending changes nothing here")
        assertEquals(path, vm.uiState.value.localPath)

        ended.value = listOf(app.tenshu.drive.data.EndedShareModel("realm", "Trip", cleanedUp = false))
        advanceUntilIdle()

        assertTrue(vm.uiState.value.accessEnded)
        assertNull(vm.uiState.value.localPath)
        assertEquals(listOf(path), store.deleted)
    }

    /** A re-invited member opens the folder before the monitor's next poll, which still lists the old end. */
    @Test
    fun aStaleEndAtOpen_doesNotCloseTheViewer_butALaterEndDoes() = vmTest { vms ->
        val store = MemoryStore()
        val stale = app.tenshu.drive.data.EndedShareModel("realm", "Trip", cleanedUp = true)
        val ended = kotlinx.coroutines.flow.MutableStateFlow(listOf(stale))
        val vm = viewModel(vms, "beach.jpg", Streams(bytes(100)), store, endedShares = ended)
        advanceUntilIdle()
        assertFalse(vm.uiState.value.accessEnded, "an end listed before this screen opened is not this session's")
        assertNotNull(vm.uiState.value.localPath)

        ended.value = emptyList()
        advanceUntilIdle()
        ended.value = listOf(stale)
        advanceUntilIdle()

        assertTrue(vm.uiState.value.accessEnded, "an end after the folder was seen open closes it")
    }

    /** ⚠⚠ A poll from before a re-invitation lands after it: Control, asked now, says access is back. */
    @Test
    fun aLateAnswerFromBeforeARejoin_doesNotCloseTheViewer() = vmTest { vms ->
        val store = MemoryStore()
        val ended = kotlinx.coroutines.flow.MutableStateFlow(emptyList<app.tenshu.drive.data.EndedShareModel>())
        var endedNow = false
        val vm = viewModel(vms, "beach.jpg", Streams(bytes(100)), store, endedShares = ended, isEndedNow = { endedNow })
        advanceUntilIdle()

        ended.value = listOf(app.tenshu.drive.data.EndedShareModel("realm", "Trip", cleanedUp = true))
        advanceUntilIdle()
        assertFalse(vm.uiState.value.accessEnded, "a stale answer does not close the rejoined session")
        assertNotNull(vm.uiState.value.localPath)

        endedNow = true
        ended.value = emptyList()
        advanceUntilIdle()
        ended.value = listOf(app.tenshu.drive.data.EndedShareModel("realm", "Trip", cleanedUp = true))
        advanceUntilIdle()
        assertTrue(vm.uiState.value.accessEnded, "a confirmed end does")
    }

    /** ⚠⚠ Control unreadable once: the list does not change again, so the viewer must ask again by itself. */
    @Test
    fun anUnreadableConfirmation_isAskedAgain() = vmTest { vms ->
        val store = MemoryStore()
        val ended = kotlinx.coroutines.flow.MutableStateFlow(emptyList<app.tenshu.drive.data.EndedShareModel>())
        var answers = 0
        val vm = viewModel(
            vms, "beach.jpg", Streams(bytes(100)), store, endedShares = ended,
            isEndedNow = { if (answers++ == 0) null else true },
        )
        advanceUntilIdle()

        ended.value = listOf(app.tenshu.drive.data.EndedShareModel("realm", "Trip", cleanedUp = true))
        advanceUntilIdle()

        assertTrue(vm.uiState.value.accessEnded, "the end was confirmed on the second ask")
        assertNull(vm.uiState.value.localPath)
        assertEquals(2, answers)
    }

    @Test
    fun aFileIsWrittenUnderItsRealm_soTheRealmCanBeCleared() = vmTest { vms ->
        val store = MemoryStore()
        viewModel(vms, "beach.jpg", Streams(bytes(100)), store)
        advanceUntilIdle()

        assertEquals(listOf("realm"), store.realmsCreatedFor)
    }

    @Test
    fun anImageReachesAPrivateFileInBoundedReads() = vmTest { vms ->
        val content = bytes(SHARED_FILE_READ_BYTES * 3 + 17)
        val streams = Streams(content)
        val store = MemoryStore()
        val vm = viewModel(vms, "beach.jpg", streams, store)
        advanceUntilIdle()

        val state = vm.uiState.value
        assertEquals(FilePreviewPhase.READY, state.phase)
        assertEquals(SharedFileKind.IMAGE, state.kind)
        assertContentEquals(content, store.files[assertNotNull(state.localPath)])
        assertEquals(content.size.toLong(), state.bytesRead)
        assertTrue(streams.reads.all { it.second <= SHARED_FILE_READ_BYTES }, "every read stays Binder-sized")
        assertEquals(streams.opened, streams.closed, "the stream is released")
    }

    @Test
    fun aFailedReadPresentsNoFileAndLeavesNoPlaintext() = vmTest { vms ->
        val content = bytes(SHARED_FILE_READ_BYTES * 2)
        val store = MemoryStore()
        val streams = Streams(content, failAtOffset = SHARED_FILE_READ_BYTES.toLong())
        val vm = viewModel(vms, "beach.jpg", streams, store)
        advanceUntilIdle()

        assertEquals(FilePreviewPhase.UNAVAILABLE, vm.uiState.value.phase)
        assertNull(vm.uiState.value.localPath)
        assertTrue(store.files.isEmpty(), "the partial plaintext is deleted")
        assertEquals(streams.opened, streams.closed)
    }

    @Test
    fun aStreamEndingBeforeItsDeclaredSizeIsNotAFile() = vmTest { vms ->
        val store = MemoryStore()
        val streams = Streams(bytes(1000), declaredSize = 2000)
        val vm = viewModel(vms, "report.pdf", streams, store)
        advanceUntilIdle()

        assertEquals(FilePreviewPhase.UNAVAILABLE, vm.uiState.value.phase)
        assertTrue(store.files.isEmpty())
    }

    @Test
    fun anImageOverTheDecodeCapIsNotPulledButCanStillBeSaved() = vmTest { vms ->
        val streams = Streams(bytes(1024), declaredSize = MAX_SHARED_IMAGE_PREVIEW_BYTES + 1)
        val vm = viewModel(vms, "huge.png", streams)
        advanceUntilIdle()

        val state = vm.uiState.value
        assertEquals(FilePreviewPhase.READY, state.phase)
        assertTrue(state.tooLargeToPreview)
        assertNull(state.localPath)
        assertTrue(streams.reads.isEmpty(), "nothing is downloaded until the member asks")
    }

    @Test
    fun textReadsOnlyItsBeginningAndSaysWhenItIsCut() = vmTest { vms ->
        val line = "héllo wörld\n"
        val content = line.repeat(MAX_SHARED_TEXT_PREVIEW_BYTES / line.encodeToByteArray().size + 10)
            .encodeToByteArray()
        val streams = Streams(content)
        val store = MemoryStore()
        val vm = viewModel(vms, "notes.txt", streams, store)
        advanceUntilIdle()

        val state = vm.uiState.value
        assertEquals(SharedFileKind.TEXT, state.kind)
        assertTrue(state.textTruncated)
        val text = assertNotNull(state.text)
        assertTrue(text.startsWith("héllo wörld"))
        assertFalse(text.contains('�'), "a cut never lands inside a character")
        assertTrue(store.files.isEmpty(), "a text preview writes nothing to disk")
        assertTrue(streams.reads.sumOf { it.second } <= MAX_SHARED_TEXT_PREVIEW_BYTES)
    }

    @Test
    fun aTextNamedFileHoldingBinaryIsNotRenderedAsText() = vmTest { vms ->
        val vm = viewModel(vms, "notes.txt", Streams(byteArrayOf(65, 0, 66, 0)))
        advanceUntilIdle()

        assertEquals(SharedFileKind.OTHER, vm.uiState.value.kind)
        assertNull(vm.uiState.value.text)
    }

    @Test
    fun saveMaterialisesTheWholeFileAndHandsItToThePlatformOnce() = vmTest { vms ->
        val content = bytes(SHARED_FILE_READ_BYTES + 5)
        val store = MemoryStore()
        val vm = viewModel(vms, "archive.zip", Streams(content), store)
        advanceUntilIdle()
        assertNull(vm.uiState.value.localPath, "an unpreviewable file downloads only when asked")

        vm.onSaveClicked()
        advanceUntilIdle()

        val path = assertNotNull(vm.uiState.value.saveRequestPath)
        assertContentEquals(content, store.files[path])
        vm.onSaveLaunched()
        assertNull(vm.uiState.value.saveRequestPath, "the request is one-shot")

        vm.onSaveFinished(true)
        assertEquals(FilePreviewResult.SAVED, vm.uiState.value.result)
    }

    @Test
    fun cancellingTheSystemSaveDialogReportsNothing() = vmTest { vms ->
        val vm = viewModel(vms, "archive.zip", Streams(bytes(10)))
        advanceUntilIdle()
        vm.onSaveClicked()
        advanceUntilIdle()
        vm.onSaveLaunched()

        vm.onSaveFinished(null)

        assertNull(vm.uiState.value.result)
        assertNull(vm.uiState.value.action)
    }

    @Test
    fun aSaveThatCannotReadTheFileFailsVisibly() = vmTest { vms ->
        val vm = viewModel(vms, "archive.zip", Streams(bytes(10), failAtOffset = 0))
        advanceUntilIdle()

        vm.onSaveClicked()
        advanceUntilIdle()

        assertNull(vm.uiState.value.saveRequestPath)
        assertEquals(FilePreviewResult.SAVE_FAILED, vm.uiState.value.result)
    }

    @Test
    fun aSecondActionReusesTheFileAlreadyMaterialised() = vmTest { vms ->
        val streams = Streams(bytes(100))
        val vm = viewModel(vms, "beach.jpg", streams)
        advanceUntilIdle()
        val opensAfterLoad = streams.opened

        vm.onSaveClicked()
        advanceUntilIdle()

        assertEquals(opensAfterLoad, streams.opened, "no second download")
        assertEquals(assertNotNull(vm.uiState.value.localPath), vm.uiState.value.saveRequestPath)
    }

    @Test
    fun videoStreamsWithoutATempFileWhereThePlatformCan() = vmTest { vms ->
        val streams = Streams(bytes(SHARED_FILE_READ_BYTES * 2))
        val store = MemoryStore()
        val vm = viewModel(vms, "clip.mp4", streams, store, FilePreviewSupport(streamVideo = true))
        advanceUntilIdle()

        assertNotNull(vm.uiState.value.videoStream)
        assertNull(vm.uiState.value.localPath)
        assertTrue(store.files.isEmpty())
        assertEquals(0, streams.closed, "the player owns the open stream")
    }

    @Test
    fun aKindThePlatformCannotDrawFallsBackToSaveAndOpen() = vmTest { vms ->
        val streams = Streams(bytes(10))
        val vm = viewModel(
            vms,
            "photo.heic",
            streams,
            support = FilePreviewSupport(drawImage = { false }),
        )
        advanceUntilIdle()

        assertEquals(SharedFileKind.OTHER, vm.uiState.value.kind)
        assertTrue(streams.reads.isEmpty())
    }

    /** A desktop with no player (Linux; a Windows N without the Media Feature Pack): Save and Open, nothing read. */
    @Test
    fun aVideoWithNoPlayerHereFallsBackToSaveAndOpen() = vmTest { vms ->
        val streams = Streams(bytes(10))
        val store = MemoryStore()
        val vm = viewModel(vms, "clip.mp4", streams, store, FilePreviewSupport(playVideo = { false }))
        advanceUntilIdle()

        assertEquals(SharedFileKind.OTHER, vm.uiState.value.kind)
        assertTrue(streams.reads.isEmpty())
        assertTrue(store.files.isEmpty(), "no plaintext copy for a viewer that does not exist")
    }

    /**
     * Where the desktop has a player (macOS, and Windows with the media engine) and does not stream, a
     * video stays a video and plays from a private file — the D2a path `photos-video-support.md` §18.6
     * puts the Windows player on.
     */
    @Test
    fun aVideoWithAPlayerButNoStreamPlaysFromAPrivateFile() = vmTest { vms ->
        val streams = Streams(bytes(SHARED_FILE_READ_BYTES * 2))
        val store = MemoryStore()
        val vm = viewModel(vms, "clip.mp4", streams, store, FilePreviewSupport(streamVideo = false, playVideo = { true }))
        advanceUntilIdle()

        assertEquals(SharedFileKind.VIDEO, vm.uiState.value.kind)
        assertNull(vm.uiState.value.videoStream)
        val path = assertNotNull(vm.uiState.value.localPath)
        assertTrue(path in store.files, "the whole file, in the store the ViewModel deletes from")

        vm.release()
        assertTrue(store.files.isEmpty(), "released with the screen")
    }

    /** The image gate can block on desktop (a first WIC probe), so building the ViewModel never asks it. */
    @Test
    fun theImageGateIsNotAskedWhileTheViewModelIsBuilt() = vmTest { vms ->
        var asked = 0
        val vm = viewModel(
            vms,
            "photo.heic",
            Streams(bytes(10)),
            support = FilePreviewSupport(drawImage = { asked++; true }),
        )
        assertEquals(0, asked)
        assertEquals(FilePreviewPhase.LOADING, vm.uiState.value.phase)
        advanceUntilIdle()

        assertEquals(1, asked)
        assertEquals(SharedFileKind.IMAGE, vm.uiState.value.kind)
        assertNotNull(vm.uiState.value.localPath)
    }

    @Test
    fun noStreamMeansUnavailableNeverAnEmptyFile() = vmTest { vms ->
        val vm = viewModel(vms, "beach.jpg", streams = null)
        advanceUntilIdle()

        assertEquals(FilePreviewPhase.UNAVAILABLE, vm.uiState.value.phase)
        assertNull(vm.uiState.value.localPath)
    }

    @Test
    fun theTempFileIsDeletedWhenTheScreenGoesAway() = vmTest { vms ->
        val store = MemoryStore()
        val vm = viewModel(vms, "beach.jpg", Streams(bytes(10)), store)
        advanceUntilIdle()
        val path = assertNotNull(vm.uiState.value.localPath)

        ViewModelStore().apply { put("vm", vm) }.clear()

        assertEquals(listOf(path), store.deleted)
    }

    @Test
    fun releaseIsWhatASwiftUIHostCallsAndItOnlyDeletesOnce() = vmTest { vms ->
        val store = MemoryStore()
        val vm = viewModel(vms, "beach.jpg", Streams(bytes(10)), store)
        advanceUntilIdle()
        val path = assertNotNull(vm.uiState.value.localPath)

        vm.release()
        ViewModelStore().apply { put("vm", vm) }.clear()

        assertEquals(listOf(path), store.deleted)
    }

    @Test
    fun anExecutableFromAnotherAccountCanBeSavedButNotHandedToAnotherApp() = vmTest { vms ->
        val streams = Streams(bytes(10))
        val vm = viewModel(vms, "invoice.bat", streams)
        advanceUntilIdle()
        assertFalse(vm.uiState.value.canOpenExternally)

        vm.onOpenExternallyClicked()
        advanceUntilIdle()
        assertNull(vm.uiState.value.openRequestPath)
        assertNull(vm.uiState.value.action)

        vm.onSaveClicked()
        advanceUntilIdle()
        assertNotNull(vm.uiState.value.saveRequestPath)
    }

    @Test
    fun aDocumentCanBeHandedToAnotherApp() = vmTest { vms ->
        val vm = viewModel(vms, "report.docx", Streams(bytes(10)))
        advanceUntilIdle()
        assertTrue(vm.uiState.value.canOpenExternally)

        vm.onOpenExternallyClicked()
        advanceUntilIdle()

        assertNotNull(vm.uiState.value.openRequestPath)
    }

    @Test
    fun onlyInertTypesAreHandedToAnotherApp() {
        listOf("a.jpg", "a.PDF", "a.mp4", "a.mp3", "a.txt", "a.docx", "a.xlsx").forEach {
            assertTrue(isInertSharedFile(it), it)
        }
        listOf(
            "a.exe", "a.bat", "a.cmd", "a.lnk", "a.hta", "a.msi", "a.ps1", "a.scr", "a.js", "a.vbs",
            "a.apk", "a.command", "a.app", "a.html", "a.svg", "a.docm", "a.xlsm", "a.jpg.exe", "noextension",
        ).forEach { assertFalse(isInertSharedFile(it), it) }
    }

    @Test
    fun anUntrustedNameNeverChoosesTheLocation() = vmTest { vms ->
        val store = MemoryStore()
        viewModel(vms, "../../shared_prefs/evil.jpg", Streams(bytes(10)), store)
        advanceUntilIdle()

        assertEquals(listOf("evil.jpg"), store.requestedNames)
    }

    @Test
    fun fileNamesAreReducedToOneSafeSegment() {
        assertEquals("evil.jpg", safeSharedFileName("../../evil.jpg"))
        assertEquals("evil.jpg", safeSharedFileName("..\\..\\evil.jpg"))
        assertEquals("ab.txt", safeSharedFileName("a\u0000b‮.txt"))
        assertEquals("shared-file", safeSharedFileName(".."))
        assertEquals("shared-file", safeSharedFileName("   "))
        assertEquals("notes.txt", safeSharedFileName("notes.txt"))
        assertEquals("_CON.txt", safeSharedFileName("CON.txt"))
        assertEquals("_nul", safeSharedFileName("nul"))
        assertEquals("_com1.tar.gz", safeSharedFileName("com1.tar.gz"))
        assertEquals("console.txt", safeSharedFileName("console.txt"))
        assertEquals("report.txt", safeSharedFileName("report.txt. . "))
        val long = safeSharedFileName("x".repeat(400) + ".jpeg")
        assertTrue(long.length <= 120 && long.endsWith(".jpeg"), "a long name keeps its extension")
    }

    @Test
    fun kindsFollowTheFileName() {
        assertEquals(SharedFileKind.IMAGE, sharedFileKindFor("a.JPG"))
        assertEquals(SharedFileKind.PDF, sharedFileKindFor("a.pdf"))
        assertEquals(SharedFileKind.VIDEO, sharedFileKindFor("a.mp4"))
        assertEquals(SharedFileKind.TEXT, sharedFileKindFor("a.md"))
        assertEquals(SharedFileKind.OTHER, sharedFileKindFor("a.zip"))
    }

    // --- a personal file: the owner's viewer -------------------------------------------------------------------

    private fun TestScope.personal(
        vms: OwnedViewModels,
        path: String,
        repository: FakeFilesRepository,
        store: MemoryStore = MemoryStore(),
        support: FilePreviewSupport = FilePreviewSupport(),
        endedShares: kotlinx.coroutines.flow.Flow<List<app.tenshu.drive.data.EndedShareModel>> =
            kotlinx.coroutines.flow.emptyFlow(),
    ): FilePreviewViewModel {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        return vms.own(FilePreviewViewModel(FileSource.Personal(path), repository, store, support, dispatcher, endedShares))
    }

    private fun stream(content: ByteArray) = RepositoryResult.Success(Streams(content).open())

    private val noStream = RepositoryResult.Error(RepositoryError.Unknown(ErrorCopyKey.UNEXPECTED))

    /** ⚠⚠ The read that keeps a personal file's bytes in Control's store, so it opens again offline. */
    @Test
    fun aPersonalImage_readsWholeAsTheOwnersViewerAlwaysDid() = vmTest { vms ->
        val store = MemoryStore()
        val repo = FakeFilesRepository(remoteFileBytes = bytes(10))
        val vm = personal(vms, "/photos/beach.jpg", repo, store)
        advanceUntilIdle()

        val path = assertNotNull(vm.uiState.value.localPath)
        assertContentEquals(bytes(10), store.files[path])
        assertEquals(listOf("/photos/beach.jpg"), repo.getRemoteFileCalls)
        assertTrue(repo.openStreamingCalls.isEmpty(), "no stream for a kind that renders from a file")
        assertEquals(FileRole.OWNER, vm.uiState.value.role)
        assertEquals("beach.jpg", vm.uiState.value.name)
        assertEquals(listOf(""), store.realmsCreatedFor, "filed under no shared folder")
    }

    @Test
    fun aPersonalFile_neverWatchesForAnEndedShare() = vmTest { vms ->
        var collected = false
        val ended = kotlinx.coroutines.flow.flow {
            collected = true
            emit(listOf(app.tenshu.drive.data.EndedShareModel("", null, cleanedUp = true)))
        }
        val vm = personal(vms, "/photos/beach.jpg", FakeFilesRepository(remoteFileBytes = bytes(10)), endedShares = ended)
        advanceUntilIdle()

        assertFalse(collected)
        assertFalse(vm.uiState.value.accessEnded)
        assertNotNull(vm.uiState.value.localPath)
    }

    @Test
    fun aPersonalFileThatCannotLoad_saysWhy() = vmTest { vms ->
        val repo = FakeFilesRepository(remoteFileError = RepositoryError.Unknown(ErrorCopyKey.CONTENT_UNAVAILABLE))
        val vm = personal(vms, "/doc.pdf", repo)
        advanceUntilIdle()

        assertEquals(FilePreviewPhase.UNAVAILABLE, vm.uiState.value.phase)
        assertEquals(ErrorCopyKey.CONTENT_UNAVAILABLE, vm.uiState.value.error)
        assertNull(vm.uiState.value.localPath)
    }

    /** Android and macOS: the player reads the open stream, so nothing is copied and the stream stays open for it. */
    @Test
    fun aPersonalVideo_streamsWhereThePlatformCan() = vmTest { vms ->
        val store = MemoryStore()
        val streams = Streams(bytes(100))
        val repo = FakeFilesRepository(streamingResult = RepositoryResult.Success(streams.open()))
        val vm = personal(vms, "/movies/clip.mp4", repo, store, FilePreviewSupport(streamVideo = true))
        advanceUntilIdle()

        assertNotNull(vm.uiState.value.videoStream)
        assertNull(vm.uiState.value.localPath, "no temp file where the player streams")
        assertTrue(store.files.isEmpty(), "no plaintext copy")
        assertTrue(streams.reads.isEmpty(), "the view model reads nothing; the player does")
        assertEquals(0, streams.closed, "the player owns the open stream")
        assertEquals(listOf("/movies/clip.mp4"), repo.openStreamingCalls)
        assertTrue(repo.getRemoteFileCalls.isEmpty(), "the whole-file path is never touched")
    }

    @Test
    fun aPersonalVideoWithNoStream_fallsBackToAWholeFile() = vmTest { vms ->
        val repo = FakeFilesRepository(streamingResult = noStream, remoteFileBytes = bytes(10))
        val vm = personal(vms, "/movies/clip.mp4", repo, support = FilePreviewSupport(streamVideo = true))
        advanceUntilIdle()

        assertNull(vm.uiState.value.videoStream)
        assertNotNull(vm.uiState.value.localPath)
        assertEquals(listOf("/movies/clip.mp4"), repo.getRemoteFileCalls)
    }

    /**
     * ⚠⚠ Desktop: the player needs a real file. It is written from the stream in bounded range reads, as a shared
     * video's is, never read whole into one array (an OOM at a few hundred MB, impossible past 2 GiB).
     */
    @Test
    fun aPersonalVideoForAFilePlayer_isCopiedFromTheStreamInRanges() = vmTest { vms ->
        val store = MemoryStore()
        val content = bytes(SHARED_FILE_READ_BYTES * 2 + 17)
        val streams = Streams(content)
        val repo = FakeFilesRepository(streamingResult = RepositoryResult.Success(streams.open()), remoteFileBytes = bytes(10))
        val vm = personal(vms, "/movies/clip.mp4", repo, store, FilePreviewSupport(streamVideo = false))
        advanceUntilIdle()

        val path = assertNotNull(vm.uiState.value.localPath)
        assertContentEquals(content, store.files[path])
        assertEquals(FilePreviewPhase.READY, vm.uiState.value.phase)
        assertNull(vm.uiState.value.videoStream, "the player plays the file, not the stream")
        assertTrue(repo.getRemoteFileCalls.isEmpty(), "never read whole")
        assertTrue(streams.reads.all { (_, length) -> length <= SHARED_FILE_READ_BYTES }, "bounded reads: ${streams.reads}")
        assertEquals(1, streams.closed, "the stream is released once the copy is made")
        assertEquals(content.size.toLong(), vm.uiState.value.totalBytes)
        assertEquals(content.size.toLong(), vm.uiState.value.bytesRead)
        assertEquals(listOf(""), store.realmsCreatedFor, "filed under no shared folder")
    }

    @Test
    fun aPersonalVideosCopy_goesWithTheScreen() = vmTest { vms ->
        val store = MemoryStore()
        val repo = FakeFilesRepository(streamingResult = stream(bytes(100)))
        val vm = personal(vms, "/movies/clip.mp4", repo, store, FilePreviewSupport(streamVideo = false))
        advanceUntilIdle()
        val path = assertNotNull(vm.uiState.value.localPath)

        vm.release()

        assertEquals(listOf(path), store.deleted)
        assertTrue(store.files.isEmpty(), "no plaintext left behind")
    }

    @Test
    fun aPersonalVideosCopyThatBreaksOff_leavesNoFile_andSaysSo() = vmTest { vms ->
        val store = MemoryStore()
        val streams = Streams(bytes(SHARED_FILE_READ_BYTES * 3), failAtOffset = SHARED_FILE_READ_BYTES.toLong())
        val repo = FakeFilesRepository(streamingResult = RepositoryResult.Success(streams.open()), remoteFileBytes = bytes(10))
        val vm = personal(vms, "/movies/clip.mp4", repo, store, FilePreviewSupport(streamVideo = false))
        advanceUntilIdle()

        assertEquals(FilePreviewPhase.UNAVAILABLE, vm.uiState.value.phase)
        assertNull(vm.uiState.value.localPath)
        assertTrue(store.files.isEmpty(), "the partial plaintext is deleted")
        assertTrue(repo.getRemoteFileCalls.isEmpty(), "a broken stream does not fall back to a whole read")
        assertEquals(1, streams.closed)
    }

    /** Offline, or not on the relay yet: with no stream the whole read is the one that can serve Control's bytes. */
    @Test
    fun aPersonalVideoForAFilePlayerWithNoStream_fallsBackToAWholeFile() = vmTest { vms ->
        val store = MemoryStore()
        val repo = FakeFilesRepository(streamingResult = noStream, remoteFileBytes = bytes(10))
        val vm = personal(vms, "/movies/clip.mp4", repo, store, FilePreviewSupport(streamVideo = false))
        advanceUntilIdle()

        val path = assertNotNull(vm.uiState.value.localPath)
        assertContentEquals(bytes(10), store.files[path])
        assertEquals(listOf("/movies/clip.mp4"), repo.getRemoteFileCalls)
    }

    /** ⚠ The desktop player probe loads DLLs on Windows: it is asked on the IO context, not while the VM is built. */
    @Test
    fun whetherAVideoPlays_isAskedOnceTheLoadStarts_notWhileTheViewModelIsBuilt() = vmTest { vms ->
        var asked = 0
        val repo = FakeFilesRepository(streamingResult = stream(bytes(10)))
        val vm = personal(vms, "/movies/clip.mp4", repo, support = FilePreviewSupport(playVideo = { asked++; false }))

        assertEquals(0, asked, "not asked during construction")
        assertEquals(SharedFileKind.VIDEO, vm.uiState.value.kind)
        assertEquals(FilePreviewPhase.LOADING, vm.uiState.value.phase)

        advanceUntilIdle()
        assertEquals(1, asked)
        assertEquals(SharedFileKind.OTHER, vm.uiState.value.kind, "no player: the actions only")
        assertTrue(repo.openStreamingCalls.isEmpty(), "nothing fetched for a kind with no viewer")
    }

    @Test
    fun beforeAnythingArrives_aPersonalViewerIsLoading() = vmTest { vms ->
        val vm = personal(vms, "/movies/clip.mp4", FakeFilesRepository(remoteFileBytes = bytes(3)))

        assertEquals(FilePreviewPhase.LOADING, vm.uiState.value.phase)
        assertNull(vm.uiState.value.videoStream)
        assertNull(vm.uiState.value.error)
    }

    /** ⚠ A text file can be any size, so its beginning comes from the stream when one opens. */
    @Test
    fun personalTextReadsItsBeginningFromTheStream() = vmTest { vms ->
        val content = "line\n".repeat(MAX_SHARED_TEXT_PREVIEW_BYTES).encodeToByteArray()
        val repo = FakeFilesRepository(streamingResult = stream(content))
        val vm = personal(vms, "/notes/log.txt", repo)
        advanceUntilIdle()

        assertTrue(vm.uiState.value.textTruncated)
        assertTrue(vm.uiState.value.text!!.startsWith("line\nline"))
        assertTrue(repo.getRemoteFileCalls.isEmpty())
    }

    /** ⚠⚠ With no stream a text file is not read whole and cut: it can be larger than the heap. */
    @Test
    fun personalTextWithNoStream_readsNothing_andKeepsTheHandOff() = vmTest { vms ->
        val repo = FakeFilesRepository(streamingResult = noStream, remoteFileBytes = "hello".encodeToByteArray())
        val vm = personal(vms, "/notes/a.md", repo)
        advanceUntilIdle()

        assertEquals(SharedFileKind.OTHER, vm.uiState.value.kind)
        assertEquals(FilePreviewPhase.READY, vm.uiState.value.phase)
        assertTrue(repo.getRemoteFileCalls.isEmpty(), "nothing read whole")
        assertTrue(vm.uiState.value.canOpenExternally)
    }

    @Test
    fun aPersonalFileWithNoViewer_fetchesNothingUntilOpened_andAnyTypeCanBeOpened() = vmTest { vms ->
        val repo = FakeFilesRepository(remoteFileBytes = bytes(10))
        val vm = personal(vms, "/tools/setup.bat", repo)
        advanceUntilIdle()
        assertEquals(SharedFileKind.OTHER, vm.uiState.value.kind)
        assertTrue(repo.getRemoteFileCalls.isEmpty(), "nothing is read for a kind with no viewer")
        assertTrue(vm.uiState.value.canOpenExternally, "the owner's own file, whatever its type")

        vm.onOpenExternallyClicked()
        advanceUntilIdle()
        assertNotNull(vm.uiState.value.openRequestPath)
        assertEquals(listOf("/tools/setup.bat"), repo.getRemoteFileCalls)
    }

    @Test
    fun anOwnerHasNoSaveACopy() = vmTest { vms ->
        val vm = personal(vms, "/photos/beach.jpg", FakeFilesRepository(remoteFileBytes = bytes(10)))
        advanceUntilIdle()

        vm.onSaveClicked()
        advanceUntilIdle()

        assertNull(vm.uiState.value.action)
        assertNull(vm.uiState.value.saveRequestPath)
    }

    @Test
    fun aPersonalNameIsShownAsItIs_butNeverNamesAPrivateFileUnsafely() = vmTest { vms ->
        val store = MemoryStore()
        val vm = personal(vms, "/a/what?.jpg", FakeFilesRepository(remoteFileBytes = bytes(10)), store)
        advanceUntilIdle()

        assertEquals("what?.jpg", vm.uiState.value.name)
        assertEquals(listOf("what.jpg"), store.requestedNames)
    }

    @Test
    fun aMemberIsReadOnly() = vmTest { vms ->
        val vm = viewModel(vms, "beach.jpg", Streams(bytes(10)))
        assertEquals(FileRole.MEMBER, vm.uiState.value.role)
    }

    /** ⚠ A failed action says so in its result; the viewer that is working stays. */
    @Test
    fun aFailedOwnerAction_keepsTheViewer() = vmTest { vms ->
        val repo = FakeFilesRepository(
            streamingResult = stream("hello".encodeToByteArray()),
            remoteFileError = RepositoryError.Unknown(ErrorCopyKey.CONTENT_UNAVAILABLE),
        )
        val vm = personal(vms, "/notes/a.txt", repo)
        advanceUntilIdle()
        assertEquals("hello", vm.uiState.value.text)

        vm.onOpenExternallyClicked()
        advanceUntilIdle()

        assertEquals(FilePreviewPhase.READY, vm.uiState.value.phase)
        assertEquals("hello", vm.uiState.value.text)
        assertNull(vm.uiState.value.error)
        assertEquals(FilePreviewResult.OPEN_FAILED, vm.uiState.value.result)
    }

    /** ⚠⚠ A load that throws ends on the error message: a spinner left up for good reads as a download that never ends. */
    @Test
    fun aLoadThatThrows_endsOnTheErrorMessage_notOnASpinner() = vmTest { vms ->
        val vm = personal(vms, "/photos/beach.jpg", FakeFilesRepository(beforeRemoteFile = { throw IllegalStateException("the read failed") }))
        advanceUntilIdle()

        assertEquals(FilePreviewPhase.UNAVAILABLE, vm.uiState.value.phase)
        assertEquals(ErrorCopyKey.UNEXPECTED, vm.uiState.value.error)
        assertNull(vm.uiState.value.localPath)
    }

    /** A shared file that throws while loading ends unavailable, with the shared file's own sentence, not a generic one. */
    @Test
    fun aSharedLoadThatThrows_endsUnavailable_withTheSharedFilesOwnSentence() = vmTest { vms ->
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val repository = FakeFilesRepository(sharedFileStream = { throw IllegalStateException("the stream could not open") })
        val vm = vms.own(
            FilePreviewViewModel(FileSource.Shared("realm", "file", "beach.jpg"), repository, MemoryStore(), FilePreviewSupport(), dispatcher)
        )
        advanceUntilIdle()
        assertEquals(FilePreviewPhase.UNAVAILABLE, vm.uiState.value.phase)
        assertNull(vm.uiState.value.error, "the shared file's unavailability has its own sentence")
    }

    /** A cancellation from inside the load, while the screen is still here, is a failure, not the screen going away. */
    @Test
    fun aCancellationFromInsideTheLoad_endsOnTheErrorMessage() = vmTest { vms ->
        val repo = FakeFilesRepository(beforeRemoteFile = { throw kotlinx.coroutines.CancellationException("an inner call was cancelled") })
        val vm = personal(vms, "/photos/beach.jpg", repo)
        advanceUntilIdle()

        assertEquals(FilePreviewPhase.UNAVAILABLE, vm.uiState.value.phase)
        assertEquals(ErrorCopyKey.UNEXPECTED, vm.uiState.value.error)
    }

    /** A picture still downloading after a moment says so; it is not left as a bare spinner. */
    @Test
    fun aLoadStillRunningAfterAMoment_saysItIsDownloading() = vmTest { vms ->
        val repo = FakeFilesRepository(remoteFileBytes = bytes(10), beforeRemoteFile = { delay(10_000) })
        val vm = personal(vms, "/photos/beach.jpg", repo)

        advanceTimeBy(SLOW_LOAD_MS - 1)
        runCurrent()
        assertFalse(vm.uiState.value.slow, "not before the moment has passed")

        advanceTimeBy(2)
        runCurrent()
        assertTrue(vm.uiState.value.slow)
        assertEquals(FilePreviewPhase.LOADING, vm.uiState.value.phase)

        advanceUntilIdle()
        assertEquals(FilePreviewPhase.READY, vm.uiState.value.phase)
    }

    // --- a personal file's fetch progress (drive-content-preview.md §2.2) ------------------------------------------

    /** Control's report of the read drives the screen's figures while `getRemoteFile` runs. */
    @Test
    fun whileThePictureDownloads_itsProgressShows() = vmTest { vms ->
        val ticks = MutableSharedFlow<RemoteFetchProgress>()
        val done = CompletableDeferred<Unit>()
        val repo = FakeFilesRepository(
            remoteFileBytes = bytes(10),
            beforeRemoteFile = { done.await() },
            remoteFetchProgress = ticks,
        )
        val vm = personal(vms, "/photos/beach.jpg", repo)
        runCurrent()

        ticks.emit(RemoteFetchProgress(writtenBytes = 0L, totalBytes = null))
        runCurrent()
        assertEquals(0L, vm.uiState.value.totalBytes, "no size yet: still the spinner")

        ticks.emit(RemoteFetchProgress(writtenBytes = 12_400_000L, totalBytes = 38_000_000L))
        runCurrent()
        assertEquals(12_400_000L, vm.uiState.value.bytesRead)
        assertEquals(38_000_000L, vm.uiState.value.totalBytes)
        assertEquals(FilePreviewPhase.LOADING, vm.uiState.value.phase)

        done.complete(Unit)
        advanceUntilIdle()
        assertEquals(FilePreviewPhase.READY, vm.uiState.value.phase)
        assertEquals(38_000_000L, vm.uiState.value.totalBytes, "the copy that follows does not restart the figures")
        assertEquals(0, ticks.subscriptionCount.value, "the watch stops when the read returns")
    }

    /** ⚠ Watching starts before the read, or a fast first chunk is reported before anyone listens. */
    @Test
    fun theWatchStartsBeforeTheRead() = vmTest { vms ->
        val repo = FakeFilesRepository(remoteFileBytes = bytes(10), remoteFetchProgress = MutableSharedFlow())
        personal(vms, "/photos/beach.jpg", repo)
        advanceUntilIdle()

        assertEquals(listOf("watch /photos/beach.jpg", "read /photos/beach.jpg"), repo.fetchEvents)
    }

    /**
     * ⚠⚠ Ending the watch asks Control to end its stream. A connection slow to answer that must not stand between the
     * bytes and the picture.
     */
    @Test
    fun aWatchSlowToEnd_doesNotDelayThePicture() = vmTest { vms ->
        val repo = FakeFilesRepository(
            remoteFileBytes = bytes(10),
            remoteFetchProgress = flow {
                try {
                    emit(RemoteFetchProgress(writtenBytes = 5L, totalBytes = 10L))
                    awaitCancellation()
                } finally {
                    // Ending the stream: a reply a minute late.
                    withContext(NonCancellable) { delay(60_000) }
                }
            },
        )
        val vm = personal(vms, "/photos/beach.jpg", repo)
        advanceTimeBy(1_000)
        runCurrent()

        assertEquals(FilePreviewPhase.READY, vm.uiState.value.phase)
        assertNotNull(vm.uiState.value.localPath)
    }

    /**
     * ⚠ A text file reads only a prefix of its stream and reports no bytes read, so a slow one shows the spinner and
     * the sentence with no size: a size would read "0 B of 38 MB" for the whole wait. Personal and shared alike.
     */
    @Test
    fun aSlowTextStream_showsNoFigures() = vmTest { vms ->
        val content = "line\n".repeat(100).encodeToByteArray()
        fun slowText() = StreamingContentHandle(
            handle = "slow-text",
            totalSize = 38_000_000L,
            readRangeFn = { _, offset, length ->
                delay(10_000)
                content.copyOfRange(offset.toInt(), minOf(content.size.toLong(), offset + length).toInt())
            },
            closeFn = {},
        )
        val viewers = listOf(
            personal(vms, "/notes/log.txt", FakeFilesRepository(streamingResult = RepositoryResult.Success(slowText()))),
            vms.own(
                FilePreviewViewModel(
                    FileSource.Shared("realm", "file", "notes.txt"),
                    FakeFilesRepository(sharedFileStream = ::slowText),
                    MemoryStore(),
                    FilePreviewSupport(),
                    StandardTestDispatcher(testScheduler),
                    kotlinx.coroutines.flow.emptyFlow(),
                ),
            ),
        )

        advanceTimeBy(SLOW_LOAD_MS + 1)
        runCurrent()
        for (vm in viewers) {
            assertEquals(FilePreviewPhase.LOADING, vm.uiState.value.phase)
            assertTrue(vm.uiState.value.slow)
            assertEquals(0L, vm.uiState.value.totalBytes, "no size, so no figures under the spinner")
        }
    }

    /** Nothing to report (the bytes were here, or an older Control): the spinner and the sentence, as before. */
    @Test
    fun noProgressReported_leavesTheSpinnerAndTheSentence() = vmTest { vms ->
        val repo = FakeFilesRepository(remoteFileBytes = bytes(10), beforeRemoteFile = { delay(10_000) })
        val vm = personal(vms, "/photos/beach.jpg", repo)

        advanceTimeBy(SLOW_LOAD_MS + 1)
        runCurrent()
        assertTrue(vm.uiState.value.slow)
        assertEquals(0L, vm.uiState.value.totalBytes)
        assertEquals(0L, vm.uiState.value.bytesRead)
    }

    /** A report that fails is only a missing report: the picture still opens. */
    @Test
    fun aFailingProgressReport_neverFailsTheLoad() = vmTest { vms ->
        val repo = FakeFilesRepository(
            remoteFileBytes = bytes(10),
            remoteFetchProgress = flow { throw IllegalStateException("Control went away") },
        )
        val vm = personal(vms, "/photos/beach.jpg", repo)
        advanceUntilIdle()

        assertEquals(FilePreviewPhase.READY, vm.uiState.value.phase)
    }

    /** A picture already on the device opens before the moment, and never shows the message. */
    @Test
    fun aFastLoad_neverSaysItIsDownloading() = vmTest { vms ->
        val vm = personal(vms, "/photos/beach.jpg", FakeFilesRepository(remoteFileBytes = bytes(10)))
        advanceUntilIdle()

        assertEquals(FilePreviewPhase.READY, vm.uiState.value.phase)
        assertFalse(vm.uiState.value.slow)
    }

    /** As before: handing a streamed video over would read all of it into memory. */
    @Test
    fun aStreamedPersonalVideo_offersNoHandOff() = vmTest { vms ->
        val repo = FakeFilesRepository(streamingResult = stream(bytes(100)))
        val vm = personal(vms, "/movies/clip.mp4", repo, support = FilePreviewSupport(streamVideo = true))
        advanceUntilIdle()

        assertFalse(vm.uiState.value.canOpenExternally)
        vm.onOpenExternallyClicked()
        advanceUntilIdle()
        assertTrue(repo.getRemoteFileCalls.isEmpty())
    }
}
