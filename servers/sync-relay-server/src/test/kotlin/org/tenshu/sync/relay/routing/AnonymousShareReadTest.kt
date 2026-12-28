package org.tenshu.sync.relay.routing

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.testing.testApplication
import io.netty.channel.ChannelOption
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.tenshu.sync.relay.RelayConfig
import org.tenshu.sync.relay.mailbox.ShareRegistry
import org.tenshu.sync.relay.mailbox.ShareStore
import org.tenshu.sync.relay.testModule
import org.tenshu.sync.relay.storage.BlobStore
import org.tenshu.sync.relay.storage.FileBlobStore
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.http.HttpRequest
import java.net.http.HttpResponse.BodyHandlers
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** What someone without any credential can make the share routes do (threat model T-S-02, T-R-16). */
class AnonymousShareReadTest {

    private fun config(limitPerMinute: Int) = RelayConfig(
        devMode = true,
        bindHost = "127.0.0.1",
        port = 8080,
        shareReadRateLimitPerMinute = limitPerMinute,
    )

    private suspend fun HttpClient.from(ip: String, path: String): HttpResponse =
        get(path) { header("X-Forwarded-For", ip) }

    @Test
    fun descriptorAndChunkReads_shareOneBudgetPerAddress() = testApplication {
        application { testModule(config = config(limitPerMinute = 3)) }

        assertEquals(HttpStatusCode.Gone, client.from(IP_A, "/share/none").status)
        repeat(2) { assertEquals(HttpStatusCode.Gone, client.from(IP_A, "/share/none/chunk/$it").status) }

        val chunk = client.from(IP_A, "/share/none/chunk/3")
        assertEquals(HttpStatusCode.TooManyRequests, chunk.status)
        assertNotNull(chunk.headers[HttpHeaders.RetryAfter])
        assertEquals(HttpStatusCode.TooManyRequests, client.from(IP_A, "/share/none").status)
        assertEquals(HttpStatusCode.Gone, client.from(IP_B, "/share/none").status, "another address has its own")
    }

    @Test
    fun zeroDisablesTheCap() = testApplication {
        application { testModule(config = config(limitPerMinute = 0)) }
        repeat(50) { assertEquals(HttpStatusCode.Gone, client.from(IP_A, "/share/none/chunk/0").status) }
    }

