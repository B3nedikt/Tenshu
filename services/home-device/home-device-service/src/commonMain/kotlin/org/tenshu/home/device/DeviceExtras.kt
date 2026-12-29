package org.tenshu.home.device

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.tenshu.core.Data
import org.tenshu.core.TString

/**
 * Reads the `extras` slot of a [HomeDevice] or [DeviceState] row: a compact
 * JSON object the bridge writes, for what the typed fields do not model.
 *
 * A light's colour lives there ([DeviceState.EXTRA_COLOR_HUE] and its
 * siblings), and so does the range of whites it can show
 * ([HomeDevice.EXTRA_COLOR_TEMP_MIN_MIREDS]). Both rows are positional
 * composites, so a field added to either would be a new data version that
 * every device has to move to together; a key in this slot is not.
 */
object DeviceExtras {

    /**
     * The top-level values of [extras] as text. Empty when the slot holds
     * something else: it is written from what a radio reported, and older
     * rows carry other shapes.
     */
    fun values(extras: Data): Map<String, String> {
        val text = (extras as? TString)?.get().orEmpty()
        if (!text.startsWith("{")) return emptyMap()
        val parsed = try {
            Json.parseToJsonElement(text) as? JsonObject
        } catch (e: IllegalArgumentException) {
            null
        } ?: return emptyMap()
        return parsed.mapNotNull { (key, value) -> (value as? JsonPrimitive)?.let { key to it.content } }.toMap()
    }
}

/** A colour as a light takes it: [hue] in degrees `0`..`359`, [saturation] in percent. Brightness is the level. */
data class LightColor(val hue: Int, val saturation: Int)

/** The colour the light holds, or `null` when it reports none. Seen only in [DeviceState.COLOR_MODE_COLOR]. */
fun DeviceState.colorOrNull(): LightColor? {
    val values = DeviceExtras.values(extras)
    val hue = values[DeviceState.EXTRA_COLOR_HUE]?.toIntOrNull() ?: return null
    val saturation = values[DeviceState.EXTRA_COLOR_SATURATION]?.toIntOrNull() ?: return null
    if (hue !in 0..359 || saturation !in 0..100) return null
    return LightColor(hue, saturation)
}

/** [DeviceState.COLOR_MODE_TEMP] or [DeviceState.COLOR_MODE_COLOR]; `null` when the light does not say. */
fun DeviceState.colorModeOrNull(): String? =
    DeviceExtras.values(extras)[DeviceState.EXTRA_COLOR_MODE]
        ?.takeIf { it == DeviceState.COLOR_MODE_TEMP || it == DeviceState.COLOR_MODE_COLOR }

/** The whites the light can show, coolest to warmest in mireds; `null` when the bridge did not learn them. */
fun HomeDevice.colorTempRangeMireds(): IntRange? {
    val values = DeviceExtras.values(extras)
    val min = values[HomeDevice.EXTRA_COLOR_TEMP_MIN_MIREDS]?.toIntOrNull() ?: return null
    val max = values[HomeDevice.EXTRA_COLOR_TEMP_MAX_MIREDS]?.toIntOrNull() ?: return null
    if (min !in DeviceCommand.MIN_COLOR_TEMP_MIREDS..DeviceCommand.MAX_COLOR_TEMP_MIREDS || max <= min) return null
    return min..max.coerceAtMost(DeviceCommand.MAX_COLOR_TEMP_MIREDS)
}
