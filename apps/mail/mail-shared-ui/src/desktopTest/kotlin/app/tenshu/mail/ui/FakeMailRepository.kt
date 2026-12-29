package app.tenshu.mail.ui

import app.tenshu.mail.data.MailRepository
import app.tenshu.mail.data.MailSyncSummary
import app.tenshu.mail.model.MailContactOption
import app.tenshu.mail.model.MailLabelInfo
import app.tenshu.mail.model.MailMessageDetail
import app.tenshu.mail.model.MailMessageSummary
import app.tenshu.mail.model.MailPerson
import app.tenshu.mail.model.MailResult
import app.tenshu.mail.model.AccountAnswer
import app.tenshu.mail.model.MailAccountInfo
import app.tenshu.mail.model.MailAccountSetup
import app.tenshu.mail.model.MailSendingSetup
import app.tenshu.mail.model.MailSearchEntry
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.PagingSource
import androidx.paging.PagingState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flatMapLatest
import app.tenshu.mail.model.MailConversation
import app.tenshu.mail.model.MailThreads
import app.tenshu.mail.model.MailIndexState
import app.tenshu.mail.model.MailViewTotal
import kotlinx.coroutines.flow.Flow
import kotlin.coroutines.CoroutineContext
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

    /**
     * The rows by the app's own rules, through a real `Pager` per change, as the real read does.
     * ⚠ Not `PagingData.from(…)`: a static page reports no load state, so `LazyPagingItems` keeps
     * its first `Loading` and an empty folder never reads as empty.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    override fun conversationsPaged(folder: String, label: String?, readContext: CoroutineContext): Flow<PagingData<MailConversation>> =
        messages().flatMapLatest { all ->
            val rows = if (label != null) MailThreads.labelConversations(all, label) else MailThreads.conversations(all, folder)
            Pager(PagingConfig(pageSize = 20, initialLoadSize = 20, enablePlaceholders = false)) { ListSource(rows) }.flow
        }

    /** One list, paged by position. */
    private class ListSource(private val rows: List<MailConversation>) : PagingSource<Int, MailConversation>() {
        override suspend fun load(params: LoadParams<Int>): LoadResult<Int, MailConversation> {
            val from = params.key ?: 0
            val to = (from + params.loadSize).coerceAtMost(rows.size)
            return LoadResult.Page(rows.subList(from, to), prevKey = null, nextKey = to.takeIf { it < rows.size })
        }

        override fun getRefreshKey(state: PagingState<Int, MailConversation>): Int? = null
    }

    /** The thread index's state: built unless a test says the build is under way or has stopped. */
    val indexState = MutableStateFlow<MailIndexState?>(MailIndexState(generation = 1L, leaseUntilEpochMs = 0L))

    override fun threadIndexState(): Flow<MailIndexState?> = indexState

    /** What the thread index would count, worked out over every message. */
    override fun viewTotals(): Flow<List<MailViewTotal>> = messages().map { all ->
        val folders = all.map { it.folder }.distinct().map { folder ->
            MailViewTotal(label = false, viewId = folder, unread = all.count { it.folder == folder && !it.read }, rows = MailThreads.conversations(all, folder).size)
        }
        val labels = all.flatMap { it.labels }.distinct().map { label ->
            MailViewTotal(
                label = true, viewId = label,
                unread = MailActions.unreadInView(all, MailView.Label(label)).size,
                rows = MailThreads.labelConversations(all, label).size,
            )
        }
        (folders + labels).filter { it.rows > 0 }
    }

    override suspend fun threadMessages(threadId: String): List<MailMessageSummary>? =
        stored.value.map { it.summary }.filter { it.threadId == threadId }.sortedBy { it.atEpochMs }

    override suspend fun unreadInView(folder: String, label: String?): List<String>? =
        MailActions.unreadInView(stored.value.map { it.summary }, label?.let(MailView::Label) ?: MailView.Folder(folder)).map { it.messageId }

    override fun watchMessage(messageId: String): Flow<MailMessageSummary?> =
        stored.map { all -> all.firstOrNull { it.summary.messageId == messageId }?.summary }

    override fun searchable(): Flow<List<MailSearchEntry>> = stored.map { all -> all.map { MailSearchEntry(it.summary, it.body) } }

    override fun thread(threadId: String): Flow<List<MailMessageDetail>> =
        stored.map { all -> all.filter { it.summary.threadId == threadId }.sortedBy { it.summary.atEpochMs } }

    override fun contacts(): Flow<List<MailContactOption>> = MutableStateFlow(listOf(MailContactOption("fp-ana", "Ana")))

    override suspend fun message(messageId: String): MailMessageDetail? = stored.value.firstOrNull { it.summary.messageId == messageId }

    override fun newDraftId(): String = "draft-${++minted}"

    override suspend fun saveDraft(
        messageId: String,
        recipients: List<String>,
        subject: String,
        body: String,
        threadId: String?,
        fromAccountId: String?,
        replyToMessageId: String?,
    ): MailResult<Unit> {
        draftsFrom[messageId] = fromAccountId
        val draft = message(
            id = messageId, thread = threadId ?: messageId, folder = MailFolder.DRAFTS, own = true, subject = subject, body = body,
            recipients = recipients.map { if ('@' in it) MailPerson("", it, "") else MailPerson(it, "", "") },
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

    /** The addresses [registerAddress] registered; each call's address in [registerCalls]. */
    val receiving = kotlinx.coroutines.flow.MutableStateFlow<Set<String>>(emptySet())
    val registerCalls = mutableListOf<String>()
    /** What [registerAddress] answers. */
    var registration: app.tenshu.mail.model.AddressRegistration = app.tenshu.mail.model.AddressRegistration.REGISTERED
    override fun receivingAddresses(): Flow<Set<String>> = receiving
    override suspend fun registerAddress(address: String): app.tenshu.mail.model.AddressAnswer {
        registerCalls += address
        if (registration == app.tenshu.mail.model.AddressRegistration.REGISTERED) receiving.value = receiving.value + address.lowercase()
        return app.tenshu.mail.model.AddressAnswer(registration, "meb@tenshu.me".takeIf { registration == app.tenshu.mail.model.AddressRegistration.LIMIT })
    }

    val releaseCalls = mutableListOf<String>()
    /** How many times [rotateInboxKey] was called. */
    var rotateCalls = 0
    override suspend fun rotateInboxKey(): app.tenshu.mail.model.AddressRegistration {
        rotateCalls++
        return app.tenshu.mail.model.AddressRegistration.ROTATED
    }

    override suspend fun releaseAddress(address: String): app.tenshu.mail.model.AddressRegistration {
        releaseCalls += address
        receiving.value = receiving.value - address.lowercase()
        return app.tenshu.mail.model.AddressRegistration.RELEASED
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

    /** What [sync] answers. */
    var syncSummary = MailSyncSummary(received = 0, delivered = 0, failed = 0, pending = 0, sendOutcome = "complete", collectOutcome = "complete")
    override suspend fun sync() = MailResult.Success(syncSummary)

    val storedAccounts = MutableStateFlow<List<MailAccountInfo>>(emptyList())

    /** How [addAccount] answers; [AccountAnswer.ADDED] also lists the account. */
    var accountAnswer: AccountAnswer = AccountAnswer.ADDED

    /** What Control finds, by domain; and every address it was asked about. */
    val discoveries = mutableMapOf<String, app.tenshu.mail.model.MailDiscovery>()
    val discoveryAsks = mutableListOf<String>()

    override suspend fun discoverServers(address: String): app.tenshu.mail.model.MailDiscovery? {
        discoveryAsks += address
        return discoveries[address.substringAfterLast('@').lowercase()]
    }

    /** Every [addAccount] asked for, with the password it was given. */
    val accountAdds = mutableListOf<Pair<MailAccountSetup, String>>()

    var mirrors = 0

    override fun accounts(): Flow<List<MailAccountInfo>> = storedAccounts

    override suspend fun addAccount(setup: MailAccountSetup, password: String): AccountAnswer {
        accountAdds += setup to password
        if (accountAnswer == AccountAnswer.ADDED) {
            storedAccounts.update { it + MailAccountInfo("a${it.size}", setup.address, setup.host, setup.port, setup.security, setup.username, setup.sending) }
        }
        return accountAnswer
    }

    /** The account each saved draft goes from, by its id. */
    val draftsFrom = mutableMapOf<String, String?>()

    override suspend fun setAccountSending(accountId: String, sending: MailSendingSetup): AccountAnswer {
        storedAccounts.update { all -> all.map { if (it.accountId == accountId) it.copy(sending = sending) else it } }
        return AccountAnswer.ADDED
    }

    override suspend fun removeAccount(accountId: String): MailResult<Unit> {
        storedAccounts.update { all -> all.filterNot { it.accountId == accountId } }
        return MailResult.Success(Unit)
    }

    override suspend fun mirrorAccounts(): MailResult<Unit> {
        mirrors++
        return MailResult.Success(Unit)
    }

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
