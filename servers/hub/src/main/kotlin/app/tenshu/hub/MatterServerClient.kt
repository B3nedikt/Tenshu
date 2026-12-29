package app.tenshu.hub

import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.time.Duration
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.future.await
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * The hub's view of a matter.js server: one WebSocket session, requests
 * answered by id, and whatever the server sends unasked. It exists so
 * [MatterBridge] and the pairing command run against a fake in tests, the
 * way [MqttClient] lets the Zigbee bridge run without a broker.
 */
interface MatterServerClient {

    /**
     * Whether the session is up. ⚠ `true` is not proof: a connection that
     * ended unnoticed, or a server that hangs, still reads as up. A caller
     * that depends on it asks the server something from time to time.
     */
    fun connected(): StateFlow<Boolean>

    /**
     * Everything the server sends that answers no request: its info object
     * on connect, then events once `start_listening` was called. In wire
     * order, held until read, and for **one** collector. Each message names
     * the session it arrived on, because a reader can still be handing out
     * the previous session's messages after [connect] returned.
     */
    fun unsolicited(): Flow<MatterMessage>

    /**
     * Open a session, ending the previous one. Returns its number, which
     * only ever grows. Throws when the server is not there.
     */
    suspend fun connect(): Long

    /**
     * Send [command] and wait up to [timeoutMs] for its answer. Throws
     * [IOException] when the session is down or no answer came in time.
     */
    suspend fun call(command: String, args: JsonObject = NO_ARGS, timeoutMs: Long = DEFAULT_CALL_TIMEOUT_MS): MatterReply

    suspend fun close()

    companion object {
        const val DEFAULT_URL = "ws://127.0.0.1:5580/ws"
        const val DEFAULT_CALL_TIMEOUT_MS = 10_000L
        val NO_ARGS = JsonObject(emptyMap())
    }
}

/** One unsolicited message and the [MatterServerClient.connect] session it arrived on. */
data class MatterMessage(val session: Long, val body: JsonObject)

/** A request's answer: the server's `result`, or its refusal. */
sealed interface MatterReply {
    data class Result(val value: JsonElement?) : MatterReply
    data class Error(val code: Int, val details: String) : MatterReply
}

/**
 * [MatterServerClient] over the JDK's WebSocket client, so the hub gains no
 * dependency for it.
 *
 * ⚠ The JDK's client does not report every lost connection: an end of
 * stream that is read while a message is still being delivered to the
 * listener is dropped (JDK 21), and [connected] stays true. Requests still
 * fail in their own time; [MatterBridge] reconnects on that.
 *
 * ⚠ Unsolicited messages are buffered, never dropped: an event lost here is a
 * lamp shown in the wrong state until it next changes. If a consumer falls
 * [UNSOLICITED_BUFFER] messages behind, the session is closed instead, and
 * the bridge's reconnect reads the whole world again. What is still buffered
 * then carries the old session's number, which is how a reader tells it apart.
 */
