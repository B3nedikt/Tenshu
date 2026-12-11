package app.tenshu.mail.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.tenshu.mail.data.MailRepository
import app.tenshu.mail.data.MailSyncSummary
import app.tenshu.mail.model.MailConversation
import app.tenshu.mail.model.MailLabelInfo
import app.tenshu.mail.model.MailMessageSummary
import app.tenshu.mail.model.MailResult
import app.tenshu.mail.model.MailThreads
import app.tenshu.mail.model.MailboxFolder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailLabel
import org.tenshu.mail.MailOrigin

data class MailboxUiState(
    /** The folder being viewed, when [label] is `null`. */
    val folder: String = MailFolder.INBOX,
    /** The label being viewed (a label id, or `MailLabel.STARRED`), or `null` for a folder view. */
    val label: String? = null,
    val folders: List<MailboxFolder> = MailThreads.folders(emptyList()),
    /** The labels of kind `LABEL`, as a tree. */
    val labels: List<MailLabelInfo> = emptyList(),
    /** The user folders, as a tree. */
    val userFolders: List<MailLabelInfo> = emptyList(),
    val conversations: List<MailConversation> = emptyList(),
    /** No answer yet. ⚠ Not "empty": an empty folder is `loading == false` with no rows. */
    val loading: Boolean = true,
    val syncing: Boolean = false,
    /** The last exchange the user asked for, until dismissed. */
    val lastSync: MailSyncSummary? = null,
    val problem: MailProblem? = null,
) {
    /** The view a conversation is opened from. */
    val view: MailView get() = label?.let(MailView::Label) ?: MailView.Folder(folder)
}

/**
 * The folder list, the label list, and the conversation rows of the folder or label being viewed.
 *
 * ## ⚠ What a row's actions act on (`mail-private-email-service.md` §3.9)
 *
 *  - **Label, star:** every message the row stands for ([MailActions.rowMessages]). A label moves
 *    nothing, so it may reach the messages a folder row borrows (the user's own replies in an Inbox
 *    conversation), and the conversation then appears whole in the label view.
 *  - **Move, read, delete:** only the messages in the folder being viewed, or in a label view the
 *    labelled ones ([MailActions.viewMessages]). Archiving an Inbox conversation must not take the
 *    user's own replies out of Sent.
 */
class MailboxViewModel(private val repository: MailRepository) : ViewModel() {

    private val _uiState = MutableStateFlow(MailboxUiState())
    val uiState: StateFlow<MailboxUiState> = _uiState.asStateFlow()

    private var messages: List<MailMessageSummary> = emptyList()
    private var allLabels: List<MailLabelInfo> = emptyList()
    private var answered = false

    init {
        viewModelScope.launch {
            repository.messages().collect {
                messages = it
                answered = true
                render()
            }
        }
        viewModelScope.launch {
            repository.labels().collect {
                allLabels = it
                render()
            }
        }
    }

    fun selectFolder(folder: String) {
        _uiState.update { it.copy(folder = folder, label = null) }
        render()
    }

    /** View [labelId]: a label, or `MailLabel.STARRED`. */
    fun selectLabel(labelId: String) {
        _uiState.update { it.copy(label = labelId) }
        render()
    }

    /** Deliver what is owed and collect what arrived, now. */
    fun refresh() {
        if (_uiState.value.syncing) return
        _uiState.update { it.copy(syncing = true) }
        viewModelScope.launch {
            when (val result = repository.sync()) {
                is MailResult.Success -> _uiState.update { it.copy(syncing = false, lastSync = result.value) }
                is MailResult.Failure -> _uiState.update { it.copy(syncing = false, problem = MailProblem.of(MailAction.SYNC, result)) }
            }
        }
    }

    fun archive(threadId: String) = moveTo(threadId, MailFolder.ARCHIVE)

    fun trash(threadId: String) = moveTo(threadId, MailFolder.TRASH)

    /** Move what the row shows here to [folder]: a system folder or a user folder. */
    fun moveTo(threadId: String, folder: String) = act(MailAction.MOVE) { MailActions.move(repository, viewMessages(threadId), folder) }

    fun setRead(threadId: String, read: Boolean) = act(MailAction.MARK) {
        // Marking a row unread marks only its newest message: one unread message is what makes
        // the row unread, and marking every one would bury which was new.
        val ids = if (read) viewIds(threadId) else viewIds(threadId).takeLast(1)
        repository.setRead(ids, read)
    }

    /** ⚠ For good, on every device. The UI asks first. */
    fun deleteForever(threadId: String) = act(MailAction.DELETE) { repository.delete(viewIds(threadId)) }

    /**
     * Star the row's messages, or unstar them if any is starred. [key] is the row's
     * (`MailConversation.key`): in Drafts a row is one draft, not its thread.
     */
    fun toggleStar(key: String) {
        val messages = rowMessages(key)
        act(MailAction.LABEL) { MailActions.toggleStar(repository, messages) }
    }

    /** The labels the "Label as…" dialog starts from: those every message of the row [key] carries. */
    fun labelsOnRow(key: String): Set<String> = MailActions.labelsOnAll(rowMessages(key))

