package app.tenshu.calendar.data

import app.tenshu.notify.HeldAlerts
import app.tenshu.notify.ScheduledAlert
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Instant
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.sync.Mutex
import org.tenshu.calendar.PlannedReminderAlert
import org.tenshu.calendar.ReminderAlertPlan
import org.tenshu.calendar.client.calendarService
import org.tenshu.calendar.common.reminder.CalendarAlerts
import org.tenshu.calendar.confirmReminderHandoff
import org.tenshu.calendar.plannedReminderAlerts
import org.tenshu.core.Data
import org.tenshu.core.TResult
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TenshuClient

/**
 * This app's half of the reminder handoff (`calendar-reminders-fire-in-calendar.md` §4.1):
 * fetch the plan, hold it, and confirm it if this device can deliver.
 *
 * Run when the proxy signals that the plan changed, at every process start, and once a day.
 *
 * ⚠ One at a time. A request that arrives while a refresh runs does not start a second one:
 * it is remembered, and the running one goes round again when it finishes. A burst of signals
 * therefore costs at most one more fetch.
 */
class ReminderHandoffRefresh(
    private val client: TenshuClient,
    private val holder: HeldAlerts,
    private val nowEpochMs: () -> Long,
) {
    private val running = Mutex()
    private val requested = MutableStateFlow(false)

    /**
     * @return true when the last refresh this call ran ended with the plan confirmed. False
     *   when it ended unconfirmed, and when another call was already running and took the
     *   request over. The proxy shows whatever is not confirmed.
     */
    suspend fun run(): Boolean {
        requested.value = true
        var confirmed = false
        do {
            if (!running.tryLock()) return false
            try {
                while (requested.getAndUpdate { false }) confirmed = refresh()
            } catch (e: CancellationException) {
                // ⚠ The request this run took is not done, and another caller may have left
                // one behind counting on this run. It stays owed to the next call.
                requested.value = true
                throw e
            } finally {
                running.unlock()
            }
            // ⚠ Checked again after the unlock: a request that arrived between the loop's last
            // look and the unlock found the lock taken and returned, counting on this.
        } while (requested.value)
        return confirmed
    }

    private suspend fun refresh(): Boolean {
        repeat(MAX_ATTEMPTS) {
            val plan = fetch() ?: return false
            holder.replaceScheduled(
                alerts = plan.alerts.toList().map(::scheduled),
                servedAt = Instant.fromEpochMilliseconds(plan.servedAtEpochMs.get()),
            )
            if (!holder.canDeliver()) return false

            // ⚠⚠ The lease is noted before the proxy is asked, not after. Asked first, a kill
            // between the answer and the note would leave the proxy skipping alerts this app
            // then drops for want of a lease, which shows them to nobody. Noted first, the
            // worst case is the reverse: both show one.
            val before = holder.leaseStart()
            holder.startLease(Instant.fromEpochMilliseconds(nowEpochMs()))
            when (confirm(plan.revision.get())) {
                true -> return true
                // The plan moved on between the fetch and the confirmation. Nothing was
                // confirmed, so the lease goes back to what it was, and the fetch runs again.
                false -> holder.startLease(before)
                // No answer. The proxy may have recorded it, so the lease stands.
                null -> return false
            }
        }
        return false
    }

    private suspend fun fetch(): ReminderAlertPlan? =
        answerOrNull { client.calendarService.plannedReminderAlerts() }.valueOrNull()

    private suspend fun confirm(revision: String): Boolean? =
        answerOrNull { client.calendarService.confirmReminderHandoff(revision) }.valueOrNull()?.get()

    private fun scheduled(alert: PlannedReminderAlert): ScheduledAlert = CalendarAlerts.scheduledAlert(
        alertId = alert.alertId.get(),
        title = alert.title.get(),
        body = alert.body.get(),
        tapPayload = alert.tapPayload.get(),
        fireAt = Instant.fromEpochMilliseconds(alert.fireAtEpochMs.get()),
    )

    private companion object {
        /** A plan that keeps moving under the confirmation is left to the next signal. */
        const val MAX_ATTEMPTS = 3
    }
}

internal fun <T : Data> TResult<T>?.valueOrNull(): T? = (this as? TResult.Success<T>)?.value

/**
 * The proxy's answer, or null when the call failed.
 * ⚠ A cancellation is not a failed call and is passed on: swallowed, a refresh cut short by its
 * caller's time limit would carry on in a cancelled coroutine and fail every call after it.
 */
internal suspend fun <T> answerOrNull(call: suspend () -> T): T? = try {
    call()
} catch (e: CancellationException) {
    throw e
} catch (e: Throwable) {
    null
}