class JdkMatterServerClient(
    private val url: String = MatterServerClient.DEFAULT_URL,
    private val connectTimeoutMs: Long = 5_000L,
) : MatterServerClient {

    private val json = Json { ignoreUnknownKeys = true }
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(connectTimeoutMs)).build()
    private val connectedState = MutableStateFlow(false)
    private val inbound = Channel<MatterMessage>(UNSOLICITED_BUFFER)
    private val pending = ConcurrentHashMap<String, CompletableDeferred<MatterReply>>()
    private val nextId = AtomicLong()
    private val nextSession = AtomicLong()

    /** One request on the wire at a time: the JDK's WebSocket refuses a send while another is incomplete. */
    private val sending = Mutex()

    /** Guards [current], each session's `dead`, and [connectedState] against one another. */
    private val stateLock = Any()

    private class Session(val id: Long) {
        @Volatile
        var socket: WebSocket? = null
        var dead = false
    }

    @Volatile
    private var current: Session? = null

    override fun connected(): StateFlow<Boolean> = connectedState

    override fun unsolicited(): Flow<MatterMessage> = inbound.receiveAsFlow()

    override suspend fun connect(): Long {
        close()
        val session = Session(nextSession.incrementAndGet())
        synchronized(stateLock) { current = session }
        try {
            session.socket = http.newWebSocketBuilder()
                .connectTimeout(Duration.ofMillis(connectTimeoutMs))
                .buildAsync(URI.create(url), Listener(session))
                .await()
        } catch (t: Throwable) {
            down(session, IOException("the Matter server could not be reached: $t"))
            throw t
        }
        synchronized(stateLock) {
            if (session.dead) throw IOException("the Matter server closed the session at once")
            connectedState.value = true
        }
        return session.id
    }

    override suspend fun call(command: String, args: JsonObject, timeoutMs: Long): MatterReply {
        val session = current
        val ws = session?.socket?.takeIf { connectedState.value }
            ?: throw IOException("not connected to the Matter server")
        val id = nextId.incrementAndGet().toString()
        val reply = CompletableDeferred<MatterReply>()
        pending[id] = reply
        var sent = false
        try {
            val request = buildJsonObject {
                put("message_id", id)
                put("command", command)
                put("args", args)
            }
            return withTimeoutOrNull(timeoutMs) {
                sending.withLock { ws.sendText(request.toString(), true).await() }
                sent = true
                reply.await()
            } ?: run {
                if (!sent) {
                    // A send that did not finish leaves the socket unable to send anything else.
                    ws.abort()
                    down(session, IOException("the Matter server stopped reading"))
                }
                throw IOException("the Matter server did not answer $command within $timeoutMs ms")
            }
        } finally {
            pending.remove(id)
        }
    }

    override suspend fun close() {
        val session = current ?: return
        val ws = session.socket
        if (ws != null) {
            withTimeoutOrNull(CLOSE_TIMEOUT_MS) { runCatching { ws.sendClose(WebSocket.NORMAL_CLOSURE, "").await() } }
            ws.abort()
        }
        down(session, IOException("the Matter server session was closed"))
    }

    /** End [session]. A callback of a session that is no longer the current one changes nothing. */
    private fun down(session: Session, cause: Throwable) {
        synchronized(stateLock) {
            if (session.dead) return
            session.dead = true
            if (current !== session) return
            current = null
            connectedState.value = false
        }
        pending.values.toList().forEach { it.completeExceptionally(cause) }
    }

    private fun onMessage(session: Session, text: String) {
        val message = runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return
        val id = (message["message_id"] as? JsonPrimitive)?.content
        if (id != null) {
            val errorCode = (message["error_code"] as? JsonPrimitive)?.intOrNull
            pending[id]?.complete(
                if (errorCode != null) {
                    MatterReply.Error(errorCode, (message["details"] as? JsonPrimitive)?.content.orEmpty())
                } else {
                    MatterReply.Result(message["result"])
                },
            )
            return
        }
        if (inbound.trySend(MatterMessage(session.id, message)).isFailure) {
            session.socket?.abort()
            down(session, IOException("the Matter server sent more than this hub could take in; reconnecting"))
        }
    }

    private inner class Listener(private val session: Session) : WebSocket.Listener {
        private val partial = StringBuilder()

        override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
            if (partial.length + data.length > MAX_MESSAGE_CHARS) {
                webSocket.abort()
                down(session, IOException("the Matter server sent a message over $MAX_MESSAGE_CHARS characters"))
                return null
            }
            partial.append(data)
            if (last) {
                val text = partial.toString()
                partial.setLength(0)
                onMessage(session, text)
            }
            webSocket.request(1)
            return null
        }

        override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String): CompletionStage<*>? {
            down(session, IOException("the Matter server closed the session ($statusCode)"))
            return null
        }

        override fun onError(webSocket: WebSocket, error: Throwable) {
            down(session, IOException("the Matter server session failed: $error"))
        }
    }

    companion object {
        const val UNSOLICITED_BUFFER = 4096
        private const val CLOSE_TIMEOUT_MS = 1_000L

        /** One message's ceiling: a full node dump is ~15 kB per light. */
        const val MAX_MESSAGE_CHARS = 32 * 1024 * 1024
    }
}
