package org.tenshu.sync.relay.routing

import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.netty.channel.ChannelOption
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse.BodyHandlers
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.tenshu.sync.relay.mailbox.MAX_RENDEZVOUS_PAGE_BYTES
import org.tenshu.sync.relay.mailbox.RendezvousRegistry
import org.tenshu.sync.relay.mailbox.RendezvousRegistry.Direction
import org.tenshu.sync.relay.mailbox.RendezvousStore
import org.tenshu.sync.relay.storage.RelayDatabase
import org.tenshu.sync.relay.storage.SqliteRendezvousStore
import org.tenshu.sync.relay.testModule

/** What someone who knows a session id, and nothing else, can make `GET /sync/epc/{id}/{direction}` do (T-RDV-03). */
class AnonymousFrameReadTest {

    @Test
    fun aFullDirection_isReadInPages_andNothingIsSkipped() {
        val file = File.createTempFile("relay-frames", ".db")
        try {
            RelayDatabase("jdbc:sqlite:${file.absolutePath}").use { db ->
                for (store in listOf(RendezvousStore(), SqliteRendezvousStore(db))) {
                    store.fill(frames = 20, bytes = MAX_RENDEZVOUS_FRAME_BYTES)
                    var cursor = 0L
                    val read = mutableListOf<Long>()
                    while (true) {
                        val page = assertIs<RendezvousRegistry.Fetch.Frames>(store.fetch(ID, Direction.CLIENT_TO_PROXY, cursor, NOW)).frames
                        if (page.isEmpty()) break
                        assertTrue(page.sumOf { it.payload.size } <= MAX_RENDEZVOUS_PAGE_BYTES + MAX_RENDEZVOUS_FRAME_BYTES)
                        read += page.map { it.seq }
                        cursor = page.last().seq
                    }
                    assertEquals((1L..20L).toList(), read, "every frame once, in order, from ${store::class.simpleName}")
                }
            }
        } finally {
            file.delete()
        }
    }

    /** ⚠⚠ Small pages do not bound the memory by themselves: these readers ask, and read nothing. */
    @Test(timeout = 120_000)
    fun oneAddress_holdsOnlySoManyPages_howeverSlowlyItReads() {
        // ⚠ More than the connection's own buffers take, or it is not on the heap; those are kept small below, because on
        // Linux they grow past a megabyte. And under 1 MiB as JSON: the response call returns at once, so only the wait
        // for the reader keeps the slot.
        val big = RendezvousRegistry.Frame(seq = 1, payload = ByteArray(720 * 1024))
        val small = RendezvousRegistry.Frame(seq = 1, payload = ByteArray(1))
        val store = object : RendezvousRegistry by RendezvousStore() {
            override fun fetch(sessionId: String, direction: Direction, sinceSeq: Long, nowMs: Long) =
                RendezvousRegistry.Fetch.Frames(listOf(if (direction == Direction.CLIENT_TO_PROXY) big else small))
        }
        val server = embeddedServer(
            Netty,
            configure = {
                connector { host = "127.0.0.1"; port = 0 }
                // A client that takes nothing is cut off after this; the default 10 s is short on a busy machine.
                responseWriteTimeoutSeconds = 120
                configureBootstrap = { childOption(ChannelOption.SO_SNDBUF, 64 * 1024) }
            },
        ) { testModule(rendezvousStore = store) }.start(wait = false)
        try {
            val port = runBlocking { server.engine.resolvedConnectors().first().port }
            val http = HttpClient.newHttpClient()
            fun poll(ip: String) = http.sendAsync(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/sync/epc/$ID/p2c?since=0")).header("X-Forwarded-For", ip).build(),
                BodyHandlers.ofString(),
            ).get(30, TimeUnit.SECONDS).also { assertEquals(200, it.statusCode(), "a reader takes any other answer for the end") }.body()
            val one = Json.encodeToString(FetchFramesResponse(listOf(FrameDto(seq = 1, frame = "AA==")), nextSince = 1))
            val nothingYet = Json.encodeToString(FetchFramesResponse(emptyList(), nextSince = 0))

            val idle = List(MAX_FRAME_PAGES_PER_CLIENT) {
                Socket().apply {
                    receiveBufferSize = 4 * 1024
                    connect(InetSocketAddress("127.0.0.1", port))
                    getOutputStream().write("GET /sync/epc/$ID/c2p HTTP/1.1\r\nHost: x\r\nX-Forwarded-For: $IP_A\r\n\r\n".toByteArray())
                    getOutputStream().flush()
                }
            }
            try {
                // Each answer has begun, so each holds its slot.
                idle.forEach { assertEquals('H'.code, it.getInputStream().read()) }
                assertEquals(nothingYet, poll(IP_A), "it was served beside all the pages nobody has read")
                assertEquals(one, poll(IP_B), "another address is served")

                idle.first().close()
                // ⚠ The relay notices on its own time; a slot that never came back ends this with the test's timeout.
                while (poll(IP_A) != one) Thread.onSpinWait()
            } finally {
                idle.forEach(Socket::close)
            }
        } finally {
            server.stop(0, 0)
        }
    }

    private fun RendezvousRegistry.fill(frames: Int, bytes: Int) {
        provision(ID, ownerId = "alice", expiresAtMs = NOW + RENDEZVOUS_TTL_MS, nowMs = NOW, maxSessionsPerOwner = 1)
        repeat(frames) {
            assertEquals(
                RendezvousRegistry.AppendResult.APPENDED,
                append(ID, Direction.CLIENT_TO_PROXY, ByteArray(bytes), NOW, maxFramesPerDirection = 256),
            )
        }
    }

    private companion object {
        const val ID = "0123456789abcdef0123456789abcdef"
        const val NOW = 1_000_000L
        const val IP_A = "203.0.113.7"
        const val IP_B = "203.0.113.8"
    }
}
