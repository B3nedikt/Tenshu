package org.tenshu.mail.common

import org.tenshu.core.common.util.sha256
import org.tenshu.core.common.util.toHexLower
import org.tenshu.mail.mime.MailMimeMessage

/**
 * The row key of a **received** message: a hash of who sent it and the id they gave it
 * (`docs/proposals/mail-private-email-service.md` §3.6; threat model T-ML-02).
 *
 * ⚠⚠ **A sender's message id is never used as a row key as-is.** The id inside a sealed message is
 * the sender's choice. Keyed by it alone, any contact could pick the id of a message from someone
 * else — or of one of this user's own drafts — and overwrite that row. Hashing the sender's
 * fingerprint in gives each contact a key space of its own.
 *
 * It is deterministic, so two devices that collect the same message write the same row, and a
 * message the mail server replays overwrites itself.
 *
 * @param senderFingerprint the sender's `TenshuIdentity.fingerprint`, from this user's own
 *   contact row — never a value taken from the message.
 * @param wireMessageId the id the sender put in the sealed message; untrusted, any text.
 */
fun receivedMailMessageId(senderFingerprint: String, wireMessageId: String): String {
    require(senderFingerprint.isNotEmpty() && senderFingerprint.none { it == '\n' }) {
        "A received message needs its sender's fingerprint."
    }
    // The fingerprint cannot contain the separator, so where it ends is unambiguous whatever
    // the untrusted id holds.
    return sha256("$RECEIVED_ID_DOMAIN\n$senderFingerprint\n$wireMessageId".encodeToByteArray()).toHexLower()
}

private const val RECEIVED_ID_DOMAIN = "tenshu-mail-received-message-v1"

/**
 * The `contentId` of a received message's attachment set: a hash of the message and of every
 * pointer in it.
 *
 * ⚠⚠ Derived from the **content**, not from the message alone. Two devices that collect the same
 * message derive the same id and write the same rows. But a sender can post one message id twice
 * with different attachments, and two devices can each collect a different copy: under an id
 * derived from the message alone their rows would interleave into a set neither copy had. With
 * this, each copy is its own set, and the merge of the message row picks one of them whole.
 *
 * @param bodyPart the envelope's off-row body, hashed in only when there is one, so a message
 *   without one keeps the id it always had.
 */
fun receivedAttachmentContentId(
    messageId: String,
    attachments: List<MailEnvelopeAttachment>,
    bodyPart: MailEnvelopeAttachment? = null,
): String {
    // U+001F cannot appear in any field `openMail` accepted, so the fields cannot run together.
    fun pointer(it: MailEnvelopeAttachment): String =
        listOf(it.share, it.key, it.name, it.mime, it.size.toString(), it.cid, it.expiresAt.toString()).joinToString("\u001F")
    val pointers = attachments.joinToString("\u001E") { pointer(it) } +
        (bodyPart?.let { "\u001D" + pointer(it) } ?: "")
    return sha256("$RECEIVED_ATTACHMENTS_DOMAIN\n$messageId\n$pointers".encodeToByteArray()).toHexLower()
}

private const val RECEIVED_ATTACHMENTS_DOMAIN = "tenshu-mail-received-attachments-v1"

/**
 * The row key of an **imported** message: a hash of its bytes
 * (`docs/proposals/mail-private-email-service.md` §3.9 *Importing mail*).
 *
 * ⚠⚠ Never its `Message-ID`: that is the file's word, and a key taken from it would let one
 * message overwrite another (T-ML-02). From the bytes, importing the same file again, on this
 * device or another, writes the same row.
 */
fun importedMailMessageId(raw: ByteArray): String =
    sha256(IMPORTED_ID_DOMAIN.encodeToByteArray() + raw).toHexLower()

private const val IMPORTED_ID_DOMAIN = "tenshu-mail-imported-message-v1\n"

/**
 * The row key of a message **mirrored from an account at another provider**: where the server keeps
 * it (`docs/proposals/mail-private-email-service.md` §3.11 *Accounts and the one-way mirror*).
 *
 * ⚠⚠ Never its `Message-ID` or its bytes: the same message in two mailboxes is two messages on an
 * IMAP server, and a sender's `Message-ID` would let one message overwrite another. On Gmail
 * ([gmailMessageId] given) the id Gmail gives the message, which is the same in every label, so the
 * message is one row; elsewhere its mailbox, `UIDVALIDITY` and UID. A run that repeats writes the
 * same row.
 */
fun accountMailMessageId(
    accountId: String,
    mailbox: String,
    uidValidity: Long,
    uid: Long,
    gmailMessageId: String? = null,
): String {
    val place = if (gmailMessageId != null) "gmail\n$gmailMessageId" else "imap\n$mailbox\n$uidValidity\n$uid"
    return sha256("$ACCOUNT_ID_DOMAIN$accountId\n$place".encodeToByteArray()).toHexLower()
}

private const val ACCOUNT_ID_DOMAIN = "tenshu-mail-account-message-v1\n"

/**
 * The `contentId` of an imported message's pieces as the reader of version [readerVersion]
 * (`MailMime.READER_VERSION`) reads them: one per message and reader, as its bytes fix them. Version
 * 1 keeps the id every import had before readers were versioned.
 */
fun importedMailContentId(messageId: String, readerVersion: Int = 1): String =
    if (readerVersion <= 1) {
        sha256("$IMPORTED_CONTENT_DOMAIN\n$messageId".encodeToByteArray()).toHexLower()
    } else {
        sha256("$IMPORTED_CONTENT_DOMAIN\n$messageId\nreader $readerVersion".encodeToByteArray()).toHexLower()
    }

/**
 * The `contentId` of an imported message read as the user's unsent draft (a Gmail draft): its own,
 * never a reading's, since a draft's pieces differ from a received reading's of the same file (its
 * body is plain text). ⚠⚠ Without the reader's version: a draft is never read again.
 */
fun importedDraftContentId(messageId: String): String =
    sha256("$IMPORTED_CONTENT_DOMAIN\n$messageId\ndraft".encodeToByteArray()).toHexLower()

private const val IMPORTED_CONTENT_DOMAIN = "tenshu-mail-imported-content-v1"

/**
 * The thread of an internet message: a hash of the first id of its `References` chain (the
 * thread's root), else of what it replies to, else of its own `Message-ID`. `null` when it has
 * none, and it is a thread of its own.
 *
 * ⚠ A message from Gmail's Takeout is in the thread Gmail put it in ([MailMimeMessage.gmailThreadId]),
 * whatever its `References` say: Gmail also joins mail by subject that names no other message,
 * and the user's threads should stay as Gmail showed them. Hashed in its own domain, so a Gmail
 * thread id can never equal a `References` root.
 *
 * ⚠ Hashed so a thread id never carries the sender's text. The ids are the senders' word, so
 * a message can claim a place in any thread whose root id it names; it can only join a thread,
 * never change a message in it.
 */
fun internetThreadId(message: MailMimeMessage): String? {
    message.gmailThreadId?.let { return sha256("$GMAIL_THREAD_DOMAIN\n$it".encodeToByteArray()).toHexLower() }
    val root = message.references.firstOrNull()
        ?: message.inReplyTo.firstOrNull()
        ?: message.messageId.ifEmpty { null }
        ?: return null
    return sha256("$INTERNET_THREAD_DOMAIN\n$root".encodeToByteArray()).toHexLower()
}

private const val INTERNET_THREAD_DOMAIN = "tenshu-mail-internet-thread-v1"

private const val GMAIL_THREAD_DOMAIN = "tenshu-mail-gmail-thread-v1"
