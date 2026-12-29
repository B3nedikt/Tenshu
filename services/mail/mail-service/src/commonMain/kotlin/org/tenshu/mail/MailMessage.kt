package org.tenshu.mail

import org.tenshu.core.Composite
import org.tenshu.core.TBoolean
import org.tenshu.core.TString
import org.tenshu.core.core.TContext
import org.tenshu.core.core.create
import org.tenshu.core.entity.CompositeDataIdProvider
import org.tenshu.core.entity.Entity
import org.tenshu.core.entity.StringDataIdProviderSchema
import org.tenshu.core.number.TInteger
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.boolean
import org.tenshu.core.schema.composite
import org.tenshu.core.schema.int
import org.tenshu.core.schema.string
import org.tenshu.core.schema.stringDataId
import org.tenshu.core.trait.ConflictStrategy
import org.tenshu.core.trait.SyncStrategy
import org.tenshu.core.trait.Syncable

/**
 * One mail message in the user's own realm: a received message, one the user sent, or a draft
 * (`docs/proposals/mail-private-email-service.md` §3.6).
 *
 * Personal-realm `Syncable(Eager)`: ciphertext to every server, like any entity. This row is the
 * **durable** copy of a message; the mail server's mailbox is only how it got here.
 *
 * **The parity shape** (§3.6, *Toward parity*): every field Proton-level mail needs on the row a
 * folder listing reads, so later features add rows rather than reshape this one. One folder per
 * message. Labels live in rows of their own; a long or HTML body and the attachments are content
 * pieces of [contentId] (`MailAttachment`), with their bytes on the realm's content plane.
 *
 * ## The row has independent halves, each with its own clock
 *
 *  - **Content** — everything from [threadId] to [sentAtEpochMs]. Taken *whole* from one side by
 *    `MailMessageMerger`: a sent message beats a draft, then the later edit. Fixed once a message
 *    is sent or received; only an unsent draft's content changes.
 *  - **Receipt** — [receivedAtEpochMs], the earlier of two devices' collections.
 *  - **State** — four independent registers, each with its own stamp: [folder], [read],
 *    [snoozedUntilEpochMs], [category] (which also records whether the user set it). Two
 *    devices changing different registers both keep their change.
 *  - **Flags** — [answered] and [forwarded], which only ever become true.
 *
 * ⚠⚠ **A collected message carries every state stamp at `0`**, so any state the user actually
 * set outranks a copy collected later by another device. **A writer that changes a register must
 * advance that register's stamp** past the clock and past the stored stamp, and must carry every
 * other register across untouched.
 *
 * ⚠⚠ **Every write of this row is a replace-write.** Write it only through [MailMessageValues]
 * (`existing.values().copy(…)`), so no writer can drop a field it does not know about.
 */
interface MailMessage : Composite {

    override val schema: CompositeSchema get() = Schema

    /**
     * The row key. For a message written on this user's devices, the id the client chose. For a
     * received message, **never the sender's id as sent**: see `receivedMailMessageId`.
     */
    val messageId: TString get() = getField(Field.MESSAGE_ID)

    /**
     * The conversation this message belongs to. A new conversation's id is its first message's
     * id; a reply copies it. ⚠ For received mail it is the sender's word, and is unguessable
     * rather than verified: anyone who was sent a message of a thread can add to it.
     */
    val threadId: TString get() = getField(Field.THREAD_ID)

    /** One of [MailOrigin]. ⚠ The test for "mine": never inferred from the parties. */
    val origin: TString get() = getField(Field.ORIGIN)

    /**
     * Which of the user's own addresses the message was sent from or delivered to; `""` for the
     * pairwise contact address of M0 (§3.5).
     */
    val identity: TString get() = getField(Field.IDENTITY)

    /** The parties, as [MailParty.encode] writes them. Read with [parties]. */
    val partiesEncoded: TString get() = getField(Field.PARTIES)

    val subject: TString get() = getField(Field.SUBJECT)

