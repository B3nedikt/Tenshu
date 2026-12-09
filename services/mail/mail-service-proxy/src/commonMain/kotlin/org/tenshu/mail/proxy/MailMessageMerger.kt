package org.tenshu.mail.proxy

import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.TBoolean
import org.tenshu.core.TString
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.entity.Entity
import org.tenshu.core.number.TInteger
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailMessage
import org.tenshu.mail.MailMessageValues
import org.tenshu.mail.MailParty
import org.tenshu.sync.common.SemanticMerger

/**
 * Resolves two states of one [MailMessage] by its stamps, not by which block arrived last
 * (`docs/proposals/mail-private-email-service.md` §3.6).
 *
 * ## ⚠⚠ The bug this exists for
 *
 * Both of a user's devices can collect the same new message from the mail server before either
 * has synced. The phone files it under Archive. The laptop's freshly-collected copy — in the
 * inbox, unread — then syncs with a later clock. Under last-writer-wins the laptop's copy is the
 * whole truth, and **the message the user archived is back in the inbox, unread.** A collected
 * message carries every state stamp at `0`, so here the phone's state wins whatever order the
 * blocks arrive in.
 *
 * ## The rules
 *
 *  - **Content** (thread, origin, parties, subject, bodies, headers, …, and the two content
 *    stamps) is taken whole from one side: a sent message beats a draft of it, and between two
 *    drafts the later edit wins. Never field by field, which could pair one device's subject with
 *    another's body. Off-row content travels with it by [MailMessage.contentId].
 *  - **`receivedAt`** is the earlier of the two: the message arrived when the first device got it.
 *  - **Each state register is resolved on its own** by its own stamp — folder, read, snooze, and
 *    category — so a snooze on one device and a mark-read on another both survive.
 *  - **Category: a user's choice beats a classifier's**, whatever the stamps; then the later.
 *  - **`answered` and `forwarded` only ever become true**: either side's `true` wins.
 *  - **Then the folder is repaired** if it does not fit the chosen content
 *    ([MailFolder.isAllowed]). One device can send a draft while another moves that draft back
 *    out of Trash; the merge would otherwise hold a sent message in Drafts. A folder this version
 *    does not know is kept if it is well formed: it was written by a newer client, and repairing
 *    it would undo that client's move on every device.
 *
 * ⚠⚠ **Every rule is a maximum over a total order, so the merge converges.** `existing` is
 * whatever *this* device holds, so two devices call this with the arguments swapped; a rule that
 * preferred either argument would leave them disagreeing for good. Ties are broken by comparing
 * the values themselves, never by argument position. `MailMessageMergerTest` runs every case both
 * ways round and in every order of three.
 */
class MailMessageMerger : SemanticMerger {
    override val typeId: String = MailMessage.ID

    /**
     * Every rule in [merge] compares the two values and none prefers an argument, and the row has
     * no collection, so an older state can be merged into a newer one: a change that reaches a
     * device after a later one is still applied, whichever device pushed first.
     */
    override val mergesOlderStates: Boolean get() = true

    override fun merge(sessionContext: SessionContext, existing: Data, incoming: Data): Data {
        val a = existing.values()
        val b = incoming.values()

        val content = maxOf(a, b, CONTENT_ORDER)
        val folder = maxOf(a, b, compareBy<MailMessageValues> { it.folderChangedAtEpochMs }.thenBy { it.folder })
        val read = maxOf(a, b, compareBy<MailMessageValues> { it.readChangedAtEpochMs }.thenBy { it.read })
        val snooze = maxOf(
            a, b, compareBy<MailMessageValues> { it.snoozeChangedAtEpochMs }.thenBy { it.snoozedUntilEpochMs },
        )
        val category = maxOf(
            a, b,
            compareBy<MailMessageValues> { it.categoryByUser }
                .thenBy { it.categoryChangedAtEpochMs }
                .thenBy { it.category },
        )
        val placedIn = if (MailFolder.isAllowed(content.origin, content.sentAtEpochMs, folder.folder)) {
            folder.folder
        } else {
            MailFolder.defaultFor(content.origin, content.sentAtEpochMs)
        }

        return Entity.create<MailMessage>(
            context = sessionContext.context,
            composite = MailMessage.create(
                sessionContext.context,
                content.copy(
                    // The key is the same on both sides by construction.
                    messageId = b.messageId,
                    receivedAtEpochMs = earliestNonZero(a.receivedAtEpochMs, b.receivedAtEpochMs),
                    folder = placedIn,
                    folderChangedAtEpochMs = folder.folderChangedAtEpochMs,
                    read = read.read,
                    readChangedAtEpochMs = read.readChangedAtEpochMs,
                    snoozedUntilEpochMs = snooze.snoozedUntilEpochMs,
                    snoozeChangedAtEpochMs = snooze.snoozeChangedAtEpochMs,
                    category = category.category,
                    categoryChangedAtEpochMs = category.categoryChangedAtEpochMs,
                    categoryByUser = category.categoryByUser,
                    answered = a.answered || b.answered,
                    forwarded = a.forwarded || b.forwarded,
                ),
            ),
        )
    }

