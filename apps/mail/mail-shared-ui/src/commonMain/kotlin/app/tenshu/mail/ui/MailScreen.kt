package app.tenshu.mail.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Drafts
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Inbox
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import app.tenshu.mail.model.MailLabelInfo
import org.tenshu.mail.MailLabel
import app.tenshu.mail.model.MailConversation
import app.tenshu.mail.model.MailboxFolder
import app.tenshu.mail.shared.resources.*
import kotlin.time.Clock
import org.jetbrains.compose.resources.stringResource
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf
import org.tenshu.mail.MailFolder

/** What the right-hand pane shows. */
private sealed interface Open {
    data class Thread(val threadId: String, val folder: String, val label: String? = null) : Open

    /** [key] tells two composers apart, so a second "New message" is a fresh one. */
    data class Composer(val key: Int, val draftId: String? = null, val reply: MailReply? = null) : Open
}

/** The mailbox: folders, the conversations of one, and the open conversation or composer. */
@Composable
fun MailScreen(
    viewModel: MailboxViewModel = koinViewModel(),
    search: MailSearchViewModel = koinViewModel(),
    files: MailFiles = koinInject(),
    /** The window is closing: save an open composer first, then [onExit]; [onExitRefused] if it cannot. */
    exitRequested: Boolean = false,
    onExit: () -> Unit = {},
    onExitRefused: () -> Unit = {},
) {
    val state by viewModel.uiState.collectAsState()
    val searchState by search.uiState.collectAsState()
    var open by remember { mutableStateOf<Open?>(null) }
    var composers by remember { mutableStateOf(0) }
    // Where to go once the open composer has saved what was written. ⚠ A composer is never just
    // replaced: every route away from it goes through its own close, or the text would be lost.
    var afterComposer by remember { mutableStateOf<(() -> Unit)?>(null) }
    // The label editor: a new label or folder of a kind, or an existing one.
    var editing by remember { mutableStateOf<LabelEditing?>(null) }
    var editingAddresses by remember { mutableStateOf(false) }

    fun go(next: () -> Unit) {
        if (open is Open.Composer) afterComposer = next else next()
    }

    LaunchedEffect(exitRequested) { if (exitRequested) go(onExit) }
    val scope = rememberCoroutineScope()

    Row(Modifier.fillMaxSize()) {
        Sidebar(
            state = state,
            onFolder = {
                // Choosing a folder leaves the search: the folder is what the user asked to see.
                search.clear()
                viewModel.selectFolder(it)
                if (open is Open.Thread) open = null
            },
            onLabel = {
                // As a folder does: the label is what the user asked to see.
                search.clear()
                viewModel.selectLabel(it)
                if (open is Open.Thread) open = null
            },
            onNewLabel = { kind -> editing = LabelEditing(kind, null) },
            onEditLabel = { label -> editing = LabelEditing(label.kind, label) },
            onCompose = { go { open = Open.Composer(++composers) } },
            onRefresh = viewModel::refresh,
            onDismissSync = viewModel::dismissSync,
            onImport = { scope.launch { files.pickImport()?.let(viewModel::importMail) } },
            onDismissImport = viewModel::dismissImport,
            onOwnAddresses = {
                viewModel.openOwnAddresses()
                editingAddresses = true
            },
        )
        VerticalDivider()
        Column(Modifier.width(360.dp).fillMaxHeight()) {
            state.problem?.let { ProblemLine(it.text(), viewModel::dismissProblem) }
            MailSearchField(searchState.query, search::onQueryChanged, search::clear)
            val selectedKey = when (val pane = open) {
                is Open.Thread -> pane.threadId
                is Open.Composer -> pane.draftId
                null -> null
            }
            fun openRow(row: MailConversation, folder: String, label: String?) = go {
                // A draft opens in the composer: it is the one kind of message still being written.
                open = if (row.latest.draft && folder == MailFolder.DRAFTS && label == null) {
                    Open.Composer(++composers, draftId = row.latest.messageId)
                } else {
                    Open.Thread(row.threadId, folder, label)
                }
            }
            if (searchState.active) {
                // A result opens as its own folder shows it, whichever folder the sidebar is on.
                val selected = when (val pane = open) {
                    is Open.Thread -> pane.folder to pane.threadId
                    is Open.Composer -> pane.draftId?.let { MailFolder.DRAFTS to it }
                    null -> null
                }
                MailSearchResults(
                    searchState,
                    selected,
                    labels = state.labels,
                    userFolders = state.userFolders,
                    onOpen = { openRow(it.conversation, it.folder, label = null) },
                )
            } else {
                if (state.unreadInView > 0) key(state.view) { MarkAllReadBar(state.unreadInView, viewModel::markAllRead) }
                ConversationList(
                    state = state,
                    selectedKey = selectedKey,
                    onOpen = { openRow(it, state.folder, state.label) },
                    onToggleStar = { row -> viewModel.toggleStar(row.key) },
                )
            }
        }
        VerticalDivider()
        Box(Modifier.weight(1f).fillMaxHeight()) {
            when (val pane = open) {
                null -> Centered(stringResource(Res.string.mail_no_selection))
                is Open.Thread -> OwnedPane(pane) {
                    ConversationPane(
                        viewModel = koinViewModel<ConversationViewModel>(parameters = { parametersOf(pane.threadId, pane.folder, pane.label) }),
                        onClose = { if (open == pane) open = null },
                        onReply = { open = Open.Composer(++composers, reply = it) },
                        onEditDraft = { open = Open.Composer(++composers, draftId = it) },
                    )
                }
                is Open.Composer -> OwnedPane(pane) {
                    val composer = koinViewModel<ComposeViewModel>(parameters = { parametersOf(pane.draftId, pane.reply) })
                    ComposePane(
                        viewModel = composer,
                        closeRequested = afterComposer != null,
                        onDone = { done ->
                            val next = afterComposer
                            afterComposer = null
                            if (open == pane) open = null
                            viewModel.composerClosed(done, composer.messageId)
                            next?.invoke()
                            // Sending queued the message; this delivers it, and outlives the composer.
                            if (done == ComposeDone.SENT) viewModel.refresh()
                        },
                        // The save failed: stay, with the text and the reason on screen.
                        onCloseRefused = {
                            afterComposer = null
                            if (exitRequested) onExitRefused()
                        },
                    )
                }
            }
        }
    }

    editing?.let { LabelEditor(it, state, viewModel) { editing = null } }
    if (editingAddresses) {
        OwnAddressesDialog(state.ownAddresses, state.ownAddressRefused, viewModel::setOwnAddress) { editingAddresses = false }
    }
    state.importQuestion?.let { ImportQuestionDialog(it, viewModel::answerImportQuestion, viewModel::cancelImport) }
}