    /** The start of the body as a listing shows it ([MailMessageValues.previewOf]). */
    val preview: TString get() = getField(Field.PREVIEW)

    /**
     * The plain-text body as far as it stays on the row: the whole body when [bodyFormat] is
     * [MailBodyFormat.INLINE], else at most [MailBodyFormat.INLINE_MAX_CHARS] of a plain-text
     * reading of the off-row body. ⚠ Eager on every device, so search can read it locally.
     */
    val body: TString get() = getField(Field.BODY)

    /**
     * One of [MailBodyFormat]: [MailBodyFormat.INLINE] when [body] is the whole body, else the
     * format of the full body, which is a content piece of [contentId] (`MailAttachment.Kind.BODY`).
     */
    val bodyFormat: TString get() = getField(Field.BODY_FORMAT)

    /**
     * The off-row content of this version of the message (the full body when [bodyFormat] says
     * there is one, and the attachments), or `""` for none. ⚠⚠ A new draft revision with off-row
     * content takes a **new** id, so the pieces always belong to the content the merger chose and can never be paired with another
     * device's version of it.
     */
    val contentId: TString get() = getField(Field.CONTENT_ID)

    /**
     * How many attachments this version of the content has (`MailAttachment`). ⚠⚠ The count is
     * what tells a complete set from one still arriving by sync: the rows are separate, and a
     * message must never be sent with fewer than it names.
     */
    val attachmentCount: TInteger get() = getField(Field.ATTACHMENT_COUNT)

    /** The whole message's size in bytes, attachments included. */
    val sizeBytes: TInteger get() = getField(Field.SIZE_BYTES)

    /** The internet `Message-ID`, or `""` for Tenshu-to-Tenshu mail. */
    val internetMessageId: TString get() = getField(Field.INTERNET_MESSAGE_ID)

    /** The internet `In-Reply-To`, or `""`. */
    val inReplyTo: TString get() = getField(Field.IN_REPLY_TO)

    /** The internet `References`, ids separated by spaces as in the header, or `""`. */
    val references: TString get() = getField(Field.REFERENCES)

    /** One of [MailSecurity]: how the message reached this device. */
    val security: TString get() = getField(Field.SECURITY)

    /** Why the edge filed the message as spam, or `""`. */
    val spamReason: TString get() = getField(Field.SPAM_REASON)

    /** The `List-Unsubscribe` target, or `""`. */
    val listUnsubscribe: TString get() = getField(Field.LIST_UNSUBSCRIBE)

    /** Where the sender asked for a read receipt to go, or `""`. */
    val readReceiptTo: TString get() = getField(Field.READ_RECEIPT_TO)

    /** When the **sender** asked the message to expire, or `0`. Content, not state. */
    val expiresAtEpochMs: TInteger get() = getField(Field.EXPIRES_AT_EPOCH_MS)

    /** When the content was last written by its author, in epoch milliseconds. */
    val editedAtEpochMs: TInteger get() = getField(Field.EDITED_AT_EPOCH_MS)

    /**
     * When the author sent it, by the author's clock; `0` for a draft that has not been sent.
     * ⚠ `0` is the test for "still a draft", and is what makes the content editable.
     */
    val sentAtEpochMs: TInteger get() = getField(Field.SENT_AT_EPOCH_MS)

    /** When this user's device collected it; `0` for a message the user wrote. */
    val receivedAtEpochMs: TInteger get() = getField(Field.RECEIVED_AT_EPOCH_MS)

    /** One of [MailFolder], or a folder a newer version knows ([MailFolder.isWellFormed]). */
    val folder: TString get() = getField(Field.FOLDER)

    /** When the user last changed [folder]; `0` = never. */
    val folderChangedAtEpochMs: TInteger get() = getField(Field.FOLDER_CHANGED_AT_EPOCH_MS)

    val read: TBoolean get() = getField(Field.READ)

    /** When the user last changed [read]; `0` = never. */
    val readChangedAtEpochMs: TInteger get() = getField(Field.READ_CHANGED_AT_EPOCH_MS)

