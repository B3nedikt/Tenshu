package app.tenshu.hub

import kotlin.math.abs
import org.tenshu.home.device.DeviceCommand
import org.tenshu.home.device.DeviceState

/**
 * Whether a device's reported state shows that a command took effect.
 *
 * A radio bridge learns a command's effect from the device's own report,
 * which arrives after the command was accepted. The outcome row carries a
 * state, and the issuer takes that state as confirmed; written before the
 * report, it would show the device as it was before the command.
 * [DeviceBridgeHost] therefore holds the outcome back for the report,
 * bounded, and this says which report it is waiting for.
 */
object CommandConfirmation {

    /**
     * How long an accepted command's outcome waits for the device to report
     * its effect. A bulb that fades to its new level reports late; the wait
     * holds up nothing but this one outcome.
     */
    const val WINDOW_MS = 3_000L

    /**
     * `true`: [now] shows the effect of [verb]. `false`: not yet.
     * `null`: this verb has no effect that a state shows, so there is
     * nothing to wait for.
     *
     * [before] is the state when the command was handed to the bridge.
     */
    fun confirms(verb: String, argValue: String, before: BridgeDeviceState?, now: BridgeDeviceState?): Boolean? =
        when (verb) {
            DeviceCommand.VERB_SET_POWER -> when (argValue) {
                DeviceCommand.ARG_ON -> now?.powerOn == true
                DeviceCommand.ARG_OFF -> now?.powerOn == false
                else -> null
            }

            // Without a known state before it, a flip cannot be told from no flip.
            DeviceCommand.VERB_TOGGLE -> before?.powerOn?.let { was -> now?.powerOn == !was }

            DeviceCommand.VERB_SET_LEVEL -> argValue.trim().toIntOrNull()?.let { wanted ->
                when {
                    // A dimmer with no power state shows "off" as level 0.
                    wanted <= 0 -> now?.powerOn == false || (now?.powerOn == null && now?.levelPercent == 0)
                    // A device that reports no power state confirms by its level alone.
                    else -> now?.powerOn != false &&
                        now?.levelPercent?.let { abs(it - wanted.coerceAtMost(100)) <= LEVEL_TOLERANCE } == true
                }
            }

            // A light that does not say which of the two it shows confirms by the value alone.
            DeviceCommand.VERB_SET_COLOR_TEMP -> DeviceCommand.parseColorTempArg(argValue)?.let { wanted ->
                now?.colorMode != DeviceState.COLOR_MODE_COLOR &&
                    now?.colorTempMireds?.let { abs(it - wanted) <= COLOR_TEMP_TOLERANCE_MIREDS } == true
            }

            DeviceCommand.VERB_SET_COLOR -> DeviceCommand.parseColorArg(argValue)?.let { (hue, saturation) ->
                val nowHue = now?.colorHue
                val nowSaturation = now?.colorSaturation
                now?.colorMode != DeviceState.COLOR_MODE_TEMP &&
                    nowHue != null && nowSaturation != null &&
                    abs(nowSaturation - saturation) <= COLOR_TOLERANCE &&
                    // Hue is a circle, and means nothing for a colour with almost none of it.
                    (saturation <= COLOR_TOLERANCE || hueDistance(nowHue, hue) <= COLOR_TOLERANCE)
            }

            else -> null
        }

    private fun hueDistance(a: Int, b: Int): Int = abs(a - b).mod(360).let { minOf(it, 360 - it) }

    /** Percent ↔ device units does not round-trip exactly. */
    private const val LEVEL_TOLERANCE = 1

    /** A light rounds a white tone to what it can show. */
    private const val COLOR_TEMP_TOLERANCE_MIREDS = 5

    /** Degrees and percent ↔ device units, and hue and saturation ↔ xy, do not round-trip exactly. */
    private const val COLOR_TOLERANCE = 4
}
