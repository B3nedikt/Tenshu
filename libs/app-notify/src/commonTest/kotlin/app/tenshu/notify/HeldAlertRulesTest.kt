package app.tenshu.notify

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class HeldAlertRulesTest {
    private val channel = AlertChannel("reminders", "Reminders", AlertImportance.HIGH)
    private val now = Instant.fromEpochMilliseconds(1_785_000_000_000L)
    private val lease = 26.hours
    private val longAgo = Instant.DISTANT_PAST

    private fun mayPost(leaseStart: Instant?, deliverAt: Instant, alarmsLostAt: Instant, lease: Duration) =
        HeldAlertRules.mayPost(leaseStart, deliverAt, alarmsLostAt, lease, margin = HeldAlertRules.LEASE_MARGIN)

    private fun alert(id: String, at: Instant, title: String = id) =
        ScheduledAlert(AppAlert(id = id, channel = channel, title = title), deliverAt = at)

    // --- reconcile ---------------------------------------------------------------------------

    @Test
    fun an_alert_that_left_the_plan_is_cancelled_while_it_is_still_ahead() {
        val diff = HeldAlertRules.reconcile(
            desired = emptyList(),
            known = listOf(alert("a", now + 10.minutes)),
            servedAt = now,
        )
        assertEquals(listOf("a"), diff.cancel)
    }

    /**
     * ⚠⚠ The plan served at an alert's own instant no longer contains it. Cancelling it there
     * would take away an alert whose alarm is firing and that nobody has shown.
     */
    @Test
    fun an_alert_due_at_or_before_the_serve_time_is_never_cancelled() {
        val diff = HeldAlertRules.reconcile(
            desired = emptyList(),
            known = listOf(alert("due", now), alert("earlier", now - 1.minutes), alert("ahead", now + 1.seconds)),
            servedAt = now,
        )
        assertEquals(listOf("ahead"), diff.cancel)
    }

    @Test
    fun a_changed_alert_is_set_again_and_an_unchanged_one_is_left() {
        val same = alert("same", now + 10.minutes)
        val diff = HeldAlertRules.reconcile(
            desired = listOf(same, alert("moved", now + 30.minutes), alert("renamed", now + 5.minutes, title = "New")),
            known = listOf(same, alert("moved", now + 20.minutes), alert("renamed", now + 5.minutes, title = "Old")),
            servedAt = now,
        )
        assertEquals(listOf("moved", "renamed"), diff.schedule.map { it.id })
        assertTrue(diff.cancel.isEmpty())
    }

    // --- the lease ---------------------------------------------------------------------------

    @Test
    fun with_no_lease_nothing_is_posted() {
        assertFalse(mayPost(leaseStart = null, deliverAt = now, alarmsLostAt = longAgo, lease = lease))
    }

    @Test
    fun an_alert_inside_the_lease_is_posted() {
        assertTrue(mayPost(now - 2.hours, now, longAgo, lease))
    }

    @Test
    fun an_alert_past_the_lease_is_not() {
        assertFalse(mayPost(now - lease - 2.minutes, now, longAgo, lease))
    }

    /** The other side's record of the confirmation is the later one, by the length of the call. */
    @Test
    fun the_margin_covers_the_gap_between_this_sides_note_and_the_other_sides() {
        assertTrue(mayPost(now - lease - 30.seconds, now, longAgo, lease))
    }

    @Test
    fun a_lease_from_before_the_alarms_were_lost_posts_nothing() {
        assertFalse(mayPost(now - 2.hours, now, alarmsLostAt = now - 1.hours, lease = lease))
    }

    /** A boot time is worked out from two clocks and moves by milliseconds between readings. */
    @Test
    fun a_lease_begun_just_as_the_process_started_still_counts() {
        assertTrue(mayPost(now - 10.minutes, now, alarmsLostAt = now - 10.minutes + 2.seconds, lease = lease))
    }
}