    /** Hidden until this time, or `0` for not snoozed. */
    val snoozedUntilEpochMs: TInteger get() = getField(Field.SNOOZED_UNTIL_EPOCH_MS)

    /** When the user last changed [snoozedUntilEpochMs]; `0` = never. */
    val snoozeChangedAtEpochMs: TInteger get() = getField(Field.SNOOZE_CHANGED_AT_EPOCH_MS)

    /** The inbox category (Primary, Social, …), or `""` for none. */
    val category: TString get() = getField(Field.CATEGORY)

    /** When [category] was last set, by the user or a classifier; `0` = never. */
    val categoryChangedAtEpochMs: TInteger get() = getField(Field.CATEGORY_CHANGED_AT_EPOCH_MS)

    /** ⚠ Whether the user chose [category]. A user's choice always beats a classifier's. */
    val categoryByUser: TBoolean get() = getField(Field.CATEGORY_BY_USER)

    /** The user has replied to it. Only ever becomes true. */
    val answered: TBoolean get() = getField(Field.ANSWERED)

    /** The user has forwarded it. Only ever becomes true. */
    val forwarded: TBoolean get() = getField(Field.FORWARDED)

    companion object {
        const val ID = "tenshu/mail/message"

        val Schema: CompositeSchema = composite(
            id = ID,
            parent = Composite.Schema,
            // ⚠⚠ `ConflictStrategy.Merge`, or `MailMessageMerger` is never called: sync asks a
            // merger only for a type that declares it, and resolves every other by last writer
            // wins on the whole row, which loses one of two devices' register changes.
            traits = listOf(MailMessageDataIdProvider.Schema, Syncable(SyncStrategy.Eager, ConflictStrategy.Merge)),
            fields = {
                string(Field.MESSAGE_ID)
                string(Field.THREAD_ID)
                string(Field.ORIGIN)
                string(Field.IDENTITY)
                string(Field.PARTIES)
                string(Field.SUBJECT)
                string(Field.PREVIEW)
                string(Field.BODY)
                string(Field.BODY_FORMAT)
                string(Field.CONTENT_ID)
                int(Field.ATTACHMENT_COUNT)
                int(Field.SIZE_BYTES)
                string(Field.INTERNET_MESSAGE_ID)
                string(Field.IN_REPLY_TO)
                string(Field.REFERENCES)
                string(Field.SECURITY)
                string(Field.SPAM_REASON)
                string(Field.LIST_UNSUBSCRIBE)
                string(Field.READ_RECEIPT_TO)
                int(Field.EXPIRES_AT_EPOCH_MS)
                int(Field.EDITED_AT_EPOCH_MS)
                int(Field.SENT_AT_EPOCH_MS)
                int(Field.RECEIVED_AT_EPOCH_MS)
                string(Field.FOLDER)
                int(Field.FOLDER_CHANGED_AT_EPOCH_MS)
                boolean(Field.READ)
                int(Field.READ_CHANGED_AT_EPOCH_MS)
                int(Field.SNOOZED_UNTIL_EPOCH_MS)
                int(Field.SNOOZE_CHANGED_AT_EPOCH_MS)
                string(Field.CATEGORY)
                int(Field.CATEGORY_CHANGED_AT_EPOCH_MS)
                boolean(Field.CATEGORY_BY_USER)
                boolean(Field.ANSWERED)
                boolean(Field.FORWARDED)
            }
        )

        /** The one way to build a row: from a complete set of [values]. */
        fun create(context: TContext, values: MailMessageValues): MailMessage = with(values) {
            context.create(
                type = ID,
                fields = listOf(
                    messageId,
                    threadId,
                    origin,
                    identity,
                    MailParty.encode(parties),
                    subject,
                    preview,
                    body,
                    bodyFormat,
                    contentId,
                    attachmentCount,
                    sizeBytes,
                    internetMessageId,
                    inReplyTo,
                    references,
                    security,
                    spamReason,
                    listUnsubscribe,
                    readReceiptTo,
                    expiresAtEpochMs,
                    editedAtEpochMs,
                    sentAtEpochMs,
                    receivedAtEpochMs,
                    folder,
                    folderChangedAtEpochMs,
                    read,
                    readChangedAtEpochMs,
                    snoozedUntilEpochMs,
                    snoozeChangedAtEpochMs,
                    category,
                    categoryChangedAtEpochMs,
                    categoryByUser,
                    answered,
                    forwarded,
                ),
            )
        }
    }

