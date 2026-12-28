package org.tenshu.calendar.common.reminder

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * The wake-up decision (`calendar-app.md` §4.1).
 *
 * ⭐ Everything the `Punctual` op decides, minus the two effects it cannot be
 * tested with — an alarm firing and a notification appearing.
 */
class ReminderDrainCalculatorTest {

    private val now = Instant.fromEpochMilliseconds(1_785_000_000_000L)

    private fun at(minutesFromNow: Int): Instant = now + minutesFromNow.minutes

    /** A reminder at the start of an event with no length, unless [endsMinutesFromNow] says otherwise. */
    private fun due(id: String, minutesFromNow: Int, endsMinutesFromNow: Int = minutesFromNow) = DueReminder(
        key = id,
        eventId = "e-$id",
        recurrenceId = "r-$id",
        reminderId = "rem-$id",
        calendarId = "work",
        fireAt = at(minutesFromNow),
        occurrenceStart = at(minutesFromNow),
        occurrenceEnd = at(endsMinutesFromNow),
        title = "Standup",
        body = "",
        redacted = false,
        snoozed = false,
    )

    private fun drain(
        planned: List<DueReminder>,
        now: Instant,
        catchUpWindow: Duration = ReminderDrainCalculator.DEFAULT_CATCH_UP,
        settled: (DueReminder) -> Boolean = { false },
    ) = ReminderDrainCalculator.drain(planned, now, catchUpWindow, settled)

    @Test
    fun nothing_planned_is_nothing_to_do() {
        val drain = drain(emptyList(), now)

        assertTrue(drain.deliver.isEmpty())
        assertTrue(drain.missed.isEmpty())
        assertNull(drain.nextWakeAt)
    }

    @Test
    fun a_reminder_due_right_now_is_delivered() {
        val drain = drain(listOf(due("a", 0)), now)

        assertEquals(listOf("a"), drain.deliver.map { it.key })
        assertNull(drain.nextWakeAt, "nothing is left to wait for")
    }

    @Test
    fun a_future_reminder_is_not_delivered_but_sets_the_wake() {
        val drain = drain(listOf(due("a", 30)), now)

        assertTrue(drain.deliver.isEmpty())
        assertEquals(at(30), drain.nextWakeAt)
    }

    /**
     * ⚠⚠ **The next wake is the EARLIEST**, not the first in the list. Arming for
     * a later one would let every reminder before it pass unnoticed — and the
     * planner sorts by fire time, so a bug here hides behind sorted input.
     */
    @Test
    fun the_next_wake_is_the_earliest_upcoming_reminder() {
        val drain = drain(
            listOf(due("late", 120), due("soon", 10), due("mid", 60)),
            now,
        )

        assertEquals(at(10), drain.nextWakeAt)
    }

    // --- the catch-up window -------------------------------------------------

    /**
     * ⭐ RE-D6's three-way answer, with Calendar's tighter constant: a reminder
     * that is a little late still gives real warning, so it fires.
     */
    @Test
    fun a_slightly_late_reminder_still_fires() {
        val drain = drain(listOf(due("a", -4)), now)

        assertEquals(listOf("a"), drain.deliver.map { it.key })
        assertTrue(drain.missed.isEmpty())
    }

    /**
     * ⚠⚠ …and a very late one does **not**. A reminder for something that
     * started twelve minutes ago is worse than useless: it reports a thing you
     * have already missed, and teaches you to distrust the ones that arrive on
     * time.
     */
    @Test
    fun a_reminder_past_the_catch_up_window_is_recorded_as_missed_not_fired() {
        val drain = drain(listOf(due("a", -12)), now)

        assertTrue(drain.deliver.isEmpty())
        assertEquals(listOf("a"), drain.missed.map { it.key })
    }

    /** ⚠ The boundary is inclusive — exactly at the window is still worth firing. */
    @Test
    fun the_catch_up_boundary_is_inclusive() {
        val drain = drain(
            listOf(due("a", -5)),
            now,
            catchUpWindow = 5.minutes,
        )

        assertEquals(listOf("a"), drain.deliver.map { it.key })
    }

    @Test
    fun the_window_is_configurable() {
        val planned = listOf(due("a", -12))

        assertTrue(drain(planned, now, 5.minutes).deliver.isEmpty())
        assertEquals(1, drain(planned, now, 20.minutes).deliver.size)
    }

