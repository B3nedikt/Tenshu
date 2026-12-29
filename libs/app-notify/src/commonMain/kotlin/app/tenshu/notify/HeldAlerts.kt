package app.tenshu.notify

import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * What an app that holds scheduled alerts as its own alarms offers the code that keeps them
 * current (`calendar-reminders-fire-in-calendar.md` §4).
 *
 * ⚠ Narrower than [SchedulingNotificationPresenter], and separate from it: this is the side a
 * refresh talks to, and a test double for it needs no notion of posting.
 */
interface HeldAlerts {
    /**
     * Makes the held set equal to [alerts], except that an alert due at or before [servedAt]
     * is never cancelled ([HeldAlertRules.reconcile]).
     */
    fun replaceScheduled(alerts: List<ScheduledAlert>, servedAt: Instant)

    /** Whether an alert held now would reach the user at its time. */
    fun canDeliver(): Boolean

    /** When the lease this app posts under began, or null when it has none. */
    fun leaseStart(): Instant?

    /** Starts the lease at [at], or gives it up with null. */
    fun startLease(at: Instant?)
}

/** The decisions of a holder, apart from any platform so both can be tested as plain functions. */
object HeldAlertRules {
    /**
     * [AlertReconciler.diff], minus every cancellation of an alert due at or before [servedAt].
     *
     * ⚠⚠ The plan and this app's alarm are set for the same instant. A plan served at that
     * instant no longer contains the alert that is firing, and a refresh that ran before the
     * alarm's own receiver would cancel an alert nobody has shown yet.
     */
    fun reconcile(
        desired: List<ScheduledAlert>,
        known: Collection<ScheduledAlert>,
        servedAt: Instant,
    ): AlertDiff {
        val diff = AlertReconciler.diff(desired, known)
        val due = known.filter { it.deliverAt <= servedAt }.mapTo(mutableSetOf()) { it.id }
        return diff.copy(cancel = diff.cancel.filterNot { it in due })
    }

    /**
     * Whether the holder shows an alert due at [deliverAt] itself.
     *
     * The other side stops leaving alerts to the holder once its record of the confirmation is
     * older than [lease] at [deliverAt], or older than [alarmsLostAt]. This is the same test on
     * the holder's own record.
     *
     * ⚠ [margin] widens the lease on this side only. The holder notes its lease before it asks,
     * so its instant is the earlier of the two, and without the margin an alert due in that
     * gap at the lease's end would be left by one side and dropped by the other.
     */
    fun mayPost(
        leaseStart: Instant?,
        deliverAt: Instant,
        alarmsLostAt: Instant,
        lease: Duration,
        margin: Duration,
    ): Boolean =
        leaseStart != null &&
            leaseStart + lease + margin >= deliverAt &&
            leaseStart + margin >= alarmsLostAt

    val LEASE_MARGIN: Duration = 1.minutes
}