    object Field {
        const val MESSAGE_ID = "$ID/messageId"
        const val THREAD_ID = "$ID/threadId"
        const val ORIGIN = "$ID/origin"
        const val IDENTITY = "$ID/identity"
        const val PARTIES = "$ID/parties"
        const val SUBJECT = "$ID/subject"
        const val PREVIEW = "$ID/preview"
        const val BODY = "$ID/body"
        const val BODY_FORMAT = "$ID/bodyFormat"
        const val CONTENT_ID = "$ID/contentId"
        const val ATTACHMENT_COUNT = "$ID/attachmentCount"
        const val SIZE_BYTES = "$ID/sizeBytes"
        const val INTERNET_MESSAGE_ID = "$ID/internetMessageId"
        const val IN_REPLY_TO = "$ID/inReplyTo"
        const val REFERENCES = "$ID/references"
        const val SECURITY = "$ID/security"
        const val SPAM_REASON = "$ID/spamReason"
        const val LIST_UNSUBSCRIBE = "$ID/listUnsubscribe"
        const val READ_RECEIPT_TO = "$ID/readReceiptTo"
        const val EXPIRES_AT_EPOCH_MS = "$ID/expiresAtEpochMs"
        const val EDITED_AT_EPOCH_MS = "$ID/editedAtEpochMs"
        const val SENT_AT_EPOCH_MS = "$ID/sentAtEpochMs"
        const val RECEIVED_AT_EPOCH_MS = "$ID/receivedAtEpochMs"
        const val FOLDER = "$ID/folder"
        const val FOLDER_CHANGED_AT_EPOCH_MS = "$ID/folderChangedAtEpochMs"
        const val READ = "$ID/read"
        const val READ_CHANGED_AT_EPOCH_MS = "$ID/readChangedAtEpochMs"
        const val SNOOZED_UNTIL_EPOCH_MS = "$ID/snoozedUntilEpochMs"
        const val SNOOZE_CHANGED_AT_EPOCH_MS = "$ID/snoozeChangedAtEpochMs"
        const val CATEGORY = "$ID/category"
        const val CATEGORY_CHANGED_AT_EPOCH_MS = "$ID/categoryChangedAtEpochMs"
        const val CATEGORY_BY_USER = "$ID/categoryByUser"
        const val ANSWERED = "$ID/answered"
        const val FORWARDED = "$ID/forwarded"
    }
}

/** Who wrote a message: this user, or someone who sent it to them. */
object MailOrigin {
    const val OWN = "OWN"
    const val RECEIVED = "RECEIVED"

    val ALL: Set<String> = setOf(OWN, RECEIVED)
}

/** How a message reached this device. Strings, so the edge's values arrive without a reshape. */
object MailSecurity {
    /** Written on this user's devices. */
    const val LOCAL = "LOCAL"

    /** Sealed end to end between two contacts from the invitation handshake (§3.7). */
    const val CONTACT_SEALED = "CONTACT_SEALED"

    /**
     * Read from a file the user chose (`ImportMailMessage`). ⚠ Nothing about it was checked: its
     * sender, date and every other field are the file's word.
     */
    const val IMPORTED = "IMPORTED"

    /**
     * Received from the internet through the mail edge (§3.10), with the edge's authentication
     * results after it: `INTERNET;spf=…;dkim=…;dmarc=…;arc=…` ([ofEdge]). ⚠ The message's own
     * fields are the sender's word; only these results are the edge's.
     */
    const val INTERNET = "INTERNET"

