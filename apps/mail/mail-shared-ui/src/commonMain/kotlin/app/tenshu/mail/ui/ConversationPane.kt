package app.tenshu.mail.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Reply
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.MarkEmailUnread
import androidx.compose.material.icons.filled.Unarchive
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.material.icons.automirrored.filled.DriveFileMove
import androidx.compose.material.icons.automirrored.filled.Label
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.LocalContentColor
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import app.tenshu.mail.model.MailLabelInfo
import app.tenshu.mail.model.MailThreads
import org.tenshu.mail.MailLabel
import app.tenshu.mail.model.MailAttachmentInfo
import app.tenshu.mail.model.MailMessageDetail
import app.tenshu.mail.shared.resources.*
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailOutboxEntry

/** One open conversation: its messages, and what can be done with it from this folder. */
@Composable
fun ConversationPane(
    viewModel: ConversationViewModel,
    onClose: () -> Unit,
    onReply: (MailReply) -> Unit,
    onEditDraft: (messageId: String) -> Unit,
    files: MailFiles = koinInject(),
) {
    val state by viewModel.uiState.collectAsState()
    val scope = rememberCoroutineScope()
    var confirmDelete by remember { mutableStateOf(false) }
    var labelling by remember { mutableStateOf(false) }
    var moving by remember { mutableStateOf(false) }

    LaunchedEffect(state.gone) { if (state.gone) onClose() }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                state.subject.ifBlank { stringResource(Res.string.mail_no_subject) },
                Modifier.weight(1f),
                style = MaterialTheme.typography.titleLarge,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            // A label view is not a folder: only the actions that do not depend on one.
            val folder = if (state.label == null) state.folder else null
            val inTrash = folder == MailFolder.TRASH
            val isDrafts = folder == MailFolder.DRAFTS
            if (!isDrafts) viewModel.reply()?.let { reply -> Action(Icons.AutoMirrored.Filled.Reply, Res.string.mail_action_reply) { onReply(reply) } }
            IconButton(onClick = viewModel::toggleStar, modifier = Modifier.testTag("conversation-star")) {
                Icon(
                    if (state.starred) Icons.Default.Star else Icons.Default.StarBorder,
                    contentDescription = stringResource(if (state.starred) Res.string.mail_action_unstar else Res.string.mail_action_star),
                    tint = if (state.starred) Color(0xFFF9A825) else LocalContentColor.current,
                )
            }
            IconButton(onClick = { labelling = true }, modifier = Modifier.testTag("conversation-label-as")) {
                Icon(Icons.AutoMirrored.Filled.Label, contentDescription = stringResource(Res.string.mail_action_label_as))
            }
            if (!isDrafts) {
                IconButton(onClick = { moving = true }, modifier = Modifier.testTag("conversation-move-to")) {
                    Icon(Icons.AutoMirrored.Filled.DriveFileMove, contentDescription = stringResource(Res.string.mail_action_move_to))
                }
            }
            if (folder == MailFolder.INBOX) Action(Icons.Default.MarkEmailUnread, Res.string.mail_action_mark_unread, viewModel::markUnread)
            // Archive takes anything that is not an unsent draft; a draft's only other home is Trash.
            if (folder == MailFolder.INBOX || folder == MailFolder.SENT) {
                Action(Icons.Default.Archive, Res.string.mail_action_archive, viewModel::archive)
            }
            if (inTrash || folder == MailFolder.ARCHIVE) Action(Icons.Default.Unarchive, Res.string.mail_action_restore, viewModel::restore)
            if (inTrash) {
                Action(Icons.Default.DeleteForever, Res.string.mail_action_delete_forever) { confirmDelete = true }
            } else {
                Action(Icons.Default.Delete, Res.string.mail_action_trash, viewModel::trash)
            }
        }
        state.problem?.let { ProblemLine(it.text(), viewModel::dismissProblem) }
        HorizontalDivider()
        if (state.loading) {
            Centered(stringResource(Res.string.mail_loading))
        } else {
            val now = remember(state.messages) { Clock.System.now().toEpochMilliseconds() }
            LazyColumn(Modifier.fillMaxSize()) {
                items(state.messages, key = { it.summary.messageId }) { message ->
                    MessageCard(
                        message = message,
                        labels = state.labels,
                        now = now,
                        onEditDraft = { onEditDraft(message.summary.messageId) },
                        onSaveAttachment = { attachment ->
                            scope.launch {
                                val bytes = viewModel.attachmentData(attachment.attachmentId) ?: return@launch
                                try {
                                    files.save(attachment.fileName, bytes)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    viewModel.onAttachmentSaveFailed()
                                }
                            }
                        },
                    )
                    HorizontalDivider()
                }
            }
        }
    }

    if (labelling) {
        val labels = MailThreads.tree(state.labels.filter { it.kind == MailLabel.Kind.LABEL })
        LabelAsDialog(
            labels = labels,
            initial = viewModel.labelsOnAll(),
            // Archiving from Archive, Trash or Drafts is no step at all.
            offerArchive = state.label != null || state.folder == MailFolder.INBOX || state.folder == MailFolder.SENT ||
                (state.folder !in MailFolder.ALL),
            onApply = { add, remove, alsoArchive ->
                labelling = false
                viewModel.labelAs(add, remove, alsoArchive)
            },
            onDismiss = { labelling = false },
        )
    }

    if (moving) {
        MoveToDialog(
            targets = viewModel.moveTargets(),
            userFolders = MailThreads.tree(state.labels.filter { it.kind == MailLabel.Kind.FOLDER }),
            onMove = {
                moving = false
                viewModel.moveTo(it)
            },
            onDismiss = { moving = false },
        )
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(Res.string.mail_delete_confirm_title)) },
            text = { Text(stringResource(Res.string.mail_delete_confirm_body)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    viewModel.deleteForever()
                }) { Text(stringResource(Res.string.mail_action_delete_forever)) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text(stringResource(Res.string.mail_cancel)) } },
        )
    }
}

