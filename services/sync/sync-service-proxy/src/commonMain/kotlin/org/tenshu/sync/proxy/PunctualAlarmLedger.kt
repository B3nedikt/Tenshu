package org.tenshu.sync.proxy

/** One punctual alarm this device asked the OS for, as the device records it. */
data class PunctualAlarm(
    val dedupKey: String,
    val opId: String,
    val triggerAtEpochMs: Long,
)

/** What to do with the recorded alarms when the OS may have dropped them. */
data class PunctualAlarmRestore(
    /** Still ahead: set again at the recorded instant. */
    val rearm: List<PunctualAlarm>,
    /** Already past: the wake was lost or is late, so the op runs now. */
    val overdue: List<PunctualAlarm>,
)

/**
 * The platform-agnostic half of restoring Android's punctual alarms.
 *
 * ⚠⚠ **Why a record exists at all.** `AlarmManager` forgets every alarm at a reboot and when the
 * app is force-stopped, and it cannot be asked what it still holds. The stored `ScheduleItem`
 * cannot stand in either: it carries a delay, not an instant. So the device writes down each alarm
 * it sets, drops the entry when the alarm fires or is cancelled, and after a boot or a process
 * start sets again whatever is still written down.
 *
 * ⚠ An entry that is already past is not set again: its op runs once, now. The op decides what a
 * late run still does (a reminder's catch-up window, a routine's `Missed`), and arming the next
 * wake is part of that run.
 */
object PunctualAlarmLedger {

    fun encode(alarm: PunctualAlarm): String = "${alarm.triggerAtEpochMs}$SEPARATOR${alarm.opId}"

    /** `null` for a value this build cannot read: the entry is ignored, never guessed at. */
    fun decode(dedupKey: String, value: String?): PunctualAlarm? {
        val parts = value?.split(SEPARATOR, limit = 2) ?: return null
        if (parts.size != 2) return null
        val triggerAt = parts[0].toLongOrNull() ?: return null
        val opId = parts[1].takeIf { it.isNotBlank() } ?: return null
        return PunctualAlarm(dedupKey = dedupKey, opId = opId, triggerAtEpochMs = triggerAt)
    }

    fun restore(recorded: Collection<PunctualAlarm>, nowEpochMs: Long): PunctualAlarmRestore {
        val (rearm, overdue) = recorded
            .sortedWith(compareBy({ it.triggerAtEpochMs }, { it.dedupKey }))
            .partition { it.triggerAtEpochMs > nowEpochMs }
        return PunctualAlarmRestore(rearm = rearm, overdue = overdue)
    }

    private const val SEPARATOR = "|"
}
