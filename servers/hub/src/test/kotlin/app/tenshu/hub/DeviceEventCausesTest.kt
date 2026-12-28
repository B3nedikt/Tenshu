package app.tenshu.hub

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Which reports reach the routines, and which carry the id a routine recognises its own work by (RE-D9). */
class DeviceEventCausesTest {

    private var now = 0L
    private val causes = DeviceEventCauses(echoWindowMs = 10_000, elapsedMs = { now })

    private fun light(on: Boolean, level: Int = 100, extras: String = "") =
        BridgeDeviceState(deviceId = "light", powerOn = on, levelPercent = level, extras = extras)

    private fun runCommand(id: String) {
        causes.commandStarts("light", id)
        causes.commandEnded("light")
    }

    @Test
    fun aRepeatedReport_isNoEvent() {
        assertEquals("", causes.causeOf(light(on = true)))
        assertNull(causes.causeOf(light(on = true)))
        assertEquals("", causes.causeOf(light(on = false)))
        assertEquals("", causes.causeOf(BridgeDeviceState(deviceId = "other")), "another device's first report is one")
    }

    /** ⚠ A bridge can report the effect before `execute` returns. */
    @Test
    fun whatHappensWhileACommandRuns_isItsDoing() {
        causes.causeOf(light(on = false))
        runCommand("first")
        causes.commandStarts("light", "second")
        assertEquals("second", causes.causeOf(light(on = true)))
        now += 60_000
        assertEquals("second", causes.causeOf(light(on = true, level = 40)), "a slow radio is still running it")
    }

    @Test
    fun theEcho_namesTheCommand_andAChangeLongAfterItDoesNot() {
        causes.causeOf(light(on = false))
        runCommand("mine")
        now += 10_000
        assertEquals("mine", causes.causeOf(light(on = true)))
        now += 1
        assertEquals("", causes.causeOf(light(on = false)), "somebody used the wall switch")
        assertEquals("", causes.causeOf(light(on = true)), "and again")
    }

    /** Else a routine that watches for "on" and sets the level runs again on every report of the lamp it lit. */
    @Test
    fun aDeviceThatStaysAsTheCommandLeftIt_stillNamesIt() {
        causes.causeOf(light(on = false))
        runCommand("mine")
        causes.causeOf(light(on = true, extras = """{"voltage":3000,"last_seen":"a","action":""}"""))
        now += 3_600_000
        assertEquals("mine", causes.causeOf(light(on = true, extras = """{"voltage":2990,"last_seen":"b","action":""}""")))
        assertEquals("", causes.causeOf(light(on = true, extras = """{"voltage":2990,"last_seen":"b","action":"double"}""")))
    }

    /** ⚠⚠ Else "when the lamp is on, set 40 %" runs again on every watt, and uses up its throttle. */
    @Test
    fun whatMovesByItself_doesNotEndACommandsDoing() {
        fun lamp(deciWatts: Int, online: Boolean = true, level: Int = 40) =
            BridgeDeviceState("light", online = online, powerOn = true, levelPercent = level, powerDrawDeciW = deciWatts, temperatureDeciC = deciWatts)
        runCommand("mine")
        causes.causeOf(lamp(98))
        now += 60_000
        assertEquals("mine", causes.causeOf(lamp(101)))
        assertEquals("", causes.causeOf(lamp(101, level = 10)), "somebody dimmed it")
    }

    /** "When the lamp comes back online, set 40 %": it returns looking exactly as the last command left it. */
    @Test
    fun aDeviceThatWentAwayAndCameBack_isNoLongerTheCommandsDoing() {
        runCommand("mine")
        causes.causeOf(light(on = true))
        now += 60_000
        assertEquals("", causes.causeOf(light(on = true).copy(online = false)))
        assertEquals("", causes.causeOf(light(on = true)))
    }

    /** ⚠⚠ Else "when the lamp is on" fires as the lamp disappears, and for every device when the broker restarts. */
    @Test
    fun aDeviceThatIsGone_saysNothingButThat() {
        val lamp = light(on = true, extras = """{"occupancy":true}""")
        assertEquals(mapOf("online" to "false"), lamp.copy(online = false).toRoutineEvent("", nowMs = 1).fields)
        assertEquals(
            mapOf("online" to "true", "power" to "on", "levelPercent" to "100", "occupancy" to "true"),
            lamp.toRoutineEvent("", nowMs = 1).fields,
        )
    }

    @Test
    fun aReportThatDiffersOnlyInTheRadio_isNoEvent_exceptFromAButton() {
        fun said(extras: String) = causes.causeOf(BridgeDeviceState("sensor", extras = extras))
        assertEquals("", said("""{"occupancy":true,"linkquality":90,"last_seen":"a"}"""))
        assertNull(said("""{"occupancy":true,"linkquality":88,"last_seen":"b"}"""))
        assertEquals("", said("""{"occupancy":true,"illuminance":5,"linkquality":88}"""))
        assertEquals("", said("""{"occupancy":false,"illuminance":5,"linkquality":88}"""))
        assertEquals("", said("""{"action":"single","linkquality":90}"""))
        assertEquals("", said("""{"action":"single","linkquality":88}"""), "pressed again")
        assertEquals("", said("""{"action":"","linkquality":88}"""))
        assertNull(said("""{"action":"","linkquality":70}"""))
    }

    @Test
    fun aCommandThatChangedNothing_isComparedWithWhatWasThereBefore() {
        causes.causeOf(light(on = true, extras = """{"voltage":3000}"""))
        runCommand("mine")
        now += 60_000
        assertEquals("mine", causes.causeOf(light(on = true, extras = """{"voltage":2990}""")))
        assertEquals("", causes.causeOf(light(on = false)))
    }
}
