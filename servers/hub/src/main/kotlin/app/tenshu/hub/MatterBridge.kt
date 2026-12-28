package app.tenshu.hub

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.tenshu.home.device.DeviceState

/**
 * Bridge #2 (`home-device-matter.md`): **Matter via a matter.js server
 * sidecar**. The hub is a WebSocket *client* of a controller that runs
 * beside it under its own user; the controller owns the fabric, the
 * Bluetooth leg of commissioning and every socket Matter needs on the home
 * network. This process opens none of them.
 *
 * All wire semantics live in the pure [Matter] object; this class owns I/O
 * and lifecycle:
 *
 *  - **The world is read on every connect.** `start_listening` returns every
 *    node with its attributes, so a hub that starts after the controller, or
 *    reconnects after it restarted, derives everything again.
 *  - **State is pushed.** Attribute reports update a per-node cache and the
 *    rows are projected from it again; nothing is polled.
 *  - **Order.** Events are applied only on top of the snapshot they follow:
 *    one that is read before the snapshot's answer has been applied waits
 *    for it.
 *  - **Liveness.** A node the controller cannot reach is offline; when the
 *    controller itself is gone, every row is, the bridge's own included.
 *    ⚠ "Gone" is not left to the socket: the JDK's WebSocket client can miss
 *    a connection that ends while it is delivering a message, and a
 *    controller can hang with its socket open. The bridge asks the
 *    controller a question every [livenessIntervalMs] and reconnects when
 *    no answer comes.
 *  - **A command never holds the host.** The host runs commands one at a
 *    time under a 2-minute staleness window, so a device that does not
 *    answer costs [commandTimeoutMs] and a failed outcome, not the queue.
 *
 * Devices are admitted at the node itself (`tenshu-hub matter pair`), so
 * this bridge has no admission window to open.
 */
