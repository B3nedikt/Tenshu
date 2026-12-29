package app.tenshu.hub

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * Which bridge reports are events, and which of them a command of ours caused (`routines-engine.md` RE-D9).
 *
 * A bridge sends the state of **every** device whenever one of them moves, so a report that repeats what a device last
 * said is no event: taken as one, a motion sensor that still says "occupied" would switch the light back on as soon as
 * somebody switched it off by hand. Nor is one that differs only in how well the radio heard it, which every report does.
 *
 * A report names the last command run on its device while that command runs, for [echoWindowMs] after it, and for as
 * long as what a command can set then stays as it was left. ⚠⚠ Not for longer: a routine ignores reports that name its own
 * command, so one that names it for ever makes the routine deaf to that device.
 */
class DeviceEventCauses(
    private val echoWindowMs: Long = DEFAULT_ECHO_WINDOW_MS,
    /** ⚠ Not the wall clock, which jumps when the hub gets its time after a boot. */
    private val elapsedMs: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private class Cause(val commandId: String) {
        var endedAtMs: Long? = null

        /** What the device looked like when it last reported inside the window. */
        var left: Looks? = null
    }

    /**
     * What a command can set, the words a device says, and whether it is there at all: a lamp that was away and came
     * back is an event, however it looks. ⚠⚠ Nothing that drifts: a lamp's power draw does, and "when the lamp is on, set
     * 40 %" would run again on every watt.
     */
    private data class Looks(
        val online: Boolean,
        val powerOn: Boolean?,
        val levelStep: Int?,
        val colorTempStep: Int?,
        val colorHueStep: Int?,
        val colorSaturationStep: Int?,
        val colorMode: String?,
        val named: Map<String, String>,
    )

    private val lastReported = HashMap<String, BridgeDeviceState>()
    private val causes = HashMap<String, Cause>()

    /** ⚠ Before the command is handed to the bridge, which may report its effect before it returns. */
    @Synchronized
    fun commandStarts(deviceId: String, commandId: String) {
        causes[deviceId] = Cause(commandId)
    }

    @Synchronized
    fun commandEnded(deviceId: String) {
        causes[deviceId]?.endedAtMs = elapsedMs()
    }

    /** The id of the command that caused this report, `""` when none of ours did, `null` when it is no event. */
    @Synchronized
    fun causeOf(state: BridgeDeviceState): String? {
        val before = lastReported.put(state.deviceId, state)
        if (before != null && isRepeat(before, state)) return null
        val cause = causes[state.deviceId] ?: return ""
        val looks = looksOf(state)
        val endedAt = cause.endedAtMs
        if (endedAt == null || elapsedMs() - endedAt <= echoWindowMs) {
            cause.left = looks
            return cause.commandId
        }
        if (looks == (cause.left ?: before?.let(::looksOf))) return cause.commandId
        causes.remove(state.deviceId)
        return ""
    }

    private fun looksOf(state: BridgeDeviceState): Looks {
        val steps = gate.quantise(state)
        return Looks(
            state.online,
            steps.powerOn,
            steps.levelStep,
            steps.colorTempStep,
            steps.colorHueStep,
            steps.colorSaturationStep,
            steps.colorMode,
            namedExtras(state.extras),
        )
    }

    /** ⚠ A button says the same word for every press, so there the radio's figures are all that tells two apart. */
    private fun isRepeat(before: BridgeDeviceState, now: BridgeDeviceState): Boolean {
        if (before == now) return true
        val extras = extrasOf(now)
        if (!extras["action"].isNullOrEmpty()) return false
        return before.copy(extras = "") == now.copy(extras = "") && extrasOf(before) - RADIO_KEYS == extras - RADIO_KEYS
    }

    /** The extras that are words or yes/no (`occupancy`, `contact`, `action`); numbers drift. */
    private fun namedExtras(extras: String): Map<String, String> =
        (parsed(extras) - RADIO_KEYS).filterValues { it.toDoubleOrNull() == null }

    private fun extrasOf(state: BridgeDeviceState): Map<String, String> = parsed(state.extras)

    private fun parsed(extras: String): Map<String, String> {
        if (extras.isBlank()) return emptyMap()
        return runCatching {
            Json.parseToJsonElement(extras).jsonObject.mapNotNull { (key, value) -> (value as? JsonPrimitive)?.let { key to it.content } }.toMap()
        }.getOrElse { emptyMap() }
    }

    companion object {
        /** A Zigbee device confirms within a second or two; a transition to a new level takes a few more. */
        const val DEFAULT_ECHO_WINDOW_MS = 10_000L

        /** How well, and when, the radio last heard the device: never what the device has to say. */
        private val RADIO_KEYS = setOf("linkquality", "last_seen")

        private val gate = DeviceStatePublishGate()
    }
}
