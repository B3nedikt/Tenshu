package org.tenshu.mail.server.routing

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import java.util.Base64
import org.tenshu.mail.server.AnonymousRateLimits
import org.tenshu.mail.server.MailServerConfig
import org.tenshu.mail.server.SenderAuth
import org.tenshu.mail.server.mailbox.MailRegistry
import org.tenshu.mail.server.refuseIfLimited
import org.tenshu.mail.server.storage.DiskFloor

/**
 * The mailbox routes (`docs/proposals/mail-private-email-service.md` §3.5):
 *
 *  - `POST /mail/{address}`       — sender appends a sealed message.    *Entitlement token*
 *  - `GET  /mail/{address}`       — recipient reads; deletes nothing.   *Anonymous — address is the capability*
 *  - `POST /mail/{address}/ack`   — recipient deletes what it stored.   *Anonymous — address is the capability*
 *
 * Sending is authenticated so the queue is bounded per sender
 * ([MailServerConfig.maxOpenMailPerSender]); reading and acking carry no credential, so this server
 * never learns who a recipient is. The address is an HKDF of the two contacts' handshake secret and
 * every blob is sealed to the recipient's key, so a leaked address lets a third party **delete**
 * queued mail (denial) but never read it.
 *
 * ⚠⚠ **Read and delete are two calls on purpose.** The recipient acks only after the message is
 * durable in its own realm; a destructive read would lose mail on a crash in between.
 */
fun Route.configureMailRouting(
    config: MailServerConfig,
    senderAuth: SenderAuth,
    mailStore: MailRegistry,
    rateLimits: AnonymousRateLimits = AnonymousRateLimits.OFF,
    diskFloor: DiskFloor? = null,
    nowEpochMillis: () -> Long = { System.currentTimeMillis() },
) {
    route("/mail/{address}") {
        post {
            val senderKey = senderAuth.requireSender(call) ?: return@post
            val address = call.parameters["address"]
            if (!isValidMailAddress(address)) {
                call.respond(HttpStatusCode.BadRequest, "Invalid mail address")
                return@post
            }
            if (refuseUnderDiskFloor(call, diskFloor)) return@post
            val body = try {
                call.receive<PostMailRequest>()
            } catch (e: Exception) {
                call.respond(HttpStatusCode.BadRequest, "Malformed JSON body")
                return@post
            }
            val sealed = try {
                decodeMailCapped(body.sealedMessage)
            } catch (e: IllegalArgumentException) {
                call.respond(HttpStatusCode.BadRequest, "Invalid base64 payload")
                return@post
            }
            if (sealed == null) {
                call.respond(HttpStatusCode.PayloadTooLarge, "sealed message exceeds $MAX_MAIL_BLOB_BYTES bytes")
                return@post
            }
            if (sealed.isEmpty()) {
                call.respond(HttpStatusCode.BadRequest, "Empty message")
                return@post
            }
            // ⚠ Again: the sender decides how long a body takes, so many can be under way when the room ends.
            if (refuseUnderDiskFloor(call, diskFloor)) return@post
            val now = nowEpochMillis()
            when (
                val result = mailStore.append(
                    address = address!!,
                    senderKey = senderKey,
                    sealedMessage = sealed,
                    expiresAtMs = now + MAIL_TTL_MS,
                    nowMs = now,
                    maxOpenPerSender = config.maxOpenMailPerSender,
                    maxPerAddress = config.maxMailPerAddress,
                )
            ) {
                is MailRegistry.AppendResult.Stored ->
                    call.respond(HttpStatusCode.OK, PostMailResponse(seq = result.seq))

                MailRegistry.AppendResult.SenderCapExceeded ->
                    call.respond(HttpStatusCode.TooManyRequests, "undelivered-mail cap reached")

                MailRegistry.AppendResult.MailboxFull ->
                    call.respond(HttpStatusCode.TooManyRequests, "mailbox full")
            }
        }

        get {
            if (rateLimits.read.refuseIfLimited(call)) return@get
            val address = call.parameters["address"]
            if (!isValidMailAddress(address)) {
                call.respond(HttpStatusCode.BadRequest, "Invalid mail address")
                return@get
            }
            val after = call.request.queryParameters["after"]?.let { raw ->
                raw.toLongOrNull()?.takeIf { it >= 0 } ?: run {
                    call.respond(HttpStatusCode.BadRequest, "Invalid cursor")
                    return@get
                }
            } ?: 0L
            // ⚠ An empty mailbox and an address nobody ever wrote to answer the same: 200 with an
            // empty list. A 404 would tell a prober which addresses are in use.
            val messages = mailStore.list(address!!, afterSeq = after, limit = MAIL_PAGE_SIZE, nowMs = nowEpochMillis())
            call.respond(
                HttpStatusCode.OK,
                GetMailResponse(messages.map { MailMessageDto(seq = it.seq, sealedMessage = b64(it.sealedMessage)) }),
            )
        }

        post("/ack") {
            if (rateLimits.ack.refuseIfLimited(call)) return@post
            val address = call.parameters["address"]
            if (!isValidMailAddress(address)) {
                call.respond(HttpStatusCode.BadRequest, "Invalid mail address")
                return@post
            }
            val body = try {
                call.receive<AckMailRequest>()
            } catch (e: Exception) {
                call.respond(HttpStatusCode.BadRequest, "Malformed JSON body")
                return@post
            }
            if (body.seqs.size > MAX_MAIL_ACK_SEQS) {
                call.respond(HttpStatusCode.PayloadTooLarge, "too many seqs")
                return@post
            }
            mailStore.ack(address!!, body.seqs)
            // Idempotent: acking something already gone is still a success.
            call.respond(HttpStatusCode.NoContent)
        }
    }
}

