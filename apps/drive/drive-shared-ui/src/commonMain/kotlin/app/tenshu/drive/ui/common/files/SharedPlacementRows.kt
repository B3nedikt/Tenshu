package app.tenshu.drive.ui.common.files

import app.tenshu.drive.shared.resources.file_item_more_actions
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FolderShared
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import app.tenshu.drive.data.SharedFolderModel
import app.tenshu.drive.shared.resources.Res
import app.tenshu.drive.shared.resources.file_actions_move
import app.tenshu.drive.shared.resources.file_actions_rename
import app.tenshu.drive.shared.resources.files_shared_folder_badge
import app.tenshu.drive.shared.resources.shared_add_to_drive_error
import app.tenshu.drive.shared.resources.shared_remove_from_drive
import app.tenshu.drive.ui.common.rename.RenameFileDialogContent
import app.tenshu.drive.ui.screens.files.FilesScreenViewModel
import app.tenshu.drive.ui.screens.shared.PlacementNames
import app.tenshu.drive.shared.resources.files_shared_folder_awaiting_account
import app.tenshu.drive.shared.resources.files_shared_folder_unavailable
import app.tenshu.drive.ui.error.driveLabel
import app.tenshu.error.ErrorCopyKey
import org.jetbrains.compose.resources.stringResource

/**
 * The folders shared with this user that they put in this folder (`drive-shared-placements.md` §4.1), above the
 * listing. Opening one browses the share, read-only (§4.4); its menu renames, moves or removes the placement (§4.5),
 * which changes only this user's Files, never the share.
 *
 * ⚠ Above the paged list, never inside it: the list's empty gate and its head-insert rule both count paged rows, and a
 * placement is not a personal file.
 */
@Composable
fun SharedPlacementRows(
    viewModel: FilesScreenViewModel,
    onOpen: (realmId: String, name: String) -> Unit,
    onMove: (realmId: String, path: String) -> Unit,
) {
    LaunchedEffect(viewModel) { viewModel.watchSharedPlacements() }
    val placements by viewModel.sharedPlacements.collectAsState()
    val rename by viewModel.placementRename.collectAsState()
    val error by viewModel.placementError.collectAsState()
    SharedPlacementRows(
        placements = placements,
        onOpen = onOpen,
        onRename = viewModel::onRenamePlacement,
        onMove = { onMove(it.sharedRealmId, PlacementNames.pathOf(it.parentPath, it.name)) },
        onRemove = viewModel::onRemovePlacement,
    )
    error?.let { key ->
        Text(
            text = stringResource(Res.string.shared_add_to_drive_error, ErrorCopyKey(key).driveLabel()),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                .clickable(onClick = viewModel::onPlacementErrorShown),
        )
    }
    rename?.let { open ->
        RenameFileDialogContent(
            uiState = open.state,
            onNewNameChanged = viewModel::onPlacementNameChanged,
            onConfirm = viewModel::onConfirmPlacementRename,
            onDismiss = viewModel::onPlacementRenameDismissed,
        )
    }
}

@Composable
fun SharedPlacementRows(
    placements: List<SharedFolderModel>,
    onOpen: (realmId: String, name: String) -> Unit,
    onRename: (SharedFolderModel) -> Unit = {},
    onMove: (SharedFolderModel) -> Unit = {},
    onRemove: (SharedFolderModel) -> Unit = {},
) {
    if (placements.isEmpty()) return
    Column(modifier = Modifier.fillMaxWidth()) {
        placements.forEach { placement ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onOpen(placement.sharedRealmId, placement.name) }
                    .padding(start = 16.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    Icons.Default.FolderShared,
                    contentDescription = null,
                    modifier = Modifier.size(40.dp).padding(end = 16.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(placement.name, style = MaterialTheme.typography.bodyLarge)
                    Text(
                        // §4.6's states, as *Shared with me* shows them (`drive-shared-placements.md` §16).
                        stringResource(
                            when {
                                placement.unavailable -> Res.string.files_shared_folder_unavailable
                                placement.awaitingAccount -> Res.string.files_shared_folder_awaiting_account
                                else -> Res.string.files_shared_folder_badge
                            },
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                PlacementMenu(
                    placement = placement,
                    onRename = onRename,
                    onMove = onMove,
                    onRemove = onRemove,
                )
            }
        }
        HorizontalDivider()
    }
}

@Composable
private fun PlacementMenu(
    placement: SharedFolderModel,
    onRename: (SharedFolderModel) -> Unit,
    onMove: (SharedFolderModel) -> Unit,
    onRemove: (SharedFolderModel) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(
            onClick = { expanded = true },
            modifier = Modifier.testTag("placement_menu_${placement.sharedRealmId}"),
        ) {
            Icon(
                Icons.Default.MoreVert,
                contentDescription = stringResource(Res.string.file_item_more_actions, placement.name),
            )
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(Res.string.file_actions_rename)) },
                onClick = { expanded = false; onRename(placement) },
            )
            DropdownMenuItem(
                text = { Text(stringResource(Res.string.file_actions_move)) },
                onClick = { expanded = false; onMove(placement) },
            )
            DropdownMenuItem(
                text = { Text(stringResource(Res.string.shared_remove_from_drive)) },
                onClick = { expanded = false; onRemove(placement) },
            )
        }
    }
}
