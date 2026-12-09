package app.tenshu.drive.ui.screens.files

import app.tenshu.drive.data.SharedFolderModel

/**
 * Which of a member's placements the folder at [folderPath] shows (`drive-shared-placements.md` §4.1, §4.8): those
 * whose parent is that folder, and, at the top level, those whose parent no longer exists, so a share is never lost
 * because the folder it sat in was moved to Trash or deleted.
 *
 * [existingFolders] answers which of the given parent paths still exist; `null` means it could not tell, and then an
 * orphan is shown nowhere rather than guessed into the top level twice.
 *
 * ⚠ An orphan comes back with the top level as its parent, because that is where it is drawn and where its row's
 * *Rename* and *Move* start from: `placeSharedRealm` refuses a parent that is not a folder, so the recorded one would
 * make a rename of it fail.
 */
internal suspend fun placementsShownIn(
    folderPath: String,
    placements: List<SharedFolderModel>,
    existingFolders: suspend (List<String>) -> Set<String>?,
): List<SharedFolderModel> {
    val folder = normalisePath(folderPath)
    val direct = placements.filter { normalisePath(it.parentPath) == folder }
    if (folder != ROOT) return direct
    val elsewhere = placements.filter { normalisePath(it.parentPath) != ROOT }
    if (elsewhere.isEmpty()) return direct
    val parents = elsewhere.map { normalisePath(it.parentPath) }.distinct()
    val existing = existingFolders(parents) ?: return direct
    return direct + elsewhere.filter { normalisePath(it.parentPath) !in existing }.map { it.copy(parentPath = ROOT) }
}

private const val ROOT = "/"

private fun normalisePath(path: String): String = "/" + path.trim('/')
