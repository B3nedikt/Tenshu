package app.tenshu.hub

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.tenshu.home.device.DeviceCommand
import org.tenshu.home.device.DeviceState

/**
 * [MatterBridge] against the in-memory [FakeMatterServerClient]: what only
 * exists once payloads meet a session — the world read on connect, pushed
 * state, event order around the snapshot, commands and their failures, and
 * the controller going away and coming back.
 *
 * Mapping itself is covered purely in [MatterMappingTest]; routing uses the
 * internal `onSnapshot` / `onUnsolicited` seams where a deterministic
 * assertion is worth more than a coroutine race.
 */
class MatterBridgeTest {

    private fun obj(text: String) = Json.parseToJsonElement(text) as JsonObject

    private fun snapshot(vararg node: String) =
        Matter.parseNodes(Json.parseToJsonElement(MatterFixtures.nodes(*node)))

    private fun bridge(client: FakeMatterServerClient = FakeMatterServerClient(), commandTimeoutMs: Long = 200) =
        MatterBridge(
            client = client,
            hubDeviceId = MatterFixtures.HUB,
            backoff = Zigbee2MqttBridge.Backoff(initialMs = 20, maxMs = 50),
            commandTimeoutMs = commandTimeoutMs,
            log = {},
        )

    private suspend fun MatterBridge.light() = states().first().first { it.deviceId == MatterFixtures.LIGHT_ID }

    // ---- routing ---------------------------------------------------------------------

    @Test
    fun beforeAnyControllerTheBridgeRowExistsAndIsOffline() = runBlocking<Unit> {
        val bridge = bridge()

        assertEquals(listOf(MatterFixtures.BRIDGE_ID), bridge.devices().first().map { it.deviceId })
        assertEquals(listOf(false), bridge.states().first().map { it.online })
        assertEquals("matter:hub-1", bridge.bridgeId, "two hubs are two bridges")
    }

    @Test
    fun aSnapshotThenAnAttributeReportMovesTheState() = runBlocking<Unit> {
        val bridge = bridge()
        bridge.onSnapshot(snapshot(MatterFixtures.LIGHT_NODE))
        assertEquals(true, bridge.light().powerOn)

        bridge.onUnsolicited(obj(MatterFixtures.attributeUpdated(3, "1/6/0", "false")))
        bridge.onUnsolicited(obj(MatterFixtures.attributeUpdated(3, "1/8/0", "127")))

        assertEquals(false, bridge.light().powerOn)
        assertEquals(50, bridge.light().levelPercent)
        assertEquals(370, bridge.light().colorTempMireds, "a report for one attribute erases no other")
    }

    @Test
    fun anEventReadBeforeItsSnapshotIsAppliedOnTopOfIt() = runBlocking<Unit> {
        val bridge = bridge()

        // The report follows the snapshot on the wire but is read first.
        bridge.onUnsolicited(obj(MatterFixtures.attributeUpdated(3, "1/6/0", "false")))
        assertEquals(1, bridge.states().first().size, "nothing to apply it to yet")
        bridge.onSnapshot(snapshot(MatterFixtures.LIGHT_NODE))

        assertEquals(false, bridge.light().powerOn, "the snapshot said on; the later report wins")
    }

    @Test
    fun nodesJoinChangeAndLeave() = runBlocking<Unit> {
        val bridge = bridge()
        bridge.onSnapshot(emptyList())

        bridge.onUnsolicited(obj("""{"event": "node_added", "data": ${MatterFixtures.LIGHT_NODE}}"""))
        assertTrue(bridge.devices().first().any { it.deviceId == MatterFixtures.LIGHT_ID })

        val unreachable = MatterFixtures.LIGHT_NODE.replace("\"available\": true", "\"available\": false")
        bridge.onUnsolicited(obj("""{"event": "node_updated", "data": $unreachable}"""))
        assertFalse(bridge.light().online)

        bridge.onUnsolicited(obj("""{"event": "node_removed", "data": 3}"""))
        assertEquals(listOf(MatterFixtures.BRIDGE_ID), bridge.devices().first().map { it.deviceId })
    }

