package app.tenshu.mail.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.tenshu.mail.data.MailRepository
import app.tenshu.mail.model.MailAccountInfo
import app.tenshu.mail.model.MailAccountSetups
import app.tenshu.mail.model.MailAttachmentInfo
import app.tenshu.mail.model.MailContactOption
import app.tenshu.mail.model.MailMessageDetail
import app.tenshu.mail.model.MailResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.tenshu.mail.MailBodyFormat

data class ComposeUiState(
    /** Every contact mail can go to; the picker's choices. */
    val contacts: List<MailContactOption> = emptyList(),
    /**
     * Recipients in the order chosen: contacts by fingerprint, internet addresses (with `@`) as
     * written. ⚠ Contacts take Tenshu mail ([from] `null`), addresses mail from an account.
     */
    val recipients: List<String> = emptyList(),
    /** The accounts that can send (§3.11 *Sending from an account*): the From picker's choices. */
    val senders: List<MailAccountInfo> = emptyList(),
    /** The account the message goes from, or `null` for Tenshu mail. */
    val from: String? = null,
    val subject: String = "",
    val body: String = "",
    val attachments: List<MailAttachmentInfo> = emptyList(),
    /** An existing draft is still being read; the fields are not editable yet. */
    val loading: Boolean = false,
    /** An attach, send or close is running. ⚠ Not set by the background save: typing never waits for it. */
    val busy: Boolean = false,
    val done: ComposeDone? = null,
    val problem: MailProblem? = null,
)

/** How the composer ended. */
enum class ComposeDone {
    SENT,
    SAVED,
    DISCARDED,

    /** The draft to continue is not there, or could not be read. Nothing was written. */
    MISSING,

    /**
     * The draft is there, but its whole body is not on this device yet (it reaches the content
     * plane when the writing device's composer closes, or at its next mail sync). Nothing was
     * written.
     */
    BODY_NOT_HERE,

    /**
     * The draft's body is HTML, which the composer cannot edit: it edits plain text, so its first
     * save would write the text reading of the body over the markup. Nothing was written.
     */
    FORMATTED,
}

/**
 * Writing a message: a new one, a reply, or an existing draft.
 *
 * ⚠ Nothing is written until there is something to keep: a composer opened and closed leaves no
 * draft. From the first change on, what is written is saved [autosaveDelayMs] after the last one,
 * so closing the window, or the app dying, loses at most that much. Attaching a file saves first,
 * because an attachment belongs to a draft that exists.
 *
 * ⚠⚠ A draft is one row that every device of the user can edit, and the merge takes a draft's
 * content whole from one of them. So while nothing here is unsaved, the fields follow the stored
 * row ([follow]): a composer left open would otherwise show, and on *Send* seem to send, text
 * another device has since replaced. Unsaved typing is never replaced; its next save is this
 * device's version.
 */
