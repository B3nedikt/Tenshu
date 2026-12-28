package org.tenshu.calendar

import org.tenshu.core.Operation
import org.tenshu.core.TResult
import org.tenshu.core.asTaskInteractor
import org.tenshu.core.core.findOperation
import org.tenshu.core.request.RequestObject
import org.tenshu.core.schema.OperationSchema
import org.tenshu.core.schema.operation
import org.tenshu.core.schema.toType
import org.tenshu.core.trait.IoOperation
import org.tenshu.core.trait.TerminalOperation

suspend fun CalendarService.plannedReminderAlerts(): TResult<ReminderAlertPlan> =
    findOperation<PlannedReminderAlerts>(PlannedReminderAlerts.ID)
        .plannedReminderAlerts()
        .asTaskInteractor<ReminderAlertPlan>()
        .execute()

/**
 * The alerts due after now over the plan's horizon, at most `ReminderPlanner.DEFAULT_LIMIT`, for
 * an app that holds them on this device (`calendar-reminders-fire-in-calendar.md` §4.1).
 *
 * ⚠ Not `HeadlessSafe` and not `Punctual`: nothing schedules it, a client calls it.
 */
interface PlannedReminderAlerts : Operation {

    override val schema: OperationSchema
        get() = Schema

    fun plannedReminderAlerts(): RequestObject

    companion object {
        const val ID = "tenshu/calendar/service/plannedReminderAlerts"

        val Schema = operation(
            id = ID,
            receiver = CalendarService.Schema.toType(),
            returnType = ReminderAlertPlan.Schema.toType(),
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }
}
