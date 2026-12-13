package app.tenshu.mail.ui

import app.tenshu.mail.data.MailRepository
import app.tenshu.mail.data.MailSyncSummary
import app.tenshu.mail.model.MailContactOption
import app.tenshu.mail.model.MailLabelInfo
import app.tenshu.mail.model.MailMessageDetail
import app.tenshu.mail.model.MailMessageSummary
import app.tenshu.mail.model.MailPerson
import app.tenshu.mail.model.MailResult
import app.tenshu.mail.model.MailSearchEntry
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import org.tenshu.mail.MailFolder

/** A mailbox in memory, for tests of the panes. It keeps what the screens write, and nothing else. */
class FakeMailRepository(
    initial: List<MailMessageDetail> = emptyList(),
    labels: List<MailLabelInfo> = emptyList(),
) : MailRepository {

    val stored = MutableStateFlow(initial)
    val storedLabels = MutableStateFlow(labels)
    private var minted = 0

    override fun labels(): Flow<List<MailLabelInfo>> = storedLabels

    override fun newLabelId(): String = "label-${++minted}"

    override suspend fun createLabel(labelId: String, kind: String, name: String, color: String, parentId: String?): MailResult<Unit> {
        storedLabels.update { it + MailLabelInfo(labelId, kind, parentId.orEmpty(), name, color, notify = true, order = (it.size + 1) * 1_000L) }
        return MailResult.Success(Unit)
    }

    override suspend fun updateLabel(labelId: String, name: String, color: String, notify: Boolean): MailResult<Unit> {
        storedLabels.update { all -> all.map { if (it.labelId == labelId) it.copy(name = name, color = color, notify = notify) else it } }
        return MailResult.Success(Unit)
    }

    override suspend fun deleteLabel(labelId: String): MailResult<Unit> {
        storedLabels.update { all -> all.filterNot { it.labelId == labelId } }
        return change(stored.value.map { it.summary.messageId }) { it.copy(labels = it.labels - labelId) }
    }

    /** Every [reorderLabel] asked for: the label, and the one it now stands before. */
    val reorders = mutableListOf<Pair<String, String?>>()

    override suspend fun reorderLabel(labelId: String, beforeLabelId: String?): MailResult<Unit> {
        reorders += labelId to beforeLabelId
        return MailResult.Success(Unit)
    }

    override suspend fun applyLabel(messageIds: List<String>, labelId: String) = change(messageIds) { it.copy(labels = it.labels + labelId) }

    override suspend fun removeLabel(messageIds: List<String>, labelId: String) = change(messageIds) { it.copy(labels = it.labels - labelId) }

    override fun messages(): Flow<List<MailMessageSummary>> = stored.map { all -> all.map { it.summary } }

    override fun searchable(): Flow<List<MailSearchEntry>> = stored.map { all -> all.map { MailSearchEntry(it.summary, it.body) } }

    override fun thread(threadId: String): Flow<List<MailMessageDetail>> =
        stored.map { all -> all.filter { it.summary.threadId == threadId }.sortedBy { it.summary.atEpochMs } }

    override fun contacts(): Flow<List<MailContactOption>> = MutableStateFlow(listOf(MailContactOption("fp-ana", "Ana")))

    override suspend fun message(messageId: String): MailMessageDetail? = stored.value.firstOrNull { it.summary.messageId == messageId }

    override fun newDraftId(): String = "draft-${++minted}"

    override suspend fun saveDraft(
        messageId: String,
        recipientFingerprints: List<String>,
        subject: String,
        body: String,
        threadId: String?,
    ): MailResult<Unit> {
        val draft = message(
            id = messageId, thread = threadId ?: messageId, folder = MailFolder.DRAFTS, own = true, subject = subject, body = body,
            recipients = recipientFingerprints.map { MailPerson(it, "", "") },
        )
        stored.update { all -> all.filterNot { it.summary.messageId == messageId } + draft }
        return MailResult.Success(Unit)
    }

    override suspend fun send(messageId: String) = change(listOf(messageId)) { it.copy(folder = MailFolder.SENT, draft = false) }

    override suspend fun move(messageIds: List<String>, folder: String) = change(messageIds) { it.copy(folder = folder) }

    override suspend fun setRead(messageIds: List<String>, read: Boolean) = change(messageIds) { it.copy(read = read) }

    override suspend fun delete(messageIds: List<String>): MailResult<Unit> {
        stored.update { all -> all.filterNot { it.summary.messageId in messageIds } }
        return MailResult.Success(Unit)
    }

    override suspend fun addAttachment(messageId: String, fileName: String, mimeType: String, bytes: ByteArray) = MailResult.Success(Unit)

    override suspend fun removeAttachment(messageId: String, attachmentId: String) = MailResult.Success(Unit)

    /** Every message [importMessage] was given, in order. */
    val imported = mutableListOf<ByteArray>()

    /** The user's own addresses, as [setOwnAddress] keeps them; each import's list in [importedOwn]. */
    val own = kotlinx.coroutines.flow.MutableStateFlow<Set<String>>(emptySet())
    val importedOwn = mutableListOf<Set<String>>()
    override fun ownAddresses(): Flow<Set<String>> = own
    var ownReadFails = false
    var ownWriteFails = false
    override suspend fun readOwnAddresses(): Set<String>? = own.value.takeUnless { ownReadFails }
    override suspend fun setOwnAddress(address: String, own: Boolean): Boolean {
        if (ownWriteFails) return false
        val a = org.tenshu.mail.MailOwnAddresses.normalize(address) ?: return false
        this.own.value = if (own) this.own.value + a else this.own.value - a
        return true
    }

    override suspend fun importMessage(bytes: ByteArray, ownAddresses: Set<String>, gmailLabels: Boolean, thunderbirdFlags: Int?): MailResult<Boolean> {
        importedOwn += ownAddresses
        imported += bytes
        return MailResult.Success(true)
    }

    /** Every draft [publishDraft] was asked to publish, in order. */
    val published = mutableListOf<String>()

    override suspend fun publishDraft(messageId: String) {
        published += messageId
    }

    /** What [setImagesAlwaysFrom] stored, as [imagesAlwaysFrom] reads it back. */
    val alwaysFrom = MutableStateFlow<Set<String>>(emptySet())

    override fun imagesAlwaysFrom(): Flow<Set<String>> = alwaysFrom

    /** When set, [setImagesAlwaysFrom] stores nothing and says so. */
    var failImagesAlwaysFrom = false

    override suspend fun setImagesAlwaysFrom(fingerprint: String, always: Boolean): Boolean {
        if (failImagesAlwaysFrom) return false
        alwaysFrom.value = if (always) alwaysFrom.value + fingerprint else alwaysFrom.value - fingerprint
        return true
    }

    /** Bytes [attachmentData] answers with, by attachment or body piece id; any other is not here. */
    val pieces = HashMap<String, ByteArray>()

    override suspend fun attachmentData(attachmentId: String): MailResult<ByteArray?> = MailResult.Success(pieces[attachmentId])

    override suspend fun sync() = MailResult.Success(MailSyncSummary(received = 0, delivered = 0, failed = 0, pending = 0, sendOutcome = "complete", collectOutcome = "complete"))

    private fun change(ids: List<String>, change: (MailMessageSummary) -> MailMessageSummary): MailResult<Unit> {
        stored.update { all -> all.map { if (it.summary.messageId in ids) it.copy(summary = change(it.summary)) else it } }
        return MailResult.Success(Unit)
    }

    companion object {
        fun message(
            id: String,
            thread: String,
            folder: String,
            own: Boolean = false,
            subject: String = "Subject of $thread",
            body: String = "Body of $id",
            read: Boolean = true,
            at: Long = 1_000,
            recipients: List<MailPerson> = emptyList(),
            labels: Set<String> = emptySet(),
        ) = MailMessageDetail(
            summary = MailMessageSummary(
                messageId = id, threadId = thread, own = own,
                sender = if (own) null else MailPerson("fp-ana", "", "Ana"),
                recipients = recipients, subject = subject, preview = body.take(40), atEpochMs = at,
                folder = folder, read = read, draft = folder == MailFolder.DRAFTS, attachmentCount = 0, labels = labels,
            ),
            body = body,
            attachments = emptyList(),
            outbox = emptyMap(),
        )
    }
}
