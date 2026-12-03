package app.tenshu.mail.model

import app.tenshu.error.ErrorCopyKey

/** A folder of the mailbox, as the sidebar lists it. [id] is a `MailFolder` value. */
data class MailboxFolder(val id: String, val unread: Int)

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
)

/** One attachment of a message. */
data class MailAttachmentInfo(
    val attachmentId: String,
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Long,
    /** The transit copy is gone and this device never fetched it. */
    val unavailable: Boolean,
)

/** One message of an open conversation, with its body. */
data class MailMessageDetail(
    val summary: MailMessageSummary,
    val body: String,
    val attachments: List<MailAttachmentInfo>,
    /** Deliveries of this message still owed, or given up: recipient fingerprint to outbox state. */
    val outbox: Map<String, String>,
)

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
