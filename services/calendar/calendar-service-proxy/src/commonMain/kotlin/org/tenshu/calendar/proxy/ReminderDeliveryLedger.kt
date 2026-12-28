package org.tenshu.calendar.proxy

import kotlin.time.Instant
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import org.tenshu.calendar.common.reminder.HeldAlert
import org.tenshu.calendar.common.reminder.ServedAlert

/**
 * What this device knows about each reminder firing: that it was coming, and that it was shown
 * (`calendar-reminders-fire-in-calendar.md` §4.4).
 *
 * `DeliverDueReminders` runs on every calendar change as well as at each reminder's time, and a
 * late reminder stays worth showing for as long as its occurrence runs. Two things follow.
 *
 * **Shown.** Without a record, a reminder inside that allowance is shown again on every run,
 * including one the user swiped away.
 *
 * **Expected.** A firing whose time has passed is either one this device was waiting for and
 * missed, or one that only now came to exist with its time already behind it: a reminder added
 * to a running event, an event moved, a calendar synced in. Only the first is a late reminder.
 * A run records the firings it sees ahead of it, and a late one counts only if it was recorded.
 *
 * **Held.** On Android the Calendar app may hold alerts and show them itself. It fetches a plan,
 * sets its alarms, and confirms the plan's revision. From then the proxy leaves those firings
 * to it, under the conditions of `ReminderAlertPlans.isHeld`.
 *
 * Device-local, never synced: what was shown on this phone says nothing about another.
 *
 * ⚠ Only read where the presenter posts for itself. A `SchedulingNotificationPresenter` hands the
 * schedule to the OS, which shows each alert once by its id.
 *
 * ⚠ Implementations are called from whichever thread runs the op, possibly two at once, and must
 * be safe for that.
 */
interface ReminderDeliveryLedger {

    /**
     * Records firings seen ahead of [now], each with the instant its entry may be dropped at.
     * One already recorded is left as it is.
     */
    fun expect(keepUntilByDeliveryKey: Map<String, Instant>, now: Instant)

    /** True when [deliveryKey] was recorded by [expect] and has not expired. */
    fun wasExpected(deliveryKey: String, now: Instant): Boolean

    /**
     * True when [deliveryKey] was taken by [claim] and has not expired: it was shown here, or
     * left to the app that holds it.
     */
    fun wasPosted(deliveryKey: String, now: Instant): Boolean

    /**
     * Takes [deliveryKey], to post it or to leave it to its holder. True for exactly one
     * caller; false when it was taken already. The entry may be dropped once [keepUntil] has passed.
     *
     * ⚠ One step, so two runs at the same moment cannot both show the firing.
     */
    fun claim(deliveryKey: String, keepUntil: Instant, now: Instant): Boolean

    /**
     * Remembers the plan a fetch was just served, or would be served now. It replaces the one
     * remembered before.
     *
     * ⚠⚠ A held firing that is **still ahead** and not in [alerts] is dropped here, and a
     * confirmation of another plan no longer counts as current. The holder cancels what
     * leaves the plan as soon as it has fetched it, confirmed or not. Were the firing to come
     * back unchanged, the old entry would have this side leave it to a holder with no alarm.
     * ⚠ Here and not at [confirm]: the confirmation may never arrive. A fetch whose answer is
     * lost errs the other way, and both show it.
     */
    fun served(revision: String, alerts: List<ServedAlert>, now: Instant)

    /**
     * The holder confirmed [revision]. True when that is the plan last [served]: each of its
     * alerts is then held, stamped with [now]. False when the plan has moved on, and nothing
     * changes.
     *
     * ⚠⚠ A firing an earlier confirmation held, **and that is already due**, stays until its
     * own expiry. The holder shows alert *x* on time, then confirms a newer plan without *x*:
     * a late wake must still find *x* held, or it shows it a second time.
     * ⚠⚠ A firing of this plan that is **already due and was not held before** does not become
     * held. The holder's alarm for it fired before this confirmation, outside any lease, and
     * the holder dropped it.
     */
    fun confirm(revision: String, now: Instant): Boolean

    /** What the holder confirmed for [deliveryKey], or null when nothing current. */
    fun held(deliveryKey: String, now: Instant): HeldAlert?

    /** The revision last confirmed, or null. Compared with the current one to decide a signal. */
    fun confirmedRevision(): String?
}

/**
 * A ledger that lasts as long as the process.
 *
 * For a host with nothing to persist to, and for tests. ⚠ On a host whose process is restarted
 * while reminders are due (Android), it forgets what was shown: bind a persisted one there.
 */
class InMemoryReminderDeliveryLedger : ReminderDeliveryLedger {
    private val lock = reentrantLock()
    private val expected = mutableMapOf<String, Instant>()
    private val posted = mutableMapOf<String, Instant>()
    private val held = mutableMapOf<String, Pair<HeldAlert, ServedAlert>>()
    private var servedRevision: String? = null
    private var servedAlerts: List<ServedAlert> = emptyList()
    private var confirmed: String? = null

    override fun expect(keepUntilByDeliveryKey: Map<String, Instant>, now: Instant): Unit = lock.withLock {
        expected.entries.removeAll { it.value < now }
        keepUntilByDeliveryKey.forEach { (key, keepUntil) -> if (key !in expected) expected[key] = keepUntil }
    }

    override fun wasExpected(deliveryKey: String, now: Instant): Boolean = lock.withLock {
        expected[deliveryKey]?.let { it >= now } ?: false
    }

    override fun wasPosted(deliveryKey: String, now: Instant): Boolean = lock.withLock {
        posted[deliveryKey]?.let { it >= now } ?: false
    }

    override fun claim(deliveryKey: String, keepUntil: Instant, now: Instant): Boolean = lock.withLock {
        posted.entries.removeAll { it.value < now }
        if (deliveryKey in posted) return@withLock false
        posted[deliveryKey] = keepUntil
        true
    }

    override fun served(revision: String, alerts: List<ServedAlert>, now: Instant): Unit = lock.withLock {
        servedRevision = revision
        servedAlerts = alerts
        val inPlan = alerts.mapTo(mutableSetOf()) { it.deliveryKey }
        held.entries.removeAll { (key, entry) -> entry.second.fireAt > now && key !in inPlan }
        if (confirmed != revision) confirmed = null
    }

    override fun confirm(revision: String, now: Instant): Boolean = lock.withLock {
        if (revision != servedRevision) return@withLock false
        held.entries.removeAll { it.value.second.keepUntil < now }
        servedAlerts.forEach {
            if (it.fireAt <= now && it.deliveryKey !in held) return@forEach
            held[it.deliveryKey] = HeldAlert(it.fingerprint, confirmedAt = now) to it
        }
        confirmed = revision
        true
    }

    override fun held(deliveryKey: String, now: Instant): HeldAlert? = lock.withLock {
        held[deliveryKey]?.takeIf { it.second.keepUntil >= now }?.first
    }

    override fun confirmedRevision(): String? = lock.withLock { confirmed }
}
