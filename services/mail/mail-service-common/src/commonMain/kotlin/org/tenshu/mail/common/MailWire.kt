package org.tenshu.mail.common

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.tenshu.mail.MailAttachment
import org.tenshu.mail.MailBodyFormat
import org.tenshu.core.common.util.hkdfSha256
import org.tenshu.core.common.util.toHexLower
import org.tenshu.core.security.SyncCryptoManager

/*
 * How a message travels between two contacts
 * (`docs/proposals/mail-private-email-service.md` §3.7; threat model §8.27).
 *
 *   address = HKDF(seed ‖ senderKey ‖ recipientKey, "tenshu/mail/address/v1", 16)
 *   authKey = HKDF(seed ‖ senderKey ‖ recipientKey, "tenshu/mail/auth/v1",    32)
 *   inner   = AEAD(authKey, envelope, aad = address)
 *   sealed  = sealToIdentity(recipientKey, inner, info = "tenshu/mail/message/v1", aad = address)
 *
 * `seed` is the secret the two contacts' invitation handshake left with both of them
 * (`TenshuIdentity.grantSeed`). No server ever holds it.
 *
 * ⚠⚠ **The two layers do different jobs, and the inner one is the one that says who sent it.**
 * The outer seal makes the message readable only with the recipient's private key, but a sealed
 * box is anonymous: anyone holding the recipient's *public* key and the address can make one, and
 * the mail server sees every address. The inner layer can only be produced with `authKey`, which
 * takes the pair's secret. A reader therefore treats a blob as mail from a contact **only** if the
 * inner layer opens under that contact's key.
 *
 * Everything is directional: sender and recipient enter in order, so the address and key for
 * A→B differ from those for B→A, and a message cannot be reflected back at its author.
 */

/** Raw length of a mailbox address; hex-encoded on the wire, as the mail server expects. */
const val MAIL_ADDRESS_LENGTH = 16

/**
 * The largest encoded [MailEnvelope] that may be sent. The mail server caps a sealed message at
 * 64 KiB; the two encryption layers add well under the 4 KiB left here.
 */
const val MAX_MAIL_ENVELOPE_BYTES = 60 * 1024

/**
 * The envelope format this code writes. It reads every version from [MIN_MAIL_ENVELOPE_VERSION]
 * up to this one.
 *
 * ⚠⚠ **Raising it:** add a branch for the new version to `readEnvelope` and keep every older one.
 * Mail is collected long after it is sent, and from senders who have not updated; a version this
 * code stops reading is mail it deletes (`OpenedMail.NotGenuine`).
 *
 * ⚠ **A field an older reader must not drop needs a raise.** Readers ignore unknown fields, so a
 * field added without one is silently lost on every device still on the old version. With a raise,
 * those devices see `OpenedMail.Unsupported` and keep the message for an updated app.
 */
const val MAIL_ENVELOPE_VERSION = 3

/**
 * The oldest format that can carry [MailEnvelope.bodyPart]. A sender writes this version only for
 * a message that has one, and [ATTACHMENTS_ENVELOPE_VERSION] otherwise, so a contact whose app is
 * older still reads every message that has no off-row body.
 */
const val BODY_PART_ENVELOPE_VERSION = 3

/** The format that added [MailEnvelope.attachments]. */
const val ATTACHMENTS_ENVELOPE_VERSION = 2

/**
 * The oldest envelope format this code still reads; anything older is deleted as
 * [OpenedMail.NotGenuine]. ⚠⚠ Raise it only once no sender can still write that version — the
 * relay's own rule for `RELAY_PROTOCOL_VERSION` (a `[min, current]` window, no flag day).
 */
const val MIN_MAIL_ENVELOPE_VERSION = 1

private val ADDRESS_INFO = "tenshu/mail/address/v1".encodeToByteArray()
private val AUTH_INFO = "tenshu/mail/auth/v1".encodeToByteArray()
private val SEAL_INFO = "tenshu/mail/message/v1".encodeToByteArray()

private const val KEY_LENGTH = 32
private const val MAX_ID_LENGTH = 256
private const val MAX_RECIPIENTS = 256

/**
 * The mailbox [senderPublicKey] posts to and [recipientPublicKey] collects from.
 *
 * @param sharedSecret the pair's handshake secret. ⚠ Must not be empty: an address derived from
 *   the two public keys alone could be computed by anyone who knows them.
 */
fun deriveMailAddress(
    senderPublicKey: ByteArray,
    recipientPublicKey: ByteArray,
    sharedSecret: ByteArray,
): ByteArray = derive(senderPublicKey, recipientPublicKey, sharedSecret, ADDRESS_INFO, MAIL_ADDRESS_LENGTH)

/** The key only this sender and this recipient can derive; see the file comment. */
internal fun deriveMailAuthKey(
    senderPublicKey: ByteArray,
    recipientPublicKey: ByteArray,
    sharedSecret: ByteArray,
): ByteArray = derive(senderPublicKey, recipientPublicKey, sharedSecret, AUTH_INFO, KEY_LENGTH)

