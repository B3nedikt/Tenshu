package app.tenshu.mail.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.tenshu.mail.data.MailRepository
import app.tenshu.mail.model.MailMessageDetail
import app.tenshu.mail.model.MailResult
import app.tenshu.mail.model.MailThreads
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.tenshu.mail.MailFolder

data class ConversationUiState(
    val folder: String,
    val subject: String = "",
    /** The messages the row stood for, oldest first (`MailThreads.counted`). */
    val messages: List<MailMessageDetail> = emptyList(),
    val loading: Boolean = true,
    /** The conversation is no longer in this folder (moved, deleted): the screen should close. */
    val gone: Boolean = false,
    val problem: MailProblem? = null,
)

/** What a reply starts from. */
data class MailReply(val threadId: String, val recipientFingerprints: List<String>, val subject: String)

/** One conversation, as the folder it was opened from shows it. */
class ConversationViewModel(
    private val repository: MailRepository,
    private val threadId: String,
    private val folder: String,
) : ViewModel() {

    private val _uiState = MutableStateFlow(ConversationUiState(folder = folder))
    val uiState: StateFlow<ConversationUiState> = _uiState.asStateFlow()

    /** Messages this screen has already marked read, so "mark unread" is not undone by the next emission. */
    private val markedRead = HashSet<String>()

    init {
        viewModelScope.launch {
            repository.thread(threadId).collect { thread ->
                val counted = MailThreads.counted(thread.map { it.summary }, threadId, folder).map { it.messageId }.toSet()
                val messages = thread.filter { it.summary.messageId in counted }
                _uiState.update {
                    it.copy(
                        // The conversation is named by its first message, as every mail client does.
                        subject = messages.firstOrNull()?.summary?.subject ?: it.subject,
                        messages = messages,
                        loading = false,
                        gone = it.gone || messages.isEmpty(),
                    )
                }
                // Opening a conversation reads what is in this folder, and only that.
                val unread = messages.filter { !it.summary.read && it.summary.folder == folder && markedRead.add(it.summary.messageId) }
                if (unread.isNotEmpty()) repository.setRead(unread.map { it.summary.messageId }, true)
            }
        }
    }

    fun archive() = move(MailFolder.ARCHIVE)

    fun trash() = move(MailFolder.TRASH)

    /**
     * Out of Trash or Archive, back to where each message belongs: received mail to the Inbox,
     * sent mail to Sent, a draft to Drafts.
     */
    fun restore() = act(MailAction.MOVE) {
        var result: MailResult<Unit> = MailResult.Success(Unit)
        for (message in inFolder()) {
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
        val ids = inFolder().takeLast(1).map { it.summary.messageId }
        // ⚠ Before the write: its own re-emission arrives while this screen is still open, and a
        // message this screen never marked read itself would be marked read again by it.
        markedRead += ids
        repository.setRead(ids, false)
            .also { if (it is MailResult.Success) _uiState.update { state -> state.copy(gone = true) } }
    }

    /** The UI could not write an attachment where the user chose. */
    fun onAttachmentSaveFailed() = _uiState.update { it.copy(problem = MailProblem.FileFailed(MailAction.OPEN_ATTACHMENT)) }

    /** ⚠ For good, on every device. The UI asks first. */
    fun deleteForever() = act(MailAction.DELETE) { repository.delete(inFolder().map { it.summary.messageId }) }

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

    private fun move(target: String) = act(MailAction.MOVE) { repository.move(inFolder().map { it.summary.messageId }, target) }

    /** ⚠ Actions act on the messages in the folder this was opened from, never the borrowed ones. */
    private fun inFolder(): List<MailMessageDetail> = _uiState.value.messages.filter { it.summary.folder == folder }

    private fun act(action: MailAction, op: suspend () -> MailResult<Unit>) {
        viewModelScope.launch {
            val result = op()
            if (result is MailResult.Failure) _uiState.update { it.copy(problem = MailProblem.of(action, result)) }
        }
    }
}
