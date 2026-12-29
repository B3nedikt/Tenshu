package org.tenshu.mail.server

import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.contentType
import io.ktor.server.application.Application
import io.ktor.server.application.plugin
import io.ktor.server.routing.HttpMethodRouteSelector
import io.ktor.server.routing.RoutingNode
import io.ktor.server.routing.RoutingRoot
import io.ktor.server.routing.getAllRoutes
import io.ktor.server.routing.path
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import org.tenshu.mail.server.inbox.MAX_INBOX_CHUNK_BYTES
import org.tenshu.mail.server.inbox.MAX_INBOX_HEADER_BYTES
import org.tenshu.mail.server.routing.MAX_BATCH_ITEMS
import org.tenshu.mail.server.routing.MAX_MAIL_BLOB_BYTES
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [RequestBodyLimits]: an over-limit body is a `413`, never a buffered read, and no limit refuses what its route takes. */
class RequestBodyLimitsTest {

    private val address = "00112233445566778899aabbccddeeff"
    private val edgeSecret = "edge-secret-for-tests"
    private val config = devConfig().copy(
        edgeCredentialSha256Hex = EdgeAuth.sha256(edgeSecret.encodeToByteArray()).joinToString("") { "%02x".format(it) },
    )

    private fun paddedJson(bytes: Long) = """{"pad":"${"a".repeat(bytes.toInt())}"}"""

    /** The routes that read a body from a caller with no credential. */
    @Test
    fun anAnonymousRoute_refusesADeclaredOversizeBody() = testApplication {
        application { module(config) }
        for (route in listOf("/registry/closure", "/mail/$address/ack", "/inbox/$address/ack")) {
            val response = client.post(route) {
                contentType(ContentType.Application.Json)
                setBody(paddedJson(RequestBodyLimits.DEFAULT_BYTES))
            }
            assertEquals(HttpStatusCode.PayloadTooLarge, response.status, route)
            assertTrue("payload_too_large" in response.bodyAsText(), route)
        }
    }

    /** No `Content-Length` to refuse on: the body has to be cut off while it streams. */
    @Test
    fun aBodyWithNoDeclaredLength_isCutOffAtTheLimit() = testApplication {
        application { module(config) }
        val streamed = object : OutgoingContent.WriteChannelContent() {
            override val contentType = ContentType.Text.Plain
            override suspend fun writeTo(channel: ByteWriteChannel) {
                runCatching { repeat(128) { channel.writeFully(ByteArray(64 * 1024) { 'a'.code.toByte() }) } }
            }
        }
        assertEquals(HttpStatusCode.PayloadTooLarge, client.post("/registry/closure") { setBody(streamed) }.status)
    }

    /** The largest batch the route accepts is within its limit: what answers is the batch's own check. */
    @Test
    fun theLargestBatch_reachesItsRoute() = testApplication {
        application { module(config) }
        val sealed = Base64.getEncoder().encodeToString(ByteArray(MAX_INBOX_HEADER_BYTES))
        val items = List(MAX_BATCH_ITEMS) {
            """{"address":"${"a".repeat(60)}$it@tenshu.example","inboxId":"$address","keyId":"0011223344556677",""" +
                """"stageId":"${it.toString().padStart(32, '0')}","header":"$sealed","chunkCount":1}"""
        }
        val response = client.post("/inbox/batch") {
            header(EdgeAuth.EDGE_HEADER, edgeSecret)
            contentType(ContentType.Application.Json)
            setBody("""{"items":[${items.joinToString(",")}]}""")
        }
        assertEquals(HttpStatusCode.Conflict, response.status, response.bodyAsText())
    }

    @Test
    fun noLimit_isBelowWhatItsRouteTakes() {
        fun base64(bytes: Int) = (bytes + 2L) / 3 * 4
        assertTrue(RequestBodyLimits.DEFAULT_BYTES > base64(MAX_INBOX_HEADER_BYTES))
        assertTrue(RequestBodyLimits.MESSAGE_BYTES > base64(MAX_MAIL_BLOB_BYTES))
        assertTrue(RequestBodyLimits.CHUNK_BYTES > MAX_INBOX_CHUNK_BYTES)
    }

    @Test
    fun everyLargeRoute_namesARouteThatExists() {
        val stale = RequestBodyLimits.LARGE_ROUTES.keys - servedRoutes()
        assertTrue(stale.isEmpty(), "LARGE_ROUTES names routes the server does not serve, so they now get the default: $stale")
        assertEquals(RequestBodyLimits.DEFAULT_BYTES, RequestBodyLimits.limitFor(HttpMethod.Post, "/some/new/route"))
    }

    /** `"METHOD template"` for every handler the server registers. */
    private fun servedRoutes(): Set<String> {
        lateinit var app: Application
        var served = emptySet<String>()
        testApplication {
            application {
                module(config)
                app = this
            }
            startApplication()
            served = app.plugin(RoutingRoot).getAllRoutes().mapNotNull { route ->
                val method = generateSequence(route as RoutingNode?) { it.parent }
                    .firstNotNullOfOrNull { (it.selector as? HttpMethodRouteSelector)?.method }
                method?.let { "${it.value} ${route.path.ifEmpty { "/" }}" }
            }.toSet()
        }
        assertTrue(served.size > 8, "found only ${served.size} routes; the walk has rotted")
        return served
    }
}
