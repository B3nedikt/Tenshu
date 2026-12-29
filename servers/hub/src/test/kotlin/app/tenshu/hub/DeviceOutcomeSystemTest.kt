package app.tenshu.hub

import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import java.io.File as JavaFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import org.tenshu.core.TResult
import org.tenshu.home.device.DeviceState
import org.tenshu.home.device.HomeDevice
import org.tenshu.home.device.client.getDeviceState
import org.tenshu.home.device.client.homeDeviceService
import org.tenshu.home.device.client.setDeviceLevel
import org.tenshu.home.device.client.setDevicePower
import org.tenshu.systemtest.TestClientRole
import org.tenshu.systemtest.TestSystem
import org.tenshu.systemtest.bootstrapAsHost

/**
 * What state a command's outcome row carries, and when it is written, for a
 * bridge that works as the radio bridges do: `execute` only says the command
 * was accepted, and the device's new state arrives later as a report.
 *
 * The bridge here reports only when the test says so, so every "not yet" is
 * asserted after the hub has shown it took the step before it.
 */
class DeviceOutcomeSystemTest {

    /** Accepts every command and changes nothing by itself; [report] is the device speaking. */
    private class ManualBridge(override val bridgeId: String, vararg lamps: String) : DeviceBridge {
        val ids = lamps.map { "$bridgeId:$it" }
        val executed = CopyOnWriteArrayList<String>()
        private val states = MutableStateFlow(ids.map { BridgeDeviceState(deviceId = it, powerOn = true, levelPercent = 100) })
        private val devices = MutableStateFlow(
            ids.map {
                BridgeDevice(
                    deviceId = it,
                    kind = HomeDevice.KIND_LIGHT,
                    capabilityIds = listOf(HomeDevice.CAP_POWER, HomeDevice.CAP_LEVEL),
                    defaultName = it,
                )
            },
        )

        override fun devices(): Flow<List<BridgeDevice>> = devices
        override fun states(): Flow<List<BridgeDeviceState>> = states
        override suspend fun execute(deviceId: String, verb: String, argValue: String): BridgeCommandResult {
            executed += "$deviceId $verb $argValue"
            return BridgeCommandResult(DeviceState.OUTCOME_OK, newState = null)
        }
        override suspend fun setPermitJoin(seconds: Int) = BridgeCommandResult(DeviceState.OUTCOME_UNSUPPORTED)
        override fun start(scope: CoroutineScope) = Unit
        override fun stop() = Unit

        fun report(deviceId: String, change: (BridgeDeviceState) -> BridgeDeviceState) =
            states.update { all -> all.map { if (it.deviceId == deviceId) change(it) else it } }
    }