/** The label editor's subject: a new label or folder of [kind], or [existing]. */
private data class LabelEditing(val kind: String, val existing: MailLabelInfo?)

/** The label editor over [viewModel]. */
@Composable
private fun LabelEditor(editing: LabelEditing, state: MailboxUiState, viewModel: MailboxViewModel, onDone: () -> Unit) {
    val siblings = if (editing.kind == MailLabel.Kind.FOLDER) state.userFolders else state.labels
    LabelEditorDialog(
        kind = editing.kind,
        existing = editing.existing,
        // Deep enough already: a new one inside would pass the limit, and the service would refuse it.
        parents = siblings.filter { it.depth < MailLabel.MAX_DEPTH - 1 },
        onSave = { name, color, parentId, notify ->
            val existing = editing.existing
            if (existing == null) viewModel.createLabel(editing.kind, name, color, parentId) else viewModel.updateLabel(existing.labelId, name, color, notify)
            onDone()
        },
        onDelete = {
            editing.existing?.let { viewModel.deleteLabel(it.labelId) }
            onDone()
        },
        onMove = { by -> editing.existing?.let { viewModel.moveLabel(it.labelId, by) } },
        onDismiss = onDone,
    )
}

/**
 * Gives [content] a view-model store of its own, cleared when [key] changes or the pane leaves: a
 * conversation's view model must not outlive the conversation being on screen.
 */
