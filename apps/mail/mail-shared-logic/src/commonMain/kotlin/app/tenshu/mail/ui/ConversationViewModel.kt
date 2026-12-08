package app.tenshu.mail.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.tenshu.mail.data.MailRepository
import app.tenshu.mail.model.MailLabelInfo
import app.tenshu.mail.model.MailMessageDetail
import app.tenshu.mail.model.MailResult
import app.tenshu.mail.model.MailThreads
import app.tenshu.mail.model.readableBody
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailLabel

data class ConversationUiState(
    val folder: String,
    /** The label it was opened from (`MailLabel.STARRED` for Starred), or `null` from a folder. */
    val label: String? = null,
    /** Every label and user folder, for names, chips and the "Label as…" and "Move to…" choices. */
    val labels: List<MailLabelInfo> = emptyList(),
    val subject: String = "",
    /** The messages the row stood for, oldest first (`MailThreads.counted`). */
    val messages: List<MailMessageDetail> = emptyList(),
    val loading: Boolean = true,
    /** The conversation is no longer in this folder (moved, deleted): the screen should close. */
    val gone: Boolean = false,
    val problem: MailProblem? = null,
) {
    /** Starred if any message here is. */
    val starred: Boolean get() = messages.any { MailLabel.STARRED in it.summary.labels }
}

/** What a reply starts from. */
data class MailReply(val threadId: String, val recipientFingerprints: List<String>, val subject: String)

/**
 * One conversation, as the folder or label it was opened from shows it. Its actions act on the
 * messages the row stood for (label, star) or on those in the view (move, read, delete), by the
 * same rule as the list ([MailActions]).
 */
