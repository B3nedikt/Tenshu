package app.tenshu.mail.data

import org.tenshu.mail.accountId
import org.tenshu.mail.sending
import org.tenshu.mail.host
import org.tenshu.mail.port
import org.tenshu.mail.username
import org.tenshu.mail.address
import app.tenshu.mail.model.AccountAnswer
import app.tenshu.mail.model.MailAccountInfo
import app.tenshu.mail.model.MailAccountSetup
import app.tenshu.mail.model.MailSendingSetup
import app.tenshu.mail.model.MailDiscovery
import org.tenshu.mail.AddMailAccount
import org.tenshu.mail.MailAccount
import org.tenshu.mail.addMailAccount
import org.tenshu.mail.discoverMailServers
import org.tenshu.mail.mirrorMailAccounts
import org.tenshu.mail.removeMailAccount
import org.tenshu.mail.SetMailAccountSending
import org.tenshu.mail.setMailAccountSending
import org.tenshu.core.toTString
import org.tenshu.mail.MailOwnAddresses
import org.tenshu.mail.MailThreadIndexState
import org.tenshu.mail.MailView
import org.tenshu.core.collection.list.search
import org.tenshu.core.ifEmptyError
import app.tenshu.mail.model.MailIndexState
import app.tenshu.error.ErrorCopyKey
import app.tenshu.error.errorCopyKey
import app.tenshu.mail.model.SenderCheck
import app.tenshu.mail.model.MailAttachmentInfo
import app.tenshu.mail.model.MailContactOption
import app.tenshu.mail.model.MailMessageDetail
import app.tenshu.mail.model.MailMessageSummary
import app.tenshu.mail.model.MailPerson
import app.tenshu.mail.model.MailResult
import app.tenshu.mail.model.MailSearchEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onStart
import kotlin.random.Random
import org.tenshu.contact.Person
import org.tenshu.contact.TenshuIdentity
import org.tenshu.contact.client.contactService
import org.tenshu.contact.displayName
import org.tenshu.contact.fingerprint
import org.tenshu.contact.personId
import org.tenshu.core.Data
import org.tenshu.core.InvalidParameter
import org.tenshu.core.TResult
import org.tenshu.core.TString
import org.tenshu.core.equalTo
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.filter
import org.tenshu.core.collection.list.fields
import org.tenshu.core.collection.list.flow
import org.tenshu.core.collection.list.getAll
import org.tenshu.core.collection.list.select
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.entity.Entity
import org.tenshu.core.toTByteArray
import org.tenshu.mail.ImportMailMessage
import org.tenshu.mail.MailAttachment
import org.tenshu.mail.MailLabel
import org.tenshu.mail.MailLabelEntry
import org.tenshu.mail.applied
import org.tenshu.mail.applyMailLabel
import org.tenshu.mail.color
import org.tenshu.mail.createMailLabel
import org.tenshu.mail.deleteMailLabel
import org.tenshu.mail.kind
import org.tenshu.mail.labelId
import org.tenshu.mail.name
import org.tenshu.mail.notify
import org.tenshu.mail.order
import org.tenshu.mail.parentId
import org.tenshu.mail.removeMailLabel
import org.tenshu.mail.reorderMailLabel
import org.tenshu.mail.updateMailLabel
import app.tenshu.mail.model.MailLabelInfo
import org.tenshu.mail.MailBodyFormat
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailMessage
import org.tenshu.mail.MailOrigin
import org.tenshu.mail.MailOutboxEntry
import org.tenshu.mail.MailParty
import org.tenshu.mail.addMailAttachment
import org.tenshu.mail.attachmentCount
import org.tenshu.mail.attachmentId
import org.tenshu.mail.body
import org.tenshu.mail.bodyFormat
import org.tenshu.mail.client.mailService
import app.tenshu.mail.model.MailPreferences
import org.tenshu.preference.client.preferenceService
import org.tenshu.preference.client.set
import org.tenshu.preference.client.valueOf
import org.tenshu.mail.contentId
import org.tenshu.mail.deleteMailMessage
import org.tenshu.mail.editedAtEpochMs
import org.tenshu.mail.fileName
import org.tenshu.mail.inlineCid
import org.tenshu.mail.folder
import org.tenshu.mail.getMailAttachmentData
import org.tenshu.mail.kind
import org.tenshu.mail.messageId
import org.tenshu.mail.mimeType
import org.tenshu.mail.moveMailMessage
import org.tenshu.mail.origin
import org.tenshu.mail.partiesEncoded
import org.tenshu.mail.position
import org.tenshu.mail.preview
import org.tenshu.mail.read
import org.tenshu.mail.receivedAtEpochMs
import org.tenshu.mail.MailSecurity
import org.tenshu.mail.recipientFingerprint
import org.tenshu.mail.importMailMessage
import org.tenshu.mail.publishMailDraft
import org.tenshu.mail.removeMailAttachment
import org.tenshu.mail.saveMailDraft
import org.tenshu.mail.sendMailMessage
import org.tenshu.mail.security
import org.tenshu.mail.sentAtEpochMs
import org.tenshu.mail.SetMailMessageRead
import org.tenshu.mail.setMailMessageRead
import org.tenshu.mail.sizeBytes
import org.tenshu.mail.state
import org.tenshu.mail.subject
import org.tenshu.mail.syncMail
import org.tenshu.mail.registerMailAddress
import org.tenshu.mail.releaseMailAddress
import org.tenshu.mail.rotateMailInboxKey
import org.tenshu.mail.RotateMailInboxKey
import org.tenshu.mail.RegisterMailAddress
import org.tenshu.mail.ReleaseMailAddress
import app.tenshu.mail.model.AddressAnswer
import app.tenshu.mail.model.AddressRegistration
import org.tenshu.preference.Preference
import org.tenshu.mail.threadId
import androidx.paging.LoadState
import androidx.paging.LoadStates
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import app.tenshu.mail.model.MailConversation
import app.tenshu.mail.model.MailViewTotal
import app.tenshu.mail.model.MailThreads
import org.tenshu.core.TBoolean
import org.tenshu.core.inRange
import org.tenshu.core.oneOf
import org.tenshu.core.number.TInteger
import org.tenshu.core.collection.list.sortByDescending
import org.tenshu.core.collection.list.thenBy
import org.tenshu.core.paging.keysetPagingSource
import org.tenshu.mail.MailIndexCodec
import org.tenshu.mail.MailListing
import org.tenshu.mail.MailService
import org.tenshu.mail.MailThreadIndex
import org.tenshu.mail.MailViewTotals
import kotlin.coroutines.CoroutineContext
import org.tenshu.mail.unavailable
import app.tenshu.mail.model.readableBody