private fun derive(
    senderPublicKey: ByteArray,
    recipientPublicKey: ByteArray,
    sharedSecret: ByteArray,
    info: ByteArray,
    length: Int,
): ByteArray {
    require(sharedSecret.isNotEmpty()) { "Mail needs the contact's handshake secret." }
    require(senderPublicKey.size == KEY_LENGTH && recipientPublicKey.size == KEY_LENGTH) {
        "Mail keys are 32-byte X25519 public keys."
    }
    return hkdfSha256(
        ikm = sharedSecret + senderPublicKey + recipientPublicKey,
        salt = ByteArray(0),
        info = info,
        length = length,
    )
}

/**
 * What is inside a sealed message. Everything here is the **sender's word**: the reader takes the
 * sender's identity from which contact's key opened the message, never from a field.
 */
@Serializable
data class MailEnvelope(
    val v: Int = MAIL_ENVELOPE_VERSION,
    /** The sender's id for this message. Any text; the reader hashes it (`receivedMailMessageId`). */
    val id: String,
    /** The conversation's id. */
    val thread: String,
    /** Every recipient's contact key fingerprint, as the sender addressed it. */
    val to: List<String>,
    val subject: String,
    val body: String,
    /** When the sender sent it, by the sender's clock, in epoch milliseconds. */
    val sentAt: Long,
    /** Since version 2. A version-1 envelope has none, whatever it carries. */
    val attachments: List<MailEnvelopeAttachment> = emptyList(),
    /**
     * Since version 3: the full body, when it is too long or too rich for [body], which then holds
     * its plain-text start. Fetched like an attachment; [MailEnvelopeAttachment.mime] says whether
     * it is `text/plain` or `text/html`. An older envelope has none, whatever it carries.
     */
    val bodyPart: MailEnvelopeAttachment? = null,
)

/**
 * Where a recipient fetches one attachment, and what it is
 * (`mail-private-email-service.md` §3.8). The bytes travel as a share on the relay, sealed under
 * [key]; this pointer travels inside the sealed message, so only its recipients can open them.
 */
@Serializable
data class MailEnvelopeAttachment(
    /** The share's id on the relay. */
    val share: String,
    /** `K_share`, base64url without padding. */
    val key: String,
    val name: String,
    val mime: String = "",
    /** The plaintext size in bytes. The recipient refuses a share that is any other size. */
    val size: Long,
    /** The `Content-ID` an HTML body refers to it by, or `""`. */
    val cid: String = "",
    /** When the share stops being served, in epoch milliseconds. */
    val expiresAt: Long = 0L,
)

@Serializable
private class EnvelopeVersion(val v: Int = 0)

private val json = Json {
    ignoreUnknownKeys = true
    // ⚠⚠ Without this the version, which has a default, is left out of the encoded envelope, and
    // every reader takes a genuine message for a malformed one.
    encodeDefaults = true
    // A message with no body part is written as it was before body parts existed: no `bodyPart`
    // key at all, so its size and its bytes are what an older reader expects.
    explicitNulls = false
}

fun MailEnvelope.encode(): ByteArray = json.encodeToString(MailEnvelope.serializer(), this).encodeToByteArray()

/** Whether this envelope is small enough to be sent at all. */
fun MailEnvelope.fitsInOneMessage(): Boolean = encode().size <= MAX_MAIL_ENVELOPE_BYTES

/** A message ready to post: where, and what. */
class SealedMail(val address: ByteArray, val sealed: ByteArray) {
    val addressHex: String get() = address.toHexLower()
}

/** Seal [envelope] from [senderPublicKey] to [recipientPublicKey]. */
fun sealMail(
    crypto: SyncCryptoManager,
    envelope: MailEnvelope,
    senderPublicKey: ByteArray,
    recipientPublicKey: ByteArray,
    sharedSecret: ByteArray,
): SealedMail {
    val address = deriveMailAddress(senderPublicKey, recipientPublicKey, sharedSecret)
    val inner = crypto.encryptWithAad(
        plaintext = envelope.encode(),
        key = deriveMailAuthKey(senderPublicKey, recipientPublicKey, sharedSecret),
        associatedData = address,
    )
    val sealed = crypto.sealToIdentity(
        plaintext = inner,
        recipientEncPublicKey = recipientPublicKey,
        info = SEAL_INFO,
        aad = address,
    )
    return SealedMail(address, sealed)
}

/** What a blob taken from a contact's mailbox turned out to be. */
sealed interface OpenedMail {
    /** Mail from the contact whose keys opened it. */
    class Genuine(val envelope: MailEnvelope) : OpenedMail

    /**
     * Not mail from that contact: it did not open under this recipient's key, or not under the
     * pair's key, or it opened and was not a well-formed envelope. Never to be shown, and safe to
     * delete — no later version of this code could read it differently.
     */
    data object NotGenuine : OpenedMail

    /**
     * Authentic — it opened under the pair's key — but written in an envelope [version] newer
     * than this code reads. ⚠ Must be **kept**, not deleted: an updated app can read it.
     */
    class Unsupported(val version: Int) : OpenedMail
}

