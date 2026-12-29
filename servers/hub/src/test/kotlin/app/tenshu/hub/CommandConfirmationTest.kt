package app.tenshu.hub

import kotlin.test.Test
import kotlin.test.assertEquals
import org.tenshu.home.device.DeviceCommand
import org.tenshu.home.device.DeviceState

class CommandConfirmationTest {

    private fun state(on: Boolean? = null, level: Int? = null) =
        BridgeDeviceState(deviceId = "d", powerOn = on, levelPercent = level)

    private fun confirms(verb: String, arg: String, before: BridgeDeviceState?, now: BridgeDeviceState?) =
        CommandConfirmation.confirms(verb, arg, before, now)

    @Test
    fun powerIsConfirmedByTheStateThatWasAskedFor() {
        val on = state(on = true)
        val off = state(on = false)
        assertEquals(false, confirms(DeviceCommand.VERB_SET_POWER, DeviceCommand.ARG_OFF, on, on))
        assertEquals(true, confirms(DeviceCommand.VERB_SET_POWER, DeviceCommand.ARG_OFF, on, off))
        assertEquals(true, confirms(DeviceCommand.VERB_SET_POWER, DeviceCommand.ARG_ON, on, on), "already so: nothing to wait for")
        assertEquals(false, confirms(DeviceCommand.VERB_SET_POWER, DeviceCommand.ARG_ON, null, null))
        assertEquals(null, confirms(DeviceCommand.VERB_SET_POWER, "sideways", on, on))
    }

    @Test
    fun aToggleIsConfirmedByTheOppositeOfWhatWasThereBefore() {
        val on = state(on = true)
        assertEquals(false, confirms(DeviceCommand.VERB_TOGGLE, "", on, on))
        assertEquals(true, confirms(DeviceCommand.VERB_TOGGLE, "", on, state(on = false)))
        assertEquals(null, confirms(DeviceCommand.VERB_TOGGLE, "", null, on), "no state before: a flip cannot be recognised")
        assertEquals(null, confirms(DeviceCommand.VERB_TOGGLE, "", state(), on))
    }

    @Test
    fun aLevelIsConfirmedWithinTheRoundingOfTheDevicesUnits() {
        val before = state(on = true, level = 100)
        assertEquals(false, confirms(DeviceCommand.VERB_SET_LEVEL, "65", before, before))
        assertEquals(true, confirms(DeviceCommand.VERB_SET_LEVEL, "65", before, state(on = true, level = 65)))
        assertEquals(true, confirms(DeviceCommand.VERB_SET_LEVEL, "65", before, state(on = true, level = 64)))
        assertEquals(false, confirms(DeviceCommand.VERB_SET_LEVEL, "65", before, state(on = true, level = 80)), "still on its way")
        assertEquals(false, confirms(DeviceCommand.VERB_SET_LEVEL, "65", before, state(on = false, level = 65)))
        assertEquals(true, confirms(DeviceCommand.VERB_SET_LEVEL, "65", before, state(level = 65)), "a dimmer with no power state")
        assertEquals(true, confirms(DeviceCommand.VERB_SET_LEVEL, "0", before, state(on = false, level = 100)), "level 0 is off")
        assertEquals(false, confirms(DeviceCommand.VERB_SET_LEVEL, "0", before, before))
        assertEquals(true, confirms(DeviceCommand.VERB_SET_LEVEL, "0", state(level = 50), state(level = 0)), "a dimmer with no power state")
        assertEquals(false, confirms(DeviceCommand.VERB_SET_LEVEL, "0", state(level = 50), state(level = 50)))
        assertEquals(true, confirms(DeviceCommand.VERB_SET_LEVEL, "250", before, state(on = true, level = 100)), "above the scale is the top of it")
        // A lamp that was off reports its level and its power separately.
        val off = state(on = false, level = 100)
        assertEquals(false, confirms(DeviceCommand.VERB_SET_LEVEL, "65", off, state(on = false, level = 65)))
        assertEquals(false, confirms(DeviceCommand.VERB_SET_LEVEL, "65", off, state(on = true, level = 100)))
        assertEquals(true, confirms(DeviceCommand.VERB_SET_LEVEL, "65", off, state(on = true, level = 65)))
        assertEquals(null, confirms(DeviceCommand.VERB_SET_LEVEL, "bright", before, before))
    }

    @Test
    fun aVerbWithNoStateToShowIsNotWaitedFor() {
        assertEquals(null, confirms(DeviceCommand.VERB_PERMIT_JOIN, "60", null, null))
        assertEquals(null, confirms("somethingNew", "", state(on = true), state(on = true)))
    }

    private fun light(mode: String? = null, mireds: Int? = null, hue: Int? = null, saturation: Int? = null) =
        BridgeDeviceState(
            deviceId = "d",
            powerOn = true,
            colorTempMireds = mireds,
            colorHue = hue,
            colorSaturation = saturation,
            colorMode = mode,
        )

    @Test
    fun aWhiteToneIsConfirmedByTheMiredsAndByTheLightShowingAWhite() {
        val before = light(DeviceState.COLOR_MODE_COLOR, mireds = 370, hue = 120, saturation = 50)
        val verb = DeviceCommand.VERB_SET_COLOR_TEMP
        assertEquals(false, confirms(verb, "250", before, before))
        assertEquals(false, confirms(verb, "250", before, before.copy(colorTempMireds = 250)), "the value came, the light still shows a colour")
        assertEquals(true, confirms(verb, "250", before, before.copy(colorTempMireds = 252, colorMode = DeviceState.COLOR_MODE_TEMP)))
        assertEquals(true, confirms(verb, "250", before, light(mode = null, mireds = 250)), "a light that does not say which it shows")
        assertEquals(false, confirms(verb, "250", before, light(DeviceState.COLOR_MODE_TEMP, mireds = 300)))
        assertEquals(null, confirms(verb, "warm", before, before))
    }

    @Test
    fun aColourIsConfirmedWithinWhatTheUnitsLoseAndAroundTheCircle() {
        val before = light(DeviceState.COLOR_MODE_TEMP, mireds = 370, hue = 0, saturation = 100)
        val verb = DeviceCommand.VERB_SET_COLOR
        fun now(hue: Int, saturation: Int, mode: String? = DeviceState.COLOR_MODE_COLOR) =
            light(mode, mireds = 370, hue = hue, saturation = saturation)

        assertEquals(false, confirms(verb, "120,50", before, before))
        assertEquals(true, confirms(verb, "120,50", before, now(121, 49)))
        assertEquals(false, confirms(verb, "120,50", before, now(121, 49, DeviceState.COLOR_MODE_TEMP)), "it holds the colour and shows a white")
        assertEquals(false, confirms(verb, "120,50", before, now(140, 50)))
        assertEquals(false, confirms(verb, "120,50", before, now(120, 80)))
        assertEquals(true, confirms(verb, "358,100", before, now(1, 100)), "359 and 0 are neighbours")
        assertEquals(true, confirms(verb, "200,0", before, now(37, 1)), "white has no hue to compare")
        assertEquals(false, confirms(verb, "120,50", before, light(DeviceState.COLOR_MODE_COLOR)), "no colour reported")
        assertEquals(null, confirms(verb, "blue", before, before))
    }
}
