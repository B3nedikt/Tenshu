package org.tenshu.calendar.common.reminder

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

class ReminderAlertPlansTest {

    private val fireAt = Instant.fromEpochMilliseconds(1_785_000_000_000L)

    private fun due(
        eventId: String = "standup",
        title: String = "Standup",
        body: String = "Room A",
        fireAt: Instant = this.fireAt,
    ) = DueReminder(
        key = ReminderPlanner.keyFor("$eventId|15", "2026-08-03T09:00"),
        eventId = eventId,
        recurrenceId = "2026-08-03T09:00",
        reminderId = "$eventId|15",
        calendarId = "work",
        fireAt = fireAt,
        occurrenceStart = fireAt + 15.minutes,
        occurrenceEnd = fireAt + 75.minutes,
        title = title,
        body = body,
        redacted = false,
        snoozed = false,
    )

    // --- names -------------------------------------------------------------------------------

    @Test
    fun the_fingerprint_follows_everything_that_is_shown() {
        val base = ReminderAlertPlans.fingerprint(due())

        assertEquals(base, ReminderAlertPlans.fingerprint(due()))
        assertNotEquals(base, ReminderAlertPlans.fingerprint(due(title = "Stand-up")))
        assertNotEquals(base, ReminderAlertPlans.fingerprint(due(body = "Room B")))
        assertNotEquals(base, ReminderAlertPlans.fingerprint(due(fireAt = fireAt + 1.minutes)))
    }

    @Test
    fun text_moved_between_title_and_body_is_a_different_fingerprint() {
        assertNotEquals(
            ReminderAlertPlans.fingerprint(due(title = "ab", body = "c")),
            ReminderAlertPlans.fingerprint(due(title = "a", body = "bc")),
        )
    }

    @Test
    fun the_delivery_key_ignores_text_and_follows_the_instant() {
        assertEquals(ReminderAlertPlans.deliveryKey(due()), ReminderAlertPlans.deliveryKey(due(title = "Renamed")))
        assertNotEquals(
            ReminderAlertPlans.deliveryKey(due()),
            ReminderAlertPlans.deliveryKey(due(fireAt = fireAt + 10.minutes)),
        )
    }

    @Test
    fun an_unchanged_plan_keeps_its_revision_in_any_order() {
        val a = due("a")
        val b = due("b")

        assertEquals(ReminderAlertPlans.revisionOf(listOf(a, b)), ReminderAlertPlans.revisionOf(listOf(b, a)))
    }

    @Test
    fun any_change_to_the_plan_changes_its_revision() {
        val a = due("a")
        val b = due("b")
        val revision = ReminderAlertPlans.revisionOf(listOf(a, b))

        assertNotEquals(revision, ReminderAlertPlans.revisionOf(listOf(a)))
        assertNotEquals(revision, ReminderAlertPlans.revisionOf(listOf(a, due("b", title = "Renamed"))))
        assertNotEquals(revision, ReminderAlertPlans.revisionOf(emptyList()))
    }

    // --- held --------------------------------------------------------------------------------

    private val fingerprint = "f1"
    private val longAgo = Instant.DISTANT_PAST

    private fun held(confirmedBeforeFiring: kotlin.time.Duration, fingerprint: String = this.fingerprint) =
        HeldAlert(fingerprint, confirmedAt = fireAt - confirmedBeforeFiring)

    @Test
    fun a_firing_confirmed_within_the_lease_is_held() {
        assertTrue(ReminderAlertPlans.isHeld(fingerprint, held(2.hours), fireAt, alarmsLostAt = longAgo))
    }

    @Test
    fun nothing_confirmed_is_not_held() {
        assertFalse(ReminderAlertPlans.isHeld(fingerprint, held = null, fireAt = fireAt, alarmsLostAt = longAgo))
    }

    @Test
    fun a_holder_with_other_content_does_not_hold_this_firing() {
        assertFalse(
            ReminderAlertPlans.isHeld(fingerprint, held(2.hours, fingerprint = "old"), fireAt, alarmsLostAt = longAgo)
        )
    }

    @Test
    fun a_confirmation_older_than_the_lease_at_the_firing_does_not_hold() {
        assertTrue(ReminderAlertPlans.isHeld(fingerprint, held(ReminderAlertPlans.LEASE), fireAt, longAgo))
        assertFalse(
            ReminderAlertPlans.isHeld(fingerprint, held(ReminderAlertPlans.LEASE + 1.minutes), fireAt, longAgo)
        )
    }

    @Test
    fun alarms_lost_after_the_confirmation_and_before_the_firing_do_not_hold() {
        assertFalse(
            ReminderAlertPlans.isHeld(fingerprint, held(2.hours), fireAt, alarmsLostAt = fireAt - 1.hours)
        )
    }

    /**
     * ⚠⚠ A phone that was off over the firing booted after it. The holder's alarm never fired,
     * so this must not read as "the alarm was live when it came due".
     */
    @Test
    fun alarms_lost_after_the_firing_do_not_hold_either() {
        assertFalse(
            ReminderAlertPlans.isHeld(fingerprint, held(2.hours), fireAt, alarmsLostAt = fireAt + 1.hours)
        )
    }

    @Test
    fun a_confirmation_after_the_loss_holds_again() {
        assertTrue(
            ReminderAlertPlans.isHeld(fingerprint, held(1.hours), fireAt, alarmsLostAt = fireAt - 2.hours)
        )
    }
}
