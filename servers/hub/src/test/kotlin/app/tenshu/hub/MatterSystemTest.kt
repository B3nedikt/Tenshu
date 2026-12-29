package app.tenshu.hub

import app.tenshu.home.data.ClientDeviceSource
import io.ktor.client.HttpClient
import java.io.File as JavaFile
import java.util.Collections
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import org.koin.core.qualifier.named
import org.koin.dsl.module
import org.tenshu.core.TResult
import org.tenshu.core.getOrNull
import org.tenshu.home.device.DeviceState
import org.tenshu.home.device.HomeDevice
import org.tenshu.home.device.client.getDeviceState
import org.tenshu.home.device.client.getHomeDevices
import org.tenshu.home.device.client.homeDeviceService
import org.tenshu.home.device.client.setDeviceLevel
import org.tenshu.home.device.client.setDevicePower
import org.tenshu.sync.approvePairingOffer
import org.tenshu.sync.client.syncService
import org.tenshu.sync.respondToPairingOffer
import org.tenshu.systemtest.TestClient
import org.tenshu.systemtest.TestSystem
import org.tenshu.systemtest.TestClientRole
import org.tenshu.systemtest.bootstrapAsHost

/**
 * Matter end to end with a **fake controller but a real everything-else**:
 * a recorded matter.js node dump → [MatterBridge] → [DeviceBridgeHost] →
 * synced `HomeDevice`/`DeviceState` rows → a manager client (Home's own
 * [ClientDeviceSource] seam) → a command row → a `device_command` request →
 * the device's attribute report → the updated row back on the manager.
 *
 * [Zigbee2MqttSystemTest] with the other radio: everything but the
 * controller's socket and the devices themselves is production code.
 */
class MatterSystemTest {

