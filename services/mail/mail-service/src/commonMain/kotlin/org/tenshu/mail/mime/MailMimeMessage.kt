package org.tenshu.mail.mime

/**
 * An internet message as [MailMime.read] reads it: what Mail keeps of it, decoded, and nothing it
 * would have to interpret again (`docs/proposals/mail-private-email-service.md` §3.2 step 5).
 *
 * ⚠⚠ Every field is the **sender's claim**. `From` in particular is whatever the message says:
 * who sent it is known only from what the edge checked (SPF, DKIM, DMARC), never from here.
 */
data class MailMimeMessage(
    val from: List<MailMimeAddress>,
    val replyTo: List<MailMimeAddress>,
    val to: List<MailMimeAddress>,
    val cc: List<MailMimeAddress>,
    val bcc: List<MailMimeAddress>,
    /** `""` when there is none. */
    val subject: String,
    /** The `Date` header, or `null` when it is missing or cannot be read. */
    val dateEpochMs: Long?,
    /** The `Message-ID`, without its angle brackets; `""` when there is none. */
    val messageId: String,
    val inReplyTo: List<String>,
    /** At most [MailMime.MAX_IDS]: the first (the thread's root) and the newest. */
    val references: List<String>,
    /** The `List-Unsubscribe` targets, in order (`mailto:` and `https:` alike, unchecked). */
    val listUnsubscribe: List<String>,
    /** Where a read receipt is asked to go (`Disposition-Notification-To`), or `""`. */
    val readReceiptTo: String,
    /** The plain-text body, line ends as `\n`; `null` when the message has none. */
    val textBody: String?,
    /** The HTML body, as sent; `null` when the message has none. */
    val htmlBody: String?,
    val attachments: List<MailMimeAttachment>,
    /** What could not be read as written. Empty for a well-formed message. */
    val problems: Set<MailMimeProblem>,
    /**
     * The labels Gmail's Takeout put on it (`X-Gmail-Labels`), decoded and unquoted, in order; at
     * most [MailMime.MAX_IDS]. ⚠ Read only where Takeout writes it, as the first two fields beside
     * `X-GM-THRID`: lower down it is a header the sender wrote.
     */
    val gmailLabels: List<String> = emptyList(),
    /**
     * The Gmail thread Takeout says it belongs to (`X-GM-THRID`, Gmail's decimal thread id), or
     * `null`. ⚠ Read only where Takeout writes it, as the first two fields beside
     * `X-Gmail-Labels`, and only when it is the decimal number Gmail writes.
     */
    val gmailThreadId: String? = null,
    /**
     * Thunderbird's flags for it (`X-Mozilla-Status`, hexadecimal), or `null`. ⚠ Read only as the
     * first field, where Thunderbird writes it.
     */
    val mozillaStatus: Int? = null,
    /**
     * The mailboxes it was delivered to (`Delivered-To`, `X-Original-To`), lower-cased, at most
     * [MailMime.MAX_IDS]. Written by servers along the way, so a hint and never proof: the import
     * only asks the user about the one most of a file names.
     */
    val deliveredTo: List<String> = emptyList(),
)

/** One mailbox of an address header. */
data class MailMimeAddress(
    /** `local@domain`, the domain lower-cased. */
    val address: String,
    /** The display name, decoded; `""` when there is none. */
    val name: String,
)

/** One part that is not a body: a file, an inline image, a forwarded message. */
class MailMimeAttachment(
    /** Decoded, with any directory part and control characters removed; never blank. */
    val fileName: String,
    /** `type/subtype`, lower-cased. */
    val mimeType: String,
    val bytes: ByteArray,
    /** The `Content-ID` without its angle brackets, what a `cid:` names; `""` when there is none. */
    val contentId: String,
    /** Meant to be shown in the body rather than listed (`Content-Disposition: inline`). */
    val inline: Boolean,
) {
    override fun equals(other: Any?): Boolean =
        other is MailMimeAttachment && fileName == other.fileName && mimeType == other.mimeType &&
            contentId == other.contentId && inline == other.inline && bytes.contentEquals(other.bytes)

    override fun hashCode(): Int = (fileName.hashCode() * 31 + mimeType.hashCode()) * 31 + bytes.contentHashCode()

    override fun toString(): String = "MailMimeAttachment($fileName, $mimeType, ${bytes.size} bytes, cid=$contentId, inline=$inline)"
}

/** Something [MailMime.read] could not take as written. The rest is still read. */
enum class MailMimeProblem {
    /** Larger than [MailMime.MAX_BYTES]: only that much was read. */
    TOO_LARGE,

    /** A header section that never ended, or a multipart with no closing boundary. */
    TRUNCATED,

    /** Multiparts nested deeper than [MailMime.MAX_DEPTH]: the deeper ones were left out. */
    TOO_DEEP,

    /** More than [MailMime.MAX_PARTS] parts: the rest were left out. */
    TOO_MANY_PARTS,

    /** A text in a character set this reader does not know, read as UTF-8. */
    UNKNOWN_CHARSET,
}
