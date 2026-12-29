package org.tenshu.calendar.proxy.impl

import app.tenshu.notify.NotificationPresenter
import app.tenshu.notify.SchedulingNotificationPresenter
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant
import org.tenshu.calendar.proxy.ReminderDeliveryLedger
import org.tenshu.calendar.proxy.ReminderHolderState
import org.tenshu.calendar.proxy.ReminderPlanSignal
import org.tenshu.calendar.common.reminder.CalendarAlerts
import org.tenshu.calendar.common.reminder.DueReminder
import org.tenshu.calendar.common.reminder.ReminderAlertPlans
import org.tenshu.calendar.common.reminder.ReminderDrainCalculator
import org.tenshu.core.Data
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.proxy.executor.SyncOperationImplementation

/**
 * The wake-up: show what is due, arm the next one (CA-5c).
 *
 * ⚠⚠ **Both halves, every time, and they are not independent.** Delivering
 * without re-arming means exactly one reminder ever fires; re-arming without
 * delivering means none do. That is why `ReminderDrainCalculator` answers both
 * questions from one pass rather than being called twice with two windows.
 *
 * ⚠ Two plans, one behind now and one ahead. Behind, by
 * [ReminderDrainCalculator.LATE_LOOKBACK], so a wake the OS delivered late, or a
 * phone that was off, still finds what it has not shown. Ahead by a week, far
 * enough to find a next wake, near enough that a re-plan on every calendar edit
 * stays cheap. ⚠ Planned separately because the planner keeps the earliest
 * `limit` reminders: in one plan a busy day behind now would push the next wake
 * out of the result.
 *
 * ⚠⚠ What was shown, and what was coming, is recorded in [ledger], because this
 * op also runs on every calendar change. Without the first, each run inside the
 * late allowance shows the same reminder again. Without the second, adding a
 * reminder to a running event shows it at once
 * (`calendar-reminders-fire-in-calendar.md` §4.4).
 */
internal class DeliverDueRemindersImplementation(
    private val presenter: NotificationPresenter,
    private val ledger: ReminderDeliveryLedger,
    private val holder: ReminderHolderState,
    private val signal: ReminderPlanSignal,
    private val nowEpochMs: () -> Long,
    private val zoneId: () -> String,
    private val catchUpWindow: Duration = ReminderDrainCalculator.DEFAULT_CATCH_UP,
) : SyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val now = Instant.fromEpochMilliseconds(nowEpochMs())
        val upcoming = sessionContext.forwardReminders(now, zoneId())

        // ⚠⚠ **On a platform that pre-arms, hand over the whole forward set and
        // stop there** (`calendar-app.md` §4.6). Once the OS holds a trigger the
        // reminder fires whether or not this process is alive, so an alarm of our
        // own would be a second, worse copy of a schedule the OS already has —
        // and the two would drift the moment one of them was throttled.
        if (presenter is SchedulingNotificationPresenter) {
            presenter.replaceScheduled(upcoming.map(CalendarAlerts::scheduledAlert))
            return null as T
        }

        // ⚠⚠ No limit behind now. The planner keeps the *earliest* `limit`, and behind now the
        // earliest are the ones least worth having: with a limit, a busy day would fill it with
        // reminders shown hours ago and cut off the one that is due this minute.
        val behind = sessionContext.planReminders(
            from = now - ReminderDrainCalculator.LATE_LOOKBACK,
            until = now,
            zoneId = zoneId(),
            limit = Int.MAX_VALUE,
        )
        // Read at most once a run, and only if some firing is held at all.
        val holderNow = HolderNow(holder)
        val drain = ReminderDrainCalculator.drain(
            planned = behind + upcoming,
            now = now,
            catchUpWindow = catchUpWindow,
            settled = { due ->
                val key = ReminderAlertPlans.deliveryKey(due)
                // ⚠ Past the short allowance, only a firing this device was waiting for is a
                // late reminder. One that came to exist with its time already behind it (added
                // to a running event, moved, synced in) is not.
                ledger.wasPosted(key, now) ||
                    leaveToHolder(due, key, now, holderNow) ||
                    (now - due.fireAt > catchUpWindow && !ledger.wasExpected(key, now))
            },
        )

        // ⚠ Posting first, arming second. A crash between them loses one alert;
        // the other order would lose the whole future schedule, and the next
        // calendar edit re-arms anyway.
        // ⚠ Nothing is claimed when the presenter cannot post: a reminder that could not be
        // shown because notifications are off stays due, and is shown if they come back in time.
        // ⚠ Claimed before it is posted, so two runs at one moment show it once.
        if (presenter.canPost()) {
            drain.deliver.forEach { due ->
                if (ledger.claim(ReminderAlertPlans.deliveryKey(due), reminderRecordKeptUntil(due), now)) {
                    presenter.post(CalendarAlerts.scheduledAlert(due).alert)
                }
            }
        }
        ledger.expect(upcoming.associate { ReminderAlertPlans.deliveryKey(it) to reminderRecordKeptUntil(it) }, now)

        // What a fetch would be served now, and a signal while the holder has confirmed something
        // else. ⚠ On every run while the two differ, not once per change: a signal that is lost
        // is repaired by the next run.
        val revision = ReminderAlertPlans.revisionOf(upcoming)
        ledger.served(revision, upcoming.map(::servedAlert), now)
        if (ledger.confirmedRevision() != revision && holderNow.canHold) signal.planChanged()

        ReminderArmer(sessionContext, implementationFactory, nowEpochMs)(
            ReminderDrainCalculator.wakeAt(
                nextDue = drain.nextWakeAt,
                now = now,
                anyReminders = sessionContext.allReminders().isNotEmpty(),
            )?.toEpochMilliseconds()
        )
        return null as T
    }

    /**
     * Leaves this firing to the app that holds alerts on this device, when it is answerable
     * for it (`calendar-reminders-fire-in-calendar.md` §4.3), and remembers having done so.
     *
     * ⚠⚠ Remembered by claiming the firing, as if it had been posted here. The decision is
     * made once, at the first run after the firing came due, with what is true then. A later
     * run must not make it again: by then the holder may have been stopped, updated or
     * rebooted, or the event's text edited, none of which un-shows what it showed.
     * ⚠ The ledger is asked first. With nothing confirmed, the holder is never read.
     */
    private fun leaveToHolder(due: DueReminder, deliveryKey: String, now: Instant, holderNow: HolderNow): Boolean {
        val held = ledger.held(deliveryKey, now) ?: return false
        val left = holderNow.canHold && ReminderAlertPlans.isHeld(
            fingerprint = ReminderAlertPlans.fingerprint(due),
            held = held,
            fireAt = due.fireAt,
            alarmsLostAt = holderNow.alarmsLostAt,
        )
        if (left) ledger.claim(deliveryKey, reminderRecordKeptUntil(due), now)
        return left
    }

    /** The holder as it is during one run. Each answer is read when first needed, and once. */
    private class HolderNow(holder: ReminderHolderState) {
        val canHold: Boolean by lazy { holder.canHold() }
        val alarmsLostAt: Instant by lazy { holder.alarmsLostAt() }
    }
}

/**
 * ⚠ A week, and longer than `ReminderDrainCalculator.REPLAN_EVERY`.
 * Long enough that "there is nothing to wake for" is almost
 * always true rather than an artefact of a short horizon, short enough
 * that re-planning on every calendar edit does not walk a year of
 * recurrences.
 */
internal val REMINDER_PLAN_HORIZON = 7.days
