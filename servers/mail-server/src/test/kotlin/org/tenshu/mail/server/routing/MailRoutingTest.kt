package org.tenshu.mail.server.routing

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.util.Base64
import kotlinx.serialization.json.Json
import org.tenshu.mail.server.MailServerConfig
import org.tenshu.mail.server.TestIssuer
import org.tenshu.mail.server.devConfig
import org.tenshu.mail.server.mailbox.MailStore
import org.tenshu.mail.server.module
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The mailbox routes in dev mode (`mail-private-email-service.md` §3.5): append, non-destructive
 * read, ack, and every limit. Token authentication is `SenderAuthTest`.
 */
class MailRoutingTest {

    private val address = "00112233445566778899aabbccddeeff"
    private val json = Json { ignoreUnknownKeys = true }

    private fun b64(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)

    private suspend fun ApplicationTestBuilder.send(
        body: String,
        to: String = address,
        owner: String? = "alice",
    ): HttpResponse = client.post("/mail/$to") {
        owner?.let { header("X-Dev-Sender", it) }
        contentType(ContentType.Application.Json)
        setBody("""{"sealedMessage":"${b64(body.encodeToByteArray())}"}""")
    }

    private suspend fun ApplicationTestBuilder.read(query: String = ""): List<MailMessageDto> {
        val response = client.get("/mail/$address$query")
        assertEquals(HttpStatusCode.OK, response.status)
        return json.decodeFromString<GetMailResponse>(response.bodyAsText()).messages
    }

    private fun MailMessageDto.text() = Base64.getDecoder().decode(sealedMessage).decodeToString()

    private suspend fun ApplicationTestBuilder.ack(seqs: List<Long>): HttpResponse =
        client.post("/mail/$address/ack") {
            contentType(ContentType.Application.Json)
            setBody("""{"seqs":$seqs}""")
        }

    @Test
    fun twoMessagesBothArrive_readingTwiceKeepsThem_ackRemovesThem() = testApplication {
        val store = MailStore()
        application { module(devConfig(), mailStore = store) }

        val first = send("one")
        assertEquals(HttpStatusCode.OK, first.status)
        val firstSeq = json.decodeFromString<PostMailResponse>(first.bodyAsText()).seq
        assertEquals(HttpStatusCode.OK, send("two").status)

        // The read needs no credentials, and a second send did not overwrite the first.
        assertEquals(listOf("one", "two"), read().map { it.text() })
        val again = read()
        assertEquals(listOf("one", "two"), again.map { it.text() }, "a read consumed the mailbox")
        assertEquals(firstSeq, again.first().seq)

        assertEquals(listOf("two"), read("?after=$firstSeq").map { it.text() })

        assertEquals(HttpStatusCode.NoContent, ack(listOf(firstSeq)).status)
        assertEquals(listOf("two"), read().map { it.text() })
        // Acking the same seq again still succeeds.
        assertEquals(HttpStatusCode.NoContent, ack(listOf(firstSeq)).status)
        assertEquals(1, store.recordCount())
    }

    @Test
    fun anEmptyMailboxIs200WithNoMessages_never404() = testApplication {
        application { module(devConfig()) }
        assertEquals(emptyList(), read())
    }

    @Test
    fun sendingWithoutAuth_returns401_butReadingAndAckingNeedNone() = testApplication {
        application {
            module(MailServerConfig(devMode = false, entitlementIssuerPublicKeyB64 = TestIssuer().publicKeyB64))
        }
        assertEquals(HttpStatusCode.Unauthorized, send("x", owner = null).status)
        // ⚠ Outside dev mode the dev header is just an unknown header.
        assertEquals(HttpStatusCode.Unauthorized, send("x", owner = "alice").status)
        assertEquals(HttpStatusCode.OK, client.get("/mail/$address").status)
        assertEquals(HttpStatusCode.NoContent, ack(listOf(1)).status)
    }

    @Test
    fun malformedRequests_return400() = testApplication {
        application { module(devConfig()) }
        assertEquals(HttpStatusCode.BadRequest, send("x", to = "not-hex").status)
        assertEquals(HttpStatusCode.BadRequest, client.get("/mail/not-hex").status)
        assertEquals(HttpStatusCode.BadRequest, client.get("/mail/$address?after=abc").status)
        assertEquals(HttpStatusCode.BadRequest, client.get("/mail/$address?after=-1").status)
        assertEquals(HttpStatusCode.BadRequest, send("").status)
        val notBase64 = client.post("/mail/$address") {
            header("X-Dev-Sender", "alice")
            contentType(ContentType.Application.Json)
            setBody("""{"sealedMessage":"***"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, notBase64.status)
        val badAck = client.post("/mail/$address/ack") {
            contentType(ContentType.Application.Json)
            setBody("""{"nope":1}""")
        }
        assertEquals(HttpStatusCode.BadRequest, badAck.status)
    }

    @Test
    fun anOversizedMessage_returns413_andTheLargestAllowedOneIsStored() = testApplication {
        val store = MailStore()
        application { module(devConfig(), mailStore = store) }

        suspend fun post(size: Int) = client.post("/mail/$address") {
            header("X-Dev-Sender", "alice")
            contentType(ContentType.Application.Json)
            setBody("""{"sealedMessage":"${b64(ByteArray(size) { 7 })}"}""")
        }
        assertEquals(HttpStatusCode.PayloadTooLarge, post(MAX_MAIL_BLOB_BYTES + 1).status)
        assertEquals(0, store.recordCount())
        assertEquals(HttpStatusCode.OK, post(MAX_MAIL_BLOB_BYTES).status)
        assertEquals(MAX_MAIL_BLOB_BYTES, Base64.getDecoder().decode(read().single().sealedMessage).size)
    }

    @Test
    fun theSenderCap_returns429() = testApplication {
        application { module(devConfig(maxOpenMailPerSender = 1)) }
        assertEquals(HttpStatusCode.OK, send("a").status)
        val second = send("b", to = "ffffffffffffffffffffffffffffffff")
        assertEquals(HttpStatusCode.TooManyRequests, second.status)
        // Another sender is unaffected.
        assertEquals(HttpStatusCode.OK, send("c", owner = "bob").status)
    }

    @Test
    fun aFullMailbox_returns429() = testApplication {
        application { module(devConfig(maxMailPerAddress = 1)) }
        assertEquals(HttpStatusCode.OK, send("a").status)
        val second = send("b", owner = "bob")
        assertEquals(HttpStatusCode.TooManyRequests, second.status)
        assertTrue(second.bodyAsText().contains("mailbox full"))
    }

    @Test
    fun aPageHoldsAtMostThePageSize_andTheCursorReachesTheRest() = testApplication {
        application { module(devConfig()) }
        repeat(MAIL_PAGE_SIZE + 3) { assertEquals(HttpStatusCode.OK, send("m$it").status) }

        val page = read()
        assertEquals(MAIL_PAGE_SIZE, page.size)
        val rest = read("?after=${page.last().seq}")
        assertEquals(listOf("m64", "m65", "m66"), rest.map { it.text() })
    }

    @Test
    fun tooManySeqsInOneAck_returns413() = testApplication {
        application { module(devConfig()) }
        assertEquals(HttpStatusCode.PayloadTooLarge, ack((1L..MAX_MAIL_ACK_SEQS + 1L).toList()).status)
    }

    @Test
    fun health_answers200() = testApplication {
        application { module(devConfig()) }
        assertEquals(HttpStatusCode.OK, client.get("/health").status)
    }
}
