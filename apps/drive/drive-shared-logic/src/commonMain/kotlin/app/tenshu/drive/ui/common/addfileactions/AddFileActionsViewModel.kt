package app.tenshu.drive.ui.common.addfileactions

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.tenshu.drive.data.CloudPreflightDecision
import app.tenshu.drive.data.ConflictResolution
import app.tenshu.drive.data.FilesRepository
import app.tenshu.drive.data.RepositoryError
import app.tenshu.drive.data.RepositoryResult
import app.tenshu.drive.data.keepBothCandidateName
import app.tenshu.drive.domain.StorageGateDecision
import app.tenshu.drive.ui.common.folderupload.FolderUploadController
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

class AddFileActionsViewModel(
    private val filesRepository: FilesRepository,
    private val folderUpload: FolderUploadController,
    /** Where a picked file's name read and upload run — never Main (see [uploadFile]). */
    private val pickWorkDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {

    val uiState: StateFlow<AddFileActionsUiState> get() = _uiState
    private val _uiState: MutableStateFlow<AddFileActionsUiState> = MutableStateFlow(
        AddFileActionsUiState()
    )

    /**
     * Conflicts waiting behind the one on screen ([AddFileActionsUiState.uploadConflict]).
     *
     * A multi-select pick is N concurrent uploads, so several can collide at once. The dialog
     * shows one at a time; the rest wait here in arrival order and each resolution surfaces the
     * next. Touched only from `viewModelScope` (Main), so it needs no lock.
     */
    private val queuedConflicts = ArrayDeque<UploadConflict>()
    private var nextConflictId = 1L

    /**
     * How many picked files are in flight at once.
     *
     * ⚠ A multi-select pick used to start every upload at the same instant. Each one holds a
     * Control Binder thread for its whole call and has Control read the file whole into its
     * heap (`file-streaming-upload.md` §1), so a 50-photo pick was 50 files resident in Control
     * together and a Binder pool too busy to serve Drive's own listing reads.
     */
    private val pickedUploads = Semaphore(MAX_CONCURRENT_PICKED_UPLOADS)

    init {
        // The folder-upload loop lives in the app-scoped FolderUploadController
        // (Phase 3a — it must outlive this ViewModel). The ViewModel only
        // mirrors the controller's state into the FAB UI state; a recreated
        // ViewModel re-attaches to an in-flight upload via this collector.
        viewModelScope.launch {
            folderUpload.state.collect { fu ->
                _uiState.update { it.copy(folderUpload = fu) }
            }
        }
    }

    fun showAddFileActions() {
        _uiState.update { it.copy(showAddFileActions = true) }
    }

    fun hideAddFileActions() {
        _uiState.update { it.copy(showAddFileActions = false) }
    }

    fun showCreateFolder() {
        _uiState.update { it.copy(showAddFolder = true) }
    }

    fun hideCreateFolder() {
        _uiState.update { it.copy(showAddFolder = false) }
    }

    fun uploadFile(uriString: String, parentPath: String) {
        viewModelScope.launch {
            // ⚠⚠ Off Main, both of them. `viewModelScope` is `Main.immediate`, and the host calls
            // this once per pick from inside the picker's result callback — so anything blocking
            // here ran N times back to back before the resumed screen could draw its first frame,
            // which on a large pick is a black screen. On Android the name is a ContentResolver
            // query and the upload a second query, a descriptor open and a synchronous Binder push.
            val (fileName, result) = withContext(pickWorkDispatcher) {
                pickedUploads.withPermit {
                    val fileName = filesRepository.getFileName(uriString) ?: "Unknown"
                    fileName to filesRepository.uploadFile(uriString, parentPath, fileName)
                }
            }
            handleUploadResult(result, uriString, parentPath, fileName)
        }
    }

    /** Dismiss the failure message raised by a blocked or failed upload. */
    fun dismissUploadError() {
        _uiState.update { it.copy(uploadError = null) }
    }

    /**
     * Report an upload that failed **before** the repository was reached — the host could not
     * turn the user's pick into bytes at all (an unreadable document, a photo whose file
     * representation would not load).
     *
     * Without this the host's only option is to drop the pick on the floor, which is the same
     * silence [uploadFile]'s own failure branch used to have: the user chose a file and nothing
     * whatsoever happened.
     */
    fun reportUploadFailed() {
        _uiState.update { it.copy(uploadError = ERROR_UPLOAD_FAILED) }
    }

    private fun handleUploadResult(
        result: RepositoryResult<Unit>,
        uriString: String,
        parentPath: String,
        fileName: String
    ) {
        when (result) {
            // ⚠ A success must not touch [AddFileActionsUiState.uploadConflict]: in a multi-pick
            // it belongs to a *different* file, and clearing it skipped that file silently.
            is RepositoryResult.Success -> Unit

            is RepositoryResult.Error -> when (result.error) {
                is RepositoryError.AlreadyExists ->
                    enqueueConflict(UploadConflict(uriString, parentPath, fileName, nextConflictId++))
                // Subscribed but over quota (ADR 0019): surface the storage dialog
                // instead of silently dropping the failure. A *missing* subscription
                // doesn't reach here — local-first uploads succeed locally.
                is RepositoryError.InsufficientStorage -> _uiState.update {
                    it.copy(storageGateBlock = StorageGateDecision.Full)
                }
                // ⚠ This was `else -> Unit`: an upload that failed for any other reason left no
                // trace at all — the user picked a file and it silently never appeared.
                RepositoryError.StillSyncing,
                RepositoryError.MoveNeedsLocalBytes,
                RepositoryError.InvalidName,
                RepositoryError.OwnDriveLocation,
                is RepositoryError.UnexpectedError,
                is RepositoryError.PlacementRefused,
                is RepositoryError.Unknown -> _uiState.update {
                    it.copy(uploadError = ERROR_UPLOAD_FAILED)
                }
            }
        }
    }

    /**
     * *Keep both* for conflict [conflictId]: the next conflict is shown at once and this file is
     * retried under the first free `name (n).ext` in the background.
     *
     * ⚠ No-op unless [conflictId] is the conflict on screen — a repeated or late answer must not
     * consume the next file's conflict.
     */
    fun resolveConflictKeepBoth(conflictId: Long) {
        val conflict = takeDisplayedConflict(conflictId) ?: return
        viewModelScope.launch {
            var counter = 1
            while (counter < KEEP_BOTH_LIMIT) {
                val candidateName = keepBothCandidateName(conflict.fileName, counter)
                val result = filesRepository.uploadFile(
                    uriString = conflict.uriString,
                    parentPath = conflict.parentPath,
                    fileName = candidateName
                )
                // Only a collision justifies another candidate name.
                if (result is RepositoryResult.Error &&
                    result.error is RepositoryError.AlreadyExists
                ) {
                    counter++
                    continue
                }
                // ⚠ Anything else ends the loop AND is reported. The quota gate has its own
                // dialog; every other failure used to end the loop saying nothing, so *Keep
                // both* looked like it had worked.
                if (result is RepositoryResult.Error) {
                    _uiState.update {
                        when (result.error) {
                            is RepositoryError.InsufficientStorage ->
                                it.copy(storageGateBlock = StorageGateDecision.Full)

                            else -> it.copy(uploadError = ERROR_UPLOAD_FAILED)
                        }
                    }
                }
                return@launch
            }
            // Ran out of candidate names — say so, rather than reporting a generic failure after
            // 99 silent attempts.
            _uiState.update { it.copy(uploadError = ERROR_TOO_MANY_COPIES) }
        }
    }

    /**
     * Skip conflict [conflictId] (that file is not uploaded) and show the next one, if any.
     * No-op unless it is the conflict on screen, as for [resolveConflictKeepBoth].
     */
    fun cancelConflict(conflictId: Long) {
        takeDisplayedConflict(conflictId)
    }

    private fun enqueueConflict(conflict: UploadConflict) {
        if (_uiState.value.uploadConflict == null) {
            _uiState.update { it.copy(uploadConflict = conflict) }
        } else {
            queuedConflicts.addLast(conflict)
        }
    }

    /** Remove the displayed conflict if it is [conflictId], showing the next queued one. */
    private fun takeDisplayedConflict(conflictId: Long): UploadConflict? {
        val shown = _uiState.value.uploadConflict?.takeIf { it.id == conflictId } ?: return null
        _uiState.update { it.copy(uploadConflict = queuedConflicts.removeFirstOrNull()) }
        return shown
    }

    /** Dismiss the storage (over-quota) dialog raised by a blocked upload. */
    fun dismissStorageGate() {
        _uiState.update { it.copy(storageGateBlock = null) }
    }

    // --- Folder upload -----------------------------------------------------
    //
    // Thin delegation to the app-scoped FolderUploadController. The loop,
    // blanket-choice / pending-conflict state, and the auto-dismiss timer all
    // live there so an in-flight upload + its cancel lever outlive this
    // ViewModel (Phase 3a). The UI surface (App.kt / FolderUploadUi) is
    // unchanged — it still calls these methods and observes
    // `uiState.folderUpload`, now mirrored from the controller (see `init`).

    fun uploadFolder(uriString: String, parentPath: String) =
        folderUpload.uploadFolder(uriString, parentPath)

    fun cancelFolderUpload() = folderUpload.cancel()

    fun dismissFolderUpload() = folderUpload.dismiss()

    fun resolveFolderConflict(resolution: ConflictResolution, applyToAll: Boolean) =
        folderUpload.resolveConflict(resolution, applyToAll)

    fun resolveFolderCloudPreflight(decision: CloudPreflightDecision) =
        folderUpload.resolvePreflight(decision)

    companion object {
        /** Stable tokens for [AddFileActionsUiState.uploadError]; the screen owns the copy. */
        const val ERROR_UPLOAD_FAILED = "upload_failed"
        const val ERROR_TOO_MANY_COPIES = "too_many_copies"

        /** Safety stop for [resolveConflictKeepBoth]'s counter. */
        private const val KEEP_BOTH_LIMIT = 100

        /** See [pickedUploads]. */
        private const val MAX_CONCURRENT_PICKED_UPLOADS = 3
    }
}
