package app.tenshu.drive.ui.common.delete

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import app.tenshu.ui.theme.spacing
import app.tenshu.drive.shared.resources.Res
import app.tenshu.drive.shared.resources.delete_confirm_backup_note
import app.tenshu.drive.shared.resources.delete_confirm_body_file
import app.tenshu.drive.shared.resources.delete_confirm_body_folder
import app.tenshu.drive.shared.resources.delete_confirm_body_many
import app.tenshu.drive.shared.resources.delete_confirm_body_many_folders
import app.tenshu.drive.shared.resources.delete_confirm_cancel
import app.tenshu.drive.shared.resources.delete_confirm_confirm
import app.tenshu.drive.shared.resources.delete_confirm_title_many
import app.tenshu.drive.shared.resources.delete_confirm_title_one
import app.tenshu.drive.ui.common.backup.BackupDeleteDialog
import org.jetbrains.compose.resources.stringResource

/**
 * Asks before a delete runs. Drive has no trash and no undo, so this names what goes (the item,
 * or how many), says a folder takes its contents, and says it is permanent.
 *
 * A lone Synced-Folders destination renders [BackupDeleteDialog] instead: that warning already
 * says the delete is permanent, and stacking a second dialog would train the user to click
 * through the one that matters (`drive-synced-folders.md` §3.9).
 */
@Composable
fun DeleteConfirmDialog(
    confirmation: DeleteConfirmation,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    onManageSyncedFolders: (() -> Unit)? = null,
) {
    val loneBackup = confirmation.backupDestinations.singleOrNull()
        ?.takeIf { confirmation.count == 1 }
    if (loneBackup != null) {
        BackupDeleteDialog(
            destination = loneBackup,
            onConfirm = onConfirm,
            onDismiss = onDismiss,
            onManageSyncedFolders = onManageSyncedFolders,
        )
        return
    }

    val name = confirmation.singleName
    val title = if (name != null) {
        stringResource(Res.string.delete_confirm_title_one, name)
    } else {
        stringResource(Res.string.delete_confirm_title_many, confirmation.count)
    }
    val body = stringResource(
        when {
            name != null && confirmation.folderCount > 0 -> Res.string.delete_confirm_body_folder
            name != null -> Res.string.delete_confirm_body_file
            confirmation.folderCount > 0 -> Res.string.delete_confirm_body_many_folders
            else -> Res.string.delete_confirm_body_many
        },
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.s)) {
                Text(body)
                if (confirmation.backupDestinations.isNotEmpty()) {
                    Text(
                        text = stringResource(Res.string.delete_confirm_backup_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(
                    text = stringResource(Res.string.delete_confirm_confirm),
                    color = MaterialTheme.colorScheme.error,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(Res.string.delete_confirm_cancel))
            }
        },
    )
}
