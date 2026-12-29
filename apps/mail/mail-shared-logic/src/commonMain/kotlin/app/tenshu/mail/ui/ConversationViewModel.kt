package app.tenshu.mail.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.tenshu.mail.model.MailAccountInfo
import app.tenshu.mail.data.MailRepository
import app.tenshu.mail.model.MailLabelInfo
import app.tenshu.mail.model.MailMessageDetail
import app.tenshu.mail.model.MailPerson
import app.tenshu.mail.model.MailResult
import app.tenshu.mail.model.MailThreads
import app.tenshu.mail.model.readableBody
import app.tenshu.mail.model.readableDocument
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.tenshu.mail.MailDocument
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
    /**
     * The contacts whose remote images load without asking, by fingerprint. ⚠ Empty until read,
     * and empty if the read fails: an unknown answer never loads an image.
     */
    val imagesAlwaysFrom: Set<String> = emptySet(),
    /** The user's own internet addresses, lower-cased: empty until read. */
    val ownAddresses: Set<String> = emptySet(),
) {
    /**
     * Who the header names: everyone in [messages], newest first, without the user, by the list's
     * rule ([MailThreads.people], [MailThreads.withoutUser]). Empty when the user is alone in it.
     * ⚠ Only the header: each message's own From and To lines name everyone.
     */
    val people: List<MailPerson> get() = MailThreads.withoutUser(MailThreads.people(messages.map { it.summary }), ownAddresses)

    /** Starred if any message here is. */
    val starred: Boolean get() = messages.any { MailLabel.STARRED in it.summary.labels }
}

/**
 * What a reply starts from.
 * @param recipients contacts by fingerprint, or internet addresses (with `@`).
 * @param fromAccountId the account the answered mail came to or went from, which the reply goes
 *   from (§3.11 *Sending from an account*); `null` for Tenshu mail.
 * @param replyToMessageId the message answered, whose headers the reply threads by.
 */
