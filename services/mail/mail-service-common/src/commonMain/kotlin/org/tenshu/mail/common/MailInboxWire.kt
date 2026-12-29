package org.tenshu.mail.common

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.tenshu.core.common.util.nextSecureRandomBytes
import org.tenshu.core.common.util.sha256
import org.tenshu.core.common.util.toHexLower
import org.tenshu.core.security.SyncCryptoManager

/*
 * How the edge stores a message for a user's inbox, and how a device opens it
 * (`docs/proposals/mail-private-email-service.md` §3.10 *What the edge stores*; threat model A52).
 *
 *   frame  = FRAME_VERSION ‖ len(keyId) ‖ keyId ‖ sealToIdentity(inboxKey, header JSON,
 *            info = "tenshu/mail/inbox/header/v1", aad = inboxId ‖ 0 ‖ keyId)
 *   chunk  = AEAD(contentKey, raw[i·CHUNK ..], aad = "tenshu/mail/inbox/chunk/v1" ‖ deliveryId ‖ i ‖ count)
 *
 * The key id is outside the seal so a device knows which key to try; it is bound inside too, by
 * the AAD and the header's own `keyId`. A fresh content key per message seals its chunks, each
 * bound to its delivery, place and count, so no chunk can be moved to another message, reordered
 * or dropped unseen; the header's size and SHA-256 of the raw bytes are checked after joining.
 *
 * ⚠⚠ This is the edge's code as much as the device's: the M1a test edge seals with it, and M1b's
 * real edge is to use the same functions, so the two can never disagree on the format.
 */

/** The frame layout this code writes; a frame of another version is a newer format, kept for a newer app. */
const val INBOX_FRAME_VERSION: Int = 1

/**
 * The header format this code writes and reads. ⚠⚠ A header of a later version opens but is
 * **not** stored: it is counted `deferred` and kept on the server for an app that reads it
 * (§3.10's failure table). Raise it for any field an older reader must not drop.
 */
const val INBOX_HEADER_VERSION: Int = 1

/** Plaintext bytes per chunk. */
const val INBOX_CHUNK_BYTES: Int = 1024 * 1024

/** The largest raw message the edge accepts (D11), and so the largest a device reads. */
const val MAX_INBOX_MESSAGE_BYTES: Long = 25L * 1024 * 1024

private val HEADER_INFO = "tenshu/mail/inbox/header/v1".encodeToByteArray()
private val CHUNK_AAD = "tenshu/mail/inbox/chunk/v1".encodeToByteArray()
private const val DELIVERED_ID_DOMAIN = "tenshu-mail-delivered-message-v1"
private const val CONTENT_KEY_BYTES = 32

/**
 * The sealed header. Every field is the edge's word about the SMTP session, never the message's.
 *
 * @property deliveryId the edge's random id for this delivery, 32 hex characters: the message's key
 *   ([deliveredMailMessageId]), so two devices draining it write one row, and a replay changes nothing.
 * @property arrivedAt when the edge accepted it, epoch ms.
 * @property mailFrom the SMTP `MAIL FROM` (may be empty, a bounce); @property rcptTo the user's address it was sent to.
 * @property registered the registry's canonical form of [rcptTo] (`canonicalMailAddress`), the address
 *   the edge looked up: `ana.b+news@` arrives for `anab@`. Empty from an edge that predates it (the
 *   M1a test edge before M1b-2). ⚠ An older reader drops it, which is harmless: it only adds a way to
 *   recognise the user's own address, so [INBOX_HEADER_VERSION] stays.
 * @property spf, dkim, dmarc, arc the edge's verdicts (`pass`, `fail`, `softfail`, `neutral`,
 *   `none`, `temperror`, `permerror`). ⚠ A DMARC `pass` is aligned by definition, and is the only
 *   result that makes a sender verified (§3.10 *Spam and sender trust*).
 * @property dmarcDomain the domain a DMARC `pass` was given for, as the filter names it; empty without a pass, and
 *   from an edge that predates it. ⚠⚠ Read [dmarc] only through [dmarcResultFor], with the sender this device shows:
 *   the filter and the device read the same `From` header with different parsers, and a sender can write one they
 *   read differently. ⚠ An older reader drops it and shows the pass as before, so [INBOX_HEADER_VERSION] stays.
 * @property spamScore the filter's score; @property spam whether the edge suspects it (Spam folder, D14).
 * @property contentKey base64 of the fresh key the chunks are sealed under.
 * @property size, chunks, sha256 the raw message's length, chunk count and hash (hex).
 */