/**
 * [MailRepository] over the real `:mail-service`, through Control.
 *
 * ## How a read works
 *
 * The messages relation is read whole and narrowed in memory. ⚠ There is no index over folder or
 * thread to push the narrowing into, and a mailbox row without its body is small; the listing
 * therefore never projects `body`, which is the one large field. The thread view does project it,
 * for every message, and keeps one thread: correct at the size a mailbox is today, and the first
 * thing to replace when it is not (a thread index, §3.9 *Owed*). [searchable] projects it too, for
 * device-local search, and is subscribed only while a query stands.
 *
 * ⚠ A read of the messages that fails, or that Control never answers, emits **nothing**: the
 * screen keeps what it showed and the shell's reachability banner explains why
 * (`mailControlReachability`). Names, attachments and delivery state fall back to empty.
 */
class TenshuMailRepository(
    private val client: TenshuClient,
    /** Mints the id of a new draft ([newDraftId]). A seam so a test gets ids it can name. */
    private val newMessageId: () -> String = { "m-" + randomHex() },
    /** Mints the id of a new label. ⚠ Never shaped like a system name (`MailLabel.isValidId`): lower-case hex. */
    private val newLabelIdSource: () -> String = { "l-" + randomHex() },
    /** The domain the receiving dialog offers ([MailRepository.receivingDomain]). */
    override val receivingDomain: String = org.tenshu.mail.common.MailAddressRules.DEFAULT_DOMAIN,
) : MailRepository {

    private val mail get() = client.mailService

    // ⚠ Built inside the flow, so a service this graph cannot reach fails into `catch` (nobody)
    // rather than out of this call.
    override fun imagesAlwaysFrom(): Flow<Set<String>> =
        flow { emitAll(client.preferenceService.realmSettings.flow()) }
            .mapNotNull { (it as? TResult.Success)?.value?.valueOf(MailPreferences.ImagesAlwaysFrom)?.toSet() }
            .onStart { emit(emptySet()) }
            .catch { emit(emptySet()) }
            .distinctUntilChanged()

    override suspend fun publishDraft(messageId: String) {
        try {
            mail.publishMailDraft(messageId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The next mail sync publishes it.
        }
    }

    override fun ownAddresses(): Flow<Set<String>> =
        flow { emitAll(client.preferenceService.realmSettings.flow()) }
            .mapNotNull { (it as? TResult.Success)?.value?.valueOf(MailPreferences.OwnAddresses)?.toSet() }
            .onStart { emit(emptySet()) }
            .catch { emit(emptySet()) }
            .distinctUntilChanged()

    override suspend fun readOwnAddresses(): Set<String>? = try {
        (client.preferenceService.realmSettings.getAll() as? TResult.Success)?.value?.valueOf(MailPreferences.OwnAddresses)?.toSet()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    override suspend fun setOwnAddress(address: String, own: Boolean): Boolean =
        setAddressListed(MailPreferences.OwnAddresses, address, own)

    override fun receivingAddresses(): Flow<Set<String>> =
        flow { emitAll(client.preferenceService.realmSettings.flow()) }
            .mapNotNull { (it as? TResult.Success)?.value?.valueOf(MailPreferences.ReceivingAddresses)?.toSet() }
            .onStart { emit(emptySet()) }
            .catch { emit(emptySet()) }
            .distinctUntilChanged()

    override suspend fun registerAddress(address: String): AddressAnswer {
        val normal = MailOwnAddresses.normalize(address) ?: return AddressAnswer(AddressRegistration.BAD_ADDRESS)
        var held: String? = null
        val outcome = when (val answer = result { mail.registerMailAddress(normal.toTString(client.environment.tContext)) }) {
            is MailResult.Failure -> when (answer.reason) {
                InvalidParameter.Reasons.BAD_FORMAT -> AddressRegistration.BAD_ADDRESS
                InvalidParameter.Reasons.NOT_READY -> AddressRegistration.NO_MAIL_SERVER
                else -> AddressRegistration.FAILED
            }
            is MailResult.Success -> when (val word = (answer.value as? TString)?.get()) {
                RegisterMailAddress.Outcome.REGISTERED -> AddressRegistration.REGISTERED
                RegisterMailAddress.Outcome.TAKEN -> AddressRegistration.TAKEN
                RegisterMailAddress.Outcome.YEARLY_LIMIT -> AddressRegistration.YEARLY_LIMIT
                RegisterMailAddress.Outcome.RESERVED -> AddressRegistration.RESERVED
                RegisterMailAddress.Outcome.NOT_ALLOWED -> AddressRegistration.NOT_ALLOWED
                RegisterMailAddress.Outcome.OFFLINE -> AddressRegistration.OFFLINE
                RegisterMailAddress.Outcome.NOT_ENTITLED -> AddressRegistration.NOT_ENTITLED
                RegisterMailAddress.Outcome.NOT_SIGNED_IN -> AddressRegistration.NOT_SIGNED_IN
                else -> {
                    held = RegisterMailAddress.Outcome.heldAddressOf(word)
                    if (held != null) AddressRegistration.LIMIT else AddressRegistration.FAILED
                }
            }
        }
        if (outcome == AddressRegistration.REGISTERED) {
            // The registry is the truth; these lists only show it, and mail to the address is the user's.
            setAddressListed(MailPreferences.ReceivingAddresses, normal, true)
            setAddressListed(MailPreferences.OwnAddresses, normal, true)
        }
        return AddressAnswer(outcome, held)
    }

    override suspend fun releaseAddress(address: String): AddressRegistration {
        val normal = MailOwnAddresses.normalize(address) ?: return AddressRegistration.BAD_ADDRESS
        val outcome = when (val answer = result { mail.releaseMailAddress(normal.toTString(client.environment.tContext)) }) {
            is MailResult.Failure -> when (answer.reason) {
                InvalidParameter.Reasons.BAD_FORMAT -> AddressRegistration.BAD_ADDRESS
                InvalidParameter.Reasons.NOT_READY -> AddressRegistration.NO_MAIL_SERVER
                else -> AddressRegistration.FAILED
            }
            is MailResult.Success -> when ((answer.value as? TString)?.get()) {
                ReleaseMailAddress.Outcome.RELEASED -> AddressRegistration.RELEASED
                ReleaseMailAddress.Outcome.OFFLINE -> AddressRegistration.OFFLINE
                ReleaseMailAddress.Outcome.NOT_ENTITLED -> AddressRegistration.NOT_ENTITLED
                ReleaseMailAddress.Outcome.NOT_SIGNED_IN -> AddressRegistration.NOT_SIGNED_IN
                else -> AddressRegistration.FAILED
            }
        }
        if (outcome == AddressRegistration.RELEASED) setAddressListed(MailPreferences.ReceivingAddresses, normal, false)
        return outcome
    }

    override suspend fun rotateInboxKey(): AddressRegistration {
        // ⚠⚠ The stored list, read now, never a failed read's empty default: rotating with no
        // addresses would make a new key and leave every address on the old one.
        val stored = try {
            (client.preferenceService.realmSettings.getAll() as? TResult.Success)?.value
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } ?: return AddressRegistration.FAILED
        val addresses = stored.valueOf(MailPreferences.ReceivingAddresses).mapNotNull(MailOwnAddresses::normalize).distinct()
        // ⚠⚠ Nor an empty list read before the settings synced: the key would move and every
        // address the dialog shows would stay on the old one, reported as rotated.
        if (addresses.isEmpty()) return AddressRegistration.FAILED
        return when (val answer = result { mail.rotateMailInboxKey(addresses) }) {
            is MailResult.Failure -> when (answer.reason) {
                InvalidParameter.Reasons.NOT_READY -> AddressRegistration.NO_MAIL_SERVER
                else -> AddressRegistration.FAILED
            }
            is MailResult.Success -> when ((answer.value as? TString)?.get()) {
                RotateMailInboxKey.Outcome.ROTATED -> AddressRegistration.ROTATED
                RotateMailInboxKey.Outcome.SOME_TAKEN -> AddressRegistration.ROTATED_SOME_TAKEN
                RotateMailInboxKey.Outcome.OFFLINE -> AddressRegistration.OFFLINE
                RotateMailInboxKey.Outcome.NOT_ENTITLED -> AddressRegistration.NOT_ENTITLED
                RotateMailInboxKey.Outcome.NOT_SIGNED_IN -> AddressRegistration.NOT_SIGNED_IN
                else -> AddressRegistration.FAILED
            }
        }
    }

    /**
     * Adds [address] to the address list [preference], or takes it off, reading the stored list
     * just before writing. `false` when [address] is not one address, the list could not be read,
     * it would hold more than `MailOwnAddresses.MAX`, or the write did not land.
     */
    private suspend fun setAddressListed(preference: Preference<List<String>>, address: String, listed: Boolean): Boolean = try {
        val normal = MailOwnAddresses.normalize(address)
        val prefs = client.preferenceService
        // ⚠ Not `readOnce`: it answers a failed read with the default, and writing that back
        // would empty the list.
        val stored = (prefs.realmSettings.getAll() as? TResult.Success)?.value
        if (normal == null || stored == null) {
            false
        } else {
            val current = stored.valueOf(preference).toSet()
            val next = if (listed) current + normal else current - normal
            when {
                next == current -> true
                next.size > MailOwnAddresses.MAX -> false
                else -> prefs.set(preference, next.sorted()) is TResult.Success
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        false
    }

    override suspend fun setImagesAlwaysFrom(fingerprint: String, always: Boolean): Boolean = try {
        val prefs = client.preferenceService
        // ⚠ Not `readOnce`: it answers a failed read with the default, and writing that back
        // would empty the list.
        val stored = (prefs.realmSettings.getAll() as? TResult.Success)?.value
        if (stored == null) {
            false
        } else {
            val current = stored.valueOf(MailPreferences.ImagesAlwaysFrom).toSet()
            val next = if (always) current + fingerprint else current - fingerprint
            next == current || prefs.set(MailPreferences.ImagesAlwaysFrom, next.sorted()) is TResult.Success
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        false
    }

    override fun messages(): Flow<List<MailMessageSummary>> =
        combine(summaryRows(), names(), placing()) { rows, names, placing -> rows.map { it.toSummary(names, placing) } }

    override fun labels(): Flow<List<MailLabelInfo>> = labelRows().map { rows -> rows.map { it.toInfo() } }

    // ── the mailbox, from the thread index (`mail-mailbox-thread-index.md` §5.4, MR-2) ──────────

    /**
     * One view's listings, a page at a time: `keysetPagingSource` over the view's **own** listings
     * array ([MailView.listings]) with the cursor `latestAt`, the shape Photos' feed pages with.
     *
     * ⚠⚠ The window owns the order (`KeysetPagingSource`): newest first, then the row key
     * **ascending** (rule 9). Ties at the cursor are the pager's `skip`, so the key stays one `Long`.
     * ⚠ The mapper is synchronous and reads nothing: a listing carries everything its row draws,
     * because the maintainer built it from the whole thread (§5.1).
     * ⚠⚠ The view is reached by a key lookup in [MailService.views] and then its own array, so the
     * page walks that view alone and its change stream watches that array alone: a write in another
     * view neither costs it nor reloads it (`mail-mailbox-thread-index.md` §11). With one flat array
     * for every view, a read flag in Spam reloaded the open Inbox at the Inbox's full cost.
     * ⚠⚠ A view with no `MailView` row is **empty**, not failed: a folder whose label was deleted,
     * or any view before Control's first build. So the page is opened only once its row is seen in
     * `views`, which Control writes only when a view first appears (§11.1): this read is answered
     * once and stays quiet. ⚠ A failed `views` read opens the page anyway, so its failure is the
     * page's and reads as failed, never as an empty folder.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    override fun conversationsPaged(folder: String, label: String?, readContext: CoroutineContext): Flow<PagingData<MailConversation>> {
        val kind = if (label != null) MailThreadIndex.ViewKind.LABEL else MailThreadIndex.ViewKind.FOLDER
        val view = label ?: folder
        val viewKey = MailViewTotals.keyOf(kind, view)
        return mail.views.select { fields(MailView.Field.KEY) }.flow()
            .map { result ->
                result.rowsOrNull()?.any { it.getFieldValue<TString>(MailView.Field.KEY).get() == viewKey } ?: true
            }
            .catch { emit(true) }
            .distinctUntilChanged()
            .flatMapLatest { exists ->
                if (exists) viewPaged(kind, view, readContext) else flowOf(PagingData.empty(NOTHING_TO_LOAD))
            }
    }

    private fun viewPaged(kind: String, view: String, readContext: CoroutineContext): Flow<PagingData<MailConversation>> {
        // ⚠ `search` types its answer `Entity<MailView>`, but a view is a plain row and what arrives
        // on the client is its `MailView` request object: hence the cast. A key lookup, so Control
        // reads one row (`SearchByKeyFastPath`). ⚠ Not `find`: its client request is refused at
        // dispatch (`unknown-parameter`).
        val listings = (mail.views
            .search { key equalTo MailViewTotals.keyOf(kind, view) }
            .ifEmptyError() as Data as MailView)
            .listings
        return listings.keysetPagingSource(
            mapper = { row -> row.toConversation() },
            cursorOf = { row -> row.getFieldValue<TInteger>(MailListing.Field.LATEST_AT).get() },
            pagingConfig = MAILBOX_PAGING_CONFIG,
            window = { list, before -> list.mailboxWindow(before) },
            projection = { window -> window.select { fields(*LISTING_FIELDS) } },
            readContext = readContext,
        )
    }

    override fun viewTotals(): Flow<List<MailViewTotal>> =
        mail.viewTotals.select { fields(*TOTALS_FIELDS) }.flow().mapNotNull { it.rowsOrNull() }.answered().map { rows ->
            rows.map {
                MailViewTotal(
                    label = it.getFieldValue<TString>(MailViewTotals.Field.VIEW_KIND).get() == MailThreadIndex.ViewKind.LABEL,
                    viewId = it.getFieldValue<TString>(MailViewTotals.Field.VIEW_ID).get(),
                    unread = it.getFieldValue<TInteger>(MailViewTotals.Field.UNREAD).get().toInt(),
                    rows = it.getFieldValue<TInteger>(MailViewTotals.Field.ROWS).get().toInt(),
                )
            }
        }

    /**
     * ⚠ The rows of one relation of at most one member: `null` is an answer ("no state row"), and
     * a read that failed is no answer at all, so the mailbox stays where it was rather than
     * calling an index built or missing on a failed read.
     *
     * ⚠⚠ **A state an older generation stamped is no state.** Its rows are not where this version
     * reads them (§11: a v4 store's listings are in the flat relation, and its views have no row),
     * so every folder would read as empty; and its lease is long gone, so it would read as a build
     * that stopped. Until this version's Control claims the build, it is the moment before that
     * claim: `null`, with the same grace. ⚠ Above `0` only: `0` and below are a build under way.
     */
    override fun threadIndexState(): Flow<MailIndexState?> =
        mail.threadIndexState.select { fields(*INDEX_STATE_FIELDS) }.flow().mapNotNull { it.rowsOrNull() }.answered().map { rows ->
            rows.firstOrNull()?.let {
                MailIndexState(
                    generation = it.getFieldValue<TInteger>(MailThreadIndexState.Field.GENERATION).get(),
                    leaseUntilEpochMs = it.getFieldValue<TInteger>(MailThreadIndexState.Field.LEASE_UNTIL_EPOCH_MS).get(),
                )
            }?.takeUnless { it.generation in 1 until MailThreadIndex.GENERATION }
        }.distinctUntilChanged()

    override suspend fun threadMessages(threadId: String): List<MailMessageSummary>? = readOnce {
        val wanted = threadId
        val rows = mail.messages.filter<MailMessage> { this.threadId equalTo wanted }
            .select { fields(*SUMMARY_FIELDS) }.getAll().rowsOrNull() ?: return@readOnce null
        val placing = placingOf(rows) ?: return@readOnce null
        // No names: a row action never draws its messages, and a contacts read could only fail it.
        rows.filter { it.threadId.get() == threadId }.map { it.toSummary(emptyMap(), placing) }
            .sortedWith(compareBy<MailMessageSummary> { it.atEpochMs }.thenBy { it.messageId })
    }

    /**
     * ⚠ Read from the messages, not from the listings: only the unread ones, which "Mark all as
     * read" exists to clear. A folder is matched as it is **listed** (`MailFolder.listedAs`), so
     * Archive takes a deleted folder's mail as its rows do (rule 6), which a `folder equalTo` read
     * would miss (`mail-mailbox-thread-index.md` §5.4).
     */
    override suspend fun unreadInView(folder: String, label: String?): List<String>? = readOnce {
        val rows = mail.messages.filter<MailMessage> { read equalTo false }
            .select { fields(*SUMMARY_FIELDS) }.getAll().rowsOrNull() ?: return@readOnce null
        val unread = rows.filter { !it.read.get() }
        val placing = (if (label != null) placingOf(unread) else placingOf(emptyList())) ?: return@readOnce null
        // ⚠ The rule `MailActions.unreadInView` states, and the one the view's unread number counts.
        unread.map { it.toSummary(emptyMap(), placing) }
            .filter { if (label != null) label in it.labels && it.folder !in MailThreads.OUTSIDE_LABEL_VIEWS else it.folder == folder }
            .map { it.messageId }
    }

    override fun watchMessage(messageId: String): Flow<MailMessageSummary?> {
        val wanted = messageId
        return mail.messages.filter<MailMessage> { this.messageId equalTo wanted }
            .select { fields(*SUMMARY_FIELDS) }.flow().mapNotNull { it.rowsOrNull() }.answered()
            .map { rows -> rows.firstOrNull { it.messageId.get() == messageId }?.toSummary(emptyMap(), Placing.NONE) }
            .distinctUntilChanged()
    }

    /**
     * What places [rows] in a view, read once: the user folders, and the labels each carries.
     * ⚠ The entries are read for these messages only (`messageId oneOf`), never every entry.
     */
    private suspend fun placingOf(rows: List<Entity<MailMessage>>): Placing? {
        val labels = mail.labels.select { fields(*LABEL_FIELDS) }.getAll().rowsOrNull() ?: return null
        val ids = rows.map { it.messageId.get() }.distinct()
        val entries = if (ids.isEmpty()) {
            emptyList()
        } else {
            mail.labelEntries.filter<MailLabelEntry> { messageId oneOf ids }
                .select { fields(*ENTRY_FIELDS) }.getAll().rowsOrNull() ?: return null
        }
        return placingOf(labels, entries)
    }

    /** A read made once; `null` for one that failed or threw, never empty. */
    private suspend fun <T> readOnce(read: suspend () -> T?): T? = try {
        read()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    override fun searchable(): Flow<List<MailSearchEntry>> =
        combine(searchRows(), names(), placing()) { rows, names, placing ->
            rows.map { MailSearchEntry(it.toSummary(names, placing), it.body.get()) }
        }

    override fun thread(threadId: String): Flow<List<MailMessageDetail>> =
        combine(threadRows(threadId), attachmentRows(), outboxRows(), names(), placing()) { rows, attachments, outbox, names, placing ->
            rows.map { it.toDetail(names, attachments, outbox, placing) }
                .sortedWith(compareBy<MailMessageDetail> { it.summary.atEpochMs }.thenBy { it.summary.messageId })
        }

    override fun contacts(): Flow<List<MailContactOption>> = names().map { names ->
        names.map { (fingerprint, name) -> MailContactOption(fingerprint, name) }
            .sortedWith(compareBy<MailContactOption> { it.name.lowercase() }.thenBy { it.fingerprint })
    }

    override suspend fun message(messageId: String): MailMessageDetail? = try {
        val wanted = messageId
        val rows = mail.messages.filter<MailMessage> { this.messageId equalTo wanted }
            .select { fields(*DETAIL_FIELDS) }.getAll().rowsOrNull()
        val row = rows?.firstOrNull { it.messageId.get() == messageId }
        // ⚠ A failed read of the attachments is a failed read of the message: a composer shown
        // a draft without them would let the user send it without them.
        val attachments = if (row == null) null else mail.attachments.filter<MailAttachment> { this.messageId equalTo wanted }
            .select { fields(*ATTACHMENT_FIELDS) }.getAll().rowsOrNull()
        val detail = if (row == null || attachments == null) null else row.toDetail(currentNames(), attachments, emptyList(), Placing.NONE)
        // ⚠⚠ The whole body, or the row's start marked as such: a composer given only the start of
        // a long body would save it back cut short.
        val bodyId = detail?.fullBodyId
        when {
            detail == null || bodyId == null -> detail
            else -> (attachmentData(bodyId) as? MailResult.Success)?.value
                ?.let { detail.copy(body = readableBody(detail.bodyFormat, it)) }
                ?: detail.copy(wholeBody = false)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // A dead dispatch may throw rather than fold.
        null
    }

    // ── writes ───────────────────────────────────────────────────────────────

    override fun newDraftId(): String = newMessageId()

    override suspend fun saveDraft(
        messageId: String,
        recipients: List<String>,
        subject: String,
        body: String,
        threadId: String?,
        fromAccountId: String?,
        replyToMessageId: String?,
    ): MailResult<Unit> {
        // An internet address has an `@`; a contact's fingerprint never does.
        val parties = recipients.distinct().map {
            if ('@' in it) MailParty(role = MailParty.Role.TO, address = it.trim()) else MailParty(role = MailParty.Role.TO, fingerprint = it)
        }
        return write { mail.saveMailDraft(messageId, parties, subject, body, threadId, fromAccountId = fromAccountId, replyToMessageId = replyToMessageId) }
    }

    override suspend fun send(messageId: String): MailResult<Unit> = write { mail.sendMailMessage(messageId) }

    override suspend fun move(messageIds: List<String>, folder: String): MailResult<Unit> =
        each(messageIds) { mail.moveMailMessage(it, folder) }

    /** In calls of at most [SetMailMessageRead.MAX_MESSAGE_IDS]; stops at the first failure. */
    override suspend fun setRead(messageIds: List<String>, read: Boolean): MailResult<Unit> {
        for (chunk in messageIds.chunked(SetMailMessageRead.MAX_MESSAGE_IDS)) {
            val result = write { mail.setMailMessageRead(chunk, read) }
            if (result is MailResult.Failure) return result
        }
        return MailResult.Success(Unit)
    }

    override fun newLabelId(): String = newLabelIdSource()

    override suspend fun createLabel(labelId: String, kind: String, name: String, color: String, parentId: String?): MailResult<Unit> =
        write { mail.createMailLabel(labelId, kind, name, color, parentId?.takeIf { it.isNotEmpty() }) }

    override suspend fun updateLabel(labelId: String, name: String, color: String, notify: Boolean): MailResult<Unit> =
        write { mail.updateMailLabel(labelId, name, color, notify) }

    override suspend fun deleteLabel(labelId: String): MailResult<Unit> = write { mail.deleteMailLabel(labelId) }

    override suspend fun reorderLabel(labelId: String, beforeLabelId: String?): MailResult<Unit> =
        write { mail.reorderMailLabel(labelId, beforeLabelId) }

    override suspend fun applyLabel(messageIds: List<String>, labelId: String): MailResult<Unit> =
        each(messageIds) { mail.applyMailLabel(it, labelId) }

    override suspend fun removeLabel(messageIds: List<String>, labelId: String): MailResult<Unit> =
        each(messageIds) { mail.removeMailLabel(it, labelId) }

    override suspend fun delete(messageIds: List<String>): MailResult<Unit> =
        each(messageIds) { mail.deleteMailMessage(it) }

    override suspend fun addAttachment(messageId: String, fileName: String, mimeType: String, bytes: ByteArray): MailResult<Unit> =
        write { mail.addMailAttachment(messageId, fileName, mimeType, bytes.toTByteArray(client.environment.tContext)) }

    override suspend fun importMessage(bytes: ByteArray, ownAddresses: Set<String>, gmailLabels: Boolean, thunderbirdFlags: Int?): MailResult<Boolean> =
        result {
            val own = ownAddresses.takeIf { it.isNotEmpty() }?.let { MailOwnAddresses.encode(it).toTString(client.environment.tContext) }
            mail.importMailMessage(bytes.toTByteArray(client.environment.tContext), own, gmailLabels, thunderbirdFlags)
        }
            .map { (it as? TString)?.get() != ImportMailMessage.LEFT_OUT }

    override suspend fun removeAttachment(messageId: String, attachmentId: String): MailResult<Unit> =
        write { mail.removeMailAttachment(messageId, attachmentId) }

    override suspend fun attachmentData(attachmentId: String): MailResult<ByteArray?> =
        result { mail.getMailAttachmentData(attachmentId) }.map { it?.get() }

    override suspend fun sync(): MailResult<MailSyncSummary> = result { mail.syncMail() }.map { result ->
        MailSyncSummary(
            received = result?.received?.get()?.toInt() ?: 0,
            delivered = result?.delivered?.get()?.toInt() ?: 0,
            failed = result?.failed?.get()?.toInt() ?: 0,
            pending = result?.pending?.get()?.toInt() ?: 0,
            sendOutcome = result?.sendOutcome?.get().orEmpty(),
            collectOutcome = result?.collectOutcome?.get().orEmpty(),
            held = result?.held?.get()?.toInt() ?: 0,
        )
    }

    /** Runs [op] for each id and stops at the first failure, which is the result. */
    private suspend fun each(ids: List<String>, op: suspend (String) -> TResult<Data?>): MailResult<Unit> {
        for (id in ids) {
            val result = write { op(id) }
            if (result is MailResult.Failure) return result
        }
        return MailResult.Success(Unit)
    }

    private suspend fun write(op: suspend () -> TResult<Data?>): MailResult<Unit> = result(op).map { }

    /**
     * ⚠ The one place a failure becomes a [MailResult.Failure]: a typed error as its key, a
     * refused parameter with the service's reason code, and anything thrown (a dead dispatch may
     * throw rather than fold) as the generic key. Never an error's own message.
     */
    private suspend fun <T : Data?> result(op: suspend () -> TResult<T>): MailResult<T?> = try {
        when (val result = op()) {
            is TResult.Failure<*> -> {
                val error = result.error
                MailResult.Failure(error.errorCopyKey(), (error as? InvalidParameter)?.reason?.get())
            }
            else -> @Suppress("UNCHECKED_CAST") MailResult.Success((result as TResult.Success<T>).value)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        MailResult.Failure(ErrorCopyKey.UNEXPECTED)
    }

    override fun accounts(): Flow<List<MailAccountInfo>> =
        mail.accounts.select { fields(*ACCOUNT_FIELDS) }.flow().mapNotNull { it.rowsOrNull() }.answered().map { rows ->
            rows.map {
                MailAccountInfo(
                    accountId = it.accountId.get(),
                    address = it.address.get(),
                    host = it.host.get(),
                    port = it.port.get().toInt(),
                    security = it.security.get(),
                    username = it.username.get(),
                    sending = it.sending?.let { s -> MailSendingSetup(s.host, s.port, s.security) },
                )
            }
        }

    override suspend fun addAccount(setup: MailAccountSetup, password: String): AccountAnswer {
        if (!setup.complete || password.isEmpty()) return AccountAnswer.BAD_INPUT
        val answer = result {
            mail.addMailAccount(setup.address.trim(), setup.host.trim(), setup.port, setup.security, setup.username.trim(), password)
        }
        val added = accountAnswerOf(answer)
        val sending = setup.sending ?: return added
        if (added != AccountAnswer.ADDED) return added
        // The account's id, as the service just wrote it: the same server and user name is the same account.
        val accountId = accounts().first().firstOrNull {
            it.host == setup.host.trim().lowercase() && it.port == setup.port && it.username == setup.username.trim()
        }?.accountId ?: return AccountAnswer.ADDED_NOT_SENDING
        return if (setAccountSending(accountId, sending) == AccountAnswer.ADDED) AccountAnswer.ADDED else AccountAnswer.ADDED_NOT_SENDING
    }

    override suspend fun setAccountSending(accountId: String, sending: MailSendingSetup): AccountAnswer {
        if (!sending.complete) return AccountAnswer.BAD_INPUT
        val answer = result { mail.setMailAccountSending(accountId, sending.host.trim(), sending.port, sending.security) }
        return when ((answer as? MailResult.Success)?.value?.let { it as? TString }?.get()) {
            SetMailAccountSending.Outcome.NOT_HERE -> AccountAnswer.NOT_HERE
            SetMailAccountSending.Outcome.NO_ACCOUNT -> AccountAnswer.FAILED
            else -> accountAnswerOf(answer)
        }
    }

    override suspend fun discoverServers(address: String): MailDiscovery? {
        val domain = address.trim().substringAfterLast('@', "")
        if (domain.isEmpty()) return null
        val answer = result { mail.discoverMailServers(address.trim()) }
        val text = ((answer as? MailResult.Success)?.value as? TString)?.get() ?: return null
        return MailDiscovery.parse(domain, text)
    }

    private fun accountAnswerOf(answer: MailResult<*>): AccountAnswer {
        return when (answer) {
            is MailResult.Failure -> if (answer.reason != null) AccountAnswer.BAD_INPUT else AccountAnswer.FAILED
            is MailResult.Success -> when ((answer.value as? TString)?.get()) {
                AddMailAccount.Outcome.ADDED -> AccountAnswer.ADDED
                AddMailAccount.Outcome.AUTH_FAILED -> AccountAnswer.AUTH_FAILED
                AddMailAccount.Outcome.UNREACHABLE -> AccountAnswer.UNREACHABLE
                AddMailAccount.Outcome.TLS -> AccountAnswer.TLS
                AddMailAccount.Outcome.INSECURE -> AccountAnswer.INSECURE
                AddMailAccount.Outcome.TIMEOUT -> AccountAnswer.TIMEOUT
                AddMailAccount.Outcome.NOT_SUPPORTED -> AccountAnswer.NOT_SUPPORTED
                else -> AccountAnswer.FAILED
            }
        }
    }

    override suspend fun removeAccount(accountId: String): MailResult<Unit> = write { mail.removeMailAccount(accountId) }

    override suspend fun mirrorAccounts(): MailResult<Unit> = write { mail.mirrorMailAccounts() }

    // ── reads ────────────────────────────────────────────────────────────────

    private fun summaryRows(): Flow<List<Entity<MailMessage>>> =
        mail.messages.select { fields(*SUMMARY_FIELDS) }.flow().mapNotNull { it.rowsOrNull() }.answered()

    /** Summaries plus `body`, and nothing else large: no content id, no attachments, no outbox. */
    private fun searchRows(): Flow<List<Entity<MailMessage>>> =
        mail.messages.select { fields(*SEARCH_FIELDS) }.flow().mapNotNull { it.rowsOrNull() }.answered()

    /**
     * One conversation's messages, bodies included. ⚠ Filtered in the store, never on the client:
     * an unfiltered detail read ships every body in the mailbox to open one conversation
     * (`timeline-home-load-performance.md` §12).
     */
    private fun threadRows(wanted: String): Flow<List<Entity<MailMessage>>> =
        mail.messages.filter<MailMessage> { threadId equalTo wanted }
            .select { fields(*DETAIL_FIELDS) }.flow().mapNotNull { it.rowsOrNull() }.answered()

    private fun labelRows(): Flow<List<Entity<MailLabel>>> =
        mail.labels.select { fields(*LABEL_FIELDS) }.flow().mapNotNull { it.rowsOrNull() }.answered()

    /**
     * What a summary needs beyond its own row: which labels each message carries, and which user
     * folders exist. ⚠ The folders are an answer, not decoration: without them every message in a
     * user folder would be listed under Archive until they arrived.
     */
    private fun placing(): Flow<Placing> = combine(
        // `null` for a read that failed: the messages are then listed where they are stored
        // (Placing.NONE), never held back waiting for labels.
        mail.labels.select { fields(*LABEL_FIELDS) }.flow().map { it.rowsOrNull() }.catch { emit(null) },
        mail.labelEntries.select { fields(*ENTRY_FIELDS) }.flow().map { it.rows() }.quiet(),
    ) { labels, entries -> if (labels == null) Placing.NONE else placingOf(labels, entries) }

    private fun placingOf(labels: List<Entity<MailLabel>>, entries: List<Entity<MailLabelEntry>>): Placing {
        // An entry whose label is gone (applied on one device while another deleted the label) is ignored.
        val known = labels.filter { it.kind.get() == MailLabel.Kind.LABEL }.map { it.labelId.get() }.toSet() + MailLabel.SYSTEM
        return Placing(
            userFolders = labels.filter { it.kind.get() == MailLabel.Kind.FOLDER }.map { it.labelId.get() }.toSet(),
            labelsOf = entries.filter { it.applied.get() && it.labelId.get() in known }
                .groupBy({ it.messageId.get() }, { it.labelId.get() })
                .mapValues { (_, ids) -> ids.toSet() },
        )
    }

    private fun Entity<MailLabel>.toInfo() = MailLabelInfo(
        labelId = labelId.get(),
        kind = kind.get(),
        parentId = parentId.get(),
        name = name.get(),
        color = color.get(),
        notify = notify.get(),
        order = order.get(),
    )

    private fun attachmentRows(): Flow<List<Entity<MailAttachment>>> =
        mail.attachments.select { fields(*ATTACHMENT_FIELDS) }.flow().map { it.rows() }.quiet()

    private fun outboxRows(): Flow<List<Entity<MailOutboxEntry>>> =
        mail.outbox.select {
            fields(MailOutboxEntry.Field.MESSAGE_ID, MailOutboxEntry.Field.RECIPIENT_FINGERPRINT, MailOutboxEntry.Field.STATE)
        }.flow().map { it.rows() }.quiet()

    /** Contact fingerprint to the name to show. ⚠ Every contact is in it, named or not. */
    private fun names(): Flow<Map<String, String>> = combine(
        client.contactService.tenshuIdentities.select { fields(*IDENTITY_FIELDS) }.flow().map { it.rows() }.quiet(),
        client.contactService.persons.select { fields(Person.Field.PERSON_ID, Person.Field.DISPLAY_NAME) }.flow().map { it.rows() }.quiet(),
    ) { identities, persons -> namesOf(identities, persons) }

    private suspend fun currentNames(): Map<String, String> = namesOf(
        client.contactService.tenshuIdentities.select { fields(*IDENTITY_FIELDS) }.getAll().rows(),
        client.contactService.persons.select { fields(Person.Field.PERSON_ID, Person.Field.DISPLAY_NAME) }.getAll().rows(),
    )

    private fun namesOf(identities: List<Entity<TenshuIdentity>>, persons: List<Entity<Person>>): Map<String, String> {
        val personNames = persons.associate { it.personId.get() to it.displayName.get() }
        return identities.associate { identity ->
            // The name the user gave the person wins over the one the contact claimed.
            val claimed = identity.getFieldValue<TString>(TenshuIdentity.Field.SELF_ASSERTED_NAME).get()
            identity.fingerprint.get() to personNames[identity.personId.get()].orEmpty().ifBlank { claimed }
        }
    }

    private fun Entity<MailMessage>.toSummary(names: Map<String, String>, placing: Placing): MailMessageSummary {
        val parties = MailParty.decode(partiesEncoded.get())
        val own = origin.get() == MailOrigin.OWN
        val sent = sentAtEpochMs.get()
        return MailMessageSummary(
            messageId = messageId.get(),
            threadId = threadId.get(),
            own = own,
            sender = parties.firstOrNull { it.role == MailParty.Role.FROM }?.toPerson(names),
            recipients = parties.filter { it.role == MailParty.Role.TO || it.role == MailParty.Role.CC }.map { it.toPerson(names) },
            subject = subject.get(),
            preview = preview.get(),
            atEpochMs = when {
                !own -> receivedAtEpochMs.get().takeIf { it > 0L } ?: sent
                sent > 0L -> sent
                else -> editedAtEpochMs.get()
            },
            folder = placing.folderOf(folder.get()),
            read = read.get(),
            draft = own && sent <= 0L,
            attachmentCount = attachmentCount.get().toInt(),
            labels = placing.labelsOf[messageId.get()].orEmpty(),
        )
    }

    private fun Entity<MailMessage>.toDetail(
        names: Map<String, String>,
        attachments: List<Entity<MailAttachment>>,
        outbox: List<Entity<MailOutboxEntry>>,
        placing: Placing,
    ): MailMessageDetail {
        val id = messageId.get()
        val content = contentId.get()
        val format = bodyFormat.get()
        val results = MailSecurity.edgeResultsOf(security.get())
        return MailMessageDetail(
            summary = toSummary(names, placing),
            senderCheck = SenderCheck.of(results),
            senderResults = results,
            body = body.get(),
            bodyFormat = format,
            fullBodyId = if (format in MailBodyFormat.OFF_ROW && content.isNotEmpty()) MailAttachment.bodyIdFor(content) else null,
            // ⚠⚠ Both keys: a message's attachments are the rows of its *current* contentId, never
            // every row naming the message (`MailAttachment`). The body piece is not one of them.
            attachments = attachments
                .filter { it.messageId.get() == id && it.contentId.get() == content && it.kind.get() == MailAttachment.Kind.ATTACHMENT }
                .sortedBy { it.position.get() }
                .map {
                    MailAttachmentInfo(
                        attachmentId = it.attachmentId.get(),
                        fileName = it.fileName.get(),
                        mimeType = it.mimeType.get(),
                        sizeBytes = it.sizeBytes.get(),
                        unavailable = it.unavailable.get(),
                        inlineCid = it.inlineCid.get(),
                    )
                },
            outbox = outbox.filter { it.messageId.get() == id }.associate { it.recipientFingerprint.get() to it.state.get() },
        )
    }

    private fun MailParty.toPerson(names: Map<String, String>): MailPerson =
        MailPerson(fingerprint = fingerprint, address = address, name = names[fingerprint].orEmpty().ifBlank { displayName })

    /**
     * One listing as the row it draws, with no second read. ⚠ People carry the message's display
     * name only: the view model names contacts (`MailboxViewModel`), so a rename reloads no page.
     */
    private fun Entity<MailListing>.toConversation(): MailConversation {
        fun string(field: String) = getFieldValue<TString>(field).get()
        fun long(field: String) = getFieldValue<TInteger>(field).get()
        fun flag(field: String) = getFieldValue<TBoolean>(field).get()
        val parties = MailParty.decode(string(MailListing.Field.PARTIES))
        val threadId = string(MailListing.Field.THREAD_ID)
        val latest = MailMessageSummary(
            messageId = string(MailListing.Field.MESSAGE_ID),
            threadId = threadId,
            own = flag(MailListing.Field.OWN),
            sender = parties.firstOrNull { it.role == MailParty.Role.FROM }?.toPerson(emptyMap()),
            recipients = parties.filter { it.role == MailParty.Role.TO || it.role == MailParty.Role.CC }.map { it.toPerson(emptyMap()) },
            subject = string(MailListing.Field.SUBJECT),
            preview = string(MailListing.Field.PREVIEW),
            atEpochMs = long(MailListing.Field.LATEST_AT),
            folder = string(MailListing.Field.FOLDER),
            read = flag(MailListing.Field.READ),
            draft = flag(MailListing.Field.DRAFT),
            attachmentCount = long(MailListing.Field.ATTACHMENT_COUNT).toInt(),
            labels = MailIndexCodec.decode(string(MailListing.Field.MESSAGE_LABELS)).toCollection(LinkedHashSet()),
        )
        return MailConversation(
            key = string(MailListing.Field.ROW_KEY),
            threadId = threadId,
            latest = latest,
            participants = MailParty.decode(string(MailListing.Field.PARTICIPANTS)).map { it.toPerson(emptyMap()) },
            count = long(MailListing.Field.COUNT).toInt(),
            unread = flag(MailListing.Field.UNREAD),
            hasAttachments = flag(MailListing.Field.HAS_ATTACHMENTS),
            labels = MailIndexCodec.decode(string(MailListing.Field.LABELS)).toCollection(LinkedHashSet()),
            folders = MailIndexCodec.decode(string(MailListing.Field.FOLDERS)),
        )
    }

    /**
     * The page window at [before] (inclusive) of one view's own listings: those at or before the
     * cursor, newest first, then row key ascending.
     *
     * ⚠⚠ Inclusive of the cursor, which `keysetPagingSource` requires: `inRange` is half-open, so
     * the end is `before + 1`. `Long.MAX_VALUE` is the "from the head" sentinel and is not widened
     * (`+ 1` would overflow). ⚠ The start is `Long.MIN_VALUE`, not 0: an imported message can be
     * dated before 1970, and a window from 0 would never list it.
     */
    private fun TList<MailListing>.mailboxWindow(before: Long?): TList<MailListing> {
        val cursor = before ?: Long.MAX_VALUE
        val end = if (cursor == Long.MAX_VALUE) cursor else cursor + 1
        return filter<MailListing> { latestAt.inRange(Long.MIN_VALUE, end) }
            .sortByDescending { latestAt }
            .thenBy { rowKey }
    }

    private companion object {
        /** A view with no row: nothing to load, and nothing more to come until it has one. */
        val NOTHING_TO_LOAD = LoadStates(
            refresh = LoadState.NotLoading(endOfPaginationReached = true),
            prepend = LoadState.NotLoading(endOfPaginationReached = true),
            append = LoadState.NotLoading(endOfPaginationReached = true),
        )
        val SUMMARY_FIELDS = arrayOf(
            MailMessage.Field.MESSAGE_ID, MailMessage.Field.THREAD_ID, MailMessage.Field.ORIGIN, MailMessage.Field.PARTIES,
            MailMessage.Field.SUBJECT, MailMessage.Field.PREVIEW, MailMessage.Field.ATTACHMENT_COUNT,
            MailMessage.Field.EDITED_AT_EPOCH_MS, MailMessage.Field.SENT_AT_EPOCH_MS, MailMessage.Field.RECEIVED_AT_EPOCH_MS,
            MailMessage.Field.FOLDER, MailMessage.Field.READ,
        )
        val SEARCH_FIELDS = SUMMARY_FIELDS + MailMessage.Field.BODY
        val DETAIL_FIELDS = SUMMARY_FIELDS + arrayOf(MailMessage.Field.BODY, MailMessage.Field.BODY_FORMAT, MailMessage.Field.CONTENT_ID, MailMessage.Field.SECURITY)
        val ATTACHMENT_FIELDS = arrayOf(
            MailAttachment.Field.ATTACHMENT_ID, MailAttachment.Field.MESSAGE_ID, MailAttachment.Field.CONTENT_ID,
            MailAttachment.Field.POSITION, MailAttachment.Field.FILE_NAME, MailAttachment.Field.MIME_TYPE,
            MailAttachment.Field.SIZE_BYTES, MailAttachment.Field.UNAVAILABLE, MailAttachment.Field.KIND,
            MailAttachment.Field.INLINE_CID,
        )
        val ACCOUNT_FIELDS = arrayOf(
            MailAccount.Field.ACCOUNT_ID, MailAccount.Field.ADDRESS, MailAccount.Field.HOST, MailAccount.Field.PORT,
            MailAccount.Field.SECURITY, MailAccount.Field.USERNAME, MailAccount.Field.SMTP_HOST, MailAccount.Field.SMTP_PORT,
            MailAccount.Field.SMTP_SECURITY,
        )
        val LABEL_FIELDS = arrayOf(
            MailLabel.Field.LABEL_ID, MailLabel.Field.KIND, MailLabel.Field.PARENT_ID, MailLabel.Field.NAME,
            MailLabel.Field.COLOR, MailLabel.Field.NOTIFY, MailLabel.Field.ORDER,
        )
        val ENTRY_FIELDS = arrayOf(MailLabelEntry.Field.KEY, MailLabelEntry.Field.MESSAGE_ID, MailLabelEntry.Field.LABEL_ID, MailLabelEntry.Field.APPLIED)
        val LISTING_FIELDS = arrayOf(
            MailListing.Field.KEY, MailListing.Field.ROW_KEY, MailListing.Field.THREAD_ID, MailListing.Field.LATEST_AT,
            MailListing.Field.UNREAD, MailListing.Field.COUNT, MailListing.Field.HAS_ATTACHMENTS, MailListing.Field.LABELS,
            MailListing.Field.FOLDERS, MailListing.Field.PARTICIPANTS, MailListing.Field.MESSAGE_ID, MailListing.Field.OWN,
            MailListing.Field.PARTIES, MailListing.Field.SUBJECT, MailListing.Field.PREVIEW, MailListing.Field.FOLDER,
            MailListing.Field.READ, MailListing.Field.DRAFT, MailListing.Field.ATTACHMENT_COUNT, MailListing.Field.MESSAGE_LABELS,
        )
        /** Only what tells a build under way from a finished one: never the label sets or the queue. */
        val INDEX_STATE_FIELDS = arrayOf(
            MailThreadIndexState.Field.STATE_KEY, MailThreadIndexState.Field.GENERATION,
            MailThreadIndexState.Field.LEASE_UNTIL_EPOCH_MS,
        )

        val TOTALS_FIELDS = arrayOf(
            MailViewTotals.Field.KEY, MailViewTotals.Field.VIEW_KIND, MailViewTotals.Field.VIEW_ID,
            MailViewTotals.Field.UNREAD, MailViewTotals.Field.ROWS,
        )

        /**
         * D3: a page of 20, and a first load of 20, Drive's `LISTING_PAGING_CONFIG` shape. ⚠ Not
         * `defaultPagingConfig()`: Paging's default first load is three pages, which only delays the
         * first row (`photos-app.md` §38).
         */
        val MAILBOX_PAGING_CONFIG = PagingConfig(pageSize = 20, initialLoadSize = 20, enablePlaceholders = false)
        val IDENTITY_FIELDS = arrayOf(
            TenshuIdentity.Field.FINGERPRINT, TenshuIdentity.Field.PERSON_ID, TenshuIdentity.Field.SELF_ASSERTED_NAME,
        )
    }
}

private fun <T : Data> TResult<TList<T>>.rows(): List<T> = (this as? TResult.Success)?.value?.toList().orEmpty()

private fun <T : Data> TResult<TList<T>>.rowsOrNull(): List<T>? = (this as? TResult.Success)?.value?.toList()

/**
 * For what a screen is *about* (the messages): only an **answer** is emitted. Nothing before
 * Control replies, so a screen can tell loading from empty; and nothing for a read that failed,
 * so a mailbox does not go blank, and an open conversation does not close, because one read did.
 */
private fun <T> Flow<List<T>>.answered(): Flow<List<T>> = catch { }

/**
 * For what only decorates the messages (names, attachments, delivery state): empty at once, so the
 * messages never wait for it.
 */
private fun <T> Flow<List<T>>.quiet(): Flow<List<T>> = onStart { emit(emptyList()) }.catch { emit(emptyList()) }

private inline fun <T, R> MailResult<T>.map(transform: (T) -> R): MailResult<R> = when (this) {
    is MailResult.Success -> MailResult.Success(transform(value))
    is MailResult.Failure -> this
}

/** What places a message in a listing: its labels, and whether its folder still exists. */
private class Placing(val userFolders: Set<String>, val labelsOf: Map<String, Set<String>>) {
    /** ⚠ For a single read that did not fetch the labels: every folder kept as stored. */
    fun folderOf(folder: String): String = if (this === NONE) folder else MailFolder.listedAs(folder, userFolders)

    companion object {
        val NONE = Placing(emptySet(), emptyMap())
    }
}

private fun randomHex(): String = Random.nextBytes(16).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
