package app.tenshu.drive.ui.screens.preview

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.tenshu.drive.data.EndedShareModel
import app.tenshu.drive.data.FilesRepository
import app.tenshu.drive.data.MAX_SHARED_IMAGE_PREVIEW_BYTES
import app.tenshu.drive.data.MAX_SHARED_TEXT_PREVIEW_BYTES
import app.tenshu.drive.data.RepositoryResult
import app.tenshu.drive.data.SHARED_FILE_READ_BYTES
import app.tenshu.drive.data.SharedFileKind
import app.tenshu.drive.data.SharedFileStore
import app.tenshu.drive.data.SharedFileWriter
import org.tenshu.sync.StreamingContentHandle
import app.tenshu.drive.data.copyKey
import app.tenshu.drive.data.copyTo
import app.tenshu.drive.data.isInertSharedFile
import app.tenshu.drive.data.platformSharedFileStore
import app.tenshu.drive.data.readPrefix
import app.tenshu.drive.data.safeSharedFileName
import app.tenshu.drive.data.sharedFileKindFor
import app.tenshu.drive.data.utf8SafeLength
import app.tenshu.error.ErrorCopyKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

/**
 * The file a viewer shows. It decides how the bytes load and which actions the viewer offers.
 *
 * - [Personal]: a file in this account's own Drive. Its owner gets every action (the file-actions sheet).
 * - [Shared]: a file in a shared folder this device is a member of. Read-only: *Save a copy*, and *Open in another
 *   app* for passive types.
 */
sealed interface FileSource {
    /** The name to show. */
    val name: String

    /** The shared folder a private copy is filed under, so its end can clear it; `""` for a personal file. */
    val realmId: String

    val role: FileRole

    data class Personal(val path: String) : FileSource {
        override val name: String get() = path.substringAfterLast('/')
        override val realmId: String get() = ""
        override val role: FileRole get() = FileRole.OWNER
    }

    /**
     * ⚠⚠ [rawName] is another account's input: only its [safeSharedFileName] reduction is shown or used.
     */
    data class Shared(override val realmId: String, val fileId: String, private val rawName: String) : FileSource {
        override val name: String = safeSharedFileName(rawName)
        override val role: FileRole get() = FileRole.MEMBER
    }
}

/** Which actions a viewer offers. */
enum class FileRole {
    /** Rename, move, details, delete through the file-actions sheet, and *Open in another app*. */
    OWNER,

    /** *Save a copy*, and *Open in another app* for passive types ([isInertSharedFile]). */
    MEMBER,
}