    /**
     * Mirrored from an account at another provider (§3.11): `ACCOUNT;<accountId>` ([ofAccount]).
     * ⚠⚠ The provider stored and could read it: never shown as protected, and nothing about its
     * sender was checked here.
     */
    const val ACCOUNT = "ACCOUNT"

    /** The `security` value of a message mirrored from the account [accountId]. */
    fun ofAccount(accountId: String): String = "$ACCOUNT;$accountId"

    /** The account a message was mirrored from, or `null` for any other message. */
    fun accountIdOf(security: String): String? =
        security.takeIf { it.startsWith("$ACCOUNT;") }?.substringAfter(';')?.takeIf { it.isNotEmpty() }

    /** The verdicts the edge reports; anything else is stored as `none`. */
    val RESULTS: Set<String> = setOf("pass", "fail", "softfail", "neutral", "none", "policy", "temperror", "permerror")

    /** The `security` value of a message the edge delivered with these results. */
    fun ofEdge(spf: String, dkim: String, dmarc: String, arc: String): String {
        fun known(result: String) = result.lowercase().takeIf { it in RESULTS } ?: "none"
        return "$INTERNET;spf=${known(spf)};dkim=${known(dkim)};dmarc=${known(dmarc)};arc=${known(arc)}"
    }

    /** The edge's results in [security], by check name; empty for mail that did not come through the edge. */
    fun edgeResultsOf(security: String): Map<String, String> {
        val parts = security.split(';')
        if (parts.first() != INTERNET) return emptyMap()
        return parts.drop(1).mapNotNull { part ->
            val (name, value) = part.split('=', limit = 2).takeIf { it.size == 2 } ?: return@mapNotNull null
            name to value
        }.toMap()
    }

    /** [security] with a DMARC pass taken back, for a row that no longer shows the sender it was given for. */
    fun withoutDmarcPass(security: String): String =
        if (security.substringBefore(';') == INTERNET) security.replace(";dmarc=pass", ";dmarc=none") else security

    /**
     * Whether the sender shows as verified: ⚠⚠ only on the edge's DMARC pass, which is aligned by
     * definition (§3.10 *Spam and sender trust*). Otherwise `From` is the sender's claim.
     */
    fun isVerifiedSender(security: String): Boolean = edgeResultsOf(security)["dmarc"] == "pass"

    /** The `spamReason` of mail the edge suspected: its filter's score. */
    fun spamReasonOf(score: Double): String = "edge-score=${if (score.isFinite()) score else 0.0}"
}

/** The parties, in stored order. */
fun MailMessage.parties(): List<MailParty> = MailParty.decode(partiesEncoded.get())

/** The contact fingerprints the message is addressed to with [role]. */
fun MailMessage.fingerprintsWithRole(role: String): List<String> =
    parties().filter { it.role == role && it.fingerprint.isNotEmpty() }.map { it.fingerprint }

/**
 * How a message's body is held (`mail-private-email-service.md` §3.6, *Toward parity* item 1).
 *
 * ⚠⚠ The full body of a non-[INLINE] message is a content piece of the message's `contentId`, so it
 * is chosen whole with the rest of the content by `MailMessageMerger` and can never be paired with
 * another device's subject or another version's attachments.
 */
object MailBodyFormat {
    /** `MailMessage.body` is the whole body, plain text. */
    const val INLINE = ""

    /** A plain-text body too long for the row; `MailMessage.body` holds its start. */
    const val TEXT = "text/plain"

    /** An HTML body; `MailMessage.body` holds the start of a plain-text reading of it. */
    const val HTML = "text/html"

    val OFF_ROW: Set<String> = setOf(TEXT, HTML)

    /**
     * The most of a body the row holds. Longer plain text goes off the row. ⚠ Characters, not
     * bytes: well under the envelope's 60 KiB even at four bytes a character.
     */
    const val INLINE_MAX_CHARS = 8 * 1024

