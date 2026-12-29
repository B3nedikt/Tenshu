package org.tenshu.mail.server.routing

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.contentLength
import io.ktor.server.request.receive
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.utils.io.readRemaining
import java.util.Base64
import kotlinx.io.readByteArray
import org.tenshu.mail.server.AnonymousRateLimits
import org.tenshu.mail.server.EdgeAuth
import org.tenshu.mail.server.inbox.InboxStore
import org.tenshu.mail.server.inbox.MAX_INBOX_CHUNKS
import org.tenshu.mail.server.inbox.MAX_INBOX_CHUNK_BYTES
import org.tenshu.mail.server.inbox.MAX_INBOX_HEADER_BYTES
import org.tenshu.mail.server.inbox.MailInboxLimits
import org.tenshu.mail.server.inbox.isValidInboxId
import org.tenshu.mail.server.refuseIfLimited
import org.tenshu.mail.server.storage.DiskFloor

/**
 * The inbox routes (`docs/proposals/mail-private-email-service.md` §3.10 *What the edge stores*):
 *
 *  - `PUT  /inbox/{inboxId}/stage/{stageId}/{index}`: the edge stages one sealed chunk.  *Edge credential*
 *  - `DELETE /inbox/{inboxId}/stage/{stageId}`      : the edge drops a stage it will not commit. *Edge credential*
 *  - `POST /inbox/{inboxId}`                        : the edge commits a header and its chunks. *Edge credential*
 *  - `GET  /inbox/{inboxId}?after=`                 : a device lists headers; deletes nothing.  *Anonymous*
 *  - `GET  /inbox/{inboxId}/{seq}/{index}`          : a device fetches one chunk.               *Anonymous*
 *  - `POST /inbox/{inboxId}/ack`                    : a device deletes headers and their chunks. *Anonymous*
 *
 * ⚠⚠ **Only the edge may append** ([EdgeAuth]). Reading and acking carry no credential, as for
 * M0's mailboxes: the inbox id is the capability, and this server never learns who reads. They are
 * budgeted per client address instead ([AnonymousRateLimits]).
 * ⚠⚠ The edge answers `250` only after the commit returns: header and every chunk committed.
 */