/**
 * One open file, personal or shared (`drive-content-preview.md` §2.1): its viewer's bytes and its actions.
 *
 * **How bytes load is the source's.**
 * - ⚠⚠ A [FileSource.Shared] file goes through the range stream, in reads of at most [SHARED_FILE_READ_BYTES].
 *   `readSharedFile` returns the whole file in one reply, which puts a large file across Binder and in two heaps.
 *   Control serves the stream from its verified copy when it has one, so a member opens a file offline, and from the
 *   relay otherwise (`drive-streaming-preview.md` §3.6).
 * - A [FileSource.Personal] file reads whole through `getRemoteFile`, as the personal viewers always did: that is
 *   the read that keeps the bytes in Control's store, so a file opened once opens again offline. Video streams where
 *   the platform can; where its player needs a real file (desktop), it is copied from the stream in the same bounded
 *   reads a shared file uses, and reads whole only when no stream opens. Text reads its beginning from the stream,
 *   and with no stream has no viewer, as before.
 *
 * Either way an image, a PDF, a non-streamed video and every *Save* / *Open* land in a private temp file
 * ([SharedFileStore]); text reads only its beginning.
 *
 * ⚠ A copy that leaves this screen must be the whole, verified file. [StreamingContentHandle.copyTo] refuses a short
 * stream, and Control checks the whole-file hash for a reader that goes in order, so a failure yields no file.
 *
 * ⚠⚠ A shared file's viewer closes when access ends, and only once Control confirms it (`shared-realm-lifecycle.md`
 * §5.3): the private copy goes at once.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FilePreviewViewModel(
    private val source: FileSource,
    private val filesRepository: FilesRepository,
    private val store: SharedFileStore = platformSharedFileStore(),
    private val support: FilePreviewSupport = FilePreviewSupport(),
    private val ioContext: CoroutineContext = Dispatchers.Default,
    /** The folders this device lost access to ([app.tenshu.drive.data.EndedSharesMonitor.ended]). */
    private val endedShares: Flow<List<EndedShareModel>> = emptyFlow(),
    /**
     * Whether access to a folder has ended, asked of Control at that moment
     * ([app.tenshu.drive.data.EndedSharesMonitor.isEndedNow]). `null`: no readable answer.
     */
    private val isEndedNow: suspend (realmId: String) -> Boolean? = { true },
) : ViewModel() {

    private val storeName = safeSharedFileName(source.name)

    private val _uiState = MutableStateFlow(
        FilePreviewUiState(
            name = source.name,
            kind = viewerFor(source.name),
            role = source.role,
            canOpenExternally = when (source.role) {
                FileRole.OWNER -> true
                FileRole.MEMBER -> isInertSharedFile(source.name)
            },
        )
    )
    val uiState: StateFlow<FilePreviewUiState> get() = _uiState

    private val materialiseLock = Mutex()

    /** Atomic: written on [ioContext], read by [onCleared] on Main. */
    private val tempFile = MutableStateFlow<String?>(null)
    private val cleared = MutableStateFlow(false)

    // Outlives viewModelScope, to release a stream the player never claimed.
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // ⚠ Last: on iOS `viewModelScope` is `Main.immediate`, so this runs during construction and
    // every field it touches must already be initialised.
    init {
        viewModelScope.launch { loadOrFail() }
        viewModelScope.launch { markSlowIfStillLoading() }
        if (source is FileSource.Shared) viewModelScope.launch { closeWhenAccessEnds(source.realmId) }
    }

    /**
     * [load], with a failure shown rather than lost. ⚠⚠ Without this a throw ends the coroutine and the screen stays
     * on its spinner for good, indistinguishable from a download that is still running. Cancellation is not a
     * failure: the screen is going away.
     */
    private suspend fun loadOrFail() {
        try {
            load()
        } catch (failure: Throwable) {
            // Only this screen going away is a cancellation to pass on. One from inside the load (an inner timeout,
            // a cancelled call) while the screen is still here is a failure like any other.
            currentCoroutineContext().ensureActive()
            println("FilePreview -> loading '${_uiState.value.name}' failed: $failure")
            _uiState.update {
                when {
                    it.phase != FilePreviewPhase.LOADING -> it
                    // A shared file's unavailability has a sentence of its own ([FilePreviewUiState.error]).
                    source is FileSource.Shared -> it.copy(phase = FilePreviewPhase.UNAVAILABLE)
                    else -> it.copy(phase = FilePreviewPhase.UNAVAILABLE, error = it.error ?: ErrorCopyKey.UNEXPECTED)
                }
            }
        }
    }

    /**
     * Says a load is slow once it has run [SLOW_LOAD_MS], so a download on a busy connection reads as one. A file
     * already on the device opens before then and shows nothing.
     */
    private suspend fun markSlowIfStillLoading() {
        delay(SLOW_LOAD_MS)
        _uiState.update { if (it.phase == FilePreviewPhase.LOADING) it.copy(slow = true) else it }
    }

    /**
     * ⚠⚠ Only an end seen after this screen saw the folder open. An entry already there can be stale: the monitor
     * polls, and a new invitation may have been accepted since. ⚠ `OrNull`: a flow that completes without the end
     * means access did not end. ⚠⚠ And confirmed with Control before closing: a poll that began before a
     * re-invitation can land after it, and would close the session the new key just opened.
     */
    private suspend fun closeWhenAccessEnds(realmId: String) {
        var seenOpen = false
        endedShares.mapLatest { ended ->
            val endedHere = ended.any { it.realmId == realmId }
            if (!endedHere) seenOpen = true
            endedHere && seenOpen && confirmEnded(realmId)
        }.firstOrNull { it } ?: return
        onAccessEnded()
    }

    /**
     * ⚠⚠ An unreadable answer is asked again while the end stays listed: the monitor republishes an unchanged list
     * as no new value, so waiting for the next one would leave the viewer, and its stream, open. A newer list
     * cancels this.
     */
    private suspend fun confirmEnded(realmId: String): Boolean {
        while (true) {
            isEndedNow(realmId)?.let { return it }
            delay(END_RECHECK_MS)
        }
    }

    /** ⚠⚠ The private copy goes now, and the screen closes: this member may no longer hold it. */
    private fun onAccessEnded() {
        release()
        _uiState.update {
            it.copy(
                accessEnded = true,
                phase = FilePreviewPhase.UNAVAILABLE,
                localPath = null,
                text = null,
                videoStream = null,
                action = null,
                saveRequestPath = null,
                openRequestPath = null,
            )
        }
    }

    /**
     * The viewer for [fileName], before the platform gates: [gateViewer] asks [FilePreviewSupport.drawImage] and
     * [FilePreviewSupport.playVideo] once the load starts, off the thread that builds this ViewModel.
     */
    private fun viewerFor(fileName: String): SharedFileKind = sharedFileKindFor(fileName)

    /**
     * Turns an image this platform cannot draw, or a video it cannot play, into [SharedFileKind.OTHER] before
     * anything is read. ⚠ On [ioContext]: the desktop answer for a HEIC can probe WIC (COM, the codec DLLs and one
     * decode), and the first video answer on Windows loads Media Foundation's DLLs, either of which would block the
     * UI thread if asked while the ViewModel is built. The screen shows its loading state until then.
     */
    private suspend fun gateViewer() {
        val shown = when (_uiState.value.kind) {
            SharedFileKind.IMAGE -> withContext(ioContext) { support.drawImage(source.name) }
            SharedFileKind.VIDEO -> withContext(ioContext) { support.playVideo() }
            else -> true
        }
        if (!shown) _uiState.update { it.copy(kind = SharedFileKind.OTHER) }
    }

    private suspend fun load() {
        gateViewer()
        when (source) {
            is FileSource.Personal -> loadPersonal()
            is FileSource.Shared -> loadShared()
        }
    }

    private suspend fun loadShared() {
        val handle = openStream()
        if (handle == null) {
            _uiState.update { it.copy(phase = FilePreviewPhase.UNAVAILABLE) }
            return
        }
        val kind = _uiState.value.kind
        // ⚠ Not for text: it reads only a prefix and reports no bytes read, so a size would show "0 B of …".
        if (kind != SharedFileKind.TEXT) _uiState.update { it.copy(totalBytes = handle.totalSize) }
        if (kind == SharedFileKind.VIDEO && support.streamVideo) {
            // The player owns this handle from here; onCleared is the backstop.
            _uiState.update { it.copy(videoStream = handle, phase = FilePreviewPhase.READY) }
            return
        }
        try {
            when {
                kind == SharedFileKind.TEXT -> loadText(handle)
                kind == SharedFileKind.OTHER -> markReady()
                kind == SharedFileKind.IMAGE && handle.totalSize > MAX_SHARED_IMAGE_PREVIEW_BYTES ->
                    _uiState.update { it.copy(tooLargeToPreview = true, phase = FilePreviewPhase.READY) }
                else -> loadFile { materialise(handle) }
            }
        } finally {
            withContext(NonCancellable) { handle.close() }
        }
    }

    /**
     * ⚠ No size cap on a personal image: the personal viewer never had one, and the owner's own file is read whole
     * anyway. ⚠ Nothing is fetched for a kind with no viewer until an action asks for it.
     */
    private suspend fun loadPersonal() {
        when (_uiState.value.kind) {
            SharedFileKind.OTHER -> markReady()
            SharedFileKind.VIDEO -> {
                val handle = openStream()
                when {
                    // ⚠ Only with no stream at all (offline, or a file not yet on the relay): the whole read is
                    // then the one that can still serve bytes Control already holds.
                    handle == null -> loadFile(::materialiseWhole)
                    support.streamVideo -> _uiState.update {
                        // ⚠ No hand-off for a streamed video, as before: it would read the whole file into memory.
                        it.copy(
                            videoStream = handle,
                            totalBytes = handle.totalSize,
                            phase = FilePreviewPhase.READY,
                            canOpenExternally = false,
                        )
                    }
                    // ⚠⚠ A player that needs a real file (desktop) gets the ranged copy a shared video gets, not a
                    // whole read: that read is one ByteArray, an OOM at a few hundred MB and impossible past 2 GiB.
                    else -> try {
                        _uiState.update { it.copy(totalBytes = handle.totalSize) }
                        loadFile { materialise(handle) }
                    } finally {
                        withContext(NonCancellable) { handle.close() }
                    }
                }
            }
            SharedFileKind.TEXT -> {
                val handle = openStream()
                if (handle != null) {
                    try {
                        // ⚠ No size here, as for a shared text file: the prefix read reports no bytes read.
                        loadText(handle)
                    } finally {
                        withContext(NonCancellable) { handle.close() }
                    }
                } else {
                    // ⚠⚠ Not a whole read cut to size: a text file can be larger than the heap. With no stream it
                    // has no viewer, as before this viewer had text, and keeps the hand-off.
                    _uiState.update { it.copy(kind = SharedFileKind.OTHER, phase = FilePreviewPhase.READY) }
                }
            }
            SharedFileKind.IMAGE, SharedFileKind.PDF -> loadFile(::materialiseWhole)
        }
    }

    private fun markReady() {
        _uiState.update { it.copy(phase = FilePreviewPhase.READY) }
    }

    private suspend fun loadFile(make: suspend () -> String?) {
        val path = materialiseLock.withLock { tempFile.value ?: make() }
        _uiState.update {
            if (path != null) it.copy(localPath = path, phase = FilePreviewPhase.READY)
            else it.copy(phase = FilePreviewPhase.UNAVAILABLE)
        }
    }

    private suspend fun loadText(handle: StreamingContentHandle) {
        val wanted = minOf(handle.totalSize, MAX_SHARED_TEXT_PREVIEW_BYTES.toLong()).toInt()
        val bytes = handle.readPrefix(wanted)
        if (bytes == null) {
            _uiState.update { it.copy(phase = FilePreviewPhase.UNAVAILABLE) }
            return
        }
        showText(bytes, truncated = handle.totalSize > wanted)
    }

    private fun showText(bytes: ByteArray, truncated: Boolean) {
        if (bytes.any { it == 0.toByte() }) {
            _uiState.update { it.copy(kind = SharedFileKind.OTHER, phase = FilePreviewPhase.READY) }
            return
        }
        val end = if (truncated) utf8SafeLength(bytes) else bytes.size
        val text = bytes.decodeToString(0, end).removePrefix("﻿")
        _uiState.update {
            it.copy(text = text, textTruncated = truncated, phase = FilePreviewPhase.READY)
        }
    }

    /**
     * ⚠ Not cancellable while it opens: a cancellation landing as the reply arrives would lose the
     * only reference to a session Control is holding open.
     */
    private suspend fun openStream(): StreamingContentHandle? {
        val handle = withContext(NonCancellable) {
            val result = when (source) {
                is FileSource.Personal -> filesRepository.openStreamingContent(source.path)
                is FileSource.Shared -> filesRepository.openSharedFileStream(source.realmId, source.fileId)
            }
            (result as? RepositoryResult.Success)?.value
        }
        if (handle != null && !currentCoroutineContext().isActive) {
            withContext(NonCancellable) { handle.close() }
            currentCoroutineContext().ensureActive()
        }
        return handle
    }

    /**
     * A personal file's whole bytes, or `null`. ⚠ Only the viewer's own load reports the reason: an action that
     * fails says so in its result, and must not replace a viewer that is working with an error.
     */
    private suspend fun readWhole(forViewer: Boolean): ByteArray? {
        val path = (source as? FileSource.Personal)?.path ?: return null
        return when (val result = watchingFetch(path) { filesRepository.getRemoteFile(path) }) {
            is RepositoryResult.Success -> result.value
            is RepositoryResult.Error -> {
                if (forViewer) {
                    _uiState.update { it.copy(error = result.error.copyKey(), phase = FilePreviewPhase.UNAVAILABLE) }
                }
                null
            }
        }
    }

    /**
     * Runs [read] while showing how far Control has got fetching [path] (`drive-content-preview.md` §2.2). The fetch
     * is [read]'s own; this only watches it, and stops watching when [read] returns.
     *
     * ⚠ Subscribed before [read] starts, so the first chunk is not missed. ⚠ Nothing to report (the bytes were here,
     * or an older Control) leaves the screen as it was: the spinner, then *still downloading*. A watch that fails
     * never fails the read.
     *
     * ⚠⚠ The watch is not a child of the read, and is cancelled without waiting for it: ending it asks Control to end
     * the stream, a round trip a slow or wedged connection would otherwise put between the bytes and the picture.
     */
    private suspend fun <T> watchingFetch(path: String, read: suspend () -> T): T {
        val watcher = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            filesRepository.remoteFileFetchProgress(path)
                .catch { failure -> println("FilePreview -> fetch progress for '$storeName' unavailable: $failure") }
                .collect { progress ->
                    _uiState.update {
                        it.copy(bytesRead = progress.writtenBytes, totalBytes = progress.totalBytes ?: 0L)
                    }
                }
        }
        try {
            return read()
        } finally {
            watcher.cancel()
        }
    }

    /** Write the whole stream to a private file. A failure leaves no file behind. */
    private suspend fun materialise(handle: StreamingContentHandle): String? = writePrivateFile(handle.totalSize) {
        handle.copyTo(it) { read -> _uiState.update { state -> state.copy(bytesRead = read) } }
    }

    /** Write a personal file's whole bytes to a private file. A failure leaves no file behind. */
    private suspend fun materialiseWhole(forViewer: Boolean = true): String? {
        val bytes = readWhole(forViewer) ?: return null
        // ⚠ The fetch drove the progress; this copy is from memory and quick, so it leaves what was shown as it is
        // rather than running the bar back to zero.
        return writePrivateFile(totalSize = null) { writer ->
            var offset = 0
            while (offset < bytes.size) {
                val end = minOf(bytes.size, offset + SHARED_FILE_READ_BYTES)
                if (!writer.write(bytes.copyOfRange(offset, end))) return@writePrivateFile false
                offset = end
            }
            true
        }
    }

    /** [totalSize] restarts the progress for a copy that reports its own; `null` leaves the progress alone. */
    private suspend fun writePrivateFile(
        totalSize: Long?,
        fill: suspend (SharedFileWriter) -> Boolean,
    ): String? = withContext(ioContext) {
        val writer = store.create(storeName, source.realmId) ?: return@withContext null
        var complete = false
        try {
            if (totalSize != null) _uiState.update { it.copy(bytesRead = 0L, totalBytes = totalSize) }
            complete = fill(writer) && writer.close()
            if (!complete) return@withContext null
            // ⚠ Recorded here, not by the caller: `withContext` throws on a cancelled job even after
            // this block finished, and a path known only to the caller would never be deleted.
            tempFile.value = writer.path
            if (cleared.value) store.delete(writer.path)
            writer.path
        } finally {
            if (!complete) {
                writer.close()
                store.delete(writer.path)
            }
        }
    }

    private suspend fun materialisedPath(): String? = materialiseLock.withLock {
        tempFile.value?.let { return@withLock it }
        when (source) {
            is FileSource.Personal -> materialiseWhole(forViewer = false)
            is FileSource.Shared -> {
                val handle = openStream() ?: return@withLock null
                try {
                    materialise(handle)
                } finally {
                    withContext(NonCancellable) { handle.close() }
                }
            }
        }
    }

    /** *Save a copy* (a member's): make sure the whole file is here, then ask the platform where it should go. */
    fun onSaveClicked() {
        if (_uiState.value.role == FileRole.MEMBER) runAction(FilePreviewAction.SAVE)
    }

    /** The platform's save flow has the file; the request is spent. */
    fun onSaveLaunched() {
        _uiState.update { it.copy(saveRequestPath = null) }
    }

    /** [saved] is `null` when the member cancelled the system dialog, which is not a failure. */
    fun onSaveFinished(saved: Boolean?) {
        _uiState.update {
            it.copy(
                action = null,
                result = when (saved) {
                    true -> FilePreviewResult.SAVED
                    false -> FilePreviewResult.SAVE_FAILED
                    null -> null
                },
            )
        }
    }

    /** Refused for a type a member may not hand over ([isInertSharedFile]), whatever the screen offers. */
    fun onOpenExternallyClicked() {
        if (_uiState.value.canOpenExternally) runAction(FilePreviewAction.OPEN)
    }

    fun onOpenLaunched() {
        _uiState.update { it.copy(openRequestPath = null) }
    }

    /** No installed app took the file. */
    fun onOpenFailed() {
        _uiState.update { it.copy(result = FilePreviewResult.OPEN_FAILED) }
    }

    fun onResultShown() {
        _uiState.update { it.copy(result = null) }
    }

    private fun runAction(action: FilePreviewAction) {
        if (_uiState.value.action != null) return
        _uiState.update { it.copy(action = action, result = null) }
        viewModelScope.launch {
            val path = materialisedPath()
            _uiState.update {
                when {
                    path == null -> it.copy(
                        action = null,
                        result = if (action == FilePreviewAction.SAVE) {
                            FilePreviewResult.SAVE_FAILED
                        } else {
                            FilePreviewResult.OPEN_FAILED
                        },
                    )
                    // Stays in progress until the platform reports back through onSaveFinished.
                    action == FilePreviewAction.SAVE -> it.copy(saveRequestPath = path)
                    else -> it.copy(action = null, openRequestPath = path)
                }
            }
        }
    }

    /**
     * Stop any transfer, delete the private file and release the stream. Idempotent and safe from
     * any thread. SwiftUI has no `ViewModelStore`, so its host calls this when the screen is gone.
     */
    fun release() {
        if (!cleared.compareAndSet(expect = false, update = true)) return
        viewModelScope.coroutineContext.cancelChildren()
        tempFile.value?.let(store::delete)
        _uiState.value.videoStream?.let { stream -> cleanupScope.launch { stream.close() } }
    }

    override fun onCleared() = release()
}

