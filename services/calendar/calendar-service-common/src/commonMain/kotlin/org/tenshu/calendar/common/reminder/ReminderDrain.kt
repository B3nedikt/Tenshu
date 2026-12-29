package org.tenshu.calendar.common.reminder

import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * What to do at a wake-up: what to show, what is too late to show, and when to
 * wake next.
 *
 * ⚠ [missed] is reported rather than discarded so a caller can record it. A
 * reminder that did not fire is a fact the user may need — silently dropping it
 * makes an OS that throttled us indistinguishable from one that did not.
 */
data class ReminderDrain(
    val deliver: List<DueReminder>,
    val missed: List<DueReminder>,
    /** When to arm the next wake; `null` when there is nothing left to wait for. */
    val nextWakeAt: Instant?,
)

/**
 * The wake-up decision for calendar reminders (`calendar-app.md` §4.1).
 *
 * ⭐⭐ **Pure, because the thing above it cannot be tested at all.** `AlarmManager`
 * firing, a notification appearing, an OS deciding to throttle us — none of that
 * is reachable from a unit test. What *is* reachable is every decision made in
 * the moment we wake, and that is all of it: this is the whole of what the
 * `Punctual` op does, minus the two effects.
 *
 * ## ⚠⚠ How late is too late
 *
 * `routines-engine.md` RE-D6 fires if late by ≤ 15 minutes and records `Missed`
 * otherwise. Calendar asks a different question: **is the occurrence over?** A
 * reminder for a meeting that is still running tells the user something they
 * can act on. One for a meeting that has ended tells them what they missed, and
 * teaches them to distrust the ones that arrive on time.
 *
 * So a late reminder is shown while its occurrence has not ended, and for
 * [DEFAULT_CATCH_UP] after its own time in any case, which covers an event with
 * no length. ⚠ A fixed allowance alone does not work on Android: an inexact
 * alarm may be delivered ten minutes or more after its time, and every reminder
 * that happened to would be dropped (`calendar-reminders-fire-in-calendar.md` §4.5).
 *
 * ⚠⚠ A wide allowance needs [drain]'s `settled`: without it every wake inside
 * the allowance shows the same reminder again.
 */
object ReminderDrainCalculator {

    /**
     * How late a reminder may always be shown, whether or not its occurrence is over.
     *
     * ⚠ Measured from the reminder's own [DueReminder.fireAt], not from the
     * event's start: "15 minutes before" fired 4 minutes late is still 11
     * minutes of warning, which is the thing the user asked for.
     */
    val DEFAULT_CATCH_UP: Duration = 5.minutes

    /**
     * How far back a wake looks for reminders it has not shown.
     *
     * ⚠ A bound on the *search*, not a second allowance: a reminder older than this is not
     * planned at all, so it is not shown even while a days-long occurrence is still running.
     * A day covers a phone that was off overnight without replaying a week on the way back.
     */
    val LATE_LOOKBACK: Duration = 24.hours

    /**
     * How long a wake may be put off while any reminder exists.
     *
     * ⚠ Shorter than the plan's horizon, or a reminder could come due between two plans.
     */
    val REPLAN_EVERY: Duration = 24.hours

    /**
     * When to wake next: at the next reminder, and never further off than [replanEvery] while
     * any reminder exists.
     *
     * ⚠ A plan sees a bounded stretch ahead. A reminder beyond it arms nothing, and with no wake
     * armed nothing plans again until a calendar row changes, so on a quiet calendar it would
     * never be armed at all. Waking on a schedule closes that.
     * ⚠ `null` with no reminders at all: saving the first one is a calendar change, and that
     * plans.
     */
    fun wakeAt(
        nextDue: Instant?,
        now: Instant,
        anyReminders: Boolean,
        replanEvery: Duration = REPLAN_EVERY,
    ): Instant? {
        if (!anyReminders) return null
        val replan = now + replanEvery
        return if (nextDue == null || nextDue > replan) replan else nextDue
    }

    /**
     * Splits [planned] at [now].
     *
     * @param planned everything `ReminderPlanner` produced, in any order. ⚠ It
     *   must cover **both sides of [now]** — anything already due *and* the
     *   upcoming ones — because the same call decides what to show and when to
     *   come back. A caller that planned only the future would deliver nothing
     *   and re-arm forever.
     * @param settled whether a reminder that is due needs nothing more: it was shown already,
     *   or something else is responsible for it. A settled reminder is neither delivered nor
     *   missed. ⚠ Not asked about a future one.
     */
    fun drain(
        planned: List<DueReminder>,
        now: Instant,
        catchUpWindow: Duration = DEFAULT_CATCH_UP,
        settled: (DueReminder) -> Boolean,
    ): ReminderDrain {
        val deliver = mutableListOf<DueReminder>()
        val missed = mutableListOf<DueReminder>()
        var nextWakeAt: Instant? = null

        planned.forEach { due ->
            when {
                // ⚠ Strictly after `now` is a *future* reminder, and the wake is
                // what will deliver it. Folding "due exactly now" into the
                // future would arm a zero-delay alarm and wake again immediately.
                due.fireAt > now ->
                    if (nextWakeAt == null || due.fireAt < nextWakeAt!!) nextWakeAt = due.fireAt

                settled(due) -> Unit

                now - due.fireAt <= catchUpWindow || now < due.occurrenceEnd -> deliver += due

                else -> missed += due
            }
        }

        return ReminderDrain(
            // ⚠ Sorted so a burst arrives in the order the events do, and so the
            // result is deterministic for a test and readable in a log.
            deliver = deliver.sortedWith(compareBy({ it.fireAt }, { it.key })),
            missed = missed.sortedWith(compareBy({ it.fireAt }, { it.key })),
            nextWakeAt = nextWakeAt,
        )
    }
}
