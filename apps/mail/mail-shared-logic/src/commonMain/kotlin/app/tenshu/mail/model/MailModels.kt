package app.tenshu.mail.model

import app.tenshu.error.ErrorCopyKey
import org.tenshu.mail.MailLabel
import org.tenshu.mail.MailBodyFormat
import org.tenshu.mail.MailDocument
import org.tenshu.mail.MailHtml

/**
 * A folder of the mailbox, as the sidebar lists it. [id] is a `MailFolder` value or a user
 * folder's label id. [name] is a user folder's name, `""` for a system folder (the UI names those);
 * [depth] is how far a user folder is nested.
 */
data class MailboxFolder(val id: String, val unread: Int, val name: String = "", val depth: Int = 0)

/** A label or user folder (`MailLabel`), with how deep it sits in the tree it is listed in. */
data class MailLabelInfo(
    val labelId: String,
    /** `MailLabel.Kind`. */
    val kind: String,
    val parentId: String,
    val name: String,
    /** `#RRGGBB`, or `""` for the default colour. */
    val color: String,
    val notify: Boolean,
    val order: Long,
    val depth: Int = 0,
)

/** One party of a message, ready to show. */
data class MailPerson(
    /** The contact key fingerprint, or `""` for an internet address. */
    val fingerprint: String,
    /** The internet address, or `""` for a contact. */
    val address: String,
    /** The best name there is: the contact's, else what the message said, else `""`. */
    val name: String,
)

/** One message as a listing shows it. No body: a listing never reads one. */
data class MailMessageSummary(
    val messageId: String,
    val threadId: String,
    val own: Boolean,
    val sender: MailPerson?,
    val recipients: List<MailPerson>,
    val subject: String,
    val preview: String,
    /** When to sort and show it by: sent for own mail, received otherwise, last edit for a draft. */
    val atEpochMs: Long,
    val folder: String,
    val read: Boolean,
    val draft: Boolean,
    val attachmentCount: Int,
    /** The labels the message carries, `MailLabel.STARRED` included. */
    val labels: Set<String> = emptySet(),
)

/** One row of a folder listing: a conversation, as far as that folder shows it. */
data class MailConversation(
    /** What tells this row from every other in its folder: the thread, or in Drafts the draft. */
    val key: String,
    val threadId: String,
    /** The newest message the row stands for; opening the row opens its thread. */
    val latest: MailMessageSummary,
    /** Everyone in the counted messages, newest first, without repeats. */
    val participants: List<MailPerson>,
    /** How many messages the row stands for. */
    val count: Int,
    val unread: Boolean,
    val hasAttachments: Boolean,
    /** Every label on the messages the row stands for, `MailLabel.STARRED` included. */
    val labels: Set<String> = emptySet(),
    /** Where the messages the row stands for live: a label view shows it beside the row. */
    val folders: List<String> = emptyList(),
) {
    val starred: Boolean get() = MailLabel.STARRED in labels
}

/** One attachment of a message. */
data class MailAttachmentInfo(
    val attachmentId: String,
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Long,
    /** The transit copy is gone and this device never fetched it. */
    val unavailable: Boolean,
    /** The `Content-ID` an HTML body names this part by (`cid:`), or `""`. */
    val inlineCid: String = "",
)

/** One message of an open conversation, with its body. */
data class MailMessageDetail(
    val summary: MailMessageSummary,
    /** The body as the row holds it: the whole body, or the plain start of an off-row one ([fullBodyId]). */
    val body: String,
    val attachments: List<MailAttachmentInfo>,
    /** Deliveries of this message still owed, or given up: recipient fingerprint to outbox state. */
    val outbox: Map<String, String>,
    /** `MailBodyFormat`: `""` when [body] is the whole body. */
    val bodyFormat: String = "",
    /**
     * The piece that holds the whole body, read like an attachment, or `null` when [body] is all of
     * it. ⚠ Shown only through [readableBody] and, for HTML, [readableDocument].
     */
    val fullBodyId: String? = null,
    /**
     * `false` when [body] is only the row's start of an off-row body because the whole body could
     * not be read on this device yet. ⚠⚠ Such a detail must never seed a composer.
     */
    val wholeBody: Boolean = true,
    /**
     * An HTML body read whole, as text and structure for the screen to render, or `null`: then
     * [body] is what is shown. [body] stays the plain-text reading, which a reply quotes and a
     * search reads.
     */
    val document: MailDocument? = null,
)

/**
 * The bytes of a full body as text to show: plain text as it is, HTML through
 * `MailHtml.toPlainText`, which loads nothing and runs nothing.
 */
fun readableBody(bodyFormat: String, bytes: ByteArray): String {
    val text = bytes.decodeToString()
    return if (bodyFormat == MailBodyFormat.HTML) MailHtml.toPlainText(text) else text
}

/**
 * The bytes of an HTML full body as text and structure to render, through `MailHtml.toDocument`,
 * which keeps no image source and no link but a web one; `null` for any other format.
 */
fun readableDocument(bodyFormat: String, bytes: ByteArray): MailDocument? =
    if (bodyFormat == MailBodyFormat.HTML) MailHtml.toDocument(bytes.decodeToString()) else null

/** A contact a message can be addressed to. */
data class MailContactOption(val fingerprint: String, val name: String)

/**
 * The outcome of a write. ⚠ A failure carries a key and, for a refused parameter, the service's
 * reason code, never a sentence: the UI writes the copy (docs/agent.md, *Errors*).
 */
sealed interface MailResult<out T> {
    data class Success<T>(val value: T) : MailResult<T>
    data class Failure(val key: ErrorCopyKey, val reason: String? = null) : MailResult<Nothing>
}
