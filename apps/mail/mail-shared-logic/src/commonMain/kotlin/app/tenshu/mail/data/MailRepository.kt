package app.tenshu.mail.data

import app.tenshu.mail.model.AccountAnswer
import app.tenshu.mail.model.MailAccountInfo
import app.tenshu.mail.model.MailAccountSetup
import app.tenshu.mail.model.MailSendingSetup
import app.tenshu.mail.model.MailDiscovery
import app.tenshu.mail.model.AddressAnswer
import app.tenshu.mail.model.AddressRegistration
import org.tenshu.mail.common.MailAddressRules
import app.tenshu.mail.model.MailContactOption
import app.tenshu.mail.model.MailLabelInfo
import app.tenshu.mail.model.MailMessageDetail
import app.tenshu.mail.model.MailMessageSummary
import app.tenshu.mail.model.MailResult
import app.tenshu.mail.model.MailSearchEntry
import androidx.paging.PagingData
import app.tenshu.mail.model.MailConversation
import app.tenshu.mail.model.MailIndexState
import app.tenshu.mail.model.MailViewTotal
import kotlinx.coroutines.flow.Flow
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * What the Mail screens read and write (`docs/proposals/mail-private-email-service.md` §3.9).
 *
 * ⚠ Reads are flows that re-emit when a row changes, wherever the change came from: this device,
 * another of the user's devices, or a message that just arrived. A screen never re-queries.
 * ⚠ A write returns a [MailResult]; it never throws for a refused or failed operation.
 */
interface MailRepository {

    /**
     * Every message, without bodies, with the labels each carries. ⚠⚠ **Not for a screen that
     * opens with the app**: it ships the whole mailbox and again on any change. The mailbox reads
     * [conversationsPaged] and [viewTotals] (`mail-mailbox-thread-index.md` MR-2); this stays for
     * tests and for what still needs every message. ⚠ A message in a user folder that no longer exists comes with
     * `folder = ARCHIVE` (`MailFolder.listedAs`), so it is never out of sight.
     * ⚠ Emits nothing until the mailbox has been read: the first emission is an answer.
     */
    fun messages(): Flow<List<MailMessageSummary>>

    /**
     * The rows of one view, a page at a time, from the thread index Control keeps
     * (`mail-mailbox-thread-index.md` §5.4): the folder [folder], or with [label] that label's view.
     * Newest conversation first, ties by row key ascending (rule 9).
     *
     * ⚠⚠ A row's people carry the name **the message** gave them, never a contact's: the caller
     * names contacts from [contacts], so renaming one reloads no page. And the user is still among
     * them (`MailThreads.withoutUser`).
     *
     * ⚠ A change to the view reloads a window from the refresh key, never the mailbox.
     * [readContext] is where a page's read runs (Photos' `feedPaging`); empty keeps it where Paging
     * calls `load`.
     */
    fun conversationsPaged(
        folder: String,
        label: String?,
        readContext: CoroutineContext = EmptyCoroutineContext,
    ): Flow<PagingData<MailConversation>>

    /**
     * Every view's numbers (`MailViewTotals`): one row per folder and label that lists anything, a
     * few rows in all. Emits nothing until they have been read.
     */
    fun viewTotals(): Flow<List<MailViewTotal>>

    /**
     * The thread index's state (`mail-mailbox-thread-index.md` §10.3): `null` while there is no
     * state row, as before Control first claims a build. Emits nothing until it has been read.
     *
     * ⚠⚠ What tells "the index is still being built" from "this folder is empty": until a build
     * is stamped, [conversationsPaged] and [viewTotals] answer with only what it has reached.
     */
    fun threadIndexState(): Flow<MailIndexState?>

    /**
     * The messages of [threadId] without bodies, with their labels, read once: what a row's actions
     * act on (`MailActions`). `null` when they could not be read, never empty for a failure.
     */
    suspend fun threadMessages(threadId: String): List<MailMessageSummary>?

    /**
     * The ids of the unread messages "Mark all as read" marks in the folder [folder], or with
     * [label] in that label's view (`MailActions.unreadInView`), read once. `null` when they could
     * not be read.
     */
    suspend fun unreadInView(folder: String, label: String?): List<String>?

    /**
     * The message [messageId] without its body, or `null` while none is stored, and again on every
     * change to it: the composer follows its draft through this, never through [messages]. Emits
     * nothing until answered. ⚠ Not named, and its folder as stored: it tells a change, not a row.
     */
    fun watchMessage(messageId: String): Flow<MailMessageSummary?>

    /** Every label and user folder, unordered. Emits nothing until they have been read. */
    fun labels(): Flow<List<MailLabelInfo>>

    /**
     * The messages of one thread, oldest first, with bodies, attachments and delivery state.
     * ⚠ As [messages]: the first emission is an answer, so an empty one means the thread is gone.
     */
    fun thread(threadId: String): Flow<List<MailMessageDetail>>