    /** The largest off-row body, in bytes. Counted apart from the attachments' 25 MiB. */
    const val MAX_BYTES: Long = 2L * 1024 * 1024

    /** Whether [format] is one this version reads. */
    fun isKnown(format: String): Boolean = format == INLINE || format in OFF_ROW

    /**
     * The start of [text] the row holds for an off-row body: at most [INLINE_MAX_CHARS] characters,
     * one fewer where the cut would split a surrogate pair, which would leave a lone half that
     * encodes as U+FFFD.
     */
    fun rowStartOf(text: String): String {
        if (text.length <= INLINE_MAX_CHARS) return text
        val end = if (text[INLINE_MAX_CHARS - 1].isHighSurrogate()) INLINE_MAX_CHARS - 1 else INLINE_MAX_CHARS
        return text.substring(0, end)
    }
}

/** True when the full body is a content piece rather than the row's [MailMessage.body]. */
val MailMessage.hasOffRowBody: Boolean get() = bodyFormat.get() in MailBodyFormat.OFF_ROW

/** True when the message has at least one attachment. */
val MailMessage.hasAttachments: Boolean get() = attachmentCount.get() > 0L

/** True when this user wrote the message, as opposed to receiving it. */
val MailMessage.isOwn: Boolean get() = origin.get() == MailOrigin.OWN

/** True for a message this user wrote and has not sent: the only kind whose content may change. */
val MailMessage.isUnsentDraft: Boolean get() = isOwn && sentAtEpochMs.get() <= 0L

/** Every field of a stored row, for a replace-write: `existing.values().copy(…)`. */
fun MailMessage.values(): MailMessageValues = MailMessageValues(
    messageId = messageId.get(),
    threadId = threadId.get(),
    origin = origin.get(),
    identity = identity.get(),
    parties = parties(),
    subject = subject.get(),
    preview = preview.get(),
    body = body.get(),
    bodyFormat = bodyFormat.get(),
    contentId = contentId.get(),
    attachmentCount = attachmentCount.get(),
    sizeBytes = sizeBytes.get(),
    internetMessageId = internetMessageId.get(),
    inReplyTo = inReplyTo.get(),
    references = references.get(),
    security = security.get(),
    spamReason = spamReason.get(),
    listUnsubscribe = listUnsubscribe.get(),
    readReceiptTo = readReceiptTo.get(),
    expiresAtEpochMs = expiresAtEpochMs.get(),
    editedAtEpochMs = editedAtEpochMs.get(),
    sentAtEpochMs = sentAtEpochMs.get(),
    receivedAtEpochMs = receivedAtEpochMs.get(),
    folder = folder.get(),
    folderChangedAtEpochMs = folderChangedAtEpochMs.get(),
    read = read.get(),
    readChangedAtEpochMs = readChangedAtEpochMs.get(),
    snoozedUntilEpochMs = snoozedUntilEpochMs.get(),
    snoozeChangedAtEpochMs = snoozeChangedAtEpochMs.get(),
    category = category.get(),
    categoryChangedAtEpochMs = categoryChangedAtEpochMs.get(),
    categoryByUser = categoryByUser.get(),
    answered = answered.get(),
    forwarded = forwarded.get(),
)

/**
 * Every field of a [MailMessage], as plain values. The only input to [MailMessage.create], so a
 * new field is a compile error at every writer rather than a value one of them silently drops.
 */