data class MailReply(
    val threadId: String,
    val recipients: List<String>,
    val subject: String,
    val fromAccountId: String? = null,
    val replyToMessageId: String? = null,
)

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

    /** The contacts whose images load without asking, as last read: what a failed change goes back to. */
    private var imagesAlwaysFromRead: Set<String> = emptySet()
    val uiState: StateFlow<ConversationUiState> = _uiState.asStateFlow()

    /** Messages this screen has already marked read, so "mark unread" is not undone by the next emission. */
    private val markedRead = HashSet<String>()

    /**
     * Full bodies read so far, by `MailMessageDetail.fullBodyId`. A body piece's id names one
     * version of the content, so an entry never goes stale.
     */
    private val fullBodies = HashMap<String, ReadBody>()

    /** Full bodies being read now, so a re-emission does not read one twice. */
    private val reading = HashSet<String>()

    /** Full bodies a read has come back without, so their start is shown as a start. */
    private val notHere = HashSet<String>()

    /**
     * Whether any answer has shown a message here. ⚠ Only then is an empty answer "gone": the
     * repository lists the label entries as empty until Control answers (`quiet()` in
     * `TenshuMailRepository.placing`), so a label view's first answer can count nothing for a
     * conversation that is in it.
     */
    private var shown = false

    /** The accounts that can send, as last read: a reply to their mail goes from them. */
    private var senders: List<MailAccountInfo> = emptyList()

    init {
        viewModelScope.launch { repository.accounts().collect { all -> senders = all.filter { it.sending != null } } }
        viewModelScope.launch { repository.labels().collect { labels -> _uiState.update { it.copy(labels = labels) } } }
        viewModelScope.launch { repository.ownAddresses().collect { own -> _uiState.update { it.copy(ownAddresses = own) } } }
        viewModelScope.launch {
            repository.imagesAlwaysFrom().collect { senders ->
                imagesAlwaysFromRead = senders
                _uiState.update { it.copy(imagesAlwaysFrom = senders) }
            }
        }
        viewModelScope.launch {
            repository.thread(threadId).collect { thread ->
                val counted = MailActions.rowMessages(thread.map { it.summary }, threadId, view).map { it.messageId }.toSet()
                val messages = thread.filter { it.summary.messageId in counted }.map(::withFullBody)
                shown = shown || messages.isNotEmpty()
                _uiState.update {
                    it.copy(
                        // The conversation is named by its first message, as every mail client does.
                        subject = messages.firstOrNull()?.summary?.subject ?: it.subject,
                        messages = messages,
                        loading = !shown,
                        gone = it.gone || (shown && messages.isEmpty()),
                    )
                }
                // After the update, so a read that landed before this block ended would fill these
                // messages. Not reachable today: a nested launch waits for this block on Main.
                messages.filter { it.fullBodyId != null && it.fullBodyId !in fullBodies }
                    .forEach { readFullBody(it.fullBodyId!!, it.bodyFormat) }
                // Opening a conversation reads what is in this view, and only that.
                val inView = MailActions.viewMessages(messages.map { it.summary }, threadId, view).map { it.messageId }.toSet()
                val unread = messages.filter { !it.summary.read && it.summary.messageId in inView && markedRead.add(it.summary.messageId) }
                if (unread.isNotEmpty()) repository.setRead(unread.map { it.summary.messageId }, true)
            }
        }
    }

    /**
     * [message] with its whole body once it has been read; until then the row's start of it, with
     * `wholeBody = false` once a read has come back without the rest, so the screen says it is a
     * start. A body still being read for the first time is not marked: it is usually on this device.
     */
    private fun withFullBody(message: MailMessageDetail): MailMessageDetail {
        val bodyId = message.fullBodyId ?: return message.copy(wholeBody = true)
        val full = fullBodies[bodyId] ?: return message.copy(wholeBody = bodyId !in notHere)
        return message.copy(body = full.text, document = full.document, wholeBody = true)
    }

    /**
     * Reads one full body, from this device or the content plane, and shows it. While it is not
     * there, or the read fails (Control unreachable, the piece's row not synced yet), the row's start
     * stays on screen and the body is read again, sooner at first, then once every
     * [MAX_BODY_RETRY_MS], for as long as this conversation is open and still shows it.
     *
     * ⚠⚠ Nothing else would read it again: the writing device publishing the body changes no row
     * here, so the thread does not emit when it arrives.
     */
    private fun readFullBody(bodyId: String, format: String) {
        if (!reading.add(bodyId)) return
        viewModelScope.launch {
            var wait = FIRST_BODY_RETRY_MS
            while (true) {
                val bytes = (repository.attachmentData(bodyId) as? MailResult.Success)?.value
                if (bytes != null) {
                    fullBodies[bodyId] = ReadBody(readableBody(format, bytes), readableDocument(format, bytes))
                    _uiState.update { state -> state.copy(messages = state.messages.map(::withFullBody)) }
                    break
                }
                if (notHere.add(bodyId)) _uiState.update { state -> state.copy(messages = state.messages.map(::withFullBody)) }
                delay(wait)
                wait = minOf(wait * 2, MAX_BODY_RETRY_MS)
                // A new version of the content names another piece; a message gone names none.
                if (_uiState.value.messages.none { it.fullBodyId == bodyId }) break
            }
            reading -= bodyId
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
     * "Report spam": the received mail here goes to Spam, read, as the edge files what it suspects
     * (§3.10 *Spam and sender trust*). ⚠ Nothing leaves the device: the decision D5 is that the
     * filter learns nothing from it, since telling the edge would hand it the message again. The
     * user's own messages stay where they are.
     */
    fun reportSpam() = act(MailAction.MOVE) {
        val received = inView().filter { !it.summary.own }.map { it.summary.messageId }
        if (received.isEmpty()) return@act MailResult.Success(Unit)
        // Read first: a failed move then leaves read mail in the Inbox, where it can be tried again.
        val read = repository.setRead(received, true)
        if (read is MailResult.Failure) read else repository.move(received, MailFolder.SPAM)
    }

    /**
     * Out of Trash, Spam or Archive, back to where each message belongs: received mail to the Inbox,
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
     * The bytes of a part the body draws (`cid:`), or `null`. ⚠ Quietly: a part not on this device
     * yet stays a placeholder, which says so itself; it is not a problem the user must dismiss.
     */
    suspend fun inlineImageData(attachmentId: String): ByteArray? =
        (repository.attachmentData(attachmentId) as? MailResult.Success)?.value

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
        val answered = received ?: newest
        // Mail at an account: it came to the account's address, or went from it.
        val parties = (listOfNotNull(answered.summary.sender) + answered.summary.recipients).map { it.address.lowercase() }.toSet()
        val account = senders.firstOrNull { it.address.lowercase() in parties }
        val recipients = (received?.summary?.sender?.let(::listOf) ?: newest.summary.recipients)
            .map { if (account != null) it.address else it.fingerprint }
            .filter { it.isNotEmpty() && (account == null || !it.equals(account.address, ignoreCase = true)) }
            .distinct()
        if (recipients.isEmpty()) return null
        val subject = _uiState.value.subject
        // "Re:" is the wire convention in every language, so it is not translated.
        return MailReply(
            threadId,
            recipients,
            if (subject.startsWith("Re:", ignoreCase = true)) subject else "Re: $subject",
            fromAccountId = account?.accountId,
            replyToMessageId = answered.summary.messageId.takeIf { account != null },
        )
    }

    fun dismissProblem() = _uiState.update { it.copy(problem = null) }

    /**
     * Whether the remote images of mail from the contact [fingerprint] load without asking. Shown
     * at once, and put back to the list last read if the write did not land.
     *
     * ⚠⚠ Only a contact's key fingerprint is ever stored (`MailPreferences.ImagesAlwaysFrom`):
     * a blank one, which is how an internet sender is told apart, is refused.
     */
    fun setImagesAlwaysFrom(fingerprint: String, always: Boolean) {
        if (fingerprint.isBlank()) return
        val shown = _uiState.value.imagesAlwaysFrom
        if ((fingerprint in shown) == always) return
        _uiState.update { it.copy(imagesAlwaysFrom = if (always) it.imagesAlwaysFrom + fingerprint else it.imagesAlwaysFrom - fingerprint) }
        viewModelScope.launch {
            // A write that did not land changes nothing stored, so no read follows to correct
            // the screen: put back what was last read.
            if (!repository.setImagesAlwaysFrom(fingerprint, always)) {
                _uiState.update { it.copy(imagesAlwaysFrom = imagesAlwaysFromRead) }
            }
        }
    }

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

/** The first wait before a whole body that was not there is read again; each wait doubles. */
private const val FIRST_BODY_RETRY_MS = 5_000L

/** The longest wait between two reads of a whole body that is not there yet. */
private const val MAX_BODY_RETRY_MS = 60_000L

/** A whole body as read: its plain text, and for HTML its document. */
private class ReadBody(val text: String, val document: MailDocument?)