    @Test
    fun unknownAndMalformedTrafficIsTolerated() = runBlocking<Unit> {
        val bridge = bridge()
        bridge.onSnapshot(snapshot(MatterFixtures.LIGHT_NODE))

        bridge.onUnsolicited(obj("""{"event": "server_shutdown"}"""))
        bridge.onUnsolicited(obj("""{"event": "attribute_updated", "data": "nonsense"}"""))
        bridge.onUnsolicited(obj("""{"event": "attribute_updated", "data": [999, "1/6/0", false]}"""))
        bridge.onUnsolicited(obj("""{"event": "node_added", "data": {"no": "id"}}"""))
        bridge.onUnsolicited(obj("""{"something": "else"}"""))

        assertEquals(true, bridge.light().powerOn)
        assertEquals(2, bridge.devices().first().size)
    }

    // ---- commands --------------------------------------------------------------------

    @Test
    fun aCommandGoesToTheRowsNodeAndEndpointAndConfirmsThroughAReport() = runBlocking<Unit> {
        val client = FakeMatterServerClient()
        val bridge = bridge(client)
        client.connect()
        bridge.onSnapshot(snapshot(MatterFixtures.LIGHT_NODE))

        val result = bridge.execute(MatterFixtures.LIGHT_ID, DeviceCommand.VERB_SET_LEVEL, "65")

        assertEquals(DeviceState.OUTCOME_OK, result.outcome)
        assertEquals(null, result.newState, "the device confirms asynchronously")
        assertEquals(
            """{"node_id":3,"endpoint_id":1,"cluster_id":8,"command_name":"MoveToLevelWithOnOff",""" +
                """"payload":{"level":165,"transitionTime":0,"optionsMask":0,"optionsOverride":0}}""",
            client.callsTo("device_command").single().toString(),
        )
    }

    @Test
    fun aColourGoesToTheLightInTheFormItTakes() = runBlocking<Unit> {
        val client = FakeMatterServerClient()
        val bridge = bridge(client)
        client.connect()
        bridge.onSnapshot(snapshot(MatterFixtures.LIGHT_NODE))

        assertEquals(DeviceState.OUTCOME_OK, bridge.execute(MatterFixtures.LIGHT_ID, DeviceCommand.VERB_SET_COLOR, "120,50").outcome)
        assertEquals(DeviceState.OUTCOME_OK, bridge.execute(MatterFixtures.LIGHT_ID, DeviceCommand.VERB_SET_COLOR_TEMP, "250").outcome)
        assertEquals(
            listOf(
                """{"node_id":3,"endpoint_id":1,"cluster_id":768,"command_name":"MoveToHueAndSaturation",""" +
                    """"payload":{"hue":85,"saturation":127,"transitionTime":0,"optionsMask":0,"optionsOverride":0}}""",
                """{"node_id":3,"endpoint_id":1,"cluster_id":768,"command_name":"MoveToColorTemperature",""" +
                    """"payload":{"colorTemperatureMireds":250,"transitionTime":0,"optionsMask":0,"optionsOverride":0}}""",
            ),
            client.callsTo("device_command").map { it.toString() },
        )

        // The same bulb, had it said it takes xy and no hue.
        bridge.onSnapshot(snapshot(MatterFixtures.LIGHT_NODE.replace("\"1/768/65532\": 25", "\"1/768/65532\": 24")))
        bridge.execute(MatterFixtures.LIGHT_ID, DeviceCommand.VERB_SET_COLOR, "0,100")
        assertTrue(client.callsTo("device_command").last().toString().contains("\"command_name\":\"MoveToColor\""))
    }

    @Test
    fun aRowWithoutColourIsNotSentOne() = runBlocking<Unit> {
        val client = FakeMatterServerClient()
        val bridge = bridge(client)
        client.connect()
        bridge.onSnapshot(snapshot(MatterFixtures.STRIP_NODE))

        val results = listOf(
            bridge.execute("matter:hub-1:7:1", DeviceCommand.VERB_SET_COLOR, "120,50"),
            bridge.execute("matter:hub-1:7:1", DeviceCommand.VERB_SET_COLOR_TEMP, "250"),
        )
        assertTrue(results.all { it.outcome == DeviceState.OUTCOME_UNSUPPORTED }, "$results")
        assertTrue(client.callsTo("device_command").isEmpty())
    }

