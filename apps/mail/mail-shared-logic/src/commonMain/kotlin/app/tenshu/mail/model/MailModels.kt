package app.tenshu.mail.model

import app.tenshu.error.ErrorCopyKey
import org.tenshu.mail.MailLabel
import org.tenshu.mail.MailBodyFormat
import org.tenshu.mail.MailDocument
import org.tenshu.mail.MailHtml
import org.tenshu.mail.MailRowMessage
import org.tenshu.mail.MailRowParty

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
    override val fingerprint: String,
    /** The internet address, or `""` for a contact. */
    override val address: String,
    /** The best name there is: the contact's, else what the message said, else `""`. */
    val name: String,
) : MailRowParty

/** One message as a listing shows it. No body: a listing never reads one. */
data class MailMessageSummary(
    override val messageId: String,
    override val threadId: String,
    override val own: Boolean,
    override val sender: MailPerson?,
    override val recipients: List<MailPerson>,
    val subject: String,
    val preview: String,
    /** When to sort and show it by: sent for own mail, received otherwise, last edit for a draft. */
    override val atEpochMs: Long,
    override val folder: String,
    override val read: Boolean,
    val draft: Boolean,
    override val attachmentCount: Int,
    /** The labels the message carries, `MailLabel.STARRED` included. */
    override val labels: Set<String> = emptySet(),
) : MailRowMessage<MailPerson>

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

/**
 * One view's numbers, as Control's thread index keeps them (`MailViewTotals`,
 * `mail-mailbox-thread-index.md` §5.1): what the sidebar and "Mark all as read" show without reading
 * the mail. ⚠ A view with no rows has no totals at all: absence is zero.
 */
data class MailViewTotal(
    /** `true` for a label view (a label, or Starred), `false` for a folder. */
    val label: Boolean,
    /** The folder as `MailFolder.listedAs` gives it, or the label id. */
    val viewId: String,
    /** Unread **messages** the view counts, not rows. */
    val unread: Int,
    /** How many rows the view lists. */
    val rows: Int,
)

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
    /** What the mail edge found about the sender; [SenderCheck.NONE] for mail that did not come through it. */
    val senderCheck: SenderCheck = SenderCheck.NONE,
    /** The edge's results by check (`spf`, `dkim`, `dmarc`, `arc`); empty for mail that did not come through it. */
    val senderResults: Map<String, String> = emptyMap(),
)

/**
 * What the edge's authentication results say about a received message's sender
 * (`mail-private-email-service.md` §3.10 *Spam and sender trust*).
 */
enum class SenderCheck {
    /** Not internet mail: a contact's, the user's own, or imported. */
    NONE,

    /** ⚠⚠ An aligned DMARC pass, and nothing less. */
    VERIFIED,

    /** No check failed, but none confirmed the sender: `From` is the sender's claim. */
    NOT_VERIFIED,

    /** DMARC failed, or, with no DMARC verdict, SPF failed and DKIM did not pass. */
    FAILED,
    ;

    companion object {
        /** The check for a message's stored `security` value. */
        fun of(results: Map<String, String>): SenderCheck = when {
            results.isEmpty() -> NONE
            results["dmarc"] == "pass" -> VERIFIED
            results["dmarc"] == "fail" -> FAILED
            results["dmarc"] in NO_VERDICT && results["spf"] == "fail" && results["dkim"] != "pass" -> FAILED
            else -> NOT_VERIFIED
        }

        private val NO_VERDICT = setOf(null, "none", "neutral", "temperror", "permerror")
    }
}

/**
 * The sender check as a screen says it.
 *
 * @property names what the sentence names: the sender's domain when verified, its address when the check failed.
 *   ⚠⚠ Never the display name, which is the sender's own words and nothing vouches for, and no format character: a
 *   bidi override could reorder the sentence around it.
 */
class SenderCheckLine(val check: SenderCheck, val names: String)

fun MailMessageDetail.senderCheckLine(): SenderCheckLine {
    val address = summary.sender?.address.orEmpty().filter { it.category != CharCategory.FORMAT }
    // DMARC vouches for the domain, not for what stands before the `@`.
    val domain = address.substringAfterLast('@', "")
    return when (senderCheck) {
        SenderCheck.VERIFIED -> if (domain.isEmpty()) SenderCheckLine(SenderCheck.NOT_VERIFIED, "") else SenderCheckLine(SenderCheck.VERIFIED, domain)
        SenderCheck.FAILED -> SenderCheckLine(SenderCheck.FAILED, address)
        SenderCheck.NOT_VERIFIED, SenderCheck.NONE -> SenderCheckLine(senderCheck, "")
    }
}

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

/**
 * How registering an address to receive internet mail at, releasing one, or rotating the inbox key
 * ended (`RegisterMailAddress.Outcome`, `ReleaseMailAddress.Outcome`, `RotateMailInboxKey.Outcome`,
 * and the refusals they throw). The UI writes the sentence.
 */
enum class AddressRegistration {
    /** Mail to the address now reaches the user's inbox. */
    REGISTERED,

    /** The address is off the registry: new mail to it is no longer taken for the user. */
    RELEASED,

    /** A new inbox key is current, and every receiving address names it. */
    ROTATED,

    /** As [ROTATED], but the registry does not have one of the receiving addresses as this account's, and it was left out. */
    ROTATED_SOME_TAKEN,

    /** Another account holds the address, or it was given up before and cannot be taken back any more. */
    TAKEN,

    /** This account already holds an address ([AddressAnswer.heldAddress]); an account has one for now. */
    LIMIT,

    /** This account has registered as many new addresses as it may in a year. */
    YEARLY_LIMIT,

    /** A reserved name, which nobody may register. */
    RESERVED,

    /** The mail server does not hand out this address (its domain or its name). */
    NOT_ALLOWED,

    /** The mail server could not be reached. */
    OFFLINE,

    /** The mail server refused this device's credential. */
    NOT_ENTITLED,

    /** This device has no credential to present. */
    NOT_SIGNED_IN,

    /** Not one address. */
    BAD_ADDRESS,

    /** No mail server is set up on this device. */
    NO_MAIL_SERVER,

    /** Anything else: the request did not complete. */
    FAILED,
}

/**
 * How registering an address ended. [heldAddress] with [AddressRegistration.LIMIT]: the address the account holds,
 * which may not be one this realm knows of.
 */
data class AddressAnswer(val outcome: AddressRegistration, val heldAddress: String? = null)