    /**
     * Every message with the plain-text body its row carries, for device-local search
     * (`MailSearch`). ⚠ The one listing read that projects `body`: subscribe only while a query is
     * being answered. `""` where the row carries no body. As [messages]: the first emission is an
     * answer, and a failed read emits nothing.
     */
    fun searchable(): Flow<List<MailSearchEntry>>

    /**
     * The contacts whose remote images load without asking, by fingerprint
     * (`MailPreferences.ImagesAlwaysFrom`). ⚠⚠ Starts empty, and a failed read is empty: an
     * unknown answer never loads an image the user did not ask for.
     */
    fun imagesAlwaysFrom(): Flow<Set<String>>

    /**
     * Adds the contact [fingerprint] to the contacts whose remote images load without asking, or
     * takes them off it. ⚠⚠ Changes the list as stored, read just before, never a copy the caller
     * holds: a write from a list not yet read would drop every other contact on every device.
     * `false` when the list could not be read or the write did not land; nothing changed then.
     */
    suspend fun setImagesAlwaysFrom(fingerprint: String, always: Boolean): Boolean

    /**
     * The internet addresses the user has said are theirs (`MailPreferences.OwnAddresses`), for
     * naming. Starts empty; a failed read is empty.
     */
    fun ownAddresses(): Flow<Set<String>>

    /** The addresses as stored now, or `null` when they could not be read. For the import. */
    suspend fun readOwnAddresses(): Set<String>?

    /**
     * Adds [address] to the user's own addresses, or takes it off, reading the stored list just
     * before writing, as [setImagesAlwaysFrom] does. `false` when [address] is not one address, the
     * list could not be read, or the write did not land.
     */
    suspend fun setOwnAddress(address: String, own: Boolean): Boolean

    /**
     * The addresses the user registered to receive internet mail at
     * (`MailPreferences.ReceivingAddresses`). Starts empty; a failed read is empty.
     */
    fun receivingAddresses(): Flow<Set<String>>

    /**
     * The domain the user's address is on (D18), which the receiving dialog offers alone. The
     * mail server decides what it hands out; a build for the local stack names its own domain.
     */
    val receivingDomain: String get() = MailAddressRules.DEFAULT_DOMAIN

    /**
     * Registers [address] with the mail server's address registry, so internet mail to it reaches
     * the user's inbox (`RegisterMailAddress`, §3.10 *The inbox*). Once registered, the address is
     * listed in [receivingAddresses] and joins the user's own addresses; a failed list write
     * changes nothing on the server and is not reported. [AddressRegistration.LIMIT] names the address
     * the account already holds: registering that one here moves its mail to this inbox.
     */
    suspend fun registerAddress(address: String): AddressAnswer

    /**
     * Takes [address] off the address registry (`ReleaseMailAddress`), so new internet mail to it
     * is no longer taken for the user; mail already in the inbox still arrives. Once released it
     * leaves [receivingAddresses] but stays one of the user's own addresses: what was sent to it
     * is still theirs. Answers [AddressRegistration.RELEASED] or a refusal.
     */
    suspend fun releaseAddress(address: String): AddressRegistration

    /**
     * Replaces the user's inbox key with a new one and registers every address in
     * [receivingAddresses] under it (`RotateMailInboxKey`, §3.10 *Rotating the inbox key*). Mail
     * sealed to the old key still arrives. Answers [AddressRegistration.ROTATED],
     * [AddressRegistration.ROTATED_SOME_TAKEN] or a refusal; after a refusal, calling again
     * finishes the same rotation. [AddressRegistration.FAILED], with nothing changed, when the
     * list could not be read.
     */
    suspend fun rotateInboxKey(): AddressRegistration

    /**
     * Make the draft [messageId]'s whole body and attachments reachable from the user's other
     * devices now, rather than at the next mail sync. Fire and forget: a draft not published here
     * is published by the next sync.
     */
    suspend fun publishDraft(messageId: String)

    /** The contacts mail can be addressed to, by name. */
    fun contacts(): Flow<List<MailContactOption>>

    /**
     * One message with its body, read once. `null` if it does not exist **or could not be read**:
     * a caller must never take `null` for "empty" and write over it.
     */
    suspend fun message(messageId: String): MailMessageDetail?

    /**
     * The id for a draft that does not exist yet. ⚠ Minted once by whoever writes the draft and
     * used for every save of it: an id minted per save would turn a save that was written but
     * not acknowledged into a second draft on retry.
     */
    fun newDraftId(): String

    /**
     * Write a draft under [messageId], creating it if it does not exist.
     * @param recipients `TO` recipients: contacts by fingerprint, or internet addresses (with `@`).
     * @param threadId the conversation a new draft answers; ignored for an existing draft.
     * @param fromAccountId the account it goes from (§3.11 *Sending from an account*), or `null` for
     *   Tenshu mail to contacts.
     * @param replyToMessageId the message a new draft answers, whose headers its own thread by.
     */
    suspend fun saveDraft(
        messageId: String,
        recipients: List<String>,
        subject: String,
        body: String,
        threadId: String? = null,
        fromAccountId: String? = null,
        replyToMessageId: String? = null,
    ): MailResult<Unit>