@Composable
private fun OwnedPane(key: Any, content: @Composable () -> Unit) {
    key(key) {
        val owner = remember {
            object : ViewModelStoreOwner {
                override val viewModelStore = ViewModelStore()
            }
        }
        DisposableEffect(owner) { onDispose { owner.viewModelStore.clear() } }
        CompositionLocalProvider(LocalViewModelStoreOwner provides owner, content = content)
    }
}

@Composable
private fun Sidebar(
    state: MailboxUiState,
    onFolder: (String) -> Unit,
    onLabel: (String) -> Unit,
    onNewLabel: (kind: String) -> Unit,
    onEditLabel: (MailLabelInfo) -> Unit,
    onCompose: () -> Unit,
    onRefresh: () -> Unit,
    onDismissSync: () -> Unit,
    onImport: () -> Unit,
    onDismissImport: () -> Unit,
    onOwnAddresses: () -> Unit,
) {
    Column(
        Modifier.width(240.dp).fillMaxHeight().verticalScroll(rememberScrollState()).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Button(onClick = onCompose, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Default.Edit, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(Res.string.mail_compose))
        }
        OutlinedButton(onClick = onRefresh, enabled = !state.syncing, modifier = Modifier.fillMaxWidth()) {
            if (state.syncing) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            } else {
                Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
            }
            Spacer(Modifier.width(8.dp))
            Text(stringResource(Res.string.mail_refresh))
        }
        val importing = state.importing
        OutlinedButton(onClick = onImport, enabled = importing == null, modifier = Modifier.fillMaxWidth().testTag("mail-import")) {
            if (importing != null) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(Res.string.mail_import_running, importing.imported))
            } else {
                Text(stringResource(Res.string.mail_import))
            }
        }
        TextButton(onClick = onOwnAddresses, modifier = Modifier.fillMaxWidth().testTag("mail-own-addresses")) {
            Text(stringResource(Res.string.mail_own_addresses))
        }
        Spacer(Modifier.height(8.dp))
        val viewingFolder = state.label == null
        state.folders.filter { it.name.isEmpty() }.forEach { folder ->
            FolderRow(folder, selected = viewingFolder && folder.id == state.folder, onClick = { onFolder(folder.id) })
        }
        FolderRow(
            MailboxFolder(MailLabel.STARRED, unread = 0),
            selected = state.label == MailLabel.STARRED,
            onClick = { onLabel(MailLabel.STARRED) },
        )
        SectionHeader(stringResource(Res.string.mail_folders), stringResource(Res.string.mail_new_folder)) { onNewLabel(MailLabel.Kind.FOLDER) }
        state.folders.filter { it.name.isNotEmpty() }.forEach { folder ->
            val info = state.userFolders.firstOrNull { it.labelId == folder.id }
            FolderRow(
                folder,
                selected = viewingFolder && folder.id == state.folder,
                onClick = { onFolder(folder.id) },
                onEdit = info?.let { { onEditLabel(it) } },
            )
        }
        SectionHeader(stringResource(Res.string.mail_labels), stringResource(Res.string.mail_new_label)) { onNewLabel(MailLabel.Kind.LABEL) }
        state.labels.forEach { label ->
            LabelRow(label, selected = state.label == label.labelId, onClick = { onLabel(label.labelId) }, onEdit = { onEditLabel(label) })
        }
        // ⚠ Below the folders: above them it moved every folder down a row as it appeared, under
        // a pointer already on its way to one.
        state.lastSync?.let {
            Spacer(Modifier.height(8.dp))
            ProblemLine(it.text(), onDismissSync, error = false)
        }
        state.importNote?.let {
            Spacer(Modifier.height(8.dp))
            val text = when (it) {
                ImportNote.ADDRESSES_UNREADABLE -> stringResource(Res.string.mail_import_addresses_unreadable)
                ImportNote.ADDRESS_NOT_SAVED -> stringResource(Res.string.mail_import_address_not_saved)
                ImportNote.LABELS_NOT_IMPORTED -> stringResource(Res.string.mail_import_labels_not_imported)
            }
            ProblemLine(text, onDismissImport)
        }
        state.lastImport?.let {
            Spacer(Modifier.height(8.dp))
            ProblemLine(it.text(), onDismissImport, error = it.failed + it.tooLarge > 0)
        }
    }
}