    @Test
    fun whatCannotBeAskedOfARowIsUnsupportedWithoutAskingTheController() = runBlocking<Unit> {
        val client = FakeMatterServerClient()
        val bridge = bridge(client)
        client.connect()
        bridge.onSnapshot(snapshot(MatterFixtures.LIGHT_NODE, MatterFixtures.STRIP_NODE))

        val unsupported = listOf(
            bridge.execute("matter:hub-1:99:1", DeviceCommand.VERB_TOGGLE, ""),
            bridge.execute(MatterFixtures.LIGHT_ID, "selfDestruct", ""),
            bridge.execute("matter:hub-1:7:1", DeviceCommand.VERB_SET_LEVEL, "40"),
            bridge.execute(MatterFixtures.BRIDGE_ID, DeviceCommand.VERB_TOGGLE, ""),
            bridge.setPermitJoin(60),
        )

        assertTrue(unsupported.all { it.outcome == DeviceState.OUTCOME_UNSUPPORTED }, "$unsupported")
        assertTrue(client.callsTo("device_command").isEmpty())
    }

    @Test
    fun aRefusalIsAFailedOutcome() = runBlocking<Unit> {
        val client = FakeMatterServerClient()
        client.handlers["device_command"] = { MatterReply.Error(5, "Node 3 does not exist") }
        val bridge = bridge(client)
        client.connect()
        bridge.onSnapshot(snapshot(MatterFixtures.LIGHT_NODE))

        assertEquals(
            DeviceState.OUTCOME_FAILED,
            bridge.execute(MatterFixtures.LIGHT_ID, DeviceCommand.VERB_TOGGLE, "").outcome,
        )
    }

    @Test
    fun anUnreachableDeviceFailsAtOnceAndASilentOneWithinTheCommandTimeout() = runBlocking<Unit> {
        val client = FakeMatterServerClient()
        client.handlers["device_command"] = { null } // never answered
        val bridge = bridge(client, commandTimeoutMs = 150)
        client.connect()

        val unreachable = MatterFixtures.LIGHT_NODE.replace("\"available\": true", "\"available\": false")
        bridge.onSnapshot(snapshot(unreachable))
        assertEquals(
            DeviceState.OUTCOME_FAILED,
            bridge.execute(MatterFixtures.LIGHT_ID, DeviceCommand.VERB_TOGGLE, "").outcome,
        )
        assertTrue(client.callsTo("device_command").isEmpty(), "no point asking for a device that is not there")

        // The host runs commands one at a time under a 2-minute window: a
        // device that does not answer must cost the timeout, not the queue.
        bridge.onSnapshot(snapshot(MatterFixtures.LIGHT_NODE))
        assertEquals(
            DeviceState.OUTCOME_FAILED,
            bridge.execute(MatterFixtures.LIGHT_ID, DeviceCommand.VERB_TOGGLE, "").outcome,
        )
        assertEquals(listOf("device_command" to 150L), client.timeouts.toList(), "the wait is the bridge's bound")
    }

    // ---- lifecycle -------------------------------------------------------------------

