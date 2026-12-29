package org.tenshu.mail.server.routing

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import java.util.Base64
import org.tenshu.mail.common.canonicalMailAddress
import org.tenshu.mail.server.EdgeAuth
import org.tenshu.mail.server.inbox.AddressRegistry
import org.tenshu.mail.server.inbox.InboxStore
import org.tenshu.mail.server.inbox.MAX_INBOX_CHUNKS
import org.tenshu.mail.server.inbox.MAX_INBOX_HEADER_BYTES
import org.tenshu.mail.server.inbox.MailInboxLimits
import org.tenshu.mail.server.inbox.isValidInboxId
import org.tenshu.mail.server.inbox.isValidInboxKeyId

/**
 * The edge's **batch commit** (`docs/proposals/mail-private-email-service.md` §3.10 *How a message
 * passes the edge*, step 3, and *M1b-2 as built*):
 *
 *  - `POST /inbox/batch`: commits one message's headers for all of its recipients.  *Edge credential*
 *
 * The edge stages each recipient's sealed chunks with `PUT /inbox/{inboxId}/stage/{stageId}/{index}`
 * first, then names every recipient here: its address, the inbox and key it sealed to, its stage
 * and its sealed header. In one transaction ([InboxStore.commitBatch]) the server checks every
 * item's chunks are staged, every inbox has room, and the registry still routes every address to
 * the inbox and key the edge sealed to, then queues every header. Answers:
 *  - 200 `{"seqs": [...]}`, in the items' order: everything committed, the edge may answer `250`;
 *  - 409 `chunks_missing`, 409 `registry_changed`, 429 `inbox_full` with the `inboxId` that is: nothing committed;
 *  - 400 for a malformed batch.
 *
 * ⚠⚠ All or nothing: a message reaches every recipient or none, so `DATA` gets one honest answer,
 * and a sender's retry after a refusal duplicates nothing.
 * ⚠ The addresses travel in the body, never the path, so no access log holds them. The server
 * keeps none of them: they are read against the registry and dropped.
 */
fun Route.configureInboxBatchRouting(
    edgeAuth: EdgeAuth,
    inboxStore: InboxStore,
    registry: AddressRegistry,
    limits: MailInboxLimits,
    nowEpochMillis: () -> Long = { System.currentTimeMillis() },
) {
    post("/inbox/batch") {
        if (!edgeAuth.requireEdge(call)) return@post
        val body = try {
            call.receive<CommitBatchRequest>()
        } catch (e: Exception) {
            call.respond(HttpStatusCode.BadRequest, "Malformed JSON body")
            return@post
        }
        if (body.items.isEmpty() || body.items.size > MAX_BATCH_ITEMS) {
            call.respond(HttpStatusCode.BadRequest, "A batch is 1 to $MAX_BATCH_ITEMS messages")
            return@post
        }
        val routes = ArrayList<Pair<String, CommitBatchItem>>(body.items.size)
        val items = ArrayList<InboxStore.BatchItem>(body.items.size)
        for (item in body.items) {
            val address = canonicalMailAddress(item.address)
            val header = runCatching { Base64.getDecoder().decode(item.header) }.getOrNull()
            if (address == null || !isValidInboxId(item.inboxId) || !isValidInboxKeyId(item.keyId) || !isValidInboxId(item.stageId) ||
                header == null || header.isEmpty() || item.chunkCount !in 1..MAX_INBOX_CHUNKS
            ) {
                call.respond(HttpStatusCode.BadRequest, "Invalid batch item")
                return@post
            }
            if (header.size > MAX_INBOX_HEADER_BYTES) {
                call.respond(HttpStatusCode.PayloadTooLarge, "header exceeds $MAX_INBOX_HEADER_BYTES bytes")
                return@post
            }
            routes += address to item
            items += InboxStore.BatchItem(item.inboxId, item.stageId, header, item.chunkCount)
        }
        if (items.map { it.inboxId to it.stageId }.toSet().size != items.size) {
            call.respond(HttpStatusCode.BadRequest, "Two items name one stage")
            return@post
        }
        val now = nowEpochMillis()
        val stillRouted = {
            routes.all { (address, item) ->
                val entry = registry.lookup(address)
                entry != null && entry.inboxId == item.inboxId && entry.keyId == item.keyId
            }
        }
        when (val result = inboxStore.commitBatch(items, now, now + MAIL_TTL_MS, limits, stillRouted)) {
            is InboxStore.BatchResult.Stored -> call.respond(HttpStatusCode.OK, CommitBatchResponse(result.seqs))
            InboxStore.BatchResult.ChunksMissing -> call.respond(HttpStatusCode.Conflict, mapOf("error" to BATCH_CHUNKS_MISSING))
            InboxStore.BatchResult.NotRouted -> call.respond(HttpStatusCode.Conflict, mapOf("error" to BATCH_REGISTRY_CHANGED))
            is InboxStore.BatchResult.InboxFull ->
                call.respond(HttpStatusCode.TooManyRequests, mapOf("error" to BATCH_INBOX_FULL, "inboxId" to result.inboxId))
        }
    }
}

/** Recipients per message the edge accepts (RFC 5321 §4.5.3.1.8 asks for at least 100), and so items per batch. */
const val MAX_BATCH_ITEMS: Int = 100

/** The `error` codes of a refused batch; the edge reads them. */
const val BATCH_CHUNKS_MISSING = "chunks_missing"
const val BATCH_REGISTRY_CHANGED = "registry_changed"
const val BATCH_INBOX_FULL = "inbox_full"

@kotlinx.serialization.Serializable
internal data class CommitBatchItem(
    val address: String,
    val inboxId: String,
    val keyId: String,
    val stageId: String,
    val header: String,
    val chunkCount: Int,
)

@kotlinx.serialization.Serializable
internal data class CommitBatchRequest(val items: List<CommitBatchItem>)

@kotlinx.serialization.Serializable
internal data class CommitBatchResponse(val seqs: List<Long>)