@Composable
private fun Action(icon: ImageVector, label: org.jetbrains.compose.resources.StringResource, onClick: () -> Unit) {
    IconButton(onClick = onClick) { Icon(icon, contentDescription = stringResource(label)) }
}

@Composable
private fun MessageCard(
    message: MailMessageDetail,
    labels: List<MailLabelInfo>,
    now: Long,
    onEditDraft: () -> Unit,
    onSaveAttachment: (MailAttachmentInfo) -> Unit,
) {
    val summary = message.summary
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    if (summary.own) stringResource(Res.string.mail_you) else summary.sender?.label().orEmpty(),
                    fontWeight = FontWeight.SemiBold,
                )
                val to = summary.recipients.map { it.label() }.joinToString(", ")
                if (summary.own && to.isNotEmpty()) {
                    Text(
                        stringResource(Res.string.mail_to_prefix, to),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (summary.draft) {
                Text(stringResource(Res.string.mail_draft_label), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelMedium)
                Spacer(Modifier.width(8.dp))
            }
            Text(mailTimeLabel(summary.atEpochMs, now), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        // What is still owed for this message, worst first: a delivery given up on outranks one waiting.
        val delivery = when {
            message.outbox.values.any { it == MailOutboxEntry.State.FAILED } -> Res.string.mail_delivery_failed
            message.outbox.isNotEmpty() -> Res.string.mail_delivery_pending
            else -> null
        }
        delivery?.let {
            Text(stringResource(it), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.error)
        }
        val chips = labels.filter { it.labelId in summary.labels }
        if (chips.isNotEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) { chips.forEach { LabelChip(it) } }
        }
        // ⚠ Plain text, selectable. A body is never rendered as markup: it is a contact's input.
        SelectionContainer { Text(message.body) }
        message.attachments.forEach { attachment ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.AttachFile, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(attachment.fileName, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.width(8.dp))
                Text(mailSizeLabel(attachment.sizeBytes), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.width(8.dp))
                // ⚠ `unavailable` says only that a device *without* the bytes cannot get them; this
                // one may have them, so saving stays offered and the view model reports which it is.
                TextButton(onClick = { onSaveAttachment(attachment) }) { Text(stringResource(Res.string.mail_save_attachment)) }
            }
        }
        // ⚠ Only where it can still be sent: a draft in Trash is moved back first.
        if (summary.draft && summary.folder == MailFolder.DRAFTS) {
            OutlinedButton(onClick = onEditDraft) { Text(stringResource(Res.string.mail_action_edit_draft)) }
        }
    }
}
