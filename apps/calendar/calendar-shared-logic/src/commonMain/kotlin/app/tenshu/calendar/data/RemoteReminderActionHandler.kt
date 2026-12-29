package app.tenshu.calendar.data

import app.tenshu.notify.AlertActionHandler
import org.tenshu.calendar.actOnReminderAlert
import org.tenshu.calendar.client.calendarService
import org.tenshu.calendar.common.reminder.CalendarAlerts
import org.tenshu.core.common.TenshuClient

/**
 * Snooze and Dismiss on a reminder this app posted itself.
 *
 * This app is not the proxy and cannot write the reminder's state, so the press goes to the
 * proxy as one op, which runs the same handler its own notifications use. The rule for what a
 * press means stays in one place.
 *
 * ⚠ False when the proxy did not answer, as well as when the payload is not a reminder's. The
 * notification then stays, which is right: a press that wrote nothing must not look done.
 */
class RemoteReminderActionHandler(
    private val client: TenshuClient,
) : AlertActionHandler {
    override suspend fun handle(tapPayload: String, actionId: String): Boolean {
        if (CalendarAlerts.parseTapPayload(tapPayload) == null) return false
        return answerOrNull { client.calendarService.actOnReminderAlert(tapPayload, actionId) }
            .valueOrNull()
            ?.get() == true
    }
}
