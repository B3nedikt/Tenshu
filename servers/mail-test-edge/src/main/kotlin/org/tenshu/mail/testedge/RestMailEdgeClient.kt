package org.tenshu.mail.testedge

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import java.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.tenshu.mail.common.MailInboxAppender
import org.tenshu.mail.common.MailInboxRegistration

/**
 * The mail server's edge routes, with the edge's service credential (`X-Edge-Credential`): the
 * registry lookup and the inbox append (`mail-private-email-service.md` §3.10).
 */
class RestMailEdgeClient(
    baseUrl: String,
    private val httpClient: HttpClient,
    private val credential: String,
) : MailInboxAppender {

    private val baseUrl = baseUrl.trimEnd('/')

    /** Where [address]'s mail goes, or `null` when nobody registered it. */
    suspend fun lookup(address: String): MailInboxRegistration? {
        val response = httpClient.post("$baseUrl/registry/lookup") {
            header(EDGE_HEADER, credential)
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(LookupBody.serializer(), LookupBody(address)))
        }
        if (response.status == HttpStatusCode.NotFound) return null
        check(response.status.isSuccess()) { "registry lookup failed: ${response.status.value}" }
        val reply = json.decodeFromString(LookupReply.serializer(), response.bodyAsText())
        return MailInboxRegistration(reply.inboxId, reply.keyId, Base64.getDecoder().decode(reply.publicKey))
    }

    override suspend fun stage(inboxId: String, stageId: String, index: Int, sealedChunk: ByteArray) {
        val response = httpClient.put("$baseUrl/inbox/$inboxId/stage/$stageId/$index") {
            header(EDGE_HEADER, credential)
            contentType(ContentType.Application.OctetStream)
            setBody(sealedChunk)
        }
        check(response.status.isSuccess()) { "stage chunk $index failed: ${response.status.value}" }
    }

    override suspend fun commit(inboxId: String, stageId: String, header: ByteArray, chunkCount: Int): Long {
        val response = httpClient.post("$baseUrl/inbox/$inboxId") {
            header(EDGE_HEADER, credential)
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(CommitBody.serializer(), CommitBody(Base64.getEncoder().encodeToString(header), stageId, chunkCount)))
        }
        check(response.status.isSuccess()) { "commit failed: ${response.status.value}" }
        return json.decodeFromString(CommitReply.serializer(), response.bodyAsText()).seq
    }

    private companion object {
        const val EDGE_HEADER = "X-Edge-Credential"
        val json = Json { ignoreUnknownKeys = true }
    }
}

// Mirror `RegistryRouting`'s and `InboxRouting`'s DTOs in `:mail-server`; its tests drive this client.

@Serializable
private class LookupBody(val address: String)

@Serializable
private class LookupReply(val inboxId: String, val keyId: String, val publicKey: String)

@Serializable
private class CommitBody(val header: String, val stageId: String, val chunkCount: Int)

@Serializable
private class CommitReply(val seq: Long)
