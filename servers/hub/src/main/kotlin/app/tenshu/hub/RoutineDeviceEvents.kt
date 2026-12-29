package app.tenshu.hub

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.tenshu.routine.proxy.ObservedStateChange

/**
 * What a routine's trigger is matched against (`routines-engine.md` RE-D11).
 *
 * ⚠⚠ Of a device that is gone only that it is gone: a bridge keeps the rest of its last report, and "when the lamp is on"
 * would fire as the lamp disappears, for every device each time the broker restarts.
 */
internal fun BridgeDeviceState.toRoutineEvent(causedByCommandId: String, nowMs: Long) = ObservedStateChange(
    deviceId = deviceId,
    fields = buildMap {
        put("online", online.toString())
        if (!online) return@buildMap
        powerOn?.let { put("power", if (it) "on" else "off") }
        levelPercent?.let { put("levelPercent", it.toString()) }
        temperatureDeciC?.let { put("temperatureDeciC", it.toString()) }
        humidityPercent?.let { put("humidityPercent", it.toString()) }
        batteryPercent?.let { put("batteryPercent", it.toString()) }
        // zigbee2mqtt reports occupancy, contact and action in the extras object and not in a typed field, and a motion
        // routine reads them by name.
        putAll(flattenExtras(extras))
    },
    freshAsOfEpochMs = nowMs,
    lastCommandId = causedByCommandId,
)

/**
 * Flattens a bridge's compact extras object into the flat string map the engine
 * matches against. ⚠ Values are stringified as they appear (`true`, `42`), which
 * is what `StateMatch` compares — a quoted JSON string would never equal `true`.
 */
private fun flattenExtras(extras: String): Map<String, String> {
    if (extras.isBlank()) return emptyMap()
    return runCatching {
        Json.parseToJsonElement(extras).jsonObject.mapValues { (_, value) ->
            (value as? JsonPrimitive)?.content ?: value.toString()
        }
    }.getOrElse { emptyMap() }
}