class ComposeViewModel(
    private val repository: MailRepository,
    /** An existing draft to continue, or `null`. */
    draftId: String? = null,
    /** What a new message answers, or `null`. Ignored with [draftId]. */
    private val reply: MailReply? = null,
    private val autosaveDelayMs: Long = 1_500,
    /**
     * Where the last save runs once this view model is cleared, since [viewModelScope] is
     * cancelled by then. It outlives the composer on purpose; it runs one save and ends.
     */
    private val flushScope: CoroutineScope = CoroutineScope(SupervisorJob()),
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        ComposeUiState(
            loading = draftId != null,
            recipients = if (draftId == null) reply?.recipients.orEmpty() else emptyList(),
            subject = if (draftId == null) reply?.subject.orEmpty() else "",
            from = if (draftId == null) reply?.fromAccountId else null,
        )
    )
    val uiState: StateFlow<ComposeUiState> = _uiState.asStateFlow()

    /** ⚠ One id for the life of this composer, whatever a save's outcome. */
    /** The draft this composer writes. */
    val messageId: String = draftId ?: repository.newDraftId()

    /** Whether a row exists under [messageId]: it was opened from one, or a save went through. */
    private var written = draftId != null

    /** What the last successful save wrote, so an unchanged draft is not written again. */
    private var saved: Content? = null

    /** One write at a time: an attach must not run between a save's read of the fields and its write. */
    private val writes = Mutex()
    private var autosave: Job? = null

    private data class Content(val recipients: List<String>, val subject: String, val body: String, val from: String? = null)

    /** Every account as last read, so a draft's sender is found by its address; `null` until read. */
    private val accounts = MutableStateFlow<List<MailAccountInfo>?>(null)

    init {
        viewModelScope.launch { repository.contacts().collect { contacts -> _uiState.update { it.copy(contacts = contacts) } } }
        viewModelScope.launch {
            repository.accounts().collect { all ->
                accounts.value = all
                _uiState.update { state -> state.copy(senders = all.filter { it.sending != null }.sortedBy { it.address.lowercase() }) }
            }
        }
        viewModelScope.launch {
            // ⚠ Its own row only (`messageId equalTo`), never the whole mailbox
            // (`mail-mailbox-thread-index.md` §5.4).
            repository.watchMessage(messageId)
                .distinctUntilChanged()
                .collect { listed -> follow(listed != null) }
        }
        if (draftId != null) {
            viewModelScope.launch {
                val draft = repository.message(draftId)
                if (draft == null || !draft.summary.draft) {
                    // ⚠⚠ Never shown as an empty composer: its next save would write the blanks
                    // over a draft that merely failed to load, or recreate one deleted elsewhere.
                    _uiState.update { it.copy(loading = false, done = ComposeDone.MISSING) }
                    return@launch
                }
                // ⚠⚠ Before the body is read as text: the composer shows and saves plain text only.
                if (draft.bodyFormat == MailBodyFormat.HTML) {
                    _uiState.update { it.copy(loading = false, done = ComposeDone.FORMATTED) }
                    return@launch
                }
                if (!draft.wholeBody) {
                    _uiState.update { it.copy(loading = false, done = ComposeDone.BODY_NOT_HERE) }
                    return@launch
                }
                val content = resolved(draft)
                saved = content
                _uiState.update {
                    it.copy(
                        loading = false,
                        recipients = content.recipients,
                        from = content.from,
                        subject = content.subject,
                        body = content.body,
                        attachments = draft.attachments,
                    )
                }
            }
        }
    }

    fun addRecipient(fingerprint: String) = edit {
        if (fingerprint in it.recipients) it else it.copy(recipients = it.recipients + fingerprint, problem = null)
    }

    /** Adds an internet address as a recipient, for mail from an account. False if it is no address. */
    fun addAddress(address: String): Boolean {
        val trimmed = address.trim()
        if (!MailAccountSetups.isAddress(trimmed)) return false
        edit { if (it.recipients.any { r -> r.equals(trimmed, ignoreCase = true) }) it else it.copy(recipients = it.recipients + trimmed, problem = null) }
        return true
    }

    fun removeRecipient(fingerprint: String) = edit { it.copy(recipients = it.recipients - fingerprint) }

    /** Sends from [accountId], or as Tenshu mail for `null`. */
    fun setFrom(accountId: String?) = edit { it.copy(from = accountId, problem = null) }

    fun setSubject(subject: String) = edit { it.copy(subject = subject) }

    fun setBody(body: String) = edit { it.copy(body = body) }

    fun attach(fileName: String, mimeType: String, bytes: ByteArray) = write {
        val problem = save()
        if (problem != null) return@write problem
        val added = repository.addAttachment(messageId, fileName, mimeType, bytes)
        if (added is MailResult.Failure) return@write MailProblem.of(MailAction.ATTACH, added)
        reloadAttachments()
        null
    }

    fun removeAttachment(attachmentId: String) = write {
        val removed = repository.removeAttachment(messageId, attachmentId)
        if (removed is MailResult.Failure) return@write MailProblem.of(MailAction.REMOVE_ATTACHMENT, removed)
        reloadAttachments()
        null
    }

    /** The UI could not read the file the user chose. */
    fun onAttachFileFailed() = _uiState.update { it.copy(problem = MailProblem.FileFailed(MailAction.ATTACH)) }

    /**
     * Queue the message. ⚠ [ComposeDone.SENT] means queued: delivering it is the exchange the
     * screen starts next, which outlives this composer.
     */
    fun send() = write {
        val state = _uiState.value
        if (state.recipients.isEmpty()) return@write MailProblem.NoRecipient
        // Tenshu mail goes to contacts, an account's to addresses: never one sent as the other.
        if (state.recipients.any { ('@' in it) != (state.from != null) }) return@write MailProblem.RecipientsDoNotFitSender
        val problem = save()
        if (problem != null) return@write problem
        when (val sent = repository.send(messageId)) {
            is MailResult.Failure -> MailProblem.of(MailAction.SEND, sent)
            is MailResult.Success -> {
                _uiState.update { it.copy(done = ComposeDone.SENT) }
                null
            }
        }
    }

    /** Close, keeping what was written as a draft. An untouched new message leaves nothing. */
    fun close() = write {
        val problem = if (untouched()) null else save()
        if (problem == null) _uiState.update { it.copy(done = ComposeDone.SAVED) }
        problem
    }

    /** Close and delete the draft, if one was ever written. */
    fun discard() = write {
        if (written) {
            val deleted = repository.delete(listOf(messageId))
            if (deleted is MailResult.Failure) return@write MailProblem.of(MailAction.DELETE, deleted)
        }
        _uiState.update { it.copy(done = ComposeDone.DISCARDED) }
        null
    }

    fun dismissProblem() = _uiState.update { it.copy(problem = null) }

    /**
     * The composer went away without a close: its screen was finished or recreated. The pending
     * autosave was cancelled with [viewModelScope], so what it would have written is saved here.
     */
    override fun onCleared() {
        val state = _uiState.value
        if (state.done != null || state.loading || untouched()) return
        if (written && content() == saved) return
        flushScope.launch { writes.withLock { save() } }
    }

    private fun content(): Content = _uiState.value.let { Content(it.recipients, it.subject, it.body, it.from) }

    /**
     * What a stored draft holds, as this composer keeps it. ⚠⚠ A draft from an account waits for the
     * accounts to be read: read as from nobody, its next save would make it Tenshu mail.
     */
    private suspend fun resolved(draft: MailMessageDetail): Content {
        val sender = draft.summary.sender?.address.orEmpty()
        val known = if (sender.isEmpty()) emptyList() else accounts.filterNotNull().first()
        return Content(
            recipients = draft.summary.recipients.map { person -> person.fingerprint.ifEmpty { person.address } }.filter { it.isNotEmpty() },
            subject = draft.summary.subject,
            body = draft.body,
            from = if (sender.isEmpty()) null else known.firstOrNull { it.address.equals(sender, ignoreCase = true) }?.accountId,
        )
    }

    /** A new message nobody has changed: there is nothing to keep. */
    private fun untouched(): Boolean =
        !written && content() == Content(reply?.recipients.orEmpty(), reply?.subject.orEmpty(), "", reply?.fromAccountId)

    private fun edit(change: (ComposeUiState) -> ComposeUiState) {
        if (_uiState.value.loading || _uiState.value.done != null) return
        _uiState.update(change)
        autosave?.cancel()
        autosave = viewModelScope.launch {
            delay(autosaveDelayMs)
            // ⚠ A background save reports nothing: the explicit close, attach or send that
            // follows runs the same save and is where a failure is shown.
            writes.withLock { if (_uiState.value.done == null && !untouched()) save() }
        }
    }

    /** Writes the fields if they differ from what was last written. Call under [writes]. */
    private suspend fun save(): MailProblem? {
        val content = content()
        if (written && content == saved) return null
        return when (
            val result = repository.saveDraft(
                messageId, content.recipients, content.subject, content.body, reply?.threadId,
                fromAccountId = content.from,
                replyToMessageId = reply?.replyToMessageId,
            )
        ) {
            is MailResult.Failure -> MailProblem.of(MailAction.SAVE_DRAFT, result)
            is MailResult.Success -> {
                written = true
                saved = content
                null
            }
        }
    }

    /**
     * The stored row changed, or left the listing. Takes it over if nothing here is unsaved.
     *
     * @param listed whether the listing still has the row. ⚠ Only that tells a draft that is gone
     *   from one that could not be read just now: [MailRepository.message] is `null` for both.
     */
    private suspend fun follow(listed: Boolean) = writes.withLock {
        val state = _uiState.value
        if (!written || state.loading || state.done != null) return@withLock
        // ⚠ Unsaved typing wins: its save is what this device contributes to the merge.
        if (content() != saved) return@withLock
        val stored = repository.message(messageId)
        if (stored == null) {
            if (!listed) _uiState.update { it.copy(done = ComposeDone.MISSING) }
            return@withLock
        }
        // Sent or discarded on another device: there is no draft left to write to.
        if (!stored.summary.draft) {
            _uiState.update { it.copy(done = ComposeDone.MISSING) }
            return@withLock
        }
        // Another device wrote a body this one cannot read yet: keep what is shown, which is saved.
        if (!stored.wholeBody) return@withLock
        val content = resolved(stored)
        // ⚠⚠ Checked again, on the state being replaced: `edit` does not wait for [writes], so the
        // user may have typed while the row was being read. Their text stays, and `saved` with it,
        // so the next save still writes it.
        val before = saved
        _uiState.update {
            if (Content(it.recipients, it.subject, it.body, it.from) != before) {
                it
            } else {
                saved = content
                it.copy(recipients = content.recipients, subject = content.subject, body = content.body, from = content.from, attachments = stored.attachments)
            }
        }
    }

    private suspend fun reloadAttachments() {
        val attachments = repository.message(messageId)?.attachments ?: return
        _uiState.update { it.copy(attachments = attachments) }
    }

    /** Runs [op] alone, with `busy` set around it; what it returns is the problem to show. */
    private fun write(op: suspend () -> MailProblem?) {
        viewModelScope.launch {
            writes.withLock {
                if (_uiState.value.done != null || _uiState.value.loading) return@withLock
                autosave?.cancel()
                _uiState.update { it.copy(busy = true, problem = null) }
                val problem = op()
                _uiState.update { it.copy(busy = false, problem = problem) }
            }
        }
    }
}