/**
 * Open a blob collected from the mailbox [senderPublicKey] posts to for this recipient.
 *
 * ⚠⚠ Never throws for a bad blob. Whatever a server or a stranger puts in a mailbox, the answer is
 * one of the three [OpenedMail] cases.
 */
fun openMail(
    crypto: SyncCryptoManager,
    sealed: ByteArray,
    senderPublicKey: ByteArray,
    myPublicKey: ByteArray,
    myPrivateKey: ByteArray,
    sharedSecret: ByteArray,
): OpenedMail {
    val address = deriveMailAddress(senderPublicKey, myPublicKey, sharedSecret)
    val plaintext = try {
        val inner = crypto.unsealFromIdentity(
            sealed = sealed,
            myEncPrivateKey = myPrivateKey,
            info = SEAL_INFO,
            aad = address,
        )
        // ⚠⚠ This is the sender check. Past this line the bytes were written by someone holding
        // the pair's secret; before it they could be anyone's.
        crypto.decryptWithAad(
            ciphertext = inner,
            key = deriveMailAuthKey(senderPublicKey, myPublicKey, sharedSecret),
            associatedData = address,
        )
    } catch (e: Throwable) {
        // ⚠⚠ Throwable, not Exception: on JS the crypto library rejects a bad key or blob with a
        // plain JavaScript `Error`, which is a Kotlin Throwable but not an Exception, and would
        // escape this function (`MailWireTest.anyChangedByteIsNotGenuine_andNothingThrows`).
        return OpenedMail.NotGenuine
    }
    return try {
        val text = plaintext.decodeToString()
        val version = json.decodeFromString(EnvelopeVersion.serializer(), text).v
        when {
            version > MAIL_ENVELOPE_VERSION -> OpenedMail.Unsupported(version)
            version < MIN_MAIL_ENVELOPE_VERSION -> OpenedMail.NotGenuine
            else -> readEnvelope(version, text)
                ?.takeIf { it.isWellFormed() }
                ?.let { OpenedMail.Genuine(it) }
                ?: OpenedMail.NotGenuine
        }
    } catch (e: Throwable) {
        OpenedMail.NotGenuine
    }
}

/**
 * The envelope in [text], written in [version], as this code's [MailEnvelope]; `null` for a
 * version it has no reader for. One branch per version in
 * [MIN_MAIL_ENVELOPE_VERSION]..[MAIL_ENVELOPE_VERSION] — `MailWireTest` opens a sample of each.
 */
private fun readEnvelope(version: Int, text: String): MailEnvelope? = when (version) {
    // ⚠ Version 1 had no attachments and version 2 no body part: anything in those fields is not
    // the sender's format, and is dropped rather than fetched.
    1 -> json.decodeFromString(MailEnvelope.serializer(), text).copy(attachments = emptyList(), bodyPart = null)
    2 -> json.decodeFromString(MailEnvelope.serializer(), text).copy(bodyPart = null)
    3 -> json.decodeFromString(MailEnvelope.serializer(), text)
    else -> null
}

private fun MailEnvelope.isWellFormed(): Boolean =
    id.isNotBlank() && id.length <= MAX_ID_LENGTH &&
        thread.length <= MAX_ID_LENGTH &&
        to.size <= MAX_RECIPIENTS &&
        // ⚠ The same form `MailParty` stores: a recipient that passed here and failed there would
        // throw in the collector on every sync, and stall collection for good.
        to.all { it.isNotEmpty() && it.length <= MAX_ID_LENGTH && it.none { c -> c.isWhitespace() || c.isISOControl() } } &&
        attachments.size <= MailAttachment.MAX_PER_MESSAGE &&
        attachments.all { it.isWellFormed() } &&
        // Cannot overflow: by here each size and the count are within their own caps.
        attachments.sumOf { it.size } <= MailAttachment.MAX_BYTES_PER_MESSAGE &&
        (bodyPart == null || bodyPart.isWellFormedBodyPart())

/** A body part is an attachment pointer of a body's type and at most a body's size. */
private fun MailEnvelopeAttachment.isWellFormedBodyPart(): Boolean =
    isWellFormed() && mime in MailBodyFormat.OFF_ROW && size <= MailBodyFormat.MAX_BYTES && cid.isEmpty()

private val SHARE_ID_FORM = Regex("^[A-Za-z0-9_-]{1,128}$")

/** A 32-byte key in base64url without padding is exactly 43 characters. */
private val SHARE_KEY_FORM = Regex("^[A-Za-z0-9_-]{43}$")

/**
 * ⚠⚠ Everything the collector will store or act on, checked here: a pointer that passed this and
 * failed later would throw in the collector on every sync and stall collection for good.
 */
private fun MailEnvelopeAttachment.isWellFormed(): Boolean =
    SHARE_ID_FORM.matches(share) && SHARE_KEY_FORM.matches(key) &&
        MailAttachment.isValidFileName(name) && MailAttachment.isValidMimeType(mime) &&
        MailAttachment.isValidInlineCid(cid) &&
        size in 0..MailAttachment.MAX_BYTES_PER_MESSAGE && expiresAt >= 0L