    @Test
    fun anOutcomeWaitsForItsDevicesReportAndHoldsNothingElseUp() = runBlocking<Unit> {
        val system = TestSystem.builder().build()
        val dataRoot = createTempDirectory("hub-outcome-test").toFile()
        var runtime: HubRuntime? = null
        val hosts = mutableListOf<DeviceBridgeHost>()
        suspend fun until(what: suspend () -> Boolean) =
            system.advanceUntil(timeout = 30.seconds, pollInterval = 100.milliseconds) { what() }
        try {
            val phone = system.client("phone", TestClientRole.RealmHost, pollingIntervalMs = 200)
            assertTrue(phone.bootstrapAsHost(deviceName = "Phone") is TResult.Success)
            runtime = HubTestHarness.assembleHub(system, dataRoot)
            runtime.start()
            HubTestHarness.pairViaOfferFlow(phone, runtime)
            val service = phone.tenshuClient.homeDeviceService

            // ---- A bridge whose devices never report unless told to; the window never runs out. ----
            val bridge = ManualBridge("manual:a", "lamp1", "lamp2")
            val (lamp1, lamp2) = bridge.ids
            val host = DeviceBridgeHost(
                runtime = runtime,
                bridge = bridge,
                journalFile = JavaFile(dataRoot, "consumed-a.log"),
                publishGate = DeviceStatePublishGate(minIntervalMs = 400),
                confirmWindowMs = 600_000,
            ).also { hosts += it; it.start() }
            until { service.getDeviceState(lamp1) != null && service.getDeviceState(lamp2) != null }

            // 1. Two lamps are switched off. Neither has reported yet, and the
            //    second command went out all the same.
            assertTrue(service.setDevicePower(lamp1, on = false, commandId = "a1") is TResult.Success)
            until { bridge.executed.size == 1 }
            assertTrue(service.setDevicePower(lamp2, on = false, commandId = "a2") is TResult.Success)
            until { bridge.executed.size == 2 }
            assertNull(host.outcomeState("a1"), "no outcome before the device has reported")
            assertNull(host.outcomeState("a2"))

            // 2. The first lamp reports: its outcome is written, with that state.
            bridge.report(lamp1) { it.copy(powerOn = false) }
            until { host.outcomeState("a1") != null }
            assertEquals(false, host.outcomeState("a1")?.powerOn)
            assertNull(host.outcomeState("a2"), "one device's report confirms nothing for another")
            until {
                val row = service.getDeviceState(lamp1)
                row?.lastCommandId?.get() == "a1" && row.lastCommandOutcome.get() == DeviceState.OUTCOME_OK
            }

            // 3. A further command for the lamp that has not reported: the
            //    waiting outcome is written first, with the state as it is,
            //    so outcomes stay in command order.
            assertTrue(service.setDeviceLevel(lamp2, percent = 30, commandId = "a3") is TResult.Success)
            until { bridge.executed.size == 3 }
            assertEquals(true, host.outcomeState("a2")?.powerOn, "nothing is claimed that the device did not report")
            assertNull(host.outcomeState("a3"))
            bridge.report(lamp2) { it.copy(levelPercent = 30) }
            until { host.outcomeState("a3") != null }
            assertEquals(30, host.outcomeState("a3")?.levelPercent)

            // 4. A command the device already satisfies has nothing to wait for.
            assertTrue(service.setDevicePower(lamp1, on = false, commandId = "a4") is TResult.Success)
            until { host.outcomeState("a4") != null }
            assertEquals(4, bridge.executed.size)

            // 4a. Two opposite commands in a row, and the first one's report
            //     still owed. The state the hub holds ("on") is older than
            //     both, so it does not confirm the second ("on") although it
            //     reads the same.
            assertEquals(true, host.outcomeState("a3")?.powerOn)
            assertTrue(service.setDevicePower(lamp2, on = false, commandId = "c1") is TResult.Success)
            until { bridge.executed.size == 5 }
            assertTrue(service.setDevicePower(lamp2, on = true, commandId = "c2") is TResult.Success)
            until { bridge.executed.size == 6 }
            assertEquals(true, host.outcomeState("c1")?.powerOn, "written first, with the state as it was")
            // The first command's report arrives, then another lamp's: neither confirms the second.
            bridge.report(lamp2) { it.copy(powerOn = false) }
            until { host.handledState(lamp2)?.powerOn == false }
            bridge.report(lamp1) { it.copy(levelPercent = 55) }
            until { host.handledState(lamp1)?.levelPercent == 55 }
            assertNull(host.outcomeState("c2"), "the hub has taken in both reports and still waits for the lamp's own")
            bridge.report(lamp2) { it.copy(powerOn = true) }
            until { host.outcomeState("c2") != null }
            assertEquals(true, host.outcomeState("c2")?.powerOn)

            // 4b. A device shown offline will not report: its outcome does not
            //     wait (this host's window would never run out).
            bridge.report(lamp1) { it.copy(online = false) }
            until { host.handledState(lamp1)?.online == false }
            assertTrue(service.setDevicePower(lamp1, on = true, commandId = "a5") is TResult.Success)
            until { host.outcomeState("a5") != null }
            assertEquals(false, host.outcomeState("a5")?.powerOn)

            // 4c. Stopping the host writes the outcome that is still waiting.
            assertTrue(service.setDeviceLevel(lamp2, percent = 80, commandId = "a6") is TResult.Success)
            until { bridge.executed.size == 8 }
            assertNull(host.outcomeState("a6"))
            hosts -= host
            host.stop()
            assertEquals(30, host.outcomeState("a6")?.levelPercent)

            // ---- A device that reports too late, behind a rate limit that never opens by itself. ----
            val slow = ManualBridge("manual:b", "lamp3")
            val lamp3 = slow.ids.single()
            val slowHost = DeviceBridgeHost(
                runtime = runtime,
                bridge = slow,
                journalFile = JavaFile(dataRoot, "consumed-b.log"),
                publishGate = DeviceStatePublishGate(minIntervalMs = 600_000),
                confirmWindowMs = 200,
            ).also { hosts += it; it.start() }
            until { service.getDeviceState(lamp3)?.levelPercent?.get() == 100L }

            // 5. The window runs out: the outcome is written with the old state.
            assertTrue(service.setDeviceLevel(lamp3, percent = 40, commandId = "b1") is TResult.Success)
            until { slowHost.outcomeState("b1") != null }
            assertEquals(100, slowHost.outcomeState("b1")?.levelPercent)

            // 6. The report it was waiting for is published at once, although
            //    the rate limit would hold any other state back…
            slow.report(lamp3) { it.copy(levelPercent = 40) }
            until { service.getDeviceState(lamp3)?.levelPercent?.get() == 40L }
            assertEquals("b1", service.getDeviceState(lamp3)?.lastCommandId?.get())

            // 7. …as it does hold back the next one.
            slow.report(lamp3) { it.copy(levelPercent = 70) }
            until { slowHost.handledState(lamp3)?.levelPercent == 70 }
            assertTrue(slowHost.hasPendingFlush(), "an ordinary change still waits for the rate limit")
            assertEquals(40L, service.getDeviceState(lamp3)?.levelPercent?.get())
        } finally {
            hosts.forEach { it.stop() }
            runtime?.shutdown()
            system.shutdown()
            dataRoot.deleteRecursively()
        }
    }
}