@Composable
private fun SectionHeader(title: String, addLabel: String, onAdd: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(start = 12.dp, top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        IconButton(onClick = onAdd, modifier = Modifier.size(28.dp)) {
            Icon(Icons.Default.Add, contentDescription = addLabel, modifier = Modifier.size(18.dp))
        }
    }
}

@Composable
private fun FolderRow(folder: MailboxFolder, selected: Boolean, onClick: () -> Unit, onEdit: (() -> Unit)? = null) {
    Surface(
        color = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.background,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
    ) {
        Row(
            Modifier.padding(start = (12 + 16 * folder.depth).dp, end = 4.dp, top = 6.dp, bottom = 6.dp).heightIn(min = 32.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(folderIcon(folder.id), contentDescription = null, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(12.dp))
            Text(folder.name.ifEmpty { folderLabel(folder.id) }, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (folder.unread > 0) {
                Text(stringResource(Res.string.mail_count, folder.unread), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
            }
            if (onEdit != null) EditButton(folder.name, onEdit)
        }
    }
}

@Composable
private fun LabelRow(label: MailLabelInfo, selected: Boolean, onClick: () -> Unit, onEdit: () -> Unit) {
    Surface(
        color = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.background,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).testTag("label-row-${label.labelId}"),
    ) {
        Row(
            Modifier.padding(start = (17 + 16 * label.depth).dp, end = 4.dp, top = 6.dp, bottom = 6.dp).heightIn(min = 32.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LabelDot(label.color)
            Spacer(Modifier.width(17.dp))
            Text(label.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            EditButton(label.name, onEdit)
        }
    }
}

@Composable
private fun EditButton(name: String, onEdit: () -> Unit) {
    IconButton(onClick = onEdit, modifier = Modifier.size(28.dp)) {
        Icon(Icons.Default.MoreVert, contentDescription = stringResource(Res.string.mail_edit_label, name), modifier = Modifier.size(16.dp))
    }
}

internal fun folderIcon(folder: String): ImageVector = when (folder) {
    MailFolder.INBOX -> Icons.Default.Inbox
    MailFolder.DRAFTS -> Icons.Default.Drafts
    MailFolder.SENT -> Icons.AutoMirrored.Filled.Send
    MailFolder.ARCHIVE -> Icons.Default.Archive
    MailFolder.TRASH -> Icons.Default.Delete
    MailLabel.STARRED -> Icons.Default.Star
    else -> Icons.Default.Folder
}

@Composable
private fun ConversationList(
    state: MailboxUiState,
    selectedKey: String?,
    onOpen: (MailConversation) -> Unit,
    onToggleStar: (MailConversation) -> Unit,
) {
    when {
        state.loading -> Centered(stringResource(Res.string.mail_loading))
        state.conversations.isEmpty() -> Centered(stringResource(Res.string.mail_empty_folder))
        else -> {
            val now = remember(state.conversations) { Clock.System.now().toEpochMilliseconds() }
            LazyColumn(Modifier.fillMaxSize()) {
                items(state.conversations, key = { it.key }) { row ->
                    ConversationRow(
                        row,
                        folder = if (state.label == null) state.folder else null,
                        labels = state.labels,
                        userFolders = state.userFolders,
                        selected = row.key == selectedKey,
                        now = now,
                        onClick = { onOpen(row) },
                        onToggleStar = { onToggleStar(row) },
                    )
                    HorizontalDivider()
                }
            }
        }
    }
}

/** One conversation row. [showFolder] names the row's folder, for a list that mixes folders. */
@Composable
internal fun ConversationRow(
    row: MailConversation,
    /** The folder being viewed, or `null` in a label view, where the row shows where its mail lives. */
    folder: String?,
    labels: List<MailLabelInfo>,
    userFolders: List<MailLabelInfo>,
    selected: Boolean,
    now: Long,
    onClick: () -> Unit,
    /**
     * Stars the messages the row stands for in the view being shown, or `null` for no star toggle:
     * search results come from other folders than the one the mailbox is showing.
     */
    onToggleStar: (() -> Unit)?,
    showFolder: Boolean = false,
) {
    val weight = if (row.unread) FontWeight.Bold else FontWeight.Normal
    Column(
        Modifier.fillMaxWidth()
            .background(if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.background)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // Who a row is "from": in Sent and Drafts the people written to, elsewhere everyone in it.
            val names = peopleNames(row.participants)
            val who = when {
                names.isEmpty() -> stringResource(Res.string.mail_you)
                folder == MailFolder.SENT || folder == MailFolder.DRAFTS -> stringResource(Res.string.mail_to_prefix, names)
                else -> names
            }
            Text(who, Modifier.weight(1f), fontWeight = weight, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (row.count > 1) {
                Text(
                    stringResource(Res.string.mail_count, row.count),
                    Modifier.padding(horizontal = 6.dp),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (row.hasAttachments) Icon(Icons.Default.AttachFile, contentDescription = null, modifier = Modifier.size(14.dp))
            if (showFolder && folder != null) {
                Text(
                    folderLabel(folder, userFolders),
                    Modifier.padding(start = 6.dp),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                )
            }
            Spacer(Modifier.width(6.dp))
            Text(mailTimeLabel(row.latest.atEpochMs, now), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (onToggleStar != null) {
                IconButton(onClick = onToggleStar, modifier = Modifier.size(28.dp).testTag("star-${row.key}")) {
                    Icon(
                        if (row.starred) Icons.Default.Star else Icons.Default.StarBorder,
                        contentDescription = stringResource(if (row.starred) Res.string.mail_action_unstar else Res.string.mail_action_star),
                        modifier = Modifier.size(18.dp),
                        tint = if (row.starred) Color(0xFFF9A825) else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        Text(
            row.latest.subject.ifBlank { stringResource(Res.string.mail_no_subject) },
            fontWeight = weight,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodyMedium,
        )
        Text(
            row.latest.preview,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val chips = labels.filter { it.labelId in row.labels }
        if (chips.isNotEmpty() || folder == null) {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                // In a label view, where the mail actually lives: Proton's small folder icon.
                if (folder == null) {
                    row.folders.forEach { where ->
                        Icon(
                            folderIcon(where),
                            contentDescription = folderLabel(where, userFolders),
                            modifier = Modifier.size(14.dp).testTag("row-folder-$where"),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                chips.take(4).forEach { LabelChip(it) }
            }
        }
    }
}

/**
 * "Mark all as read" over the list, shown while the view has unread mail. Asks first, naming
 * [unread]: which messages were unread cannot be brought back. Keyed by the view, so a dialog
 * never outlives the folder it was opened on.
 */
@Composable
private fun MarkAllReadBar(unread: Int, onMarkAllRead: () -> Unit) {
    var asking by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), horizontalArrangement = Arrangement.End) {
        TextButton(onClick = { asking = true }, modifier = Modifier.testTag("mark-all-read")) {
            Text(stringResource(Res.string.mail_mark_all_read))
        }
    }
    if (asking) {
        AlertDialog(
            onDismissRequest = { asking = false },
            title = { Text(stringResource(Res.string.mail_mark_all_read_title)) },
            text = {
                Text(if (unread == 1) stringResource(Res.string.mail_mark_all_read_one) else stringResource(Res.string.mail_mark_all_read_other, unread))
            },
            confirmButton = {
                TextButton(onClick = {
                    asking = false
                    onMarkAllRead()
                }) { Text(stringResource(Res.string.mail_mark_all_read_confirm)) }
            },
            dismissButton = { TextButton(onClick = { asking = false }) { Text(stringResource(Res.string.mail_cancel)) } },
        )
    }
}

/** A dismissable line: a problem ([error]) or a notice. */
@Composable
internal fun ProblemLine(text: String, onDismiss: () -> Unit, error: Boolean = true) {
    Surface(
        color = if (error) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceVariant,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(Modifier.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(text, Modifier.weight(1f).padding(vertical = 8.dp), style = MaterialTheme.typography.bodySmall)
            IconButton(onClick = onDismiss) {
                Icon(Icons.Default.Close, contentDescription = stringResource(Res.string.mail_dismiss), modifier = Modifier.size(16.dp))
            }
        }
    }
}

@Composable
internal fun Centered(text: String) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
