package org.tenshu.calendar.proxy.impl

import kotlin.time.Instant
import org.tenshu.calendar.ActOnReminderAlert
import org.tenshu.calendar.ConfirmReminderHandoff
import org.tenshu.calendar.PlannedReminderAlert
import org.tenshu.calendar.ReminderAlertPlan
import org.tenshu.calendar.common.reminder.CalendarAlerts
import org.tenshu.calendar.common.reminder.DueReminder
import org.tenshu.calendar.common.reminder.ReminderAlertPlans
import org.tenshu.calendar.common.reminder.ReminderDrainCalculator
import org.tenshu.calendar.common.reminder.ServedAlert
import org.tenshu.calendar.proxy.ReminderDeliveryLedger
import org.tenshu.core.Data
import org.tenshu.core.TString
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.get
import org.tenshu.core.toTBoolean

/** The firings ahead of [now] that a holder is offered: the same set a pre-arming presenter gets. */
internal fun SessionContext.forwardReminders(now: Instant, zoneId: String): List<DueReminder> =
    planReminders(from = now, until = now + REMINDER_PLAN_HORIZON, zoneId = zoneId)
        .filter { it.fireAt > now }

/** What the ledger remembers of a firing that is served. */
internal fun servedAlert(due: DueReminder): ServedAlert = ServedAlert(
    deliveryKey = ReminderAlertPlans.deliveryKey(due),
    fingerprint = ReminderAlertPlans.fingerprint(due),
    fireAt = due.fireAt,
    keepUntil = reminderRecordKeptUntil(due),
)

/** The last moment a later run could still plan this firing as late. */
internal fun reminderRecordKeptUntil(due: DueReminder): Instant =
    due.fireAt + ReminderDrainCalculator.LATE_LOOKBACK + ReminderDrainCalculator.DEFAULT_CATCH_UP

/**
 * Serves the plan and remembers it, so the confirmation that follows names a plan the ledger
 * knows.
 *
 * ⚠ Planned at the moment of the call, not read from the last `DeliverDueReminders` run: a row
 * may have changed since, and that run's debounce may not have fired yet.
 */
internal class PlannedReminderAlertsImplementation(
    private val ledger: ReminderDeliveryLedger,
    private val nowEpochMs: () -> Long,
    private val zoneId: () -> String,
) : AsyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val now = Instant.fromEpochMilliseconds(nowEpochMs())
        val forward = sessionContext.forwardReminders(now, zoneId())
        val revision = ReminderAlertPlans.revisionOf(forward)
        ledger.served(revision, forward.map(::servedAlert), now)

        val context = sessionContext.context
        return ReminderAlertPlan.create(
            context = context,
            revision = revision,
            servedAtEpochMs = now.toEpochMilliseconds(),
            alerts = forward.map { due ->
                val scheduled = CalendarAlerts.scheduledAlert(due)
                PlannedReminderAlert.create(
                    context = context,
                    alertId = scheduled.id,
                    title = scheduled.alert.title,
                    body = scheduled.alert.body,
                    tapPayload = scheduled.alert.tapPayload,
                    fireAtEpochMs = scheduled.deliverAt.toEpochMilliseconds(),
                )
            },
        ) as T
    }
}

/**
 * Records the holder's confirmation.
 *
 * ⚠ Who called is not checked. Nothing restricts which installed first-party app may call an
 * op, and a confirmation from one that shows nothing would silence these reminders for a lease.
 */
internal class ConfirmReminderHandoffImplementation(
    private val ledger: ReminderDeliveryLedger,
    private val nowEpochMs: () -> Long,
) : AsyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val revision = (params?.get(ConfirmReminderHandoff.Params.REVISION) as? TString)?.get().orEmpty()
        val confirmed = revision.isNotEmpty() &&
            ledger.confirm(revision, Instant.fromEpochMilliseconds(nowEpochMs()))
        return confirmed.toTBoolean(sessionContext.context) as T
    }
}

/**
 * A Snooze or Dismiss from an alert another app showed: the same handler the proxy's own
 * notification buttons reach, so "every reminder on the occurrence" stays in one place.
 */
internal class ActOnReminderAlertImplementation(
    private val nowEpochMs: () -> Long,
) : AsyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val tapPayload = (params?.get(ActOnReminderAlert.Params.TAP_PAYLOAD) as? TString)?.get().orEmpty()
        val actionId = (params?.get(ActOnReminderAlert.Params.ACTION_ID) as? TString)?.get().orEmpty()
        val spent = ReminderActionHandler(sessionContext, implementationFactory, nowEpochMs)
            .handle(tapPayload, actionId)
        return spent.toTBoolean(sessionContext.context) as T
    }
}
