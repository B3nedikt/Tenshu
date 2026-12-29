package app.tenshu.hub

import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * [JdkMatterServerClient] against a real socket: a WebSocket server small
 * enough to read here, speaking the frames the matter.js server speaks. It
 * is what stands behind the fake every other Matter test uses.
 */
class JdkMatterServerClientTest {

    /** Accepts WebSocket sessions on loopback; each is handed to the test as a [Peer]. */
    private class TinyWsServer : AutoCloseable {
        private val listener = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
        val peers = LinkedBlockingQueue<Peer>()
        val url = "ws://127.0.0.1:${listener.localPort}/ws"

        init {
            thread(isDaemon = true) {
                runCatching { while (true) peers += Peer(listener.accept()) }
            }
        }

        fun next(): Peer = peers.poll(10, TimeUnit.SECONDS) ?: error("no client connected")

        override fun close() {
            listener.close()
            peers.forEach { it.kill() }
        }
    }

    private class Peer(private val socket: Socket) {
        private val input = DataInputStream(socket.getInputStream())
        private val output: OutputStream = socket.getOutputStream()
        val received = LinkedBlockingQueue<String>()

        init {
            handshake()
            thread(isDaemon = true) { runCatching { readLoop() } }
        }

        private fun handshake() {
            var key = ""
            while (true) {
                val line = readLine()
                if (line.isEmpty()) break
                if (line.startsWith("Sec-WebSocket-Key:", ignoreCase = true)) key = line.substringAfter(":").trim()
            }
            val accept = Base64.getEncoder().encodeToString(
                MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()),
            )
            output.write(
                ("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                    "Sec-WebSocket-Accept: $accept\r\n\r\n").toByteArray(),
            )
            output.flush()
        }

        private fun readLine(): String {
            val line = StringBuilder()
            while (true) {
                val c = input.read()
                if (c < 0 || c == '\n'.code) return line.toString().trimEnd('\r')
                line.append(c.toChar())
            }
        }

        private fun readLoop() {
            while (true) {
                val opcode = input.readUnsignedByte() and 0x0F
                var length = (input.readUnsignedByte() and 0x7F).toLong()
                if (length == 126L) length = input.readUnsignedShort().toLong() else if (length == 127L) length = input.readLong()
                val mask = ByteArray(4).also { input.readFully(it) }
                val payload = ByteArray(length.toInt()).also { input.readFully(it) }
                for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
                if (opcode == 1) received += String(payload)
                if (opcode == 8) return
            }
        }

        /** Send [text] as one message, optionally split into [fragments] frames. */
        @Synchronized
        fun send(text: String, fragments: Int = 1) {
            val bytes = text.toByteArray()
            val size = (bytes.size + fragments - 1) / fragments
            for (i in 0 until fragments) {
                val part = bytes.copyOfRange(minOf(i * size, bytes.size), minOf((i + 1) * size, bytes.size))
                val first = (if (i == fragments - 1) 0x80 else 0) or (if (i == 0) 1 else 0)
                output.write(first)
                if (part.size < 126) {
                    output.write(part.size)
                } else {
                    output.write(126)
                    output.write(part.size shr 8)
                    output.write(part.size and 0xFF)
                }
                output.write(part)
            }
            output.flush()
        }

        fun nextRequest(): JsonObject =
            Json.parseToJsonElement(received.poll(10, TimeUnit.SECONDS) ?: error("no request arrived")) as JsonObject

        /** Go away without a closing handshake, as a killed process does. */
        fun kill() {
            runCatching { socket.shutdownOutput() }
            runCatching { socket.close() }
        }
    }

    private val server = TinyWsServer()

    @AfterTest
    fun tearDown() = server.close()

    private fun idOf(request: JsonObject) = (request["message_id"] as JsonPrimitive).content

