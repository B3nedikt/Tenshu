package org.tenshu.calendar.common.reminder

import app.tenshu.notify.HeldAlertRules
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * The two halves of the handoff decide separately who shows a reminder: the proxy by
 * [ReminderAlertPlans.isHeld], the holding app by [HeldAlertRules.mayPost].
 *
 * ⚠⚠ The one thing that must never happen is the proxy leaving a reminder that the app then
 * drops. So wherever the proxy would leave it, the app must post it. The reverse (both show
 * it) is allowed.
 */
class HandoffRulesAgreeTest {
    private val t0 = Instant.fromEpochMilliseconds(1_785_000_000_000L)
    private val lease = ReminderAlertPlans.LEASE

    private val offsets: List<Duration> = listOf(
        (-30).hours, (-27).hours, -lease - 1.minutes, -lease - 30.seconds, -lease, -lease + 30.seconds,
        (-25).hours, (-2).hours, (-1).minutes, (-1).seconds, Duration.ZERO, 1.seconds, 1.minutes, 2.hours,
    )

    @Test
    fun whenever_the_proxy_leaves_a_reminder_the_app_posts_it() {
        var left = 0
        // The app notes its lease, then asks; the proxy records the confirmation up to a
        // minute later. Past that the app's margin no longer covers the gap.
        for (callTook in listOf(Duration.ZERO, 80.milliseconds, 8.seconds, 59.seconds)) {
            for (fireOffset in offsets) for (lostOffset in offsets) {
                val leaseStart = t0
                val confirmedAt = t0 + callTook
                // Measured from the proxy's instant, so the lease's far edge is covered.
                val fireAt = confirmedAt - fireOffset
                val lostAt = confirmedAt + lostOffset
                val proxyLeaves = ReminderAlertPlans.isHeld(
                    fingerprint = "f",
                    held = HeldAlert("f", confirmedAt),
                    fireAt = fireAt,
                    alarmsLostAt = lostAt,
                )
                if (!proxyLeaves) continue
                left++
                assertTrue(
                    HeldAlertRules.mayPost(leaseStart, fireAt, lostAt, lease, margin = HeldAlertRules.LEASE_MARGIN),
                    "left by the proxy and dropped by the app: call=$callTook fire=${-fireOffset} lost=$lostOffset",
                )
            }
        }
        assertTrue(left > 50, "the grid must reach the case it is about, reached $left")
    }
}
