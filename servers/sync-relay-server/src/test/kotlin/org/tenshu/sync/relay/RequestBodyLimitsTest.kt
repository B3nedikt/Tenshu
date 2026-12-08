package org.tenshu.sync.relay

import io.ktor.client.request.post
import io.ktor.client.request.put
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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * [RequestBodyLimits] (threat model T-R-15): every route reads at most a small body unless it is
 * named as large, an over-limit body is a `413` and never a buffered read, and the table of large
 * routes cannot drift away from the routes that exist.
 */
class RequestBodyLimitsTest {

    private val overDefault = (RequestBodyLimits.DEFAULT_BYTES + 1024).toInt()

    /** Valid JSON for a `Map<String, String>` route, so only its SIZE can be what is refused. */
    private fun paddedJson(bytes: Int) = """{"pad":"${"a".repeat(bytes)}"}"""

    @Test
    fun anUnauthenticatedRoute_refusesADeclaredOversizeBody() = testApplication {
        application { testModule() }
        // Each of these is reachable with no credentials and buffered its whole body before.
        for (route in listOf("/sync/pairing/hub-offer", "/sync/pairing/ack", "/sync/pairing/response/peek", "/sync/admit-device")) {
            val response = client.post(route) {
                contentType(ContentType.Application.Json)
                setBody(paddedJson(overDefault))
            }
            assertEquals(HttpStatusCode.PayloadTooLarge, response.status, route)
            assertTrue("payload_too_large" in response.bodyAsText(), route)
        }
    }

    /** No `Content-Length` to refuse on: the body has to be cut off while it streams. */
    @Test
    fun aBodyWithNoDeclaredLength_isCutOffAtTheLimit() = testApplication {
        application { testModule() }
        var written = 0L
        val streamed = object : OutgoingContent.WriteChannelContent() {
            override val contentType = ContentType.Application.Json
            override suspend fun writeTo(channel: ByteWriteChannel) {
                val chunk = ByteArray(64 * 1024) { 'a'.code.toByte() }
                channel.writeFully("{\"pad\":\"".toByteArray())
                // 8 MiB if nothing stops it: 32 times the limit.
                runCatching {
                    repeat(128) {
                        channel.writeFully(chunk)
                        written += chunk.size
                    }
                    channel.writeFully("\"}".toByteArray())
                }
            }
        }
        val response = client.post("/sync/pairing/hub-offer") { setBody(streamed) }
        assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
    }

