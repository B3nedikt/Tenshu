package app.tenshu.calendar.data

import app.tenshu.notify.AppAlert
import app.tenshu.notify.HeldAlerts
import app.tenshu.notify.NotificationPresenter
import app.tenshu.notify.ScheduledAlert
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.TimeZone
import kotlinx.datetime.number
import kotlinx.datetime.toLocalDateTime
import org.tenshu.calendar.CalendarService
import org.tenshu.calendar.common.reminder.CalendarAlerts
import org.tenshu.calendar.deliverDueReminders
import org.tenshu.calendar.proxy.ReminderHolderState
import org.tenshu.calendar.proxy.ReminderPlanSignal
import org.tenshu.calendar.saveCalendar
import org.tenshu.calendar.saveEvent
import org.tenshu.calendar.saveReminder
import org.tenshu.calendar.test.asTenshuClient
import org.tenshu.calendar.test.createCalendarProxy
import org.tenshu.calendar.test.environmentFor
import org.tenshu.core.common.TestProxy

/**
 * The app's half of the handoff against a real proxy: what the app holds after a refresh, and
 * what the proxy then does when the reminder comes due.
 *
 * ⚠ The holder is a double. Alarms, the record and the notification are
 * `AndroidHeldAlertPresenterTest`'s.
 */
class ReminderHandoffRefreshTest {
    private class Posted : NotificationPresenter {
        val alerts = mutableListOf<AppAlert>()
        override fun canPost(): Boolean = true
        override fun post(alert: AppAlert) { alerts += alert }
        override fun cancel(ids: Collection<String>) = Unit
    }

    private class Holds(var able: Boolean = true) : HeldAlerts {
        var held: List<ScheduledAlert> = emptyList()
        var servedAt: Instant? = null
        var lease: Instant? = null

        override fun replaceScheduled(alerts: List<ScheduledAlert>, servedAt: Instant) {
            held = alerts
            this.servedAt = servedAt
        }
        override fun canDeliver(): Boolean = able
        override fun leaseStart(): Instant? = lease
        override fun startLease(at: Instant?) { lease = at }
    }

    private object CanHold : ReminderHolderState {
        override fun canHold(): Boolean = true
        override fun alarmsLostAt(): Instant = Instant.DISTANT_PAST
    }

    private val start = 1_785_000_000_000L
    private val minute = 60_000L
    private val due = start - 10 * minute
    private var clock = start - 30 * minute
    private val posted = Posted()
    private val holds = Holds()

    private fun proxy(): TestProxy = createCalendarProxy(
        presenter = posted,
        nowEpochMs = { clock },
        zoneId = { "Europe/Berlin" },
        reminderHolderState = CanHold,
        reminderPlanSignal = ReminderPlanSignal { },
    )

    private suspend fun service(proxy: TestProxy): CalendarService =
        environmentFor(proxy).getService(CalendarService.ID)

    private fun refresh(proxy: TestProxy) =
        ReminderHandoffRefresh(proxy.asTenshuClient(), holds, nowEpochMs = { clock })

    private fun local(minutesFromStart: Long): String {
        val civil = Instant.fromEpochMilliseconds(start + minutesFromStart * minute)
            .toLocalDateTime(TimeZone.of("Europe/Berlin"))
        fun p(v: Int) = v.toString().padStart(2, '0')
        return "${civil.year}-${p(civil.month.number)}-${p(civil.day)}T${p(civil.hour)}:${p(civil.minute)}"
    }

    private suspend fun CalendarService.saveStandup(title: String = "Standup") {
        saveCalendar("work", "Work", 0x4285F4)
        saveEvent("standup", title, local(0), endLocal = local(60), calendarId = "work", timeZoneId = "Europe/Berlin")
        saveReminder("standup", 10)
    }

    @Test
    fun a_refresh_holds_the_plan_as_the_alert_the_proxy_would_have_shown() = runTest {
        val proxy = proxy()
        service(proxy).saveStandup()

        assertTrue(refresh(proxy).run())

        val held = holds.held.single()
        assertEquals("Standup", held.alert.title)
        assertEquals(Instant.fromEpochMilliseconds(due), held.deliverAt)
        assertEquals(CalendarAlerts.Channel, held.alert.channel)
        assertEquals(CalendarAlerts.ACTIONS, held.alert.actions)
        assertEquals("standup", CalendarAlerts.parseTapPayload(held.alert.tapPayload)?.first)
        assertEquals(Instant.fromEpochMilliseconds(clock), holds.servedAt)
    }

    @Test
    fun once_confirmed_the_proxy_leaves_the_reminder_to_this_app() = runTest {
        val proxy = proxy()
        val service = service(proxy)
        service.saveStandup()

        assertTrue(refresh(proxy).run())
        clock = due
        service.deliverDueReminders()

        assertTrue(posted.alerts.isEmpty())
        assertEquals(Instant.fromEpochMilliseconds(start - 30 * minute), holds.lease)
    }

    @Test
    fun an_app_that_cannot_deliver_holds_the_plan_and_confirms_nothing() = runTest {
        val proxy = proxy()
        val service = service(proxy)
        service.saveStandup()
        holds.able = false

        assertFalse(refresh(proxy).run())
        clock = due
        service.deliverDueReminders()

        assertEquals(1, holds.held.size)
        assertNull(holds.lease)
        assertEquals(listOf("Standup"), posted.alerts.map { it.title })
    }

    @Test
    fun a_refresh_after_an_edit_holds_the_new_text_and_the_proxy_still_leaves_it() = runTest {
        val proxy = proxy()
        val service = service(proxy)
        service.saveStandup()
        val refresh = refresh(proxy)
        assertTrue(refresh.run())

        service.saveStandup(title = "Stand-up, moved")
        assertTrue(refresh.run())

        assertEquals("Stand-up, moved", holds.held.single().alert.title)
        clock = due
        service.deliverDueReminders()
        assertTrue(posted.alerts.isEmpty())
    }

    /** Held, edited, and not refreshed: the proxy shows the new text, whatever this app holds. */
    @Test
    fun an_edit_this_app_has_not_fetched_is_shown_by_the_proxy() = runTest {
        val proxy = proxy()
        val service = service(proxy)
        service.saveStandup()
        assertTrue(refresh(proxy).run())

        service.saveStandup(title = "Stand-up, moved")
        clock = due
        service.deliverDueReminders()

        assertEquals(listOf("Stand-up, moved"), posted.alerts.map { it.title })
    }

    @Test
    fun with_no_reminders_the_refresh_still_confirms_the_empty_plan() = runTest {
        val proxy = proxy()
        service(proxy).saveCalendar("work", "Work", 0x4285F4)

        assertTrue(refresh(proxy).run())

        assertTrue(holds.held.isEmpty())
    }

    // --- the buttons -------------------------------------------------------------------------

    @Test
    fun dismiss_is_written_by_the_proxy_and_the_reminder_does_not_come_back() = runTest {
        val proxy = proxy()
        val service = service(proxy)
        service.saveStandup()
        refresh(proxy).run()
        val payload = holds.held.single().alert.tapPayload

        assertTrue(RemoteReminderActionHandler(proxy.asTenshuClient()).handle(payload, CalendarAlerts.ACTION_DISMISS))

        holds.able = false
        refresh(proxy).run()
        assertTrue(holds.held.isEmpty())
    }

    @Test
    fun a_payload_that_is_not_a_reminders_is_not_claimed() = runTest {
        val handler = RemoteReminderActionHandler(proxy().asTenshuClient())

        assertFalse(handler.handle("drive/file/abc", CalendarAlerts.ACTION_DISMISS))
    }
}