    /**
     * Queue a draft for delivery. ⚠ A local write: delivery is [sync]'s, which the caller starts
     * and need not wait for.
     */
    suspend fun send(messageId: String): MailResult<Unit>

    suspend fun move(messageIds: List<String>, folder: String): MailResult<Unit>

    suspend fun setRead(messageIds: List<String>, read: Boolean): MailResult<Unit>

    /** The id for a label that does not exist yet. ⚠ Minted once per create, as [newDraftId]. */
    fun newLabelId(): String

    /** Make a label or user folder ([kind] is `MailLabel.Kind`) under [parentId], last among its siblings. */
    suspend fun createLabel(labelId: String, kind: String, name: String, color: String, parentId: String?): MailResult<Unit>

    suspend fun updateLabel(labelId: String, name: String, color: String, notify: Boolean): MailResult<Unit>

    /** Delete a label or folder for good. A folder's mail then shows under Archive. */
    suspend fun deleteLabel(labelId: String): MailResult<Unit>

    /** Put [labelId] just before [beforeLabelId] among its siblings, or last. */
    suspend fun reorderLabel(labelId: String, beforeLabelId: String?): MailResult<Unit>

    /** Put a label (or `MailLabel.STARRED`) on every message of [messageIds], as the user. */
    suspend fun applyLabel(messageIds: List<String>, labelId: String): MailResult<Unit>

    /** Take a label off every message of [messageIds], as the user. */
    suspend fun removeLabel(messageIds: List<String>, labelId: String): MailResult<Unit>

    /** Delete for good, on every device. ⚠ Not "move to Trash". */
    suspend fun delete(messageIds: List<String>): MailResult<Unit>

    suspend fun addAttachment(messageId: String, fileName: String, mimeType: String, bytes: ByteArray): MailResult<Unit>

    /**
     * Import one internet message ([bytes], as a file holds it), filed by what its exporter said of
     * it. Importing the same bytes again changes nothing. `false` for a message left out because
     * the exporter marked it deleted. See [MailImporter], which reads a whole file.
     * [ownAddresses] are the user's: mail from them that the exporter said nothing of is theirs.
     * With [gmailLabels] (`MailImportScan.gmailLabelsInEnglish`), the labels the user made in Gmail
     * are put on it.
     */
    suspend fun importMessage(
        bytes: ByteArray,
        ownAddresses: Set<String> = emptySet(),
        gmailLabels: Boolean = false,
        thunderbirdFlags: Int? = null,
    ): MailResult<Boolean>

    suspend fun removeAttachment(messageId: String, attachmentId: String): MailResult<Unit>

    /** The bytes, or a `null` success when this device does not have them (yet, or ever). */
    suspend fun attachmentData(attachmentId: String): MailResult<ByteArray?>

    /** Deliver what is owed and collect what arrived. */
    suspend fun sync(): MailResult<MailSyncSummary>

    /**
     * The accounts at other providers whose mail this realm mirrors (`mail-private-email-service.md`
     * §3.11), unordered. Emits nothing until they have been read.
     */
    fun accounts(): Flow<List<MailAccountInfo>>

    /**
     * Signs in to [setup]'s server with [password] and, only if that worked, saves the account; the
     * password stays in Control on this device. ⚠ [password] must not be kept by the caller.
     */
    suspend fun addAccount(setup: MailAccountSetup, password: String): AccountAnswer

    /**
     * Signs in to [sending]'s server with the account's own login and, only if that worked, keeps it
     * as the server the account sends through. Only on the device that holds the login.
     */
    suspend fun setAccountSending(accountId: String, sending: MailSendingSetup): AccountAnswer

    /**
     * Asks Control for [address]'s servers by its domain (§3.11 *Adding the accounts people have,
     * free first*, step 2). `null` when nothing was found, or this Control cannot look.
     */
    suspend fun discoverServers(address: String): MailDiscovery? = null

    /** Removes the account; its mail stays, out of the Inbox into Archive. */
    suspend fun removeAccount(accountId: String): MailResult<Unit>

    /** Mirrors now rather than at Control's next turn: after an account is added. */
    suspend fun mirrorAccounts(): MailResult<Unit>
}

/** What one exchange did, for the one line a screen shows about it. */
data class MailSyncSummary(
    val received: Int,
    val delivered: Int,
    val failed: Int,
    /** Copies still owed after the run: this device could not send them yet, or another device has to. */
    val pending: Int,
    /** `MailSyncResult.Outcome` values. */
    val sendOutcome: String,
    val collectOutcome: String,
    /** Internet mail this device could not open or store in this run; it stays on the server (§3.10). */
    val held: Int = 0,
)