    private companion object {
        /**
         * Sent beats unsent (`sentAt` is `0` for a draft), then the later edit. The remaining
         * comparisons only break exact ties, over **every content field**, and exist so the order
         * is total: two different contents can never compare equal, or which one survived would
         * depend on the argument order. ⚠ A new content field must join this list.
         */
        val CONTENT_ORDER: Comparator<MailMessageValues> = compareBy<MailMessageValues> { it.sentAtEpochMs }
            .thenBy { it.editedAtEpochMs }
            .thenBy { it.body }
            .thenBy { it.subject }
            .thenBy { MailParty.encode(it.parties) }
            .thenBy { it.threadId }
            .thenBy { it.origin }
            .thenBy { it.identity }
            .thenBy { it.preview }
            .thenBy { it.bodyFormat }
            .thenBy { it.contentId }
            .thenBy { it.attachmentCount }
            .thenBy { it.sizeBytes }
            .thenBy { it.internetMessageId }
            .thenBy { it.inReplyTo }
            .thenBy { it.references }
            .thenBy { it.security }
            .thenBy { it.spamReason }
            .thenBy { it.listUnsubscribe }
            .thenBy { it.readReceiptTo }
            .thenBy { it.expiresAtEpochMs }

        /** The earlier of two receipt times, where `0` means "not received" and never wins. */
        fun earliestNonZero(a: Long, b: Long): Long = when {
            a <= 0L -> b
            b <= 0L -> a
            else -> minOf(a, b)
        }
    }
}

/** Every field of either representation a merger is handed (see below). */
private fun Data.values(): MailMessageValues = MailMessageValues(
    messageId = string(MailMessage.Field.MESSAGE_ID),
    threadId = string(MailMessage.Field.THREAD_ID),
    origin = string(MailMessage.Field.ORIGIN),
    identity = string(MailMessage.Field.IDENTITY),
    parties = MailParty.decode(string(MailMessage.Field.PARTIES)),
    subject = string(MailMessage.Field.SUBJECT),
    preview = string(MailMessage.Field.PREVIEW),
    body = string(MailMessage.Field.BODY),
    bodyFormat = string(MailMessage.Field.BODY_FORMAT),
    contentId = string(MailMessage.Field.CONTENT_ID),
    attachmentCount = long(MailMessage.Field.ATTACHMENT_COUNT),
    sizeBytes = long(MailMessage.Field.SIZE_BYTES),
    internetMessageId = string(MailMessage.Field.INTERNET_MESSAGE_ID),
    inReplyTo = string(MailMessage.Field.IN_REPLY_TO),
    references = string(MailMessage.Field.REFERENCES),
    security = string(MailMessage.Field.SECURITY),
    spamReason = string(MailMessage.Field.SPAM_REASON),
    listUnsubscribe = string(MailMessage.Field.LIST_UNSUBSCRIBE),
    readReceiptTo = string(MailMessage.Field.READ_RECEIPT_TO),
    expiresAtEpochMs = long(MailMessage.Field.EXPIRES_AT_EPOCH_MS),
    editedAtEpochMs = long(MailMessage.Field.EDITED_AT_EPOCH_MS),
    sentAtEpochMs = long(MailMessage.Field.SENT_AT_EPOCH_MS),
    receivedAtEpochMs = long(MailMessage.Field.RECEIVED_AT_EPOCH_MS),
    folder = string(MailMessage.Field.FOLDER),
    folderChangedAtEpochMs = long(MailMessage.Field.FOLDER_CHANGED_AT_EPOCH_MS),
    read = boolean(MailMessage.Field.READ),
    readChangedAtEpochMs = long(MailMessage.Field.READ_CHANGED_AT_EPOCH_MS),
    snoozedUntilEpochMs = long(MailMessage.Field.SNOOZED_UNTIL_EPOCH_MS),
    snoozeChangedAtEpochMs = long(MailMessage.Field.SNOOZE_CHANGED_AT_EPOCH_MS),
    category = string(MailMessage.Field.CATEGORY),
    categoryChangedAtEpochMs = long(MailMessage.Field.CATEGORY_CHANGED_AT_EPOCH_MS),
    categoryByUser = boolean(MailMessage.Field.CATEGORY_BY_USER),
    answered = boolean(MailMessage.Field.ANSWERED),
    forwarded = boolean(MailMessage.Field.FORWARDED),
)

// `Entity` or bare `Composite`: a merger is handed the local state (often a lazy database
// reference wrapped in an entity) and the incoming one (materialised from the wire), and the two
// are not the same shape. The calendar mergers carry the same accessors for the same reason.

private fun Data.field(fieldId: String): Data? = when (this) {
    is Entity<*> -> getFieldValue<Data>(fieldId)
    is Composite -> getField<Data>(fieldId)
    else -> null
}

private fun Data.string(fieldId: String): String = (field(fieldId) as? TString)?.get().orEmpty()

private fun Data.boolean(fieldId: String): Boolean = (field(fieldId) as? TBoolean)?.get() ?: false

private fun Data.long(fieldId: String): Long = (field(fieldId) as? TInteger)?.get() ?: 0L
