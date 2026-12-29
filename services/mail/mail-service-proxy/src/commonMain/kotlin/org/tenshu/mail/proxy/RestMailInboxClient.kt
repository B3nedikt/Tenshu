package org.tenshu.mail.proxy

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.tenshu.mail.common.MailInboxReader
import org.tenshu.mail.common.MailInboxRegistration
import org.tenshu.mail.common.MailInboxRegistry
import org.tenshu.mail.common.MailRelayException

/**
 * The inbox routes of `:mail-server`, as a device uses them (`mail-private-email-service.md`
 * §3.10): the M1a address registry, and reading and acking the inbox.
 *
 * ⚠ Registering and releasing carry an entitlement token asked for with `MailAccountKey.TOKEN_PURPOSE`, which names
 * the account and is not the one a post carries; the address travels in the body,
 * never the path, so no access log can hold it. ⚠⚠ Reading, fetching chunks and acking carry
 * **no** credential: the inbox id is the capability, and the server must not learn who drains it.
 */
@OptIn(ExperimentalEncodingApi::class)
class RestMailInboxClient(
    baseUrl: String,
    private val httpClient: HttpClient,
    private val entitlementTokenProvider: suspend () -> String?,
) : MailInboxRegistry, MailInboxReader {

    private val baseUrl: String = baseUrl.trimEnd('/')

    override suspend fun register(address: String, registration: MailInboxRegistration, heldOnly: Boolean) {
        val token = token("register address")
        val body = RegisterBody(
            address = address,
            inboxId = registration.inboxId,
            keyId = registration.keyId,
            publicKey = Base64.encode(registration.publicKey),
            heldOnly = heldOnly,
        )
        val response = request("register address") {
            httpClient.post("$baseUrl/registry") {
                header(ENTITLEMENT_HEADER, token)
                contentType(ContentType.Application.Json)
                setBody(json.encodeToString(RegisterBody.serializer(), body))
            }
        }
        // The registry's refusals of a claim (`RegistryRouting`). ⚠ A fixed code is read from the
        // body, and the address the account holds, never its text: 409 is a held address and both of this account's limits, and
        // only a 400 that names the rules is the user's to fix; any other 400 is a malformed request.
        val refused = if (response.status.isSuccess()) null else refusal(response)
        val kind = when (response.status) {
            HttpStatusCode.Conflict -> when (refused?.error) {
                "address_limit" -> MailRelayException.Kind.LIMIT
                "address_yearly_limit" -> MailRelayException.Kind.YEARLY_LIMIT
                else -> MailRelayException.Kind.TAKEN
            }
            HttpStatusCode.UnprocessableEntity -> MailRelayException.Kind.RESERVED
            HttpStatusCode.BadRequest ->
                if (refused?.error == "address_not_allowed") MailRelayException.Kind.NOT_ALLOWED else MailRelayException.Kind.TRANSPORT
            else -> null
        }
        if (kind != null) throw MailRelayException(kind, "register address refused: ${response.status.value}", heldAddress = refused?.address)
        throwForStatus(response, "register address")
    }

    override suspend fun release(address: String) {
        val token = token("release address")
        val response = request("release address") {
            httpClient.post("$baseUrl/registry/release") {
                header(ENTITLEMENT_HEADER, token)
                contentType(ContentType.Application.Json)
                setBody(json.encodeToString(ReleaseBody.serializer(), ReleaseBody(address)))
            }
        }
        throwForStatus(response, "release address")
    }

    /** The fixed fields of a refusal, or `null` for one that is plain text. */
    private suspend fun refusal(response: HttpResponse): RefusalBody? = try {
        json.decodeFromString(RefusalBody.serializer(), response.bodyAsText())
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        null
    }

    private suspend fun token(what: String): String = try {
        entitlementTokenProvider()
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        throw MailRelayException(MailRelayException.Kind.TRANSPORT, "$what: transport failure", t)
    } ?: throw MailRelayException(MailRelayException.Kind.NOT_SIGNED_IN, "$what: no credential")

    override suspend fun list(inboxId: String, afterSeq: Long): List<MailInboxReader.QueuedHeader> {
        val response = request("list inbox") {
            httpClient.get("$baseUrl/inbox/$inboxId") { parameter("after", afterSeq) }
        }
        throwForStatus(response, "list inbox")
        return decode("list inbox") {
            json.decodeFromString(ListInboxReply.serializer(), response.bodyAsText()).messages.map {
                MailInboxReader.QueuedHeader(seq = it.seq, header = Base64.decode(it.header), chunkCount = it.chunkCount)
            }
        }
    }

    override suspend fun chunk(inboxId: String, seq: Long, index: Int): ByteArray? {
        val response = request("fetch inbox chunk") { httpClient.get("$baseUrl/inbox/$inboxId/$seq/$index") }
        if (response.status == HttpStatusCode.NotFound) return null
        throwForStatus(response, "fetch inbox chunk")
        return decode("fetch inbox chunk") { response.readRawBytes() }
    }

    override suspend fun ack(inboxId: String, seqs: List<Long>) {
        // The server takes at most this many per call.
        for (part in seqs.chunked(MAX_SEQS_PER_ACK)) {
            val response = request("ack inbox") {
                httpClient.post("$baseUrl/inbox/$inboxId/ack") {
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(AckBody.serializer(), AckBody(part)))
                }
            }
            throwForStatus(response, "ack inbox")
        }
    }

    private suspend inline fun <T> decode(what: String, block: () -> T): T =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            throw MailRelayException(MailRelayException.Kind.TRANSPORT, "$what: unreadable reply", t)
        }

    private suspend fun request(what: String, block: suspend () -> HttpResponse): HttpResponse =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            throw MailRelayException(MailRelayException.Kind.TRANSPORT, "$what: transport failure", t)
        }

    // ⚠ The status only, never the server's body text.
    private fun throwForStatus(response: HttpResponse, what: String) {
        val kind = when {
            response.status.isSuccess() -> return
            response.status == HttpStatusCode.Unauthorized ||
                response.status == HttpStatusCode.PaymentRequired ||
                response.status == HttpStatusCode.Forbidden -> MailRelayException.Kind.NOT_ENTITLED

            response.status == HttpStatusCode.Conflict -> MailRelayException.Kind.TAKEN
            response.status == HttpStatusCode.TooManyRequests -> MailRelayException.Kind.THROTTLED
            else -> MailRelayException.Kind.TRANSPORT
        }
        throw MailRelayException(kind, "$what failed: ${response.status.value}")
    }

    private companion object {
        const val ENTITLEMENT_HEADER = "X-Entitlement"
        const val MAX_SEQS_PER_ACK = 256
        val json = Json { ignoreUnknownKeys = true }
    }
}

// Mirror `RegistryRouting`'s and `InboxRouting`'s DTOs in `:mail-server`; `MailInboxEndToEndTest` drives both.

@Serializable
private class RegisterBody(val address: String, val inboxId: String, val keyId: String, val publicKey: String, val heldOnly: Boolean = false)

@Serializable
private class ReleaseBody(val address: String)

@Serializable
private class RefusalBody(val error: String? = null, val address: String? = null)

@Serializable
private class InboxHeaderBody(val seq: Long, val header: String, val chunkCount: Int)

@Serializable
private class ListInboxReply(val messages: List<InboxHeaderBody>)

@Serializable
private class AckBody(val seqs: List<Long>)