@Serializable
class InboxHeader(
    val v: Int,
    val keyId: String,
    val deliveryId: String,
    val arrivedAt: Long,
    val mailFrom: String,
    val rcptTo: String,
    val registered: String = "",
    val spf: String = "none",
    val dkim: String = "none",
    val dmarc: String = "none",
    val dmarcDomain: String = "",
    val arc: String = "none",
    val spamScore: Double = 0.0,
    val spam: Boolean = false,
    val contentKey: String,
    val size: Long,
    val chunks: Int,
    val sha256: String,
)

/** The longest domain name there is. */
const val MAX_DMARC_DOMAIN_LENGTH: Int = 253

/**
 * A DMARC result as it holds for [fromAddress], the sender shown: a `pass` only when [judgedDomain], the domain it was
 * given for, is that address's domain or one above it (a policy covers its subdomains), else `none`. Any other result
 * is unchanged.
 */
fun dmarcResultFor(dmarc: String, judgedDomain: String, fromAddress: String?): String {
    if (dmarc != "pass") return dmarc
    val judged = judgedDomain.lowercase().trimEnd('.')
    val shown = fromAddress.orEmpty().substringAfterLast('@', "").lowercase().trimEnd('.')
    return if (judged.isNotEmpty() && (shown == judged || shown.endsWith(".$judged"))) "pass" else "none"
}

/** The edge's DMARC result as it holds for [fromAddress], the sender this device shows. */
fun InboxHeader.dmarcResultFor(fromAddress: String?): String = dmarcResultFor(dmarc, dmarcDomain, fromAddress)

/** The SMTP session's facts and the filter's verdicts, as the edge hands them to [sealInboxDelivery]. */
class InboxEnvelope(
    val mailFrom: String,
    val rcptTo: String,
    val registered: String = "",
    val spf: String = "none",
    val dkim: String = "none",
    val dmarc: String = "none",
    val dmarcDomain: String = "",
    val arc: String = "none",
    val spamScore: Double = 0.0,
    val spam: Boolean = false,
)

/** One message sealed for an inbox: the [header] frame and the sealed [chunks], in order. */
class SealedInboxDelivery(val deliveryId: String, val header: ByteArray, val chunks: List<ByteArray>)

/**
 * Seals [raw] for the inbox [inboxId], to the inbox key [keyId] / [publicKey]: what the edge
 * stores. [random] draws the delivery id and the content key.
 */
