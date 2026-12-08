package app.tenshu.drive.ui.common.delete

import app.tenshu.ingest.backup.BackupDestination

/**
 * A delete the user has asked for and not yet confirmed. While one is pending nothing has been
 * deleted; the host renders the confirmation and calls back the VM's confirm or dismiss.
 *
 * Drive has no trash (`/Trash` belongs to the Photos app), so a delete is permanent and the
 * dialog is the only chance to take it back. The VM supplies the tokens; the words live in the
 * UI (ADR 0016).
 *
 * ⚠ [paths] is the snapshot taken when the delete was requested, and it is exactly what the
 * confirm deletes. Re-reading the selection at confirm time could delete something the dialog
 * never named.
 */
data class DeleteConfirmation(
    val paths: List<String>,
    /** How many of [paths] are folders. A folder takes everything under it, so the copy says so. */
    val folderCount: Int,
    /**
     * The Synced-Folders destinations among [paths] (`drive-synced-folders.md` §3.9). A lone
     * destination gets the backup warning *instead of* this dialog, never both; in a larger
     * selection the generic dialog carries one extra sentence about them.
     */
    val backupDestinations: List<BackupDestination> = emptyList(),
) {
    val count: Int get() = paths.size

    /** The display name when exactly one item goes, else `null` (the copy uses [count]). */
    val singleName: String? get() = paths.singleOrNull()?.substringAfterLast('/')
}
