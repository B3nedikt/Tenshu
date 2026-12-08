package org.tenshu.mail.proxy

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.tenshu.mail.common.MailRelayClient
import org.tenshu.mail.common.MailRelayException

/**
 * [MailRelayClient] against `:mail-server` (`mail-private-email-service.md` §3.5).
 *
 * Only [post] carries a credential: the commerce-signed entitlement token, in the `X-Entitlement`
 * header the relay reads the same token from. [list] and [ack] send none, deliberately — the
 * server must not learn who collects from a mailbox.
 *
 * Bodies are encoded and decoded here, so the [httpClient] needs no content-negotiation plugin.
 *
 * @param entitlementTokenProvider the current token, or `null` when this device has none (a
 *   paired device with no commerce session). [canPost] is then `false` and [post] fails as
 *   `NOT_SIGNED_IN` without a request: the server would only answer `401`. Collecting still works.
 */
@OptIn(ExperimentalEncodingApi::class)
class RestMailRelayClient(
    baseUrl: String,
    private val httpClient: HttpClient,
    private val entitlementTokenProvider: suspend () -> String?,
) : MailRelayClient {

    // A configured URL may end in `/`; `//mail/<address>` would still route, but would slip past
    // any access-log rule written for `/mail/` (docs/how-to/server-logging.md).
    private val baseUrl: String = baseUrl.trimEnd('/')

    override suspend fun canPost(): Boolean = token("read the sending credential") != null

    override suspend fun post(addressHex: String, sealed: ByteArray): Long {
        val token = token("post mail")
            ?: throw MailRelayException(MailRelayException.Kind.NOT_SIGNED_IN, "post mail: no sending credential")
        val response = request("post mail") {
            httpClient.post("$baseUrl/mail/$addressHex") {
                header(ENTITLEMENT_HEADER, token)
                contentType(ContentType.Application.Json)
                setBody(json.encodeToString(PostMailBody.serializer(), PostMailBody(Base64.encode(sealed))))
            }
        }
        throwForStatus(response, "post mail")
        return decode("post mail") { json.decodeFromString(PostMailReply.serializer(), response.bodyAsText()).seq }
    }

    override suspend fun list(addressHex: String, afterSeq: Long): List<MailRelayClient.QueuedMail> {
        val response = request("list mail") {
            httpClient.get("$baseUrl/mail/$addressHex") { parameter("after", afterSeq) }
        }
        throwForStatus(response, "list mail")
        return decode("list mail") {
            json.decodeFromString(ListMailReply.serializer(), response.bodyAsText()).messages.map {
                MailRelayClient.QueuedMail(seq = it.seq, sealed = Base64.decode(it.sealedMessage))
            }
        }
    }

    override suspend fun ack(addressHex: String, seqs: List<Long>) {
        if (seqs.isEmpty()) return
        // The server takes at most this many per call.
        for (chunk in seqs.chunked(MAX_SEQS_PER_ACK)) {
            val response = request("ack mail") {
                httpClient.post("$baseUrl/mail/$addressHex/ack") {
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(AckMailBody.serializer(), AckMailBody(chunk)))
                }
            }
            throwForStatus(response, "ack mail")
        }
    }

    /** The provider may reach the account server for a fresh token; that failing is a transport failure. */
    private suspend fun token(what: String): String? =
        try {
            entitlementTokenProvider()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            throw MailRelayException(MailRelayException.Kind.TRANSPORT, "$what: transport failure", t)
        }

    private suspend fun request(what: String, block: suspend () -> HttpResponse): HttpResponse =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            throw MailRelayException(MailRelayException.Kind.TRANSPORT, "$what: transport failure", t)
        }

    /** A 2xx whose body is not what a mail server sends is a transport problem, not a crash. */
    private inline fun <T> decode(what: String, block: () -> T): T =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            throw MailRelayException(MailRelayException.Kind.TRANSPORT, "$what: unreadable reply", t)
        }

    // ⚠ The status only. A reply body is never put in the message: it is server-chosen text.
    private fun throwForStatus(response: HttpResponse, what: String) {
        val kind = when {
            response.status.isSuccess() -> return
            response.status == HttpStatusCode.Unauthorized ||
                response.status == HttpStatusCode.PaymentRequired ||
                response.status == HttpStatusCode.Forbidden -> MailRelayException.Kind.NOT_ENTITLED

            response.status == HttpStatusCode.TooManyRequests -> MailRelayException.Kind.THROTTLED
            response.status == HttpStatusCode.PayloadTooLarge -> MailRelayException.Kind.TOO_LARGE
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

// Wire bodies — mirror `MailRouting`'s DTOs in `:mail-server`. `MailServerEndToEndTest` there
// drives this client against the real routes, so a drift between the two fails a test.

@Serializable
private class PostMailBody(val sealedMessage: String)

@Serializable
private class PostMailReply(val seq: Long)

@Serializable
private class QueuedMailBody(val seq: Long, val sealedMessage: String)

@Serializable
private class ListMailReply(val messages: List<QueuedMailBody>)

@Serializable
private class AckMailBody(val seqs: List<Long>)
