package app.tenshu.mail.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.tenshu.mail.data.MailRepository
import app.tenshu.mail.data.MailSyncSummary
import app.tenshu.mail.model.MailConversation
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

data class MailboxUiState(
    val folder: String = MailFolder.INBOX,
    val folders: List<MailboxFolder> = MailThreads.folders(emptyList()),
    val conversations: List<MailConversation> = emptyList(),
    /** No answer yet. ⚠ Not "empty": an empty folder is `loading == false` with no rows. */
    val loading: Boolean = true,
    val syncing: Boolean = false,
    /** The last exchange the user asked for, until dismissed. */
    val lastSync: MailSyncSummary? = null,
    val problem: MailProblem? = null,
)

/** The folder list and the conversation rows of the folder being viewed. */
class MailboxViewModel(private val repository: MailRepository) : ViewModel() {

    private val _uiState = MutableStateFlow(MailboxUiState())
    val uiState: StateFlow<MailboxUiState> = _uiState.asStateFlow()

    private var messages: List<MailMessageSummary> = emptyList()
    private var answered = false

    init {
        viewModelScope.launch {
            repository.messages().collect {
                messages = it
                answered = true
                render()
            }
        }
    }

    fun selectFolder(folder: String) {
        _uiState.update { it.copy(folder = folder) }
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

    fun archive(threadId: String) = move(threadId, MailFolder.ARCHIVE)

    fun trash(threadId: String) = move(threadId, MailFolder.TRASH)

    fun setRead(threadId: String, read: Boolean) = act(MailAction.MARK) {
        // Marking a row unread marks only its newest message: one unread message is what makes
        // the row unread, and marking every one would bury which was new.
        val ids = if (read) idsInFolder(threadId) else idsInFolder(threadId).takeLast(1)
        repository.setRead(ids, read)
    }

    /** ⚠ For good, on every device. The UI asks first. */
    fun deleteForever(threadId: String) = act(MailAction.DELETE) { repository.delete(idsInFolder(threadId)) }

    fun dismissProblem() = _uiState.update { it.copy(problem = null) }

    fun dismissSync() = _uiState.update { it.copy(lastSync = null) }

    private fun move(threadId: String, folder: String) = act(MailAction.MOVE) { repository.move(idsInFolder(threadId), folder) }

    /**
     * ⚠ A row's actions act on the thread's messages **in the folder being viewed**, oldest
     * first: archiving an Inbox conversation must not move the user's own replies out of Sent.
     */
    private fun idsInFolder(threadId: String): List<String> {
        val folder = _uiState.value.folder
        return messages.filter { it.threadId == threadId && it.folder == folder }
            .sortedWith(compareBy<MailMessageSummary> { it.atEpochMs }.thenBy { it.messageId })
            .map { it.messageId }
    }

    private fun act(action: MailAction, op: suspend () -> MailResult<Unit>) {
        viewModelScope.launch {
            val result = op()
            if (result is MailResult.Failure) _uiState.update { it.copy(problem = MailProblem.of(action, result)) }
        }
    }

    private fun render() = _uiState.update {
        it.copy(
            folders = MailThreads.folders(messages),
            conversations = MailThreads.conversations(messages, it.folder),
            loading = !answered,
        )
    }
}