    @Test
    fun aRequestIsAnsweredByItsIdAndEverythingElseIsUnsolicited() = runBlocking<Unit> {
        val client = JdkMatterServerClient(server.url)
        val session = client.connect()
        val peer = server.next()
        assertTrue(client.connected().value)

        peer.send("""{"schema_version": 15}""")
        val call = async(Dispatchers.Default) { client.call("device_command", JsonObject(mapOf("node_id" to JsonPrimitive(3)))) }
        val request = peer.nextRequest()
        assertEquals("device_command", (request["command"] as JsonPrimitive).content)
        assertEquals("""{"node_id":3}""", request["args"].toString())
        // An event overtakes the answer, and the answer arrives in three frames.
        peer.send("""{"event": "attribute_updated", "data": [3, "1/6/0", true]}""")
        peer.send("""{"message_id": "${idOf(request)}", "result": null}""", fragments = 3)

        assertEquals(MatterReply.Result(Json.parseToJsonElement("null")), withTimeout(10.seconds) { call.await() })
        val unsolicited = withTimeout(10.seconds) { listOf(client.unsolicited().first(), client.unsolicited().first()) }
        assertEquals(listOf(session, session), unsolicited.map { it.session })
        assertEquals("""{"schema_version":15}""", unsolicited[0].body.toString())
        assertTrue("event" in unsolicited[1].body)
        client.close()
    }

    @Test
    fun aRefusalCarriesItsCodeAndAnUnansweredRequestFailsInItsOwnTime() = runBlocking<Unit> {
        val client = JdkMatterServerClient(server.url)
        client.connect()
        val peer = server.next()

        val refused = async(Dispatchers.Default) { client.call("device_command") }
        peer.send("""{"message_id": "${idOf(peer.nextRequest())}", "error_code": 8, "details": "no such command"}""")
        assertEquals(MatterReply.Error(8, "no such command"), withTimeout(10.seconds) { refused.await() })

        assertFailsWith<IOException> { client.call("device_command", timeoutMs = 100) }
        val late = peer.nextRequest()
        // The answer that comes too late is dropped; the session is still good.
        peer.send("""{"message_id": "${idOf(late)}", "result": 1}""")
        val next = async(Dispatchers.Default) { client.call("ping") }
        peer.send("""{"message_id": "${idOf(peer.nextRequest())}", "result": 2}""")
        assertEquals(MatterReply.Result(JsonPrimitive(2)), withTimeout(10.seconds) { next.await() })
        client.close()
    }

    @Test
    fun aServerThatWentAwayFailsEveryRequestAndANewSessionHasANewNumber() = runBlocking<Unit> {
        val client = JdkMatterServerClient(server.url)
        val first = client.connect()
        val peer = server.next()

        val waiting = async(Dispatchers.Default) { runCatching { client.call("device_command", timeoutMs = 1_000) } }
        peer.nextRequest()
        peer.send("""{"event": "left_over"}""")
        peer.kill()

        // ⚠ Not "connected() turns false": the JDK does not report every lost
        // connection (class KDoc). What holds is that no request succeeds.
        assertIs<IOException>(withTimeout(10.seconds) { waiting.await() }.exceptionOrNull())
        assertFailsWith<IOException> { client.call("device_command", timeoutMs = 1_000) }

        val second = client.connect()
        assertTrue(second > first)
        assertTrue(client.connected().value)
        server.next().send("""{"schema_version": 15}""")
        // Whatever the first session left unread is told apart by its number.
        val seen = CopyOnWriteArrayList<MatterMessage>()
        withTimeout(10.seconds) { client.unsolicited().first { seen += it; it.session == second } }
        assertTrue(seen.all { it.session == first || it.session == second })
        assertEquals("""{"schema_version":15}""", seen.last().body.toString())
        client.close()
        assertEquals(false, client.connected().value)
    }

    @Test
    fun noServerIsAnErrorAndLeavesTheClientDisconnected() = runBlocking<Unit> {
        val url = server.url
        server.close()
        val client = JdkMatterServerClient(url, connectTimeoutMs = 2_000)
        assertFailsWith<Exception> { client.connect() }
        assertEquals(false, client.connected().value)
    }
}