/** 16 bytes hex-encoded — the wire form of the relay's grant addresses, derived the same way. */
private fun isValidMailAddress(address: String?): Boolean =
    address != null && address.length == 32 && address.all { it in '0'..'9' || it in 'a'..'f' }

/** Decode a base64 sealed message, or null when it exceeds [MAX_MAIL_BLOB_BYTES]. */
private fun decodeMailCapped(encoded: String): ByteArray? {
    if (encoded.length > (MAX_MAIL_BLOB_BYTES * 4 / 3) + 4) return null
    val decoded = Base64.getDecoder().decode(encoded)
    return decoded.takeIf { it.size <= MAX_MAIL_BLOB_BYTES }
}

/** The `error` code of the `507` new mail gets while the database volume is under its [DiskFloor]. */
internal const val DISK_FLOOR_ERROR: String = "mail_disk_floor"

/**
 * Answers `507` and returns true while the server's disk is too full to take more mail. ⚠ Only where message bytes come
 * in: an ack, a sweep and a registration must go on, and a commit writes the header and the chunks' rows, never their bytes again
 * ([org.tenshu.mail.server.storage.SqliteInboxStore]).
 */
internal suspend fun refuseUnderDiskFloor(call: ApplicationCall, diskFloor: DiskFloor?): Boolean {
    if (diskFloor == null || diskFloor.hasRoom()) return false
    call.respond(HttpStatusCode.InsufficientStorage, mapOf("error" to DISK_FLOOR_ERROR))
    return true
}

private fun b64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

/** A sealed message: headers and body text. Attachments travel by reference, not inline. */
internal const val MAX_MAIL_BLOB_BYTES: Int = 64 * 1024

/** An unread message expires after 30 days. Server-fixed; the sender sets no expiry. */
internal const val MAIL_TTL_MS: Long = 30L * 24L * 60L * 60L * 1_000L

/** Messages per `GET`; the reader pages with `after`. Bounds one response at ~5.6 MiB of base64. */
internal const val MAIL_PAGE_SIZE: Int = 64

/** Seqs per ack call — four pages' worth. */
internal const val MAX_MAIL_ACK_SEQS: Int = 256

/** Body of `POST /mail/{address}`; `sealedMessage` is base64. */
@kotlinx.serialization.Serializable
internal data class PostMailRequest(val sealedMessage: String)

/** Reply to `POST /mail/{address}`. */
@kotlinx.serialization.Serializable
internal data class PostMailResponse(val seq: Long)

@kotlinx.serialization.Serializable
internal data class MailMessageDto(val seq: Long, val sealedMessage: String)

/** Reply to `GET /mail/{address}`; oldest first. */
@kotlinx.serialization.Serializable
internal data class GetMailResponse(val messages: List<MailMessageDto>)

/** Body of `POST /mail/{address}/ack`. */
@kotlinx.serialization.Serializable
internal data class AckMailRequest(val seqs: List<Long>)
