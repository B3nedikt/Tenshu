package org.tenshu.calendar.proxy

import kotlin.time.Instant

/**
 * Tells the app that holds alerts on this device that the plan changed and it should fetch
 * (`calendar-reminders-fire-in-calendar.md` §4.1).
 *
 * ⚠ Level-triggered by its caller: sent on every run while the holder is behind, so one that
 * is lost is repaired by the next.
 */
fun interface ReminderPlanSignal {
    fun planChanged()
}

/** For a platform where no other app holds alerts. */
object NoReminderPlanSignal : ReminderPlanSignal {
    override fun planChanged() = Unit
}

/** What the proxy can see, from outside, of the app that holds alerts on this device. */
interface ReminderHolderState {

    /** False when the holder is absent, is not the first-party app, or is in the OS's stopped state. */
    fun canHold(): Boolean

    /**
     * The last instant the OS may have dropped the holder's alarms: the device's boot, or the
     * holder's last update, whichever is later.
     */
    fun alarmsLostAt(): Instant
}

/** For a platform where no other app holds alerts: nothing is ever left to one. */
object NoReminderHolder : ReminderHolderState {
    override fun canHold(): Boolean = false
    override fun alarmsLostAt(): Instant = Instant.DISTANT_PAST
}
