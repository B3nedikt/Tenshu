package app.tenshu.drive.ui.screens.shared

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.tenshu.drive.data.FilesRepository
import app.tenshu.drive.data.RepositoryResult
import app.tenshu.drive.data.SharedFolderEntry
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.tenshu.core.file.shared.SharedFile

/**
 * Browses one shared realm's `SharedFile` tree
 * (`docs/proposals/drive-shared-realm-file-model.md` §6 Phase 3d.2b): lists the
 * children at [parentFileId] via [FilesRepository.browseSharedFolder]. Folders drill
 * in (the screen pushes a nested browse destination), and a file opens on its own
 * screen (`FilePreviewViewModel` over a shared source).
 *
 * **Realm-root unwrap.** A folder share is represented in the realm by a single
 * *wrapper* node at the realm root carrying the folder's name (3d.2b-i). So when
 * we open a realm at its root and find exactly one folder, we drill straight into
 * it — the user navigated to "the shared folder", not to a list containing it,
 * and the wrapper's name becomes this screen's title (closing the joiner-naming
 * gap: the name is read from realm content, not from a `Placement` the joiner
 * never sees). A realm whose root isn't a single folder is listed verbatim.
 */
class SharedBrowseViewModel(
    private val realmId: String,
    private val parentFileId: String,
    initialTitle: String,
    private val filesRepository: FilesRepository,
) : ViewModel() {

    private val _uiState = MutableStateFlow(SharedBrowseUiState(title = initialTitle))
    val uiState: StateFlow<SharedBrowseUiState> = _uiState.asStateFlow()

    init {
        load()
    }

    /**
     * SL-8's D10: re-read the listing every [RECHECK_MS] for as long as the caller runs: the screen calls it while it is
     * shown (`LaunchedEffect`, SwiftUI `.task`), so it stops with the screen. Nothing pushes the owner's adds, edits and
     * deletes to an open listing; before this a member saw them only after reopening the folder. ⚠ A failed re-read keeps
     * what is shown.
     */
    suspend fun watchWhileShown() {
        while (true) {
            delay(RECHECK_MS)
            read(keepOnError = true)
        }
    }

    /** `fileId/class` → bytes, so the listing's re-read every [RECHECK_MS] does not fetch a row's thumbnail again. */
    private val thumbnails = mutableMapOf<String, ByteArray>()

    /**
     * [entry]'s thumbnail for [px] on the longest edge (`drive-shared-placements.md` §11.4), or `null`: none listed, not
     * arrived yet, or a read that failed. The row draws its icon then.
     */
    suspend fun thumbnail(entry: SharedFolderEntry, px: Int): ByteArray? {
        val thumbnailClass = entry.thumbnailClassFor(px) ?: return null
        val key = "${entry.fileId}/$thumbnailClass"
        thumbnails[key]?.let { return it }
        val bytes = (filesRepository.sharedThumbnail(realmId, entry.fileId, thumbnailClass) as? RepositoryResult.Success)
            ?.value ?: return null
        thumbnails[key] = bytes
        return bytes
    }

    private fun load() {
        viewModelScope.launch { read(keepOnError = false) }
    }

    private suspend fun read(keepOnError: Boolean) {
        when (val result = filesRepository.browseSharedFolder(realmId, parentFileId)) {
            is RepositoryResult.Success -> {
                val entries = result.value
                val wrapper = entries.singleOrNull()
                if (parentFileId == SharedFile.ROOT_PARENT && wrapper != null && wrapper.isFolder) {
                    unwrapInto(wrapper, keepOnError)
                } else {
                    _uiState.update { it.copy(entries = entries, loading = false, error = false) }
                }
            }
            is RepositoryResult.Error ->
                if (!keepOnError) _uiState.update { it.copy(loading = false, error = true) }
        }
    }

    /** Drill straight into the lone realm-root wrapper folder (see KDoc). */
    private suspend fun unwrapInto(wrapper: SharedFolderEntry, keepOnError: Boolean) {
        when (val inner = filesRepository.browseSharedFolder(realmId, wrapper.fileId)) {
            is RepositoryResult.Success ->
                _uiState.update {
                    it.copy(title = wrapper.name, entries = inner.value, loading = false, error = false)
                }
            is RepositoryResult.Error ->
                if (!keepOnError) _uiState.update { it.copy(loading = false, error = true) }
        }
    }

    companion object {
        /** How often an open shared folder re-reads its listing. A local read in Control, no relay call. */
        const val RECHECK_MS = 10_000L
    }
}

/** UI state for [SharedBrowseViewModel]. */
data class SharedBrowseUiState(
    val title: String,
    val entries: List<SharedFolderEntry> = emptyList(),
    val loading: Boolean = true,
    val error: Boolean = false,
)