    @Test
    fun aBodyWithinTheDefault_stillReachesItsRoute() = testApplication {
        application { testModule() }
        // Under the limit, so the route answers for itself: a missing field, not a size refusal.
        val response = client.post("/sync/pairing/hub-offer") {
            contentType(ContentType.Application.Json)
            setBody(paddedJson(1024))
        }
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    /** A large route is not held to the default: the limit that answers is its own, or the route's. */
    @Test
    fun aRouteNamedAsLarge_isNotHeldToTheDefault() = testApplication {
        application { testModule() }
        val ref = "blob-" + "a".repeat(64)
        val response = client.put("/sync/content/$ref") {
            contentType(ContentType.Application.OctetStream)
            setBody(ByteArray(overDefault))
        }
        // Whatever the route decides (it has no caller here), it was allowed to read the body.
        assertNotEquals(HttpStatusCode.PayloadTooLarge, response.status)

        val tooLarge = client.put("/sync/content/$ref") {
            contentType(ContentType.Application.OctetStream)
            setBody(ByteArray((RequestBodyLimits.BLOB_BYTES + 1).toInt()))
        }
        assertEquals(HttpStatusCode.PayloadTooLarge, tooLarge.status)
    }

    @Test
    fun everyLargeRoute_namesARouteThatExists() {
        val served = servedRoutes()
        val stale = RequestBodyLimits.LARGE_ROUTES.keys - served
        assertTrue(
            stale.isEmpty(),
            "RequestBodyLimits.LARGE_ROUTES names routes the relay does not serve, so they fell back to the " +
                "${RequestBodyLimits.DEFAULT_BYTES}-byte default and now refuse real traffic: $stale",
        )
    }

    @Test
    fun anUnlistedRoute_getsTheDefault_andNoLimitIsUnbounded() {
        assertEquals(RequestBodyLimits.DEFAULT_BYTES, RequestBodyLimits.limitFor(HttpMethod.Post, "/sync/some/new/route"))
        assertEquals(RequestBodyLimits.DEFAULT_BYTES, RequestBodyLimits.limitFor(HttpMethod.Post, UNMATCHED_ROUTE))
        // The method is part of the key: the GET beside a large PUT carries no body worth 16 MiB.
        assertEquals(RequestBodyLimits.DEFAULT_BYTES, RequestBodyLimits.limitFor(HttpMethod.Get, "/sync/content/{ref}"))
        assertTrue(RequestBodyLimits.LARGE_ROUTES.values.all { it in (RequestBodyLimits.DEFAULT_BYTES + 1)..RequestBodyLimits.BLOCK_BYTES })
    }

    /**
     * The proxy in front of the relay has ONE body cap for every route. Smaller than the relay's
     * largest limit, it refuses bodies the relay would accept, and the relay never sees why.
     * ⚠ Caddy reads `MB` as decimal and `MiB` as binary: `64MB` is 3 MiB short of 64 MiB.
     */
    @Test
    fun everyRelayCaddyfile_allowsTheRelaysLargestBody() {
        val largest = RequestBodyLimits.LARGE_ROUTES.values.max()
        for (path in listOf("servers/sync-relay-server/Caddyfile", "deploy/scaleway-dev/stack/Caddyfile")) {
            val caps = Regex("""max_size\s+(\d+)([A-Za-z]+)""").findAll(repoFile(path).readText())
                .map { caddyBytes(it.groupValues[1].toLong(), it.groupValues[2]) }
                .toList()
            assertTrue(caps.isNotEmpty(), "$path: no request_body max_size found; the parse has rotted")
            // The dev-lab file fronts other services too, so only its largest cap is the relay's.
            assertTrue(
                caps.max() >= largest,
                "$path caps a request body at ${caps.max()} bytes, below the relay's largest limit of $largest",
            )
        }
    }

    /** Caddy's size units (go-humanize): `MB` and `KB` are decimal, `MiB` and `KiB` binary. */
    private fun caddyBytes(value: Long, unit: String): Long = value * when (unit.lowercase()) {
        "b" -> 1L
        "kb" -> 1_000L
        "mb" -> 1_000_000L
        "gb" -> 1_000_000_000L
        "kib" -> 1L shl 10
        "mib" -> 1L shl 20
        "gib" -> 1L shl 30
        else -> error("unknown Caddy size unit '$unit'")
    }

    private fun repoFile(relative: String): java.io.File {
        var dir: java.io.File? = java.io.File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            val candidate = java.io.File(dir, relative)
            if (candidate.isFile) return candidate
            dir = dir.parentFile
        }
        error("could not find $relative walking up from ${System.getProperty("user.dir")}")
    }

    /** `"METHOD template"` for every handler the relay registers. */
    private fun servedRoutes(): Set<String> {
        lateinit var app: Application
        var served = emptySet<String>()
        testApplication {
            application {
                testModule()
                app = this
            }
            startApplication()
            served = app.plugin(RoutingRoot).getAllRoutes().mapNotNull { route ->
                val method = generateSequence(route as RoutingNode?) { it.parent }
                    .firstNotNullOfOrNull { (it.selector as? HttpMethodRouteSelector)?.method }
                method?.let { "${it.value} ${route.path.ifEmpty { "/" }}" }
            }.toSet()
        }
        assertTrue(served.size > 30, "found only ${served.size} routes; the walk has rotted")
        return served
    }
}