    /**
     * "Label as…": put [add] on the messages of the row [key] and take [remove] off them, then,
     * with [alsoArchive], archive what the row shows here. ⚠ Both sets are taken before the first
     * write: unlabelling the label being viewed takes the messages out of the view.
     */
    fun labelAs(key: String, add: Set<String>, remove: Set<String>, alsoArchive: Boolean) {
        val row = rowMessages(key)
        val here = if (isDraftsView()) row else viewMessages(key)
        act(MailAction.LABEL) {
            val labelled = MailActions.label(repository, row, add, remove)
            if (labelled is MailResult.Failure || !alsoArchive) labelled else MailActions.move(repository, here, MailFolder.ARCHIVE)
        }
    }

    // ── labels and folders ───────────────────────────────────────────────────

    fun createLabel(kind: String, name: String, color: String, parentId: String?) = act(MailAction.EDIT_LABEL) {
        repository.createLabel(repository.newLabelId(), kind, name.trim(), color, parentId)
    }

    fun updateLabel(labelId: String, name: String, color: String, notify: Boolean) = act(MailAction.EDIT_LABEL) {
        repository.updateLabel(labelId, name.trim(), color, notify)
    }

    /** ⚠ For good. A folder's mail then shows under Archive. The UI asks first. */
    fun deleteLabel(labelId: String) {
        val state = _uiState.value
        if (state.label == labelId || (state.label == null && state.folder == labelId)) selectFolder(MailFolder.INBOX)
        act(MailAction.EDIT_LABEL) { repository.deleteLabel(labelId) }
    }

    /** Move a label or folder one place up (`-1`) or down (`+1`) among its siblings. */
    fun moveLabel(labelId: String, by: Int) = act(MailAction.EDIT_LABEL) {
        val label = allLabels.firstOrNull { it.labelId == labelId } ?: return@act MailResult.Success(Unit)
        val siblings = allLabels.filter { it.kind == label.kind && it.parentId == label.parentId }
            .sortedWith(compareBy<MailLabelInfo> { it.order }.thenBy { it.labelId })
        val at = siblings.indexOfFirst { it.labelId == labelId }
        when {
            by < 0 && at > 0 -> repository.reorderLabel(labelId, siblings[at - 1].labelId)
            by > 0 && at + 2 < siblings.size -> repository.reorderLabel(labelId, siblings[at + 2].labelId)
            by > 0 && at + 1 < siblings.size -> repository.reorderLabel(labelId, null)
            else -> MailResult.Success(Unit)
        }
    }

    fun dismissProblem() = _uiState.update { it.copy(problem = null) }

    /**
     * The composer closed with [done]. A close the user did not ask for (the draft is gone, its body
     * is not here, or it is HTML) is said on the problem line, so the composer never vanishes unexplained.
     */
    /**
     * The composer of the draft [messageId] closed with [done]. A draft kept by closing is made
     * openable on the user's other devices now, from here because this outlives the composer.
     */
    fun composerClosed(done: ComposeDone, messageId: String) {
        if (done in UNASKED_CLOSES) _uiState.update { it.copy(problem = MailProblem.DraftNotOpened(done)) }
        if (done == ComposeDone.SAVED) viewModelScope.launch { repository.publishDraft(messageId) }
    }

    fun dismissSync() = _uiState.update { it.copy(lastSync = null) }

    private fun viewMessages(threadId: String): List<MailMessageSummary> =
        MailActions.viewMessages(messages, threadId, _uiState.value.view)

    private fun viewIds(threadId: String): List<String> = viewMessages(threadId).map { it.messageId }

    /** The messages of the row [key]: one draft in Drafts, else what the thread's row stands for. */
    private fun rowMessages(key: String): List<MailMessageSummary> =
        if (isDraftsView()) messages.filter { it.messageId == key }
        else MailActions.rowMessages(messages, key, _uiState.value.view)

    private fun isDraftsView() = _uiState.value.view == MailView.Folder(MailFolder.DRAFTS)

    private fun act(action: MailAction, op: suspend () -> MailResult<Unit>) {
        viewModelScope.launch {
            val result = op()
            if (result is MailResult.Failure) _uiState.update { it.copy(problem = MailProblem.of(action, result)) }
        }
    }

    private fun render() = _uiState.update { state ->
        val userFolders = MailThreads.tree(allLabels.filter { it.kind == MailLabel.Kind.FOLDER })
        val labels = MailThreads.tree(allLabels.filter { it.kind == MailLabel.Kind.LABEL })
        // A label that is gone (deleted on another device) leaves its view.
        val label = state.label?.takeIf { it == MailLabel.STARRED || labels.any { l -> l.labelId == it } || !answered }
        val folder = if (state.folder in MailFolder.ALL || MailFolder.isSystemShaped(state.folder) || userFolders.any { it.labelId == state.folder }) {
            state.folder
        } else {
            MailFolder.ARCHIVE
        }
        state.copy(
            folder = folder,
            label = label,
            folders = MailThreads.folders(messages, userFolders),
            labels = labels,
            userFolders = userFolders,
            conversations = if (label != null) MailThreads.labelConversations(messages, label) else MailThreads.conversations(messages, folder),
            loading = !answered,
        )
    }
}

