package org.tenshu.calendar

import org.tenshu.core.Operation
import org.tenshu.core.TBoolean
import org.tenshu.core.TResult
import org.tenshu.core.asTaskInteractor
import org.tenshu.core.core.findOperation
import org.tenshu.core.request.RequestObject
import org.tenshu.core.schema.OperationSchema
import org.tenshu.core.schema.operation
import org.tenshu.core.schema.string
import org.tenshu.core.schema.toType
import org.tenshu.core.trait.IoOperation
import org.tenshu.core.trait.TerminalOperation

suspend fun CalendarService.confirmReminderHandoff(revision: String): TResult<TBoolean> =
    findOperation<ConfirmReminderHandoff>(ConfirmReminderHandoff.ID)
        .confirmReminderHandoff(revision)
        .asTaskInteractor<TBoolean>()
        .execute()

/**
 * Says the caller has set its alarms for every alert of the plan with this revision and can
 * show them. Starts or renews the lease (`calendar-reminders-fire-in-calendar.md` §4.3).
 *
 * True when that revision is the one last served. False when the plan has moved on: fetch again.
 *
 * ⚠⚠ A caller confirms only what it can deliver. From the moment this returns true the proxy
 * stops showing those alerts itself.
 * ⚠ Writes no schema row, so a hold on the Calendar service does not refuse it.
 */
interface ConfirmReminderHandoff : Operation {

    override val schema: OperationSchema
        get() = Schema

    fun confirmReminderHandoff(revision: String): RequestObject

    companion object {
        const val ID = "tenshu/calendar/service/confirmReminderHandoff"

        val Schema = operation(
            id = ID,
            receiver = CalendarService.Schema.toType(),
            params = { string(id = Params.REVISION) },
            returnType = TBoolean.Schema.toType(),
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }

    object Params {
        const val REVISION = "$ID/revision"
    }
}
