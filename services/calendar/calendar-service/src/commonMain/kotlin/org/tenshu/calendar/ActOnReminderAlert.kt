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

suspend fun CalendarService.actOnReminderAlert(tapPayload: String, actionId: String): TResult<TBoolean> =
    findOperation<ActOnReminderAlert>(ActOnReminderAlert.ID)
        .actOnReminderAlert(tapPayload, actionId)
        .asTaskInteractor<TBoolean>()
        .execute()

/**
 * A Snooze or Dismiss pressed on an alert the caller showed
 * (`calendar-reminders-fire-in-calendar.md` §5).
 *
 * True when the alert is spent and may be removed. False when the payload names no calendar
 * occurrence, and the caller leaves the alert showing.
 *
 * ⚠ Under a hold on the Calendar service the state cannot be stored and the answer is still
 * true: a notification button has nowhere to say so.
 */
interface ActOnReminderAlert : Operation {

    override val schema: OperationSchema
        get() = Schema

    fun actOnReminderAlert(tapPayload: String, actionId: String): RequestObject

    companion object {
        const val ID = "tenshu/calendar/service/actOnReminderAlert"

        val Schema = operation(
            id = ID,
            receiver = CalendarService.Schema.toType(),
            params = {
                string(id = Params.TAP_PAYLOAD)
                string(id = Params.ACTION_ID)
            },
            returnType = TBoolean.Schema.toType(),
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }

    object Params {
        const val TAP_PAYLOAD = "$ID/tapPayload"
        const val ACTION_ID = "$ID/actionId"
    }
}