@OptIn(ExperimentalEncodingApi::class)
fun sealInboxDelivery(
    crypto: SyncCryptoManager,
    raw: ByteArray,
    inboxId: String,
    keyId: String,
    publicKey: ByteArray,
    envelope: InboxEnvelope,
    arrivedAt: Long,
    random: (Int) -> ByteArray = ::nextSecureRandomBytes,
): SealedInboxDelivery {
    require(raw.isNotEmpty() && raw.size <= MAX_INBOX_MESSAGE_BYTES) { "a message is 1 byte to 25 MiB" }
    require(keyId.isNotEmpty() && keyId.length < 256 && keyId.all { it.code in 0x21..0x7E }) { "malformed key id" }
    val deliveryId = random(16).toHexLower()
    val contentKey = random(CONTENT_KEY_BYTES)
    val count = (raw.size + INBOX_CHUNK_BYTES - 1) / INBOX_CHUNK_BYTES
    val chunks = (0 until count).map { i ->
        val plain = raw.copyOfRange(i * INBOX_CHUNK_BYTES, minOf(raw.size, (i + 1) * INBOX_CHUNK_BYTES))
        crypto.encryptWithAad(plain, contentKey, chunkAad(deliveryId, i, count))
    }
    val header = InboxHeader(
        v = INBOX_HEADER_VERSION,
        keyId = keyId,
        deliveryId = deliveryId,
        arrivedAt = arrivedAt,
        mailFrom = envelope.mailFrom,
        rcptTo = envelope.rcptTo,
        registered = envelope.registered,
        spf = envelope.spf,
        dkim = envelope.dkim,
        dmarc = envelope.dmarc,
        dmarcDomain = envelope.dmarcDomain,
        arc = envelope.arc,
        spamScore = envelope.spamScore,
        spam = envelope.spam,
        contentKey = Base64.encode(contentKey),
        size = raw.size.toLong(),
        chunks = count,
        sha256 = sha256(raw).toHexLower(),
    )
    // ⚠⚠ What every device would refuse is refused here, before the edge answers `250`.
    require(header.isWellFormed(keyId)) { "an envelope field is too long, or the arrival time is not after 1970" }
    val sealed = crypto.sealToIdentity(
        json.encodeToString(InboxHeader.serializer(), header).encodeToByteArray(),
        publicKey,
        HEADER_INFO,
        headerAad(inboxId, keyId),
    )
    val id = keyId.encodeToByteArray()
    return SealedInboxDelivery(deliveryId, byteArrayOf(INBOX_FRAME_VERSION.toByte(), id.size.toByte()) + id + sealed, chunks)
}

/**
 * Whether a message can be sealed to [publicKey] at all. ⚠⚠ Length is not enough: a low-order point (32 zero bytes)
 * gives no shared secret, so sealing throws, for a whole message and not for the one recipient.
 */
fun isUsableInboxKey(crypto: SyncCryptoManager, publicKey: ByteArray): Boolean =
    publicKey.size == 32 && runCatching { crypto.sealToIdentity(byteArrayOf(1), publicKey, HEADER_INFO, ByteArray(0)) }.isSuccess

/**
 * The body of the registry's `404` to a lookup, which tells it from any other server's: only this one lets the edge
 * refuse a recipient for good.
 */
const val NO_SUCH_ADDRESS: String = "no such address"

/** What a device makes of one queued header frame. */
sealed interface OpenedInboxHeader {
    /** Opened, in a format this code reads, every field well formed. */
    class Opened(val header: InboxHeader) : OpenedInboxHeader

    /** No key this device holds has the id the frame names: kept, for a device that has it. */
    class NoKey(val keyId: String) : OpenedInboxHeader

    /** A newer frame or header format: kept, for an app that reads it. */
    data object Newer : OpenedInboxHeader

    /** A key with the frame's id did not open it, or what opened is not a header: kept until it expires. */
    data object Unreadable : OpenedInboxHeader
}

/**
 * Opens [frame], queued in [inboxId], with the private key [privateKeyOf] gives for its key id.
 * Never throws on what the frame holds.
 */