/** What this platform can show, decided by the caller because the capability checks live in the UI. */
data class FilePreviewSupport(
    /** Play a video from the range stream rather than from a whole temp file. */
    val streamVideo: Boolean = false,
    /**
     * ⚠ Asked only for a video: on desktop the answer loads the platform player, which the router used to ask about
     * only when a video was opened, and a test JVM without the foreign-function API cannot.
     */
    val playVideo: () -> Boolean = { true },
    /** ⚠ May block (a first WIC probe on Windows), so it is asked on the ViewModel's IO context, never while it is built. */
    val drawImage: (fileName: String) -> Boolean = { true },
)

enum class FilePreviewPhase { LOADING, READY, UNAVAILABLE }

enum class FilePreviewAction { SAVE, OPEN }

enum class FilePreviewResult { SAVED, SAVE_FAILED, OPEN_FAILED }

/**
 * @property name the file's name to show, and to suggest when saving.
 * @property kind the viewer to show; [SharedFileKind.OTHER] offers the actions only.
 * @property role which actions to offer.
 * @property localPath the private file an image, PDF or non-streamed video renders from.
 * @property text the beginning of a text file, [textTruncated] when there is more.
 * @property tooLargeToPreview a shared image too big to decode here. It can still be saved.
 * @property canOpenExternally the file may be handed to another app.
 * @property action the save or open in progress.
 * @property saveRequestPath one-shot: hand this file to the platform's save flow.
 * @property openRequestPath one-shot: hand this file to another app.
 * @property error why a personal file could not load, as a catalogue key; `null` for a shared file, whose
 *   unavailability has one sentence of its own.
 */
data class FilePreviewUiState(
    val name: String,
    val kind: SharedFileKind,
    val role: FileRole = FileRole.OWNER,
    val phase: FilePreviewPhase = FilePreviewPhase.LOADING,
    val totalBytes: Long = 0L,
    val bytesRead: Long = 0L,
    val localPath: String? = null,
    val text: String? = null,
    val textTruncated: Boolean = false,
    val videoStream: StreamingContentHandle? = null,
    val tooLargeToPreview: Boolean = false,
    val canOpenExternally: Boolean = true,
    val action: FilePreviewAction? = null,
    val saveRequestPath: String? = null,
    val openRequestPath: String? = null,
    val result: FilePreviewResult? = null,
    /** Access to this folder ended: the host leaves this screen. */
    val accessEnded: Boolean = false,
    val error: ErrorCopyKey? = null,
    /** Still loading after [SLOW_LOAD_MS]: the screen says it is downloading rather than only spinning. */
    val slow: Boolean = false,
)

private const val END_RECHECK_MS = 5_000L

/** How long a load runs before the screen says it is still downloading. */
const val SLOW_LOAD_MS = 2_000L
