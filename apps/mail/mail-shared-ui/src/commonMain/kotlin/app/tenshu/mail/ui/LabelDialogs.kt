package app.tenshu.mail.ui

import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tenshu.mail.model.MailLabelInfo
import app.tenshu.mail.shared.resources.*
import app.tenshu.ui.input.focusedOnOpen
import org.jetbrains.compose.resources.stringResource
import org.tenshu.mail.MailLabel

/* The label and folder dialogs (`mail-private-email-service.md` §3.9). */

/** The colours a label can be given. `""` is the theme's default. */
internal val LABEL_PALETTE: List<String> = listOf("", "#E53935", "#FB8C00", "#FDD835", "#43A047", "#00897B", "#1E88E5", "#8E24AA")

/** A stored `#RRGGBB` as a colour, or `null` for the default or a malformed value. */
internal fun labelColor(color: String): Color? =
    if (MailLabel.isValidColor(color) && color.isNotEmpty()) Color(0xFF000000 or color.drop(1).toLong(16)) else null

@Composable
internal fun LabelDot(color: String, size: Int = 10) {
    Box(Modifier.size(size.dp).background(labelColor(color) ?: MaterialTheme.colorScheme.outline, CircleShape))
}

/** A label's name on a small tinted chip, for a conversation row. */
@Composable
internal fun LabelChip(label: MailLabelInfo) {
    val tint = labelColor(label.color) ?: MaterialTheme.colorScheme.outline
    Row(
        Modifier.background(tint.copy(alpha = 0.18f), RoundedCornerShape(6.dp)).padding(horizontal = 6.dp, vertical = 1.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label.name, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/**
 * "Label as…": one checkbox per label, ticked where every message already carries it, and Proton's
 * *Also archive* switch. ⚠ Only the labels whose box the user changed are applied or removed: a
 * label some of the messages carry starts unticked, and is left alone unless ticked and unticked.
 */
@Composable
fun LabelAsDialog(
    labels: List<MailLabelInfo>,
    initial: Set<String>,
    offerArchive: Boolean,
    onApply: (add: Set<String>, remove: Set<String>, alsoArchive: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    // ⚠ Both taken once, when the dialog opens: a sync that changes the messages' labels while it
    // is open must not reset the boxes the user changed, and what is applied is the user's change
    // to what they were shown.
    val start = remember { initial.intersect(labels.map { it.labelId }.toSet()) }
    var ticked by remember { mutableStateOf(start) }
    var alsoArchive by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("label-as-dialog"),
        title = { Text(stringResource(Res.string.mail_label_as_title)) },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                if (labels.isEmpty()) Text(stringResource(Res.string.mail_no_labels))
                labels.forEach { label ->
                    val on = label.labelId in ticked
                    Row(
                        Modifier.fillMaxWidth()
                            .toggleable(value = on, role = Role.Checkbox) {
                                ticked = if (it) ticked + label.labelId else ticked - label.labelId
                            }
                            .heightIn(min = 48.dp)
                            .testTag("label-as-${label.labelId}")
                            .padding(start = (16 * label.depth).dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = on, onCheckedChange = null)
                        Spacer(Modifier.width(12.dp))
                        LabelDot(label.color)
                        Spacer(Modifier.width(8.dp))
                        Text(label.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (offerArchive) {
                    Row(
                        Modifier.fillMaxWidth()
                            .padding(top = 12.dp)
                            .toggleable(value = alsoArchive, role = Role.Switch) { alsoArchive = it }
                            .heightIn(min = 48.dp)
                            .testTag("label-as-archive"),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(stringResource(Res.string.mail_label_also_archive), Modifier.weight(1f))
                        Switch(checked = alsoArchive, onCheckedChange = null)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onApply(ticked - start, start - ticked, alsoArchive) },
                modifier = Modifier.testTag("label-as-apply"),
            ) { Text(stringResource(Res.string.mail_label_apply)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(Res.string.mail_cancel)) } },
    )
}

/** "Move to…": the folders [targets] offers, user folders by name and indented. */
@Composable
fun MoveToDialog(
    targets: List<String>,
    userFolders: List<MailLabelInfo>,
    onMove: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("move-to-dialog"),
        title = { Text(stringResource(Res.string.mail_move_to_title)) },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                targets.forEach { target ->
                    val depth = userFolders.firstOrNull { it.labelId == target }?.depth ?: 0
                    Row(
                        Modifier.fillMaxWidth().clickable { onMove(target) }.testTag("move-to-$target")
                            .padding(start = (16 * depth).dp, top = 10.dp, bottom = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(folderIcon(target), contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(12.dp))
                        Text(folderLabel(target, userFolders), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(Res.string.mail_cancel)) } },
    )
}

/**
 * Make a label or folder ([existing] `null`), or edit one: its name, colour and, for a folder, the
 * notification switch; move it among its siblings; delete it after asking.
 *
 * @param parents the labels or folders of the same kind a new one may go inside.
 */
@Composable
fun LabelEditorDialog(
    kind: String,
    existing: MailLabelInfo?,
    parents: List<MailLabelInfo>,
    onSave: (name: String, color: String, parentId: String?, notify: Boolean) -> Unit,
    onDelete: () -> Unit = {},
    onMove: (by: Int) -> Unit = {},
    onDismiss: () -> Unit,
) {
    var name by remember { mutableStateOf(existing?.name.orEmpty()) }
    var color by remember { mutableStateOf(existing?.color.orEmpty()) }
    var parentId by remember { mutableStateOf<String?>(null) }
    var notify by remember { mutableStateOf(existing?.notify ?: true) }
    var confirmDelete by remember { mutableStateOf(false) }
    val isFolder = kind == MailLabel.Kind.FOLDER

    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("label-editor"),
        title = {
            Text(
                when {
                    existing != null -> stringResource(Res.string.mail_edit_label, existing.name)
                    isFolder -> stringResource(Res.string.mail_new_folder)
                    else -> stringResource(Res.string.mail_new_label)
                }
            )
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.take(MailLabel.MAX_NAME_LENGTH) },
                    label = { Text(stringResource(Res.string.mail_label_name)) },
                    singleLine = true,
                    // A new one starts with its name; an existing one is as often opened for its
                    // colour or to delete it, so the keyboard waits to be asked for.
                    modifier = Modifier.fillMaxWidth()
                        .then(if (existing == null) Modifier.focusedOnOpen() else Modifier)
                        .testTag("label-editor-name"),
                )
                Text(stringResource(Res.string.mail_label_color), style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    LABEL_PALETTE.forEach { option ->
                        val selected = option == color
                        Box(
                            Modifier.size(24.dp)
                                .background(labelColor(option) ?: MaterialTheme.colorScheme.outline, CircleShape)
                                .border(if (selected) 3.dp else 0.dp, MaterialTheme.colorScheme.onSurface, CircleShape)
                                .clickable { color = option }
                                .testTag("label-editor-color-${option.ifEmpty { "default" }}"),
                        )
                    }
                }
                if (existing == null && parents.isNotEmpty()) {
                    Text(stringResource(Res.string.mail_label_parent), style = MaterialTheme.typography.labelMedium)
                    ParentChoice(null, stringResource(Res.string.mail_label_parent_none), 0, parentId) { parentId = it }
                    parents.forEach { ParentChoice(it.labelId, it.name, it.depth, parentId) { id -> parentId = id } }
                }
                if (isFolder) {
                    Row(
                        Modifier.fillMaxWidth().toggleable(value = notify, role = Role.Switch) { notify = it }.heightIn(min = 48.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(stringResource(Res.string.mail_label_notify), Modifier.weight(1f))
                        Switch(checked = notify, onCheckedChange = null)
                    }
                }
                if (existing != null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(onClick = { onMove(-1) }) { Text(stringResource(Res.string.mail_label_move_up)) }
                        TextButton(onClick = { onMove(1) }) { Text(stringResource(Res.string.mail_label_move_down)) }
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = { confirmDelete = true }, modifier = Modifier.testTag("label-editor-delete")) {
                            Text(stringResource(Res.string.mail_label_delete), color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSave(name, color, parentId, notify) },
                enabled = MailLabel.isValidName(name.trim()),
                modifier = Modifier.testTag("label-editor-save"),
            ) { Text(stringResource(Res.string.mail_label_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(Res.string.mail_cancel)) } },
    )

    if (confirmDelete && existing != null) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(Res.string.mail_label_delete_confirm_title, existing.name)) },
            text = {
                Text(stringResource(if (isFolder) Res.string.mail_label_delete_confirm_folder else Res.string.mail_label_delete_confirm_label))
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDelete = false
                        onDelete()
                    },
                    modifier = Modifier.testTag("label-editor-delete-confirm"),
                ) { Text(stringResource(Res.string.mail_label_delete)) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text(stringResource(Res.string.mail_cancel)) } },
        )
    }
}

@Composable
private fun ParentChoice(id: String?, name: String, depth: Int, selected: String?, onSelect: (String?) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable { onSelect(id) }.padding(start = (16 * depth).dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = id == selected, onClick = { onSelect(id) })
        Icon(Icons.Default.Folder, contentDescription = null, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