fun openInboxHeader(
    crypto: SyncCryptoManager,
    frame: ByteArray,
    inboxId: String,
    privateKeyOf: (keyId: String) -> ByteArray?,
): OpenedInboxHeader {
    if (frame.isEmpty()) return OpenedInboxHeader.Unreadable
    val frameVersion = frame[0].toInt() and 0xFF
    if (frameVersion != INBOX_FRAME_VERSION) {
        return if (frameVersion > INBOX_FRAME_VERSION) OpenedInboxHeader.Newer else OpenedInboxHeader.Unreadable
    }
    if (frame.size < 2) return OpenedInboxHeader.Unreadable
    val idLength = frame[1].toInt() and 0xFF
    if (idLength == 0 || frame.size <= 2 + idLength) return OpenedInboxHeader.Unreadable
    val keyId = frame.copyOfRange(2, 2 + idLength).decodeToString()
    val privateKey = privateKeyOf(keyId) ?: return OpenedInboxHeader.NoKey(keyId)
    val plain = try {
        crypto.unsealFromIdentity(frame.copyOfRange(2 + idLength, frame.size), privateKey, HEADER_INFO, headerAad(inboxId, keyId))
    } catch (e: Exception) {
        return OpenedInboxHeader.Unreadable
    }
    val text = plain.decodeToString()
    val version = try {
        json.decodeFromString(VersionOnly.serializer(), text).v
    } catch (e: Exception) {
        return OpenedInboxHeader.Unreadable
    }
    if (version > INBOX_HEADER_VERSION) return OpenedInboxHeader.Newer
    val header = try {
        json.decodeFromString(InboxHeader.serializer(), text)
    } catch (e: Exception) {
        return OpenedInboxHeader.Unreadable
    }
    return if (header.isWellFormed(keyId)) OpenedInboxHeader.Opened(header) else OpenedInboxHeader.Unreadable
}

/**
 * Opens and joins [chunks] under [header], or `null` when any is missing, does not open in its
 * place, or the joined bytes are not the [InboxHeader.size] and [InboxHeader.sha256] the header
 * names. Never throws on what the chunks hold.
 */
@OptIn(ExperimentalEncodingApi::class)
fun openInboxChunks(crypto: SyncCryptoManager, header: InboxHeader, chunks: List<ByteArray?>): ByteArray? {
    if (chunks.size != header.chunks) return null
    val key = try {
        Base64.decode(header.contentKey)
    } catch (e: Exception) {
        return null
    }
    val parts = chunks.mapIndexed { i, sealed ->
        sealed ?: return null
        try {
            crypto.decryptWithAad(sealed, key, chunkAad(header.deliveryId, i, header.chunks))
        } catch (e: Exception) {
            return null
        }
    }
    if (parts.sumOf { it.size.toLong() } != header.size) return null
    val raw = ByteArray(header.size.toInt())
    var at = 0
    for (part in parts) {
        part.copyInto(raw, at)
        at += part.size
    }
    return raw.takeIf { sha256(it).toHexLower() == header.sha256 }
}

/**
 * The row key of a message drained from the inbox: a hash of the edge's delivery id
 * (`mail-private-email-service.md` §3.10 *Draining*). ⚠⚠ Never the message's `Message-ID`, which
 * is the sender's (T-ML-02). Only the edge writes to an inbox, so only the edge chooses it.
 */
fun deliveredMailMessageId(deliveryId: String): String =
    sha256("$DELIVERED_ID_DOMAIN\n$deliveryId".encodeToByteArray()).toHexLower()

private fun InboxHeader.isWellFormed(frameKeyId: String): Boolean =
    v >= 1 &&
        keyId == frameKeyId &&
        deliveryId.length == 32 && deliveryId.all { it in '0'..'9' || it in 'a'..'f' } &&
        arrivedAt > 0 &&
        size in 1..MAX_INBOX_MESSAGE_BYTES &&
        chunks.toLong() == (size + INBOX_CHUNK_BYTES - 1) / INBOX_CHUNK_BYTES &&
        sha256.length == 64 &&
        rcptTo.length <= 254 && mailFrom.length <= 254 && registered.length <= 254 &&
        dmarcDomain.length <= MAX_DMARC_DOMAIN_LENGTH &&
        listOf(spf, dkim, dmarc, arc).all { it.length <= 16 }

private fun headerAad(inboxId: String, keyId: String): ByteArray =
    inboxId.encodeToByteArray() + byteArrayOf(0) + keyId.encodeToByteArray()

private fun chunkAad(deliveryId: String, index: Int, count: Int): ByteArray =
    CHUNK_AAD + deliveryId.encodeToByteArray() + "\n$index/$count".encodeToByteArray()

@Serializable
private class VersionOnly(val v: Int)

private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
