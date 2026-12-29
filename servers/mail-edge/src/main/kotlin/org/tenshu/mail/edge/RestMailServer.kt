package org.tenshu.mail.edge

import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.tenshu.core.common.security.createDefaultSyncCryptoManager
import org.tenshu.core.security.SyncCryptoManager
import org.tenshu.mail.common.MailInboxRegistration
import org.tenshu.mail.common.NO_SUCH_ADDRESS
import org.tenshu.mail.common.isUsableInboxKey

/**
 * The mail server's edge routes, under the edge credential (`X-Edge-Credential`):
 *  - `POST /registry/lookup` ([lookup]);
 *  - `PUT  /inbox/{inboxId}/stage/{stageId}/{index}` ([stage]);
 *  - `POST /inbox/batch` ([commitBatch]), M1b-2's batch commit;
 *  - `DELETE /inbox/{inboxId}/stage/{stageId}` ([dropStage]).
 *
 * ⚠⚠ Any answer it does not expect, and any failure to get one, is [EdgeUnavailable]: a `4xx` to
 * the sender, never a `250` and never a `550`.
 */
class RestMailServer(
    baseUrl: String,
    private val http: HttpClient,
    private val credential: String,
    private val crypto: SyncCryptoManager = createDefaultSyncCryptoManager(),
) : EdgeRegistry, InboxCommitter {

    private val baseUrl = baseUrl.trimEnd('/')

    override suspend fun lookup(canonicalAddress: String): MailInboxRegistration? {
        val response = call {
            http.post("$baseUrl/registry/lookup") {
                header(EDGE_HEADER, credential)
                contentType(ContentType.Application.Json)
                setBody(json.encodeToString(LookupBody.serializer(), LookupBody(canonicalAddress)))
            }
        }
        return when (response.status) {
            HttpStatusCode.OK -> {
                val reply = decode { json.decodeFromString(LookupReply.serializer(), response.bodyAsText()) }
                val key = decode { Base64.getDecoder().decode(reply.publicKey) }
                // ⚠⚠ Found here, it defers this recipient alone. Found while sealing, it would defer the whole message,
                // for everyone else it is addressed to as well.
                if (!isUsableInboxKey(crypto, key)) throw EdgeUnavailable()
                MailInboxRegistration(reply.inboxId, reply.keyId, key)
            }
            // The registry's own "nothing registered", tombstones included. ⚠⚠ Any other 404 (a wrong base URL, a
            // proxy's) is no answer: taken for one, it would bounce all mail for good.
            HttpStatusCode.NotFound -> if (decode { response.bodyAsText() } == NO_SUCH_ADDRESS) null else throw EdgeUnavailable()
            // ⚠ A 400 too: the edge asks only for what the same canonical form accepted, so a 400 is a
            // disagreement between the two, which must not bounce mail as unknown.
            else -> throw EdgeUnavailable()
        }
    }

    override suspend fun stage(inboxId: String, stageId: String, index: Int, sealedChunk: ByteArray): InboxCommitter.StageOutcome {
        val response = call {
            http.put("$baseUrl/inbox/$inboxId/stage/$stageId/$index") {
                header(EDGE_HEADER, credential)
                contentType(ContentType.Application.OctetStream)
                setBody(sealedChunk)
            }
        }
        return when (response.status) {
            HttpStatusCode.NoContent, HttpStatusCode.OK -> InboxCommitter.StageOutcome.STAGED
            HttpStatusCode.TooManyRequests -> InboxCommitter.StageOutcome.FULL
            else -> throw EdgeUnavailable()
        }
    }

    override suspend fun dropStage(inboxId: String, stageId: String) {
        val response = call {
            http.delete("$baseUrl/inbox/$inboxId/stage/$stageId") { header(EDGE_HEADER, credential) }
        }
        if (response.status != HttpStatusCode.NoContent && response.status != HttpStatusCode.OK) throw EdgeUnavailable()
    }

    override suspend fun commitBatch(items: List<InboxCommitter.BatchItem>): InboxCommitter.BatchOutcome {
        val body = BatchBody(
            items.map {
                BatchItemBody(
                    address = it.canonicalAddress,
                    inboxId = it.registration.inboxId,
                    keyId = it.registration.keyId,
                    stageId = it.stageId,
                    header = Base64.getEncoder().encodeToString(it.header),
                    chunkCount = it.chunkCount,
                )
            },
        )
        val response = call {
            http.post("$baseUrl/inbox/batch") {
                header(EDGE_HEADER, credential)
                contentType(ContentType.Application.Json)
                setBody(json.encodeToString(BatchBody.serializer(), body))
            }
        }
        return when (response.status) {
            HttpStatusCode.OK -> {
                val seqs = decode { json.decodeFromString(BatchReply.serializer(), response.bodyAsText()).seqs }
                // A 200 that does not account for every item is not a commit this edge can vouch for.
                if (seqs.size != items.size) throw EdgeUnavailable()
                InboxCommitter.BatchOutcome.Committed
            }
            HttpStatusCode.TooManyRequests -> InboxCommitter.BatchOutcome.Full(refusalOf(response)?.inboxId)
            HttpStatusCode.Conflict -> when (refusalOf(response)?.error) {
                "registry_changed" -> InboxCommitter.BatchOutcome.RegistryChanged
                "chunks_missing" -> InboxCommitter.BatchOutcome.ChunksMissing
                else -> throw EdgeUnavailable()
            }
            else -> throw EdgeUnavailable()
        }
    }

    private suspend fun refusalOf(response: HttpResponse): ErrorReply? =
        runCatching { json.decodeFromString(ErrorReply.serializer(), response.bodyAsText()) }.getOrNull()

    private suspend inline fun call(block: () -> HttpResponse): HttpResponse =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw EdgeUnavailable(e)
        }

    private inline fun <T> decode(block: () -> T): T =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw EdgeUnavailable(e)
        }

    private companion object {
        const val EDGE_HEADER = "X-Edge-Credential"
        val json = Json { ignoreUnknownKeys = true }
    }
}

// The mail server's DTOs (`RegistryRouting`, `InboxBatchRouting`); MailEdgeEndToEndTest drives this
// client against the real routes, so a drift fails there.

@Serializable
private class LookupBody(val address: String)

@Serializable
private class LookupReply(val inboxId: String, val keyId: String, val publicKey: String)

@Serializable
private class BatchItemBody(
    val address: String,
    val inboxId: String,
    val keyId: String,
    val stageId: String,
    val header: String,
    val chunkCount: Int,
)

@Serializable
private class BatchBody(val items: List<BatchItemBody>)

@Serializable
private class BatchReply(val seqs: List<Long>)

@Serializable
private class ErrorReply(val error: String? = null, val inboxId: String? = null)