class ConversationViewModel(
    private val repository: MailRepository,
    private val threadId: String,
    private val folder: String,
    private val label: String? = null,
) : ViewModel() {

    private val view: MailView = label?.let(MailView::Label) ?: MailView.Folder(folder)

    private val _uiState = MutableStateFlow(ConversationUiState(folder = folder, label = label))
    val uiState: StateFlow<ConversationUiState> = _uiState.asStateFlow()

    /** Messages this screen has already marked read, so "mark unread" is not undone by the next emission. */
    private val markedRead = HashSet<String>()

    /**
     * Full bodies read so far, by `MailMessageDetail.fullBodyId`. A body piece's id names one
     * version of the content, so an entry never goes stale.
     */
    private val fullBodies = HashMap<String, String>()

    /** Full bodies being read now, so a re-emission does not read one twice. */
    private val reading = HashSet<String>()

    /**
     * Whether any answer has shown a message here. ⚠ Only then is an empty answer "gone": the
     * repository lists the label entries as empty until Control answers (`quiet()` in
     * `TenshuMailRepository.placing`), so a label view's first answer can count nothing for a
     * conversation that is in it.
     */
    private var shown = false

    init {
        viewModelScope.launch { repository.labels().collect { labels -> _uiState.update { it.copy(labels = labels) } } }
        viewModelScope.launch {
            repository.thread(threadId).collect { thread ->
                val counted = MailActions.rowMessages(thread.map { it.summary }, threadId, view).map { it.messageId }.toSet()
                val messages = thread.filter { it.summary.messageId in counted }.map(::withFullBody)
                shown = shown || messages.isNotEmpty()
                messages.filter { it.fullBodyId != null && it.fullBodyId !in fullBodies }
                    .forEach { readFullBody(it.fullBodyId!!, it.bodyFormat) }
                _uiState.update {
                    it.copy(
                        // The conversation is named by its first message, as every mail client does.
                        subject = messages.firstOrNull()?.summary?.subject ?: it.subject,
                        messages = messages,
                        loading = !shown,
                        gone = it.gone || (shown && messages.isEmpty()),
                    )
                }
                // Opening a conversation reads what is in this view, and only that.
                val inView = MailActions.viewMessages(messages.map { it.summary }, threadId, view).map { it.messageId }.toSet()
                val unread = messages.filter { !it.summary.read && it.summary.messageId in inView && markedRead.add(it.summary.messageId) }
                if (unread.isNotEmpty()) repository.setRead(unread.map { it.summary.messageId }, true)
            }
        }
    }

    /** [message] with its whole body, once it has been read; until then the row's start of it. */
    private fun withFullBody(message: MailMessageDetail): MailMessageDetail =
        message.fullBodyId?.let { fullBodies[it] }?.let { message.copy(body = it) } ?: message

    /**
     * Reads one full body, from this device or the content plane, and shows it. ⚠ Quiet when it is
     * not here yet: the row's start of the body stays on screen, which is the whole of what the
     * user can be shown until it arrives.
     */
    private fun readFullBody(bodyId: String, format: String) {
        if (!reading.add(bodyId)) return
        viewModelScope.launch {
            val bytes = (repository.attachmentData(bodyId) as? MailResult.Success)?.value
            reading -= bodyId
            if (bytes == null) return@launch
            fullBodies[bodyId] = readableBody(format, bytes)
            _uiState.update { state -> state.copy(messages = state.messages.map(::withFullBody)) }
        }
    }

    fun archive() = moveTo(MailFolder.ARCHIVE)

    fun trash() = moveTo(MailFolder.TRASH)

    /** "Move to…": what is here, to a system folder or a user folder. */
    fun moveTo(target: String) = act(MailAction.MOVE) { MailActions.move(repository, inView().map { it.summary }, target) }

    /** The folders "Move to…" offers. */
    fun moveTargets(): List<String> = MailActions.moveTargets(
        inView().map { it.summary },
        MailThreads.tree(_uiState.value.labels.filter { it.kind == MailLabel.Kind.FOLDER }),
    )

    fun toggleStar() = act(MailAction.LABEL) { MailActions.toggleStar(repository, _uiState.value.messages.map { it.summary }) }

    /** The labels the "Label as…" dialog starts from: those every message here carries. */
    fun labelsOnAll(): Set<String> = MailActions.labelsOnAll(_uiState.value.messages.map { it.summary })

    /** "Label as…" on every message here, then, with [alsoArchive], archive what is in this view. */
    fun labelAs(add: Set<String>, remove: Set<String>, alsoArchive: Boolean) {
        // Both taken before the first write: unlabelling the label being viewed takes them out of the view.
        val all = _uiState.value.messages.map { it.summary }
        val here = inView().map { it.summary }
        act(MailAction.LABEL) {
            val labelled = MailActions.label(repository, all, add, remove)
            if (labelled is MailResult.Failure || !alsoArchive) labelled else MailActions.move(repository, here, MailFolder.ARCHIVE)
        }
    }

    /**
     * Out of Trash or Archive, back to where each message belongs: received mail to the Inbox,
     * sent mail to Sent, a draft to Drafts.
     */
    fun restore() = act(MailAction.MOVE) {
        var result: MailResult<Unit> = MailResult.Success(Unit)
        for (message in inView()) {
            val home = when {
                message.summary.draft -> MailFolder.DRAFTS
                message.summary.own -> MailFolder.SENT
                else -> MailFolder.INBOX
            }
            result = repository.move(listOf(message.summary.messageId), home)
            if (result is MailResult.Failure) break
        }
        result
    }

    /** Marks the newest message here unread; the screen then closes, or it would be read again. */
    fun markUnread() = act(MailAction.MARK) {
        val ids = inView().takeLast(1).map { it.summary.messageId }
        // ⚠ Before the write: its own re-emission arrives while this screen is still open, and a
        // message this screen never marked read itself would be marked read again by it.
        markedRead += ids
        repository.setRead(ids, false)
            .also { if (it is MailResult.Success) _uiState.update { state -> state.copy(gone = true) } }
    }

    /** The UI could not write an attachment where the user chose. */
    fun onAttachmentSaveFailed() = _uiState.update { it.copy(problem = MailProblem.FileFailed(MailAction.OPEN_ATTACHMENT)) }

    /** ⚠ For good, on every device. The UI asks first. */
    fun deleteForever() = act(MailAction.DELETE) { repository.delete(inView().map { it.summary.messageId }) }

    /**
     * The bytes of an attachment, or `null` after setting [ConversationUiState.problem]. ⚠ The
     * caller writes them where the user chose; nothing here touches a file.
     */
    suspend fun attachmentData(attachmentId: String): ByteArray? = when (val result = repository.attachmentData(attachmentId)) {
        is MailResult.Success -> result.value ?: run {
            val unavailable = _uiState.value.messages.any { message ->
                message.attachments.any { it.attachmentId == attachmentId && it.unavailable }
            }
            _uiState.update { it.copy(problem = if (unavailable) MailProblem.AttachmentUnavailable else MailProblem.AttachmentNotHereYet) }
            null
        }
        is MailResult.Failure -> {
            _uiState.update { it.copy(problem = MailProblem.of(MailAction.OPEN_ATTACHMENT, result)) }
            null
        }
    }

    /**
     * What a reply to this conversation starts from, or `null` if there is nobody to answer: the
     * sender of the newest received message, else the recipients of the user's own newest one.
     */
    fun reply(): MailReply? {
        val messages = _uiState.value.messages.filterNot { it.summary.draft }
        val newest = messages.lastOrNull() ?: return null
        val received = messages.lastOrNull { !it.summary.own }
        val recipients = (received?.summary?.sender?.let(::listOf) ?: newest.summary.recipients)
            .map { it.fingerprint }.filter { it.isNotEmpty() }.distinct()
        if (recipients.isEmpty()) return null
        val subject = _uiState.value.subject
        // "Re:" is the wire convention in every language, so it is not translated.
        return MailReply(threadId, recipients, if (subject.startsWith("Re:", ignoreCase = true)) subject else "Re: $subject")
    }

    fun dismissProblem() = _uiState.update { it.copy(problem = null) }

    /**
     * ⚠ Move, read and delete act on the messages in the folder this was opened from (or the
     * labelled ones, from a label), never the borrowed ones.
     */
    private fun inView(): List<MailMessageDetail> {
        val ids = MailActions.viewMessages(_uiState.value.messages.map { it.summary }, threadId, view).map { it.messageId }.toSet()
        return _uiState.value.messages.filter { it.summary.messageId in ids }
    }

    private fun act(action: MailAction, op: suspend () -> MailResult<Unit>) {
        viewModelScope.launch {
            val result = op()
            if (result is MailResult.Failure) _uiState.update { it.copy(problem = MailProblem.of(action, result)) }
        }
    }
}