    /** ⚠ A missed reminder must not also set the wake — it is in the past. */
    @Test
    fun missed_reminders_do_not_arm_a_wake() {
        val drain = drain(listOf(due("a", -60), due("b", -90)), now)

        assertEquals(2, drain.missed.size)
        assertNull(drain.nextWakeAt)
    }

    // --- the three-way split -------------------------------------------------

    /**
     * ⚠⚠ **One pass answers all three questions**, and it has to: planning only
     * the future would deliver nothing and re-arm forever, while planning only
     * the past would never wake again.
     */
    @Test
    fun one_pass_splits_missed_due_and_upcoming() {
        val drain = drain(
            listOf(due("stale", -60), due("late", -2), due("nownow", 0), due("soon", 20)),
            now,
        )

        assertEquals(listOf("late", "nownow"), drain.deliver.map { it.key })
        assertEquals(listOf("stale"), drain.missed.map { it.key })
        assertEquals(at(20), drain.nextWakeAt)
    }

    /** ⚠ Deterministic output: a burst arrives in the order the events do. */
    @Test
    fun deliveries_come_back_soonest_first() {
        val drain = drain(
            listOf(due("b", -1), due("a", -3), due("c", 0)),
            now,
        )

        assertEquals(listOf("a", "b", "c"), drain.deliver.map { it.key })
    }

    // --- late, and whether the occurrence is over ------------------------------

    @Test
    fun a_reminder_far_past_its_time_is_delivered_while_its_occurrence_is_running() {
        val drain = drain(listOf(due("a", minutesFromNow = -45, endsMinutesFromNow = 15)), now)

        assertEquals(listOf("a"), drain.deliver.map { it.key })
        assertTrue(drain.missed.isEmpty())
    }

    @Test
    fun a_late_reminder_for_an_occurrence_that_has_ended_is_missed() {
        val drain = drain(listOf(due("a", minutesFromNow = -45, endsMinutesFromNow = -6)), now)

        assertTrue(drain.deliver.isEmpty())
        assertEquals(listOf("a"), drain.missed.map { it.key })
    }

    @Test
    fun an_occurrence_ending_this_instant_is_over() {
        val drain = drain(listOf(due("a", minutesFromNow = -45, endsMinutesFromNow = 0)), now)

        assertEquals(listOf("a"), drain.missed.map { it.key })
    }

    @Test
    fun the_catch_up_still_applies_after_the_occurrence_ended() {
        val drain = drain(listOf(due("a", minutesFromNow = -3, endsMinutesFromNow = -1)), now)

        assertEquals(listOf("a"), drain.deliver.map { it.key })
    }

    // --- settled ---------------------------------------------------------------

    @Test
    fun a_settled_reminder_is_neither_delivered_nor_missed() {
        val drain = drain(
            listOf(due("shown", -2), due("fresh", -1), due("old", -60)),
            now,
            settled = { it.key == "shown" || it.key == "old" },
        )

        assertEquals(listOf("fresh"), drain.deliver.map { it.key })
        assertTrue(drain.missed.isEmpty())
    }

    @Test
    fun a_future_reminder_is_never_asked_whether_it_is_settled() {
        val asked = mutableListOf<String>()
        val drain = drain(
            listOf(due("soon", 10), due("due", 0)),
            now,
            settled = { asked += it.key; false },
        )

        assertEquals(listOf("due"), asked)
        assertEquals(at(10), drain.nextWakeAt)
    }

    // --- the next wake -----------------------------------------------------------

    @Test
    fun the_wake_is_the_next_reminder_when_it_is_within_a_day() {
        assertEquals(at(90), ReminderDrainCalculator.wakeAt(at(90), now, anyReminders = true))
    }

    @Test
    fun a_reminder_further_off_than_a_day_still_wakes_within_the_day() {
        val wake = ReminderDrainCalculator.wakeAt(at(3 * 24 * 60), now, anyReminders = true)

        assertEquals(now + ReminderDrainCalculator.REPLAN_EVERY, wake)
    }

    @Test
    fun reminders_with_none_in_the_plan_still_wake_within_the_day() {
        val wake = ReminderDrainCalculator.wakeAt(nextDue = null, now = now, anyReminders = true)

        assertEquals(now + ReminderDrainCalculator.REPLAN_EVERY, wake)
    }

    @Test
    fun no_reminders_at_all_arm_nothing() {
        assertNull(ReminderDrainCalculator.wakeAt(nextDue = null, now = now, anyReminders = false))
    }
}