data class MailMessageValues(
    val messageId: String,
    val threadId: String,
    val origin: String,
    val identity: String = "",
    val parties: List<MailParty> = emptyList(),
    val subject: String = "",
    val preview: String = "",
    val body: String = "",
    val bodyFormat: String = MailBodyFormat.INLINE,
    val contentId: String = "",
    val attachmentCount: Long = 0L,
    val sizeBytes: Long = 0L,
    val internetMessageId: String = "",
    val inReplyTo: String = "",
    val references: String = "",
    val security: String = "",
    val spamReason: String = "",
    val listUnsubscribe: String = "",
    val readReceiptTo: String = "",
    val expiresAtEpochMs: Long = 0L,
    val editedAtEpochMs: Long = 0L,
    val sentAtEpochMs: Long = 0L,
    val receivedAtEpochMs: Long = 0L,
    val folder: String,
    val folderChangedAtEpochMs: Long = 0L,
    val read: Boolean = false,
    val readChangedAtEpochMs: Long = 0L,
    val snoozedUntilEpochMs: Long = 0L,
    val snoozeChangedAtEpochMs: Long = 0L,
    val category: String = "",
    val categoryChangedAtEpochMs: Long = 0L,
    val categoryByUser: Boolean = false,
    val answered: Boolean = false,
    val forwarded: Boolean = false,
) {
    /** The internet address a screen shows as the sender: the first `From` the row holds, or `null`. */
    val shownSender: String? get() = parties.firstOrNull { it.role == MailParty.Role.FROM }?.address

    companion object {
        /** The longest [MailMessage.preview]. */
        const val PREVIEW_LENGTH = 200

        /** The listing preview of [body]: whitespace collapsed, at most [PREVIEW_LENGTH] characters. */
        fun previewOf(body: String): String =
            body.split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ").take(PREVIEW_LENGTH)
    }
}

/** Field accessors for a projected [MailMessage] row. */
val Entity<out MailMessage>.messageId: TString get() = getFieldValue(MailMessage.Field.MESSAGE_ID)

val Entity<out MailMessage>.threadId: TString get() = getFieldValue(MailMessage.Field.THREAD_ID)

val Entity<out MailMessage>.origin: TString get() = getFieldValue(MailMessage.Field.ORIGIN)

val Entity<out MailMessage>.partiesEncoded: TString get() = getFieldValue(MailMessage.Field.PARTIES)

val Entity<out MailMessage>.subject: TString get() = getFieldValue(MailMessage.Field.SUBJECT)

val Entity<out MailMessage>.preview: TString get() = getFieldValue(MailMessage.Field.PREVIEW)

val Entity<out MailMessage>.body: TString get() = getFieldValue(MailMessage.Field.BODY)

val Entity<out MailMessage>.bodyFormat: TString get() = getFieldValue(MailMessage.Field.BODY_FORMAT)

val Entity<out MailMessage>.sentAtEpochMs: TInteger
    get() = getFieldValue(MailMessage.Field.SENT_AT_EPOCH_MS)

val Entity<out MailMessage>.receivedAtEpochMs: TInteger
    get() = getFieldValue(MailMessage.Field.RECEIVED_AT_EPOCH_MS)

val Entity<out MailMessage>.folder: TString get() = getFieldValue(MailMessage.Field.FOLDER)

val Entity<out MailMessage>.security: TString get() = getFieldValue(MailMessage.Field.SECURITY)

val Entity<out MailMessage>.read: TBoolean get() = getFieldValue(MailMessage.Field.READ)

val Entity<out MailMessage>.snoozedUntilEpochMs: TInteger
    get() = getFieldValue(MailMessage.Field.SNOOZED_UNTIL_EPOCH_MS)

val Entity<out MailMessage>.category: TString get() = getFieldValue(MailMessage.Field.CATEGORY)

val Entity<out MailMessage>.attachmentCount: TInteger
    get() = getFieldValue(MailMessage.Field.ATTACHMENT_COUNT)

val Entity<out MailMessage>.contentId: TString get() = getFieldValue(MailMessage.Field.CONTENT_ID)

val Entity<out MailMessage>.editedAtEpochMs: TInteger
    get() = getFieldValue(MailMessage.Field.EDITED_AT_EPOCH_MS)

interface MailMessageDataIdProvider : CompositeDataIdProvider<MailMessage> {

    override val schema: StringDataIdProviderSchema
        get() = Schema

    companion object {
        const val ID = "tenshu/mail/message/dataIdProvider"

        val Schema: StringDataIdProviderSchema = stringDataId(
            id = ID,
            fieldRef = MailMessage.Field.MESSAGE_ID,
        )
    }
}
