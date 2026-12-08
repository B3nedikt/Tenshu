package app.tenshu.drive.ui.screens.movepicker

data class MovePickerUiState(
    /** Name of the item being moved — shown in the picker title (single source). */
    val sourceName: String = "",
    /** Number of items being moved; drives a count-based title when > 1. */
    val sourceCount: Int = 1,
    /** Display name of the folder currently being browsed (root → empty). */
    val currentFolderName: String = "",
    /**
     * The browsed folder's ancestors and itself, root first — the picker's breadcrumb. The host
     * keeps one picker level on its back stack per entry, so a tap on one is a pop to that level.
     */
    val trail: List<MovePickerCrumb> = emptyList(),
    /**
     * Whether "Move here" is enabled. Disabled while a move is in flight and
     * when the browsed folder is the item's current parent (a no-op move).
     */
    val canMoveHere: Boolean = true,
    val isMoving: Boolean = false,
    /** Set once the move succeeds; the host pops the picker back to its origin. */
    val moved: Boolean = false,
    /** What the move did, set with [moved] — the host reports it and offers *Undo*. */
    val movedBatch: MovedBatch? = null,
    /** Non-null when a move failed (e.g. name clash); shown to the user. */
    val errorMessage: String? = null,
    /** Whether the "New folder" dialog is visible. */
    val showNewFolder: Boolean = false,
)

/** One breadcrumb of the picker's [MovePickerUiState.trail]; [name] is empty for the root. */
data class MovePickerCrumb(val path: String, val name: String)

/**
 * Every folder from the root down to [folderPath], root first.
 *
 * ⚠ The picker opens in the item's own folder, and the only way out of that folder upwards is this
 * list: the host pushes one picker level per entry, so Back climbs one folder and a breadcrumb tap
 * pops to its level. Opened as a single level, a nested item could only ever move further down.
 */
fun movePickerTrail(folderPath: String): List<MovePickerCrumb> {
    val names = folderPath.split("/").filter { it.isNotEmpty() }
    val trail = mutableListOf(MovePickerCrumb(path = "/", name = ""))
    var path = ""
    for (name in names) {
        path = "$path/$name"
        trail += MovePickerCrumb(path = path, name = name)
    }
    return trail
}