class MatterBridge(
    private val client: MatterServerClient,
    /** The hub this runs on. Two hubs of one household are two bridges. */
    hubDeviceId: String,
    private val backoff: Zigbee2MqttBridge.Backoff = Zigbee2MqttBridge.Backoff(),
    private val commandTimeoutMs: Long = COMMAND_TIMEOUT_MS,
    private val livenessIntervalMs: Long = LIVENESS_INTERVAL_MS,
    private val livenessTimeoutMs: Long = LIVENESS_TIMEOUT_MS,
    private val log: (String) -> Unit = { println("tenshu-hub: $it") },
) : DeviceBridge {

    override val bridgeId: String = Matter.bridgeId(hubDeviceId)

    private val lock = Any()

    /** Node id → its attribute cache. Guarded by [lock]. */
    private val nodes = LinkedHashMap<Long, Matter.Node>()

    /** Row id → where its commands go. Guarded by [lock]. */
    private var addresses: Map<String, Matter.Address> = emptyMap()

    /** Row id → its capabilities, for refusing a verb without asking the controller. Guarded by [lock]. */
    private var capabilities: Map<String, List<String>> = emptyMap()

    /** The controller session the state below belongs to. Guarded by [lock]. */
    private var session = 0L

    /** Whether the current session's snapshot has been applied. Guarded by [lock]. */
    private var synced = false

    /**
     * Rows that were listed and no longer are (a node removed at the
     * controller, an endpoint that went away). Each keeps one offline state,
     * because nothing else would ever correct the last state the realm holds
     * for it. Guarded by [lock].
     */
    private val departed = LinkedHashSet<String>()

    /** Events read before the snapshot they follow was applied. Guarded by [lock]. */
    private val heldEvents = ArrayList<JsonObject>()

    private var serverInfo: Matter.ServerInfo? = null

    private val devicesFlow = MutableStateFlow(listOf(Matter.bridgeSelfDevice(bridgeId, null)))
    private val statesFlow = MutableStateFlow(listOf(BridgeDeviceState(deviceId = bridgeId, online = false)))

    private var supervisorJob: Job? = null
    private var readerJob: Job? = null

    /** Connect attempts made — the backoff test's probe. */
    @Volatile
    var connectAttempts: Long = 0L
        private set

    override fun devices(): Flow<List<BridgeDevice>> = devicesFlow

    override fun states(): Flow<List<BridgeDeviceState>> = statesFlow

    override fun start(scope: CoroutineScope) {
        if (supervisorJob?.isActive == true) return
        readerJob = scope.launch {
            client.unsolicited().collect { message ->
                try {
                    onUnsolicited(message.body, message.session)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    log("matter: dropped a message from the controller: $t")
                }
            }
        }
        supervisorJob = scope.launch {
            var attempt = 0
            try {
                while (isActive) {
                val listening = try {
                    connectAttempts += 1
                    markDisconnected()
                    val opened = client.connect()
                    when (val reply = client.call("start_listening")) {
                        is MatterReply.Result -> {
                            onSnapshot(Matter.parseNodes(reply.value), opened)
                            true
                        }

                        is MatterReply.Error -> {
                            log("matter: the controller refused start_listening (${reply.code})")
                            false
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    log("matter: no controller ($t); retrying")
                    false
                }
                if (listening) {
                    attempt = 0
                    awaitSessionEnd()
                    log("matter: controller connection lost; reconnecting")
                }
                markDisconnected()
                attempt += 1
                delay(backoff.delayMsFor(attempt))
                }
            } finally {
                withContext(NonCancellable) { client.close() }
            }
        }
    }

    override fun stop() {
        supervisorJob?.cancel()
        supervisorJob = null
        readerJob?.cancel()
        readerJob = null
    }

    override suspend fun execute(
        deviceId: String,
        verb: String,
        argValue: String,
    ): BridgeCommandResult {
        val address: Matter.Address
        val command: Matter.ClusterCommand
        synchronized(lock) {
            address = addresses[deviceId] ?: return BridgeCommandResult(DeviceState.OUTCOME_UNSUPPORTED)
            val colorsByXy = nodes[address.nodeId]?.let { Matter.colorsByXy(it, address.endpointId) } == true
            command = Matter.command(verb, argValue, colorsByXy)
                ?: return BridgeCommandResult(DeviceState.OUTCOME_UNSUPPORTED)
            if (Matter.capabilityFor(command) !in capabilities[deviceId].orEmpty()) {
                return BridgeCommandResult(DeviceState.OUTCOME_UNSUPPORTED)
            }
            if (!synced || nodes[address.nodeId]?.available != true) {
                return BridgeCommandResult(DeviceState.OUTCOME_FAILED)
            }
        }
        return try {
            when (val reply = client.call("device_command", Matter.deviceCommandArgs(address, command), commandTimeoutMs)) {
                // The device confirms through an attribute report, which
                // flows back through `states()`: no synchronous newState.
                is MatterReply.Result -> BridgeCommandResult(DeviceState.OUTCOME_OK, newState = null)
                is MatterReply.Error -> {
                    log("matter: ${command.name} on node ${address.nodeId} refused (${reply.code}): ${BridgeText.sanitise(reply.details, 200)}")
                    BridgeCommandResult(DeviceState.OUTCOME_FAILED)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            log("matter: ${command.name} on node ${address.nodeId} failed: $t")
            BridgeCommandResult(DeviceState.OUTCOME_FAILED)
        }
    }

    /** Returns when the session is over: the client said so, or the controller stopped answering. */
    private suspend fun awaitSessionEnd() {
        while (true) {
            val ended = withTimeoutOrNull(livenessIntervalMs) { client.connected().first { !it } }
            if (ended != null) return
            try {
                // Any answer will do, a refusal included.
                client.call(LIVENESS_COMMAND, timeoutMs = livenessTimeoutMs)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                log("matter: the controller stopped answering ($t)")
                return
            }
        }
    }

    /** Matter has no admission window: a device is admitted by its setup code, at the node. */
    override suspend fun setPermitJoin(seconds: Int): BridgeCommandResult =
        BridgeCommandResult(DeviceState.OUTCOME_UNSUPPORTED)

    // ---- inbound ---------------------------------------------------------------------

    /**
     * Route one unsolicited message of [ofSession]. Never throws for content
     * reasons. A message of an earlier session is dropped: applied to this
     * session's snapshot it would put a device back into a state it has left.
     */
    internal fun onUnsolicited(message: JsonObject, ofSession: Long = synchronized(lock) { session }) {
        val info = Matter.parseServerInfo(message)
        synchronized(lock) {
            if (ofSession < session) return
            enterSession(ofSession)
            if (info != null) {
                // Read on another coroutine than the snapshot, so it may come after it.
                serverInfo = info
            } else if (!synced) {
                if (heldEvents.size < MAX_HELD_EVENTS) {
                    heldEvents += message
                } else {
                    log("matter: more than $MAX_HELD_EVENTS events ahead of their snapshot; one dropped")
                }
                return
            } else {
                applyEvent(message)
            }
            publish()
        }
        if (info != null) log("matter: controller ${info.sdkVersion}, schema ${info.schemaVersion}")
    }

    /** Apply the `start_listening` answer of [ofSession], then the events that were read ahead of it. */
    internal fun onSnapshot(snapshot: List<Matter.Node>, ofSession: Long = synchronized(lock) { session }) {
        synchronized(lock) {
            if (ofSession < session) return
            enterSession(ofSession)
            nodes.clear()
            snapshot.forEach { nodes[it.nodeId] = it }
            heldEvents.forEach { applyEvent(it) }
            heldEvents.clear()
            synced = true
            publish()
        }
        log("matter: listening; ${snapshot.size} node(s)")
    }

    /** Must hold [lock]. A newer session starts with nothing read. */
    private fun enterSession(ofSession: Long) {
        if (ofSession <= session) return
        session = ofSession
        synced = false
        heldEvents.clear()
    }

    /** Must hold [lock]. */
    private fun applyEvent(message: JsonObject) {
        val data = message["data"]
        when ((message["event"] as? JsonPrimitive)?.content) {
            "attribute_updated" -> {
                val (nodeId, path, value) = Matter.parseAttributeUpdate(data) ?: return
                val node = nodes[nodeId] ?: return
                nodes[nodeId] = node.withAttribute(path, value)
            }

            "node_added", "node_updated" -> {
                val node = Matter.parseNode(data) ?: return
                nodes[node.nodeId] = node
            }

            "node_removed" -> {
                val nodeId = Matter.nodeIdOf(data) ?: return
                nodes.remove(nodeId)
            }

            else -> Unit
        }
    }

    private fun markDisconnected() {
        synchronized(lock) {
            synced = false
            heldEvents.clear()
            publish()
        }
    }

    /**
     * Must hold [lock]: the flows are set inside it, so the projection that
     * was computed last is also the one that is emitted last.
     */
    private fun publish() {
        val projection = Matter.project(bridgeId, serverInfo, serverOnline = synced, nodes = nodes.values.toList())
        val listed = projection.devices.mapTo(HashSet()) { it.deviceId }
        departed += addresses.keys.filter { it !in listed }
        departed -= listed
        while (departed.size > Matter.MAX_DEVICES) departed.remove(departed.first())
        addresses = projection.addresses
        capabilities = projection.devices.associate { device -> device.deviceId to device.capabilityIds }
        devicesFlow.value = projection.devices
        statesFlow.value = projection.states + departed.map { BridgeDeviceState(deviceId = it, online = false) }
    }

    companion object {
        /** How long a device may take to accept a command before the outcome is `failed`. */
        const val COMMAND_TIMEOUT_MS = 8_000L

        const val LIVENESS_INTERVAL_MS = 30_000L
        const val LIVENESS_TIMEOUT_MS = 10_000L
        const val LIVENESS_COMMAND = "server_info"

        private const val MAX_HELD_EVENTS = 4096
    }
}
