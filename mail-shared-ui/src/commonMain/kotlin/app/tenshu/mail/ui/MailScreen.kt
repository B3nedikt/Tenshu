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
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import app.tenshu.mail.model.MailConversation
import app.tenshu.mail.model.MailboxFolder
import app.tenshu.mail.shared.resources.*
import kotlin.time.Clock
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf
import org.tenshu.mail.MailFolder

/** What the right-hand pane shows. */
private sealed interface Open {
    data class Thread(val threadId: String, val folder: String) : Open

    /** [key] tells two composers apart, so a second "New message" is a fresh one. */
    data class Composer(val key: Int, val draftId: String? = null, val reply: MailReply? = null) : Open
}

/** The mailbox: folders, the conversations of one, and the open conversation or composer. */
@Composable
fun MailScreen(
    viewModel: MailboxViewModel = koinViewModel(),
    /** The window is closing: save an open composer first, then [onExit]; [onExitRefused] if it cannot. */
    exitRequested: Boolean = false,
    onExit: () -> Unit = {},
    onExitRefused: () -> Unit = {},
) {
    val state by viewModel.uiState.collectAsState()
    var open by remember { mutableStateOf<Open?>(null) }
    var composers by remember { mutableStateOf(0) }
    // Where to go once the open composer has saved what was written. ⚠ A composer is never just
    // replaced: every route away from it goes through its own close, or the text would be lost.
    var afterComposer by remember { mutableStateOf<(() -> Unit)?>(null) }

    fun go(next: () -> Unit) {
        if (open is Open.Composer) afterComposer = next else next()
    }

    LaunchedEffect(exitRequested) { if (exitRequested) go(onExit) }

    Row(Modifier.fillMaxSize()) {
        Sidebar(
            state = state,
            onFolder = {
                viewModel.selectFolder(it)
                if (open is Open.Thread) open = null
            },
            onCompose = { go { open = Open.Composer(++composers) } },
            onRefresh = viewModel::refresh,
            onDismissSync = viewModel::dismissSync,
        )
        VerticalDivider()
        Column(Modifier.width(360.dp).fillMaxHeight()) {
            state.problem?.let { ProblemLine(it.text(), viewModel::dismissProblem) }
            ConversationList(
                state = state,
                selectedKey = when (val pane = open) {
                    is Open.Thread -> pane.threadId
                    is Open.Composer -> pane.draftId
                    null -> null
                },
                onOpen = { row ->
                    val folder = state.folder
                    go {
                        // A draft opens in the composer: it is the one kind of message still being written.
                        open = if (row.latest.draft && folder == MailFolder.DRAFTS) {
                            Open.Composer(++composers, draftId = row.latest.messageId)
                        } else {
                            Open.Thread(row.threadId, folder)
                        }
                    }
                },
            )
        }
        VerticalDivider()
        Box(Modifier.weight(1f).fillMaxHeight()) {
            when (val pane = open) {
                null -> Centered(stringResource(Res.string.mail_no_selection))
                is Open.Thread -> OwnedPane(pane) {
                    ConversationPane(
                        viewModel = koinViewModel<ConversationViewModel>(parameters = { parametersOf(pane.threadId, pane.folder) }),
                        onClose = { if (open == pane) open = null },
                        onReply = { open = Open.Composer(++composers, reply = it) },
                        onEditDraft = { open = Open.Composer(++composers, draftId = it) },
                    )
                }
                is Open.Composer -> OwnedPane(pane) {
                    ComposePane(
                        viewModel = koinViewModel<ComposeViewModel>(parameters = { parametersOf(pane.draftId, pane.reply) }),
                        closeRequested = afterComposer != null,
                        onDone = { done ->
                            val next = afterComposer
                            afterComposer = null
                            if (open == pane) open = null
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
    onCompose: () -> Unit,
    onRefresh: () -> Unit,
    onDismissSync: () -> Unit,
) {
    Column(Modifier.width(220.dp).fillMaxHeight().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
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
        Spacer(Modifier.height(8.dp))
        state.folders.forEach { folder -> FolderRow(folder, selected = folder.id == state.folder, onClick = { onFolder(folder.id) }) }
        // ⚠ Below the folders: above them it moved every folder down a row as it appeared, under
        // a pointer already on its way to one.
        state.lastSync?.let {
            Spacer(Modifier.height(8.dp))
            ProblemLine(it.text(), onDismissSync, error = false)
        }
    }
}

@Composable
private fun FolderRow(folder: MailboxFolder, selected: Boolean, onClick: () -> Unit) {
    Surface(
        color = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.background,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
    ) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(folderIcon(folder.id), contentDescription = null, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(12.dp))
            Text(folderLabel(folder.id), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (folder.unread > 0) {
                Text(stringResource(Res.string.mail_count, folder.unread), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
            }
        }
    }
}

private fun folderIcon(folder: String): ImageVector = when (folder) {
    MailFolder.INBOX -> Icons.Default.Inbox
    MailFolder.DRAFTS -> Icons.Default.Drafts
    MailFolder.SENT -> Icons.AutoMirrored.Filled.Send
    MailFolder.ARCHIVE -> Icons.Default.Archive
    MailFolder.TRASH -> Icons.Default.Delete
    else -> Icons.Default.Folder
}

@Composable
private fun ConversationList(state: MailboxUiState, selectedKey: String?, onOpen: (MailConversation) -> Unit) {
    when {
        state.loading -> Centered(stringResource(Res.string.mail_loading))
        state.conversations.isEmpty() -> Centered(stringResource(Res.string.mail_empty_folder))
        else -> {
            val now = remember(state.conversations) { Clock.System.now().toEpochMilliseconds() }
            LazyColumn(Modifier.fillMaxSize()) {
                items(state.conversations, key = { it.key }) { row ->
                    ConversationRow(row, state.folder, selected = row.key == selectedKey, now = now, onClick = { onOpen(row) })
                    HorizontalDivider()
                }
            }
        }
    }
}

@Composable
private fun ConversationRow(row: MailConversation, folder: String, selected: Boolean, now: Long, onClick: () -> Unit) {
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
            val names = row.participants.map { it.label() }.distinct().joinToString(", ")
            val who = when {
                folder == MailFolder.SENT || folder == MailFolder.DRAFTS -> stringResource(Res.string.mail_to_prefix, names)
                names.isEmpty() -> stringResource(Res.string.mail_you)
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
            Spacer(Modifier.width(6.dp))
            Text(mailTimeLabel(row.latest.atEpochMs, now), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