/** Where a conversation is being looked at from: a folder, or a label (Starred included). */
sealed interface MailView {
    data class Folder(val folder: String) : MailView
    data class Label(val labelId: String) : MailView
}

/**
 * The row and conversation actions both view models share (`mail-private-email-service.md` §3.9,
 * *What a conversation's actions act on*). ⚠ One copy of the rule, so the list and the open
 * conversation can never act on different messages.
 */
object MailActions {

    /** The messages a row for [threadId] stands for in [view], oldest first. */
    fun rowMessages(all: List<MailMessageSummary>, threadId: String, view: MailView): List<MailMessageSummary> = when (view) {
        is MailView.Folder -> MailThreads.counted(all, threadId, view.folder)
        is MailView.Label -> MailThreads.countedInLabel(all, threadId, view.labelId)
    }

    /**
     * The messages a move, a mark or a delete acts on: those **in the folder being viewed**, or in a
     * label view the labelled ones, oldest first.
     */
    fun viewMessages(all: List<MailMessageSummary>, threadId: String, view: MailView): List<MailMessageSummary> = when (view) {
        is MailView.Folder -> all.filter { it.threadId == threadId && it.folder == view.folder }
            .sortedWith(compareBy<MailMessageSummary> { it.atEpochMs }.thenBy { it.messageId })
        is MailView.Label -> MailThreads.countedInLabel(all, threadId, view.labelId)
    }

    /** The labels every one of [messages] carries. */
    fun labelsOnAll(messages: List<MailMessageSummary>): Set<String> =
        if (messages.isEmpty()) emptySet() else messages.map { it.labels }.reduce { a, b -> a intersect b }

    /** Put [add] on [messages] where missing, take [remove] off where present. Stops at the first failure. */
    suspend fun label(repository: MailRepository, messages: List<MailMessageSummary>, add: Set<String>, remove: Set<String>): MailResult<Unit> {
        for (labelId in add) {
            val ids = messages.filter { labelId !in it.labels }.map { it.messageId }
            if (ids.isNotEmpty()) repository.applyLabel(ids, labelId).let { if (it is MailResult.Failure) return it }
        }
        for (labelId in remove) {
            val ids = messages.filter { labelId in it.labels }.map { it.messageId }
            if (ids.isNotEmpty()) repository.removeLabel(ids, labelId).let { if (it is MailResult.Failure) return it }
        }
        return MailResult.Success(Unit)
    }

    /** Starred if any of [messages] is: then unstar every one, else star every one. */
    suspend fun toggleStar(repository: MailRepository, messages: List<MailMessageSummary>): MailResult<Unit> =
        if (messages.any { MailLabel.STARRED in it.labels }) {
            label(repository, messages, add = emptySet(), remove = setOf(MailLabel.STARRED))
        } else {
            label(repository, messages, add = setOf(MailLabel.STARRED), remove = emptySet())
        }

    /**
     * Move [messages] to [folder], skipping those already there and those [folder] cannot hold.
     * ⚠⚠ A label view, Archive or a user folder can hold received mail, the user's own replies and
     * drafts together, and the service refuses a message the folder does not allow (Sent takes
     * no received mail, Inbox none of the user's own, only Trash takes a draft). The repository
     * stops at the first refusal, so moving the whole set would move part of it and then fail.
     */
    suspend fun move(repository: MailRepository, messages: List<MailMessageSummary>, folder: String): MailResult<Unit> {
        val movable = messages.filter { it.folder != folder && allows(folder, it) }.map { it.messageId }
        return if (movable.isEmpty()) MailResult.Success(Unit) else repository.move(movable, folder)
    }

    /** Whether [folder] may hold [message]: the service's own rule, `MailFolder.isAllowed`. */
    fun allows(folder: String, message: MailMessageSummary): Boolean = MailFolder.isAllowed(
        origin = if (message.own) MailOrigin.OWN else MailOrigin.RECEIVED,
        // Only whether it was ever sent matters to the rule.
        sentAtEpochMs = if (message.draft) 0L else 1L,
        folder = folder,
    )

    /**
     * The folders "Move to…" offers for [messages]: Inbox for received mail, Sent for sent mail,
     * Archive, Trash, and every user folder, minus the one they are all in already.
     */
    fun moveTargets(messages: List<MailMessageSummary>, userFolders: List<MailLabelInfo>): List<String> {
        val here = messages.map { it.folder }.toSet()
        val system = buildList {
            if (messages.any { !it.own }) add(MailFolder.INBOX)
            if (messages.any { it.own && !it.draft }) add(MailFolder.SENT)
            add(MailFolder.ARCHIVE)
            add(MailFolder.TRASH)
        }
        return (system + userFolders.map { it.labelId }).filterNot { here.size == 1 && it in here }
    }
}

/** How a composer can close without the user asking it to. */
private val UNASKED_CLOSES = setOf(ComposeDone.MISSING, ComposeDone.BODY_NOT_HERE, ComposeDone.FORMATTED)
