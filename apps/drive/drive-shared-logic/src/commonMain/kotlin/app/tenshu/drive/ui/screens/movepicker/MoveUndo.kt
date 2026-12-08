package app.tenshu.drive.ui.screens.movepicker

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.tenshu.drive.data.FilesRepository
import app.tenshu.drive.data.RepositoryResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** One item a move put somewhere else: where it is now, and the folder it came from. */
data class MovedItem(val movedPath: String, val originalFolder: String)

/**
 * What a completed move did — enough to say so ("Moved to Photos") and to put it back.
 *
 * Set on [MovePickerUiState.movedBatch] only when every source moved: a partly failed batch reports
 * its error in the picker instead, and offers no undo.
 */
data class MovedBatch(val items: List<MovedItem>, val destinationFolder: String) {
    val count: Int get() = items.size

    /** The destination's display name; empty for the root, which the screen names itself. */
    val destinationName: String
        get() = if (destinationFolder == "/") "" else destinationFolder.substringAfterLast("/")

    /** The one item's name, for the single-item message; null for a batch. */
    val singleName: String? get() = items.singleOrNull()?.movedPath?.substringAfterLast("/")
}

/** The path [name] gets inside [folder] — the same join `TenshuFilesRepository.moveFile` makes. */
internal fun childPath(folder: String, name: String): String =
    if (folder == "/") "/$name" else "${folder.trimEnd('/')}/$name"

/**
 * Puts every item of [batch] back in the folder it came from. Best-effort, like the move: a refusal
 * (the old folder is gone, or something with that name has appeared there) leaves that item where
 * it is and the rest still go back.
 *
 * @return how many items could not be moved back; 0 means the move is fully undone.
 */
suspend fun FilesRepository.undoMove(batch: MovedBatch): Int =
    batch.items.count { moveFile(it.movedPath, it.originalFolder) is RepositoryResult.Error }

/**
 * Runs *Undo* for a finished move. Outlives the picker, which is gone by the time the user taps
 * *Undo* — so this lives at app scope (Compose) or with the Files screen (iOS), never on a picker
 * level, whose scope would cancel the undo part-way through.
 */
class MoveUndoViewModel(private val filesRepository: FilesRepository) : ViewModel() {

    /** Items the last undo could not move back; null until an undo reports, cleared once shown. */
    val undoFailures: StateFlow<Int?> get() = _undoFailures
    private val _undoFailures = MutableStateFlow<Int?>(null)

    fun undo(batch: MovedBatch) {
        viewModelScope.launch {
            val failed = filesRepository.undoMove(batch)
            if (failed > 0) _undoFailures.value = failed
        }
    }

    fun undoFailureShown() {
        _undoFailures.value = null
    }
}
