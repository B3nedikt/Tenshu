package org.tenshu.home.device.common

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.tenshu.core.common.createCoreTestRegistry
import org.tenshu.core.common.createTestContext
import org.tenshu.core.toTString
import org.tenshu.home.device.DeviceCommand
import org.tenshu.home.device.DeviceState
import org.tenshu.home.device.HomeDevice
import org.tenshu.home.device.LightColor
import org.tenshu.home.device.colorModeOrNull
import org.tenshu.home.device.colorOrNull
import org.tenshu.home.device.colorTempRangeMireds

/**
 * A light's colour and the range of its whites ride the rows' `extras` slot,
 * and a colour command's two numbers ride one argument string. Both are read
 * back here from what a hub would have written.
 */
class DeviceColourTest {

    private val registry = createCoreTestRegistry().also {
        it.registerConfig(homeDeviceServiceCommonModule)
    }
    private val context = createTestContext(registry)

    private fun state(extras: String?) = DeviceState.create(
        context = context,
        deviceId = "matter:hub-1:3:1",
        online = true,
        colorTempMireds = 370,
        freshAsOf = 1_720_000_070_000,
        extras = extras?.toTString(context),
    )

    private fun device(extras: String?) = HomeDevice.create(
        context = context,
        deviceId = "matter:hub-1:3:1",
        bridgeId = "matter:hub-1",
        kind = HomeDevice.KIND_LIGHT,
        capabilityIds = listOf(HomeDevice.CAP_POWER, HomeDevice.CAP_COLOR_TEMP).joinToString(" "),
        name = "Reading lamp",
        joinedAtEpochMs = 1_720_000_000_000,
        extras = extras?.toTString(context),
    )

    @Test
    fun aColourIsReadFromTheStateRowsExtras() {
        val showing = state("""{"linkquality":104,"colorHue":210,"colorSaturation":80,"colorMode":"color"}""")
        assertEquals(LightColor(hue = 210, saturation = 80), showing.colorOrNull())
        assertEquals(DeviceState.COLOR_MODE_COLOR, showing.colorModeOrNull())

        val held = state("""{"colorHue":0,"colorSaturation":100,"colorMode":"colorTemp"}""")
        assertEquals(LightColor(0, 100), held.colorOrNull(), "held while the light shows its white")
        assertEquals(DeviceState.COLOR_MODE_TEMP, held.colorModeOrNull())
    }

    @Test
    fun whatIsNoColourReadsAsNone() {
        for (extras in listOf(
            null,
            "",
            "linkquality=104",
            """{"linkquality":104}""",
            """{"colorHue":210}""",
            """{"colorHue":"blue","colorSaturation":80}""",
            """{"colorHue":400,"colorSaturation":80}""",
            """{"colorHue":210,"colorSaturation":180}""",
            """{"colorHue":{"deg":210},"colorSaturation":80}""",
            """{"colorHue":210,"colorSaturation":80""",
            """["colorHue",210]""",
        )) {
            assertNull(state(extras).colorOrNull(), "$extras")
        }
        assertNull(state("""{"colorMode":"disco"}""").colorModeOrNull())
        assertNull(state(null).colorModeOrNull())
    }

    @Test
    fun theRangeOfWhitesIsReadFromTheInventoryRowsExtras() {
        assertEquals(
            153..370,
            device("""{"node_id":3,"colorTempMinMireds":153,"colorTempMaxMireds":370}""").colorTempRangeMireds(),
        )
        assertNull(device(null).colorTempRangeMireds())
        assertNull(device("""{"colorTempMinMireds":153}""").colorTempRangeMireds())
        assertNull(device("""{"colorTempMinMireds":370,"colorTempMaxMireds":153}""").colorTempRangeMireds(), "upside down")
        assertNull(device("""{"colorTempMinMireds":0,"colorTempMaxMireds":370}""").colorTempRangeMireds(), "no lamp is that cool")
    }

    @Test
    fun aColourCommandsArgumentRoundTrips() {
        assertEquals("210,80", DeviceCommand.colorArg(210, 80))
        assertEquals(210 to 80, DeviceCommand.parseColorArg("210,80"))
        assertEquals("0,100", DeviceCommand.colorArg(360, 140), "360 is red again; saturation ends at 100")
        assertEquals("350,0", DeviceCommand.colorArg(-10, -5))
        assertEquals(0 to 50, DeviceCommand.parseColorArg("360, 50"))

        for (nonsense in listOf("", "210", "210,80,3", "blue,80", "210,", "-1,80", "361,80", "210,101")) {
            assertNull(DeviceCommand.parseColorArg(nonsense), nonsense)
        }
    }

    @Test
    fun aWhiteTonesArgumentIsMiredsWithinWhatALampCouldShow() {
        assertEquals(250, DeviceCommand.parseColorTempArg("250"))
        assertEquals(250, DeviceCommand.parseColorTempArg(" 250 "))
        for (nonsense in listOf("", "warm", "2.5", "49", "1001", "-250")) {
            assertNull(DeviceCommand.parseColorTempArg(nonsense), nonsense)
        }
    }
}