    @Test
    fun aHubThatStartsAfterTheControllerReadsTheWorldOnConnect() = runBlocking<Unit> {
        val client = FakeMatterServerClient()
        client.nodes = MatterFixtures.nodes(MatterFixtures.LIGHT_NODE)
        val bridge = bridge(client)
        val scope = CoroutineScope(SupervisorJob())
        try {
            bridge.start(scope)

            withTimeout(10.seconds) { bridge.states().first { states -> states.size == 2 && states.all { it.online } } }
            assertEquals(1, client.callsTo("start_listening").size)

            // Live traffic through the real reader, not the test seam.
            client.push(MatterFixtures.attributeUpdated(3, "1/6/0", "false"))
            withTimeout(10.seconds) { bridge.states().first { it.last().powerOn == false } }
        } finally {
            bridge.stop()
            scope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun theControllerGoingAwayTakesEveryRowOfflineAndItsReturnBringsThemBack() = runBlocking<Unit> {
        val client = FakeMatterServerClient()
        client.nodes = MatterFixtures.nodes(MatterFixtures.LIGHT_NODE)
        val bridge = bridge(client)
        val scope = CoroutineScope(SupervisorJob())
        try {
            bridge.start(scope)
            withTimeout(10.seconds) { bridge.states().first { states -> states.size == 2 && states.all { it.online } } }

            // Every emission from here on, so that the offline one cannot be missed.
            val seen = java.util.concurrent.CopyOnWriteArrayList<List<BridgeDeviceState>>()
            val watcher = scope.launch(start = CoroutineStart.UNDISPATCHED) { bridge.states().collect { seen += it } }

            // While it is gone the bulb is switched off at the wall.
            client.nodes = MatterFixtures.nodes(
                MatterFixtures.LIGHT_NODE.replace("\"1/6/0\": true", "\"1/6/0\": false"),
            )
            client.drop()

            withTimeout(10.seconds) { bridge.states().first { states -> states.none { it.online } || seen.any { s -> s.none { it.online } } } }
            watcher.cancel()
            assertTrue(seen.any { states -> states.size == 2 && states.none { it.online } }, "every row went offline in between")

            withTimeout(10.seconds) {
                bridge.states().first { states -> states.size == 2 && states.all { it.online } && states.last().powerOn == false }
            }
            assertTrue(client.connectCount >= 2)
            assertEquals(client.connectCount, client.callsTo("start_listening").size, "every session reads the world again")
        } finally {
            bridge.stop()
            scope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun rowsAreOfflineWhileTheControllerIsGone() = runBlocking<Unit> {
        val bridge = bridge()
        bridge.onSnapshot(snapshot(MatterFixtures.LIGHT_NODE))
        assertTrue(bridge.states().first().all { it.online })

        // What the supervisor does on a lost session, without the reconnect.
        val scope = CoroutineScope(SupervisorJob())
        val client = FakeMatterServerClient(failConnectTimes = Int.MAX_VALUE)
        val failing = MatterBridge(client, MatterFixtures.HUB, Zigbee2MqttBridge.Backoff(20, 50), log = {})
        try {
            failing.onSnapshot(snapshot(MatterFixtures.LIGHT_NODE))
            failing.start(scope)
            withTimeout(10.seconds) { failing.states().first { states -> states.none { it.online } } }
            assertEquals(2, failing.devices().first().size, "the rows stay; only their reachability changes")
        } finally {
            failing.stop()
            scope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun aControllerThatIsNotUpYetIsRetriedWithBackoff() = runBlocking<Unit> {
        val client = FakeMatterServerClient(failConnectTimes = 3)
        client.nodes = MatterFixtures.nodes(MatterFixtures.LIGHT_NODE)
        val bridge = bridge(client)
        val scope = CoroutineScope(SupervisorJob())
        try {
            bridge.start(scope)
            withTimeout(10.seconds) { bridge.states().first { it.size == 2 } }
            assertEquals(4L, bridge.connectAttempts)
        } finally {
            bridge.stop()
            scope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun aCommandIsNotSentBeforeTheSessionsWorldIsRead() = runBlocking<Unit> {
        // The controller is connected and would answer; only the snapshot is missing.
        val client = FakeMatterServerClient()
        val bridge = bridge(client)
        bridge.onSnapshot(snapshot(MatterFixtures.LIGHT_NODE), ofSession = 1)
        val opened = client.connect()
        bridge.onUnsolicited(obj(MatterFixtures.SERVER_INFO), ofSession = opened + 1)

        assertEquals(DeviceState.OUTCOME_FAILED, bridge.execute(MatterFixtures.LIGHT_ID, DeviceCommand.VERB_TOGGLE, "").outcome)
        assertEquals(0, client.callsTo("device_command").size)
        assertTrue(bridge.states().first().none { it.online })
    }

    @Test
    fun anEventOfAnEarlierSessionIsNotAppliedToALaterSnapshot() = runBlocking<Unit> {
        val bridge = bridge()
        bridge.onSnapshot(snapshot(MatterFixtures.LIGHT_NODE), ofSession = 1)
        val stale = obj(MatterFixtures.attributeUpdated(3, "1/6/0", "false"))

        // Session 2 has begun (its info was read); session 1's event is still in the reader's hands.
        bridge.onUnsolicited(obj(MatterFixtures.SERVER_INFO), ofSession = 2)
        bridge.onUnsolicited(stale, ofSession = 1)
        bridge.onSnapshot(snapshot(MatterFixtures.LIGHT_NODE), ofSession = 2)
        assertEquals(true, bridge.states().first().last().powerOn, "the lamp is on in session 2's world")

        bridge.onUnsolicited(stale, ofSession = 1)
        assertEquals(true, bridge.states().first().last().powerOn)

        bridge.onUnsolicited(stale, ofSession = 2)
        assertEquals(false, bridge.states().first().last().powerOn, "this session's own event still applies")
    }

    @Test
    fun theControllersInfoReadAfterTheSnapshotStillReachesTheBridgeRow() = runBlocking<Unit> {
        val bridge = bridge()
        bridge.onSnapshot(emptyList(), ofSession = 1)
        assertEquals("", bridge.devices().first().single().model)

        bridge.onUnsolicited(obj(MatterFixtures.SERVER_INFO), ofSession = 1)
        assertTrue(bridge.devices().first().single().model.isNotEmpty())
        assertTrue(bridge.states().first().single().online, "and the session stays read")
    }

    @Test
    fun aRowThatIsNoLongerListedIsLeftOffline() = runBlocking<Unit> {
        val bridge = bridge()
        bridge.onSnapshot(snapshot(MatterFixtures.LIGHT_NODE))
        bridge.onUnsolicited(obj("""{"event": "node_removed", "data": 3}"""))

        assertEquals(1, bridge.devices().first().size)
        val gone = bridge.states().first().single { it.deviceId == MatterFixtures.LIGHT_ID }
        assertEquals(false, gone.online, "the realm's last word on a removed device is not 'online'")

        // Coming back, it is an ordinary row again.
        bridge.onUnsolicited(obj("""{"event": "node_added", "data": ${MatterFixtures.LIGHT_NODE}}"""))
        assertEquals(listOf(true, true), bridge.states().first().map { it.online })
    }

    @Test
    fun stoppingTheBridgeClosesTheControllerSession() = runBlocking<Unit> {
        val client = FakeMatterServerClient()
        val bridge = bridge(client)
        val scope = CoroutineScope(SupervisorJob())
        bridge.start(scope)
        withTimeout(10.seconds) { bridge.states().first { states -> states.all { it.online } } }
        val before = client.closeCount
        bridge.stop()
        scope.coroutineContext.job.cancelAndJoin()
        assertEquals(before + 1, client.closeCount)
    }

    @Test
    fun aControllerThatStopsAnsweringIsReconnectedToAlthoughItsSocketStaysOpen() = runBlocking<Unit> {
        val client = FakeMatterServerClient()
        client.nodes = MatterFixtures.nodes(MatterFixtures.LIGHT_NODE)
        val bridge = MatterBridge(
            client,
            MatterFixtures.HUB,
            Zigbee2MqttBridge.Backoff(20, 50),
            livenessIntervalMs = 50,
            livenessTimeoutMs = 50,
            log = {},
        )
        val scope = CoroutineScope(SupervisorJob())
        try {
            bridge.start(scope)
            withTimeout(10.seconds) { bridge.states().first { states -> states.size == 2 && states.all { it.online } } }
            // Asked and answered: the session is kept.
            withTimeout(10.seconds) { while (client.callsTo(MatterBridge.LIVENESS_COMMAND).size < 2) delay(10) }
            assertEquals(1, client.connectCount)

            // It hangs: still connected, answers nothing.
            client.handlers[MatterBridge.LIVENESS_COMMAND] = { null }
            withTimeout(10.seconds) { while (client.connectCount < 2) delay(10) }
            assertTrue(client.connected().value)
        } finally {
            bridge.stop()
            scope.coroutineContext.job.cancelAndJoin()
        }
    }
}