    /**
     * ⚠ Over the real Netty engine, whose handler pool is the size of the CPU count: more downloads than
     * that wait on a store that does not answer, and an unrelated request must still be served. Run on
     * the handler pool, they occupy all of it. `/health` too, or an outage of shares reads as one of the relay.
     */
    @Test
    fun downloadsWaitingOnTheBlobStore_doNotStopOtherRequests() {
        val downloads = (Runtime.getRuntime().availableProcessors() * 2).coerceIn(ANONYMOUS_THREADS, MAX_SHARE_BODIES)
        val release = CountDownLatch(1)
        val stalled = CountDownLatch(ANONYMOUS_THREADS)
        val stuck = object : ShareRegistry by ShareStore() {
            override fun getChunk(shareId: String, chunkIndex: Int, nowMs: Long): ByteArray {
                stalled.countDown()
                release.await(60, TimeUnit.SECONDS)
                return byteArrayOf(1)
            }
        }
        val blobDir = File.createTempFile("relay-anonymous", "").also { it.delete(); it.mkdirs() }
        onNetty(stuck, FileBlobStore(blobDir)) { port ->
            try {
                val http = java.net.http.HttpClient.newHttpClient()
                fun send(path: String, ip: String = IP_A) = http.sendAsync(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).header("X-Forwarded-For", ip).build(),
                    BodyHandlers.discarding(),
                )
                val waiting = List(downloads) { send("/share/s/chunk/$it", ip = "198.51.100.$it") }
                assertTrue(stalled.await(30, TimeUnit.SECONDS), "the downloads never filled their pool")

                assertEquals(200, send("/").get(30, TimeUnit.SECONDS).statusCode())
                assertEquals(200, send("/health").get(30, TimeUnit.SECONDS).statusCode())

                release.countDown()
                assertTrue(waiting.all { it.get(30, TimeUnit.SECONDS).statusCode() == 200 })
            } finally {
                release.countDown()
                blobDir.deleteRecursively()
            }
        }
    }

    /**
     * ⚠⚠ A body stays on the heap until its client has read it, and a client may take its time. So the slot is held
     * until then, not only while the store is read: these clients ask, and read nothing.
     */
    @Test
    fun oneAddress_holdsOnlySoManyBodies_howeverSlowlyItReads() {
        // ⚠ Under 1 MiB: the engine's channel takes a body of that size whole, so the response call returns at once and
        // only the wait for the reader keeps the slot. A larger one can keep it by itself, and the test would not notice.
        val body = ByteArray(960 * 1024)
        val reads = CountDownLatch(MAX_SHARE_BODIES_PER_CLIENT)
        val shares = object : ShareRegistry by ShareStore() {
            override fun getChunk(shareId: String, chunkIndex: Int, nowMs: Long): ByteArray =
                if (shareId == "big") body.also { reads.countDown() } else byteArrayOf(1)
        }
        onNetty(shares) { port ->
            val http = java.net.http.HttpClient.newHttpClient()
            fun small(ip: String) = http.sendAsync(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/share/small/chunk/0")).header("X-Forwarded-For", ip).build(),
                BodyHandlers.discarding(),
            )
            fun status(ip: String): Int = small(ip).get(30, TimeUnit.SECONDS).statusCode()
            repeat(MAX_SHARE_BODIES_PER_CLIENT * 2) { assertEquals(200, status(IP_A), "a slot comes back once its body is read") }

            val idle = List(MAX_SHARE_BODIES_PER_CLIENT) {
                Socket().apply {
                    receiveBufferSize = 4 * 1024
                    connect(InetSocketAddress("127.0.0.1", port))
                    getOutputStream().write("GET /share/big/chunk/0 HTTP/1.1\r\nHost: x\r\nX-Forwarded-For: $IP_A\r\n\r\n".toByteArray())
                    getOutputStream().flush()
                }
            }
            try {
                assertTrue(reads.await(30, TimeUnit.SECONDS))
                // Each answer has begun, so its body was handed to the engine.
                idle.forEach { assertEquals('H'.code, it.getInputStream().read()) }
                val oneMore = small(IP_A)
                repeat(20) { assertEquals(200, status(IP_B), "another address does not wait") }
                assertFalse(oneMore.isDone, "it was served beside all the bodies nobody has read")

                idle.first().close()
                assertEquals(200, oneMore.get(30, TimeUnit.SECONDS).statusCode(), "it only had to wait")
            } finally {
                idle.forEach(Socket::close)
            }
        }
    }

    @Test
    fun slots_areCountedPerClientAndInAll_andOneTooManyWaits() = runTest {
        val slots = BodySlots(perClient = 2, total = 3, waitMs = 1_000)
        suspend fun free(client: String) = slots.withSlot(client) {}
        val release = CompletableDeferred<Unit>()
        val twoOfA = List(2) { launch { slots.withSlot("a") { release.await() } } }
        runCurrent()
        assertFalse(free("a"), "a holds its two")
        assertTrue(free("b"))
        val oneOfB = launch { slots.withSlot("b") { release.await() } }
        runCurrent()
        assertFalse(free("c"), "all three are out")

        val waiting = async { free("c") }
        runCurrent()
        release.complete(Unit)
        assertTrue(waiting.await(), "served as soon as one came back")
        (twoOfA + oneOfB).joinAll()
        assertTrue(free("a"))
    }

    @Test
    fun withoutAWait_oneTooManyIsRefusedAtOnce() = runTest {
        val slots = BodySlots(perClient = 1, total = 2, waitMs = 0)
        slots.withSlot("a") {
            assertFalse(slots.withSlot("a") {}, "a holds its one")
            slots.withSlot("b") { assertFalse(slots.withSlot("c") {}, "both are out") }
        }
        assertTrue(slots.withSlot("c") {}, "what was refused holds nothing")
        assertEquals(0, testScheduler.currentTime)
    }

    @Test
    fun aDownloadThatFails_givesItsSlotBack() = runTest {
        val slots = BodySlots(perClient = 1, total = 1, waitMs = 1_000)
        assertFailsWith<IllegalStateException> { slots.withSlot("a") { error("the client went away") } }
        assertTrue(slots.withSlot("a") {})
    }

    private fun onNetty(shares: ShareRegistry, blobs: BlobStore? = null, block: (port: Int) -> Unit) {
        val server = embeddedServer(
            Netty,
            configure = {
                connector { host = "127.0.0.1"; port = 0 }
                // A client that takes nothing is cut off after this; the default 10 s is short on a busy machine.
                responseWriteTimeoutSeconds = 120
                // ⚠ On Linux the connection's own buffers grow past a megabyte: a body that fits in them is not held.
                configureBootstrap = { childOption(ChannelOption.SO_SNDBUF, 64 * 1024) }
            },
        ) {
            testModule(config = config(limitPerMinute = 0), shareStore = shares, blobStore = blobs)
        }.start(wait = false)
        try {
            block(runBlocking { server.engine.resolvedConnectors().first().port })
        } finally {
            server.stop(0, 0)
        }
    }

    private companion object {
        /** The size of `BlobIo.anonymous`. */
        const val ANONYMOUS_THREADS = 8
        const val IP_A = "203.0.113.7"
        const val IP_B = "203.0.113.8"
    }
}