    @Test
    fun matterDeviceSyncsAndACommandRoundTripsExactlyOnce() = runBlocking<Unit> {
        val system = TestSystem.builder().build()
        val dataRoot = createTempDirectory("hub-matter-test").toFile()
        var runtime: HubRuntime? = null
        var host: DeviceBridgeHost? = null
        try {
            val phone = system.client("phone", TestClientRole.RealmHost, pollingIntervalMs = 200)
            assertTrue(phone.bootstrapAsHost(deviceName = "Phone") is TResult.Success)

            runtime = HubTestHarness.assembleHub(system, dataRoot)
            runtime.start()
            HubTestHarness.pairViaOfferFlow(phone, runtime)

            // The controller has been up for a while and already holds one
            // commissioned bulb: the hub derives the world from one request.
            val controller = FakeMatterServerClient()
            controller.nodes = MatterFixtures.nodes(MatterFixtures.LIGHT_NODE)
            val hubDeviceId = runtime.syncManager.currentDeviceId!!
            val bridge = MatterBridge(
                client = controller,
                hubDeviceId = hubDeviceId,
                backoff = Zigbee2MqttBridge.Backoff(initialMs = 20, maxMs = 50),
                log = {},
            )
            val lampId = Matter.deviceId(bridge.bridgeId, nodeId = 3, endpointId = 1)
            host = DeviceBridgeHost(
                runtime = runtime,
                bridge = bridge,
                publishGate = DeviceStatePublishGate(minIntervalMs = 400),
                confirmWindowMs = 5_000,
            )
            host.start()

            // As a real device does: it accepts the command and reports the
            // new level on its own channel. The report and the answer travel
            // separately, so the hub may read either first.
            controller.handlers["device_command"] = { args ->
                if ((args["command_name"] as? JsonPrimitive)?.content == "MoveToLevelWithOnOff") {
                    controller.push(MatterFixtures.attributeUpdated(3, "1/8/0", "165"))
                }
                MatterReply.Result(null)
            }

            val source = ClientDeviceSource(phone.tenshuClient)

            // 1. The bulb becomes a realm row the manager can see, in the
            //    state the controller reported.
            system.advanceUntil(timeout = 30.seconds, pollInterval = 200.milliseconds) {
                source.devices().first().any { it.deviceId == lampId && it.levelPercent == 100 }
            }
            val lamp = source.devices().first().first { it.deviceId == lampId }
            assertEquals(HomeDevice.KIND_LIGHT, lamp.kind)
            assertEquals("MOES Matter Light", lamp.name)

            // The bridge is a row too, and offers no pairing window: Home must
            // not show an Add-device flow it cannot honour.
            val bridgeRow = phone.tenshuClient.homeDeviceService.getHomeDevices()
                .first { it.deviceId.get() == bridge.bridgeId }
            assertEquals(HomeDevice.KIND_BRIDGE, bridgeRow.kind.get())
            assertEquals(HomeDevice.BRIDGE_MATTER + ":" + hubDeviceId, bridgeRow.bridgeId.get())
            assertTrue(!bridgeRow.capabilities().contains(HomeDevice.CAP_PERMIT_JOIN))

            // 2. A command from the manager becomes a cluster command, in
            //    Matter's units.
            assertTrue(
                phone.tenshuClient.homeDeviceService.setDeviceLevel(
                    lampId,
                    percent = 65,
                    commandId = "matter-level-1",
                ) is TResult.Success,
            )
            system.advanceUntil(timeout = 30.seconds, pollInterval = 200.milliseconds) {
                controller.callsTo("device_command").isNotEmpty()
            }
            assertEquals(
                """{"node_id":3,"endpoint_id":1,"cluster_id":8,"command_name":"MoveToLevelWithOnOff",""" +
                    """"payload":{"level":165,"transitionTime":0,"optionsMask":0,"optionsOverride":0}}""",
                controller.callsTo("device_command").single().toString(),
            )
            assertEquals(1L, host.executedCommandCount)

            // 3. The outcome is written with the state the device then
            //    reported, not with the one from before the command: the
            //    issuer takes the outcome row's state as the confirmed result.
            system.advanceUntil(timeout = 30.seconds, pollInterval = 200.milliseconds) {
                host.outcomeState("matter-level-1") != null
            }
            assertEquals(65, host.outcomeState("matter-level-1")?.levelPercent)
            system.advanceUntil(timeout = 30.seconds, pollInterval = 200.milliseconds) {
                val state = phone.tenshuClient.homeDeviceService.getDeviceState(lampId)
                state?.lastCommandId?.get() == "matter-level-1" &&
                    state.lastCommandOutcome.get() == DeviceState.OUTCOME_OK &&
                    state.levelPercent.get() == 65L
            }

            // 4. Re-delivery of the same command is a no-op: a physical
            //    actuation happens at most once.
            val firstIssue = host.handledCommand("matter-level-1")!!.issuedAtEpochMs
            assertTrue(
                phone.tenshuClient.homeDeviceService.setDeviceLevel(
                    lampId,
                    percent = 65,
                    commandId = "matter-level-1",
                ) is TResult.Success,
            )
            // The re-issue carries a newer `issuedAt`: wait until the hub has decided on that one.
            system.advanceUntil(timeout = 30.seconds, pollInterval = 200.milliseconds) {
                (host.handledCommand("matter-level-1")?.issuedAtEpochMs ?: 0L) > firstIssue
            }
            assertEquals(HubCommandGate.Decision.AlreadyConsumed, host.handledCommand("matter-level-1")?.decision)
            assertEquals(1L, host.executedCommandCount, "a re-delivered command must not reach the device")
            assertEquals(1, controller.callsTo("device_command").size)

            // 5. A device that accepts a command and never reports its effect
            //    still gets its outcome, with the state it last reported.
            assertTrue(
                phone.tenshuClient.homeDeviceService.setDevicePower(lampId, on = false, commandId = "matter-off-1")
                    is TResult.Success,
            )
            system.advanceUntil(timeout = 30.seconds, pollInterval = 200.milliseconds) {
                host.outcomeState("matter-off-1") != null
            }
            assertEquals(true, host.outcomeState("matter-off-1")?.powerOn, "nothing is claimed that the device did not report")
            system.advanceUntil(timeout = 30.seconds, pollInterval = 200.milliseconds) {
                val state = phone.tenshuClient.homeDeviceService.getDeviceState(lampId)
                state?.lastCommandId?.get() == "matter-off-1" && state.lastCommandOutcome.get() == DeviceState.OUTCOME_OK
            }
        } finally {
            host?.stop()
            runtime?.shutdown()
            system.shutdown()
            dataRoot.deleteRecursively()
        }
    }
}