fun Route.configureInboxRouting(
    edgeAuth: EdgeAuth,
    inboxStore: InboxStore,
    limits: MailInboxLimits,
    rateLimits: AnonymousRateLimits = AnonymousRateLimits.OFF,
    diskFloor: DiskFloor? = null,
    nowEpochMillis: () -> Long = { System.currentTimeMillis() },
) {
    route("/inbox/{inboxId}") {
        put("/stage/{stageId}/{index}") {
            if (!edgeAuth.requireEdge(call)) return@put
            val inboxId = call.parameters["inboxId"]
            val stageId = call.parameters["stageId"]
            val index = call.parameters["index"]?.toIntOrNull()
            if (!isValidInboxId(inboxId) || !isValidInboxId(stageId) || index == null || index !in 0 until MAX_INBOX_CHUNKS) {
                call.respond(HttpStatusCode.BadRequest, "Invalid inbox, stage or index")
                return@put
            }
            if (refuseUnderDiskFloor(call, diskFloor)) return@put
            val declared = call.request.contentLength()
            if (declared != null && declared > MAX_INBOX_CHUNK_BYTES) {
                call.respond(HttpStatusCode.PayloadTooLarge, "chunk exceeds $MAX_INBOX_CHUNK_BYTES bytes")
                return@put
            }
            // Read one byte past the cap, so a body without a length that is too long is seen.
            val bytes = call.receiveChannel().readRemaining(MAX_INBOX_CHUNK_BYTES.toLong() + 1).readByteArray()
            if (bytes.size > MAX_INBOX_CHUNK_BYTES) {
                call.respond(HttpStatusCode.PayloadTooLarge, "chunk exceeds $MAX_INBOX_CHUNK_BYTES bytes")
                return@put
            }
            if (bytes.isEmpty()) {
                call.respond(HttpStatusCode.BadRequest, "Empty chunk")
                return@put
            }
            if (refuseUnderDiskFloor(call, diskFloor)) return@put
            when (inboxStore.stageChunk(inboxId!!, stageId!!, index, bytes, nowEpochMillis(), limits)) {
                InboxStore.StageResult.Staged -> call.respond(HttpStatusCode.NoContent)
                InboxStore.StageResult.Full -> call.respond(HttpStatusCode.TooManyRequests, "too much staged")
            }
        }

        // A delivery that stops before its commit (a full inbox at staging, a timeout, an error) drops
        // what it staged, so abandoned stages never fill the inbox's staged-bytes cap. Idempotent.
        delete("/stage/{stageId}") {
            if (!edgeAuth.requireEdge(call)) return@delete
            val inboxId = call.parameters["inboxId"]
            val stageId = call.parameters["stageId"]
            if (!isValidInboxId(inboxId) || !isValidInboxId(stageId)) {
                call.respond(HttpStatusCode.BadRequest, "Invalid inbox or stage")
                return@delete
            }
            inboxStore.dropStage(inboxId!!, stageId!!)
            call.respond(HttpStatusCode.NoContent)
        }

        post {
            if (!edgeAuth.requireEdge(call)) return@post
            val inboxId = call.parameters["inboxId"]
            if (!isValidInboxId(inboxId)) {
                call.respond(HttpStatusCode.BadRequest, "Invalid inbox id")
                return@post
            }
            val body = try {
                call.receive<CommitInboxRequest>()
            } catch (e: Exception) {
                call.respond(HttpStatusCode.BadRequest, "Malformed JSON body")
                return@post
            }
            val header = runCatching { Base64.getDecoder().decode(body.header) }.getOrNull()
            if (header == null || header.isEmpty() || !isValidInboxId(body.stageId) || body.chunkCount !in 1..MAX_INBOX_CHUNKS) {
                call.respond(HttpStatusCode.BadRequest, "Invalid commit")
                return@post
            }
            if (header.size > MAX_INBOX_HEADER_BYTES) {
                call.respond(HttpStatusCode.PayloadTooLarge, "header exceeds $MAX_INBOX_HEADER_BYTES bytes")
                return@post
            }
            val now = nowEpochMillis()
            when (val result = inboxStore.commit(inboxId!!, body.stageId, header, body.chunkCount, now, now + MAIL_TTL_MS, limits)) {
                is InboxStore.CommitResult.Stored -> call.respond(HttpStatusCode.OK, CommitInboxResponse(seq = result.seq))
                InboxStore.CommitResult.ChunksMissing -> call.respond(HttpStatusCode.Conflict, "chunks missing")
                InboxStore.CommitResult.InboxFull -> call.respond(HttpStatusCode.TooManyRequests, "inbox full")
            }
        }

        get {
            if (rateLimits.read.refuseIfLimited(call)) return@get
            val inboxId = call.parameters["inboxId"]
            if (!isValidInboxId(inboxId)) {
                call.respond(HttpStatusCode.BadRequest, "Invalid inbox id")
                return@get
            }
            val after = call.request.queryParameters["after"]?.let { raw ->
                raw.toLongOrNull()?.takeIf { it >= 0 } ?: run {
                    call.respond(HttpStatusCode.BadRequest, "Invalid cursor")
                    return@get
                }
            } ?: 0L
            // ⚠ An empty inbox and one nobody wrote to answer alike: no prober learns which exist.
            val headers = inboxStore.list(inboxId!!, after, INBOX_PAGE_SIZE, nowEpochMillis())
            call.respond(
                HttpStatusCode.OK,
                ListInboxResponse(headers.map { InboxHeaderDto(it.seq, Base64.getEncoder().encodeToString(it.header), it.chunkCount) }),
            )
        }

        get("/{seq}/{index}") {
            if (rateLimits.read.refuseIfLimited(call)) return@get
            val inboxId = call.parameters["inboxId"]
            val seq = call.parameters["seq"]?.toLongOrNull()
            val index = call.parameters["index"]?.toIntOrNull()
            if (!isValidInboxId(inboxId) || seq == null || index == null) {
                call.respond(HttpStatusCode.BadRequest, "Invalid inbox, seq or index")
                return@get
            }
            val bytes = inboxStore.chunk(inboxId!!, seq, index, nowEpochMillis()) ?: run {
                call.respond(HttpStatusCode.NotFound, "no such chunk")
                return@get
            }
            call.respondBytes(bytes, ContentType.Application.OctetStream)
        }

        post("/ack") {
            if (rateLimits.ack.refuseIfLimited(call)) return@post
            val inboxId = call.parameters["inboxId"]
            if (!isValidInboxId(inboxId)) {
                call.respond(HttpStatusCode.BadRequest, "Invalid inbox id")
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
            inboxStore.ack(inboxId!!, body.seqs)
            call.respond(HttpStatusCode.NoContent)
        }
    }
}

/** Headers per `GET`; a header is small, the chunks are fetched one by one. */
internal const val INBOX_PAGE_SIZE: Int = 64

@kotlinx.serialization.Serializable
internal data class CommitInboxRequest(val header: String, val stageId: String, val chunkCount: Int)

@kotlinx.serialization.Serializable
internal data class CommitInboxResponse(val seq: Long)

@kotlinx.serialization.Serializable
internal data class InboxHeaderDto(val seq: Long, val header: String, val chunkCount: Int)

@kotlinx.serialization.Serializable
internal data class ListInboxResponse(val messages: List<InboxHeaderDto>)
