package app.tenshu.mail.data

import app.tenshu.mail.model.MailContactOption
import app.tenshu.mail.model.MailLabelInfo
import app.tenshu.mail.model.MailMessageDetail
import app.tenshu.mail.model.MailMessageSummary
import app.tenshu.mail.model.MailResult
import app.tenshu.mail.model.MailSearchEntry
import kotlinx.coroutines.flow.Flow

/**
 * What the Mail screens read and write (`docs/proposals/mail-private-email-service.md` §3.9).
 *
 * ⚠ Reads are flows that re-emit when a row changes, wherever the change came from: this device,
 * another of the user's devices, or a message that just arrived. A screen never re-queries.
 * ⚠ A write returns a [MailResult]; it never throws for a refused or failed operation.
 */
interface MailRepository {

    /**
     * Every message, without bodies, with the labels each carries. Folder rows and unread counts
     * are derived from this. ⚠ A message in a user folder that no longer exists comes with
     * `folder = ARCHIVE` (`MailFolder.listedAs`), so it is never out of sight.
     * ⚠ Emits nothing until the mailbox has been read: the first emission is an answer.
     */
    fun messages(): Flow<List<MailMessageSummary>>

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
     * @param recipientFingerprints contacts, as `TO` recipients.
     * @param threadId the conversation a new draft answers; ignored for an existing draft.
     */
    suspend fun saveDraft(
        messageId: String,
        recipientFingerprints: List<String>,
        subject: String,
        body: String,
        threadId: String? = null,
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
)
