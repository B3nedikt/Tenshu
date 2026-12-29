package app.tenshu.hub

import java.io.IOException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * An in-memory matter.js server good enough to test every [MatterBridge] and
 * [MatterPairingCli] behaviour that matters — the hello on connect, the
 * world on `start_listening`, pushed events, refusals, a request nobody
 * answers, and the server going away — with no Node process and no radio.
 */
class FakeMatterServerClient(
    /** The first N [connect] calls throw, as a server that is not up yet would. */
    private val failConnectTimes: Int = 0,
    private val serverInfo: String = MatterFixtures.SERVER_INFO,
) : MatterServerClient {

    /** What `start_listening` answers with: a JSON array of nodes. */
    @Volatile
    var nodes: String = "[]"

    /** Per-command answers; a handler returning `null` means the server never answers. */
    val handlers = HashMap<String, (JsonObject) -> MatterReply?>()

    /** Every request made, in order. */
    val calls = java.util.Collections.synchronizedList(mutableListOf<Pair<String, JsonObject>>())

    /** The time each request was given to be answered, in order. */
    val timeouts = java.util.Collections.synchronizedList(mutableListOf<Pair<String, Long>>())

    @Volatile
    var connectCount = 0
        private set

    private val inbound = Channel<MatterMessage>(Channel.UNLIMITED)

    /** The number of the session that is open, or was open last. */
    @Volatile
    var session = 0L
        private set

    @Volatile
    var closeCount = 0
        private set
    private val connectedState = MutableStateFlow(false)

    override fun connected(): StateFlow<Boolean> = connectedState

    override fun unsolicited(): Flow<MatterMessage> = inbound.receiveAsFlow()

    override suspend fun connect(): Long {
        connectCount += 1
        if (connectCount <= failConnectTimes) throw IOException("fake Matter server refused connection")
        session += 1
        connectedState.value = true
        push(serverInfo)
        return session
    }

    override suspend fun call(command: String, args: JsonObject, timeoutMs: Long): MatterReply {
        if (!connectedState.value) throw IOException("not connected")
        calls += command to args
        timeouts += command to timeoutMs
        val handler = handlers[command]
        if (handler != null) {
            return handler(args) ?: run {
                delay(timeoutMs)
                throw IOException("no answer to $command within $timeoutMs ms")
            }
        }
        return when (command) {
            "start_listening" -> MatterReply.Result(Json.parseToJsonElement(nodes))
            else -> MatterReply.Result(null)
        }
    }

    override suspend fun close() {
        closeCount += 1
        connectedState.value = false
    }

    /** The server sends [json] unasked, on the open session or on an earlier one. */
    fun push(json: String, ofSession: Long = session) {
        inbound.trySend(MatterMessage(ofSession, Json.parseToJsonElement(json) as JsonObject))
    }

    /** The server goes away. */
    fun drop() {
        connectedState.value = false
    }

    fun callsTo(command: String): List<JsonObject> =
        synchronized(calls) { calls.filter { it.first == command }.map { it.second } }
}
