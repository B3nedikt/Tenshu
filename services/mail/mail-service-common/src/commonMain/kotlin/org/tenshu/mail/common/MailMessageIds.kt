package org.tenshu.mail.common

import org.tenshu.core.common.util.sha256
import org.tenshu.core.common.util.toHexLower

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
