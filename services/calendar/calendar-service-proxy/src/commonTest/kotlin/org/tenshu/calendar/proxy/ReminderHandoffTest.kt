package org.tenshu.calendar.proxy

import app.tenshu.notify.AppAlert
import app.tenshu.notify.NotificationPresenter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.TimeZone
import kotlinx.datetime.number
import kotlinx.datetime.toLocalDateTime
import org.tenshu.calendar.CalendarService
import org.tenshu.calendar.ReminderAlertPlan
import org.tenshu.calendar.actOnReminderAlert
import org.tenshu.calendar.common.reminder.CalendarAlerts
import org.tenshu.calendar.confirmReminderHandoff
import org.tenshu.calendar.deleteReminder
import org.tenshu.calendar.deliverDueReminders
import org.tenshu.calendar.plannedReminderAlerts
import org.tenshu.calendar.saveCalendar
import org.tenshu.calendar.saveEvent
import org.tenshu.calendar.saveReminder
import org.tenshu.calendar.test.createCalendarProxy
import org.tenshu.calendar.test.environmentFor
import org.tenshu.calendar.client.calendarService
import org.tenshu.core.Data
import org.tenshu.core.TBoolean
import org.tenshu.core.collection.list.TList
import org.tenshu.core.common.DefaultTenshuClient
import org.tenshu.core.common.TenshuEnvironment
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.request.AsyncTaskExecutor
import org.tenshu.core.common.request.LocalRequestChain
import org.tenshu.core.schema.Type
import org.tenshu.core.TResult
import org.tenshu.core.collection.list.toList
import org.tenshu.core.get

/**
 * The handoff as the proxy sees it (`calendar-reminders-fire-in-calendar.md` §4): a client
 * fetches the plan, confirms it, and from then the proxy leaves those alerts alone, under the
 * conditions that make that safe.
 *
 * The client here is the test, playing the Calendar app. ⚠ What the app does with a plan, the
 * broadcast, and Android's own view of the app are not reachable from here.
 */
class ReminderHandoffTest {

    private class RecordingPresenter : NotificationPresenter {
        val posted = mutableListOf<AppAlert>()
        override fun canPost(): Boolean = true
        override fun post(alert: AppAlert) { posted += alert }
        override fun cancel(ids: Collection<String>) = Unit
    }

    private class Holder(var able: Boolean = true, var lostAt: Instant = Instant.DISTANT_PAST) : ReminderHolderState {
        var reads = 0
        override fun canHold(): Boolean = able.also { reads++ }
        override fun alarmsLostAt(): Instant = lostAt.also { reads++ }
    }

    private class CountingSignal : ReminderPlanSignal {
        var sent = 0
        override fun planChanged() { sent++ }
    }

    private val start = 1_785_000_000_000L
    private val minute = 60_000L

    /** The standup starts at [start] and its reminder is due ten minutes before. */
    private val due = start - 10 * minute

    private var clock = start - 30 * minute
    private var zone = "Europe/Berlin"
    private val presenter = RecordingPresenter()
    private val holder = Holder()
    private val signal = CountingSignal()

    private suspend fun service(): CalendarService = environmentFor(
        createCalendarProxy(
            presenter = presenter,
            nowEpochMs = { clock },
            zoneId = { zone },
            reminderHolderState = holder,
            reminderPlanSignal = signal,
        )
    ).getService(CalendarService.ID)

    private fun startLocal(minutesFromStart: Long): String {
        val civil = Instant.fromEpochMilliseconds(start + minutesFromStart * minute)
            .toLocalDateTime(TimeZone.of("Europe/Berlin"))
        fun p(v: Int) = v.toString().padStart(2, '0')
        return "${civil.year}-${p(civil.month.number)}-${p(civil.day)}T${p(civil.hour)}:${p(civil.minute)}"
    }

    private suspend fun CalendarService.saveStandup(title: String = "Standup") {
        saveCalendar("work", "Work", 0x4285F4)
        saveEvent("standup", title, startLocal(0), endLocal = startLocal(60),
            calendarId = "work", timeZoneId = "Europe/Berlin")
        saveReminder("standup", 10)
    }

    private suspend fun CalendarService.plan(): ReminderAlertPlan {
        val result = plannedReminderAlerts()
        if (result is TResult.Failure<*>) error("plannedReminderAlerts failed: ${result.error}")
        return (result as TResult.Success<*>).value as ReminderAlertPlan
    }

    private suspend fun CalendarService.confirm(revision: String): Boolean {
        val result = confirmReminderHandoff(revision)
        if (result is TResult.Failure<*>) error("confirmReminderHandoff failed: ${result.error}")
        return ((result as TResult.Success<*>).value as TBoolean).get()
    }

    /** Fetches and confirms, as the holding app does once its alarms are set. */
    private suspend fun CalendarService.handOff() {
        assertTrue(confirm(plan().revision.get()))
    }

    // --- the device's time zone changes ---------------------------------------------------------

    /** An event with no zone of its own, at the standup's civil time. */
    private suspend fun CalendarService.saveFloatingStandup() {
        saveCalendar("work", "Work", 0x4285F4)
        saveEvent("standup", "Standup", startLocal(0), endLocal = startLocal(60), calendarId = "work")
        saveReminder("standup", 10)
    }

    @Test
    fun a_floating_events_reminder_moves_with_the_zone_and_the_holder_is_signalled() = runTest {
        val service = service()
        service.saveFloatingStandup()
        service.handOff()
        signal.sent = 0

        // London is an hour behind Berlin, so the same civil time comes an hour later.
        zone = "Europe/London"
        service.deliverDueReminders()

        assertEquals(1, signal.sent)
        assertEquals(due + 60 * minute, service.plan().alerts.toList().single().fireAtEpochMs.get())
    }

    /**
     * The holder confirmed the reminder for the old zone's instant. Once the plan has moved,
     * the proxy shows the firing at the new instant itself until the holder confirms again.
     */
    @Test
    fun after_a_zone_change_the_proxy_shows_the_reminder_the_holder_has_not_confirmed_again() = runTest {
        val service = service()
        service.saveFloatingStandup()
        service.handOff()
        zone = "Europe/London"
        service.deliverDueReminders()

        clock = due
        service.deliverDueReminders()
        assertEquals(0, presenter.posted.size)

        clock = due + 60 * minute
        service.deliverDueReminders()
        assertEquals(1, presenter.posted.size)
    }

    /** Helsinki is an hour ahead of Berlin, so the same civil time comes an hour sooner. */
    @Test
    fun a_reminder_the_change_moves_just_behind_now_is_shown() = runTest {
        val service = service()
        service.saveFloatingStandup()
        service.deliverDueReminders()

        clock = due - 58 * minute
        zone = "Europe/Helsinki"
        service.deliverDueReminders()

        assertEquals(1, presenter.posted.size)
    }

    /**
     * ⚠⚠ Pins a gap, not a wish (`calendar-reminders-fire-in-calendar.md` §12.7). The moved
     * firing is new, so this device was never waiting for it, and past the short allowance
     * only a firing it was waiting for is shown late. The event has not even started.
     */
    @Test
    fun a_reminder_the_change_moves_well_behind_now_is_shown_by_nobody() = runTest {
        val service = service()
        service.saveFloatingStandup()
        service.deliverDueReminders()

        clock = due - 30 * minute
        zone = "Europe/Helsinki"
        service.deliverDueReminders()
        clock = due
        service.deliverDueReminders()

        assertEquals(0, presenter.posted.size)
    }

    @Test
    fun an_event_with_its_own_zone_does_not_move() = runTest {
        val service = service()
        service.saveStandup()
        service.handOff()
        signal.sent = 0

        zone = "Europe/London"
        service.deliverDueReminders()

        assertEquals(0, signal.sent)
        assertEquals(due, service.plan().alerts.toList().single().fireAtEpochMs.get())
    }

    // --- the plan ----------------------------------------------------------------------------

    @Test
    fun the_plan_lists_what_is_ahead_with_the_text_to_show() = runTest {
        val service = service()
        service.saveStandup()

        val plan = service.plan()

        val alert = plan.alerts.toList().single()
        assertEquals("Standup", alert.title.get())
        assertEquals(due, alert.fireAtEpochMs.get())
        assertTrue(CalendarAlerts.parseTapPayload(alert.tapPayload.get())?.first == "standup")
        assertEquals(clock, plan.servedAtEpochMs.get())
        assertTrue(plan.revision.get().isNotEmpty())
    }

    @Test
    fun the_revision_is_stable_until_the_plan_changes() = runTest {
        val service = service()
        service.saveStandup()
        val first = service.plan().revision.get()

        assertEquals(first, service.plan().revision.get())

        service.saveStandup(title = "Stand-up")
        assertNotEquals(first, service.plan().revision.get())
    }

    // --- who shows it ------------------------------------------------------------------------

    @Test
    fun without_a_confirmation_the_proxy_shows_the_reminder() = runTest {
        val service = service()
        service.saveStandup()
        service.plan()

        clock = due
        service.deliverDueReminders()

        assertEquals(1, presenter.posted.size)
    }

    @Test
    fun a_confirmed_alert_is_left_to_the_holder() = runTest {
        val service = service()
        service.saveStandup()
        service.handOff()

        clock = due
        service.deliverDueReminders()

        assertTrue(presenter.posted.isEmpty())
    }

    @Test
    fun a_confirmation_of_another_revision_is_refused_and_changes_nothing() = runTest {
        val service = service()
        service.saveStandup()
        service.plan()

        assertFalse(service.confirm("not-the-revision"))
        assertFalse(service.confirm(""))

        clock = due
        service.deliverDueReminders()
        assertEquals(1, presenter.posted.size)
    }

    @Test
    fun a_confirmation_of_a_plan_that_has_moved_on_is_refused() = runTest {
        val service = service()
        service.saveStandup()
        val stale = service.plan().revision.get()
        service.saveStandup(title = "Stand-up")
        service.plan()

        assertFalse(service.confirm(stale))
    }

    @Test
    fun a_holder_that_can_no_longer_hold_gets_nothing_left_to_it() = runTest {
        val service = service()
        service.saveStandup()
        service.handOff()
        holder.able = false

        clock = due
        service.deliverDueReminders()

        assertEquals(1, presenter.posted.size)
    }

    @Test
    fun an_alert_whose_text_changed_since_the_confirmation_is_shown_by_the_proxy() = runTest {
        val service = service()
        service.saveStandup()
        service.handOff()
        service.saveStandup(title = "Stand-up")

        clock = due
        service.deliverDueReminders()

        assertEquals(listOf("Stand-up"), presenter.posted.map { it.title })
    }

    @Test
    fun alarms_lost_after_the_confirmation_put_the_proxy_back_in_charge() = runTest {
        val service = service()
        service.saveStandup()
        service.handOff()
        holder.lostAt = Instant.fromEpochMilliseconds(clock + minute)

        clock = due
        service.deliverDueReminders()

        assertEquals(1, presenter.posted.size)
    }

    @Test
    fun a_confirmation_older_than_the_lease_no_longer_holds() = runTest {
        val service = service()
        clock = start - 30.hours.inWholeMilliseconds
        service.saveStandup()
        service.handOff()

        clock = due
        service.deliverDueReminders()

        assertEquals(1, presenter.posted.size)
    }

    /**
     * ⚠⚠ The holder shows the alert on time, then confirms a newer plan that no longer lists
     * it. The proxy's late wake must still find it held, or it shows it a second time.
     */
    @Test
    fun an_alert_held_under_an_earlier_confirmation_stays_held_after_a_later_one() = runTest {
        val service = service()
        service.saveStandup()
        service.deliverDueReminders()
        service.handOff()

        clock = due + 2 * minute
        assertTrue(service.plan().alerts.toList().isEmpty(), "the alert is behind now")
        service.handOff()

        clock = start + 20 * minute
        service.deliverDueReminders()

        assertTrue(presenter.posted.isEmpty(), "thirty minutes late, the event still running")
    }

    /**
     * ⚠⚠ The phone was off over the reminder's time, so the holder's alarm never fired. All the
     * proxy sees afterwards is a boot later than the firing. It must show the reminder.
     */
    @Test
    fun a_reminder_that_came_due_while_the_phone_was_off_is_shown_by_the_proxy() = runTest {
        val service = service()
        service.saveStandup()
        service.deliverDueReminders()
        service.handOff()

        holder.lostAt = Instant.fromEpochMilliseconds(start + 5 * minute)
        clock = start + 10 * minute
        service.deliverDueReminders()

        assertEquals(1, presenter.posted.size, "twenty minutes late, the event still running")
    }

    /**
     * The decision is made once. After the proxy has left a firing to its holder, nothing that
     * happens to the holder or to the event's text brings the reminder back.
     */
    @Test
    fun a_firing_left_to_the_holder_stays_left_whatever_happens_afterwards() = runTest {
        val service = service()
        service.saveStandup()
        service.handOff()
        clock = due
        service.deliverDueReminders()

        holder.lostAt = Instant.fromEpochMilliseconds(due + minute)
        holder.able = false
        service.saveEvent("standup", "Stand-up", startLocal(0), endLocal = startLocal(60),
            calendarId = "work", timeZoneId = "Europe/Berlin")
        clock = start + 20 * minute
        service.deliverDueReminders()

        assertTrue(presenter.posted.isEmpty())
    }

    /**
     * ⚠⚠ The holder cancels what leaves the plan. If the reminder then comes back unchanged
     * and the holder has not fetched that plan, the earlier confirmation must not still count:
     * the holder has no alarm for it.
     */
    @Test
    fun a_held_reminder_that_left_a_confirmed_plan_and_came_back_is_shown_by_the_proxy() = runTest {
        val service = service()
        service.saveStandup()
        service.handOff()
        service.deleteReminder("standup|10")
        service.handOff()
        service.saveReminder("standup", 10)

        clock = due
        service.deliverDueReminders()

        assertEquals(1, presenter.posted.size)
    }

    /** The same, when the holder fetched the plan without it and its confirmation never came. */
    @Test
    fun a_held_reminder_that_left_a_fetched_plan_and_came_back_is_shown_by_the_proxy() = runTest {
        val service = service()
        service.saveStandup()
        service.handOff()
        service.deleteReminder("standup|10")
        service.plannedReminderAlerts()
        service.saveReminder("standup", 10)

        clock = due
        service.deliverDueReminders()

        assertEquals(1, presenter.posted.size)
    }

    @Test
    fun a_reminder_that_joined_the_plan_after_the_confirmation_is_not_held() = runTest {
        val service = service()
        service.saveStandup()
        service.handOff()
        service.saveEvent("review", "Review", startLocal(0), endLocal = startLocal(60),
            calendarId = "work", timeZoneId = "Europe/Berlin")
        service.saveReminder("review", 10)

        clock = due
        service.deliverDueReminders()

        assertEquals(listOf("Review"), presenter.posted.map { it.title })
    }

    @Test
    fun with_nothing_confirmed_the_holder_is_read_once_a_run_however_much_is_due() = runTest {
        val service = service()
        service.saveCalendar("work", "Work", 0x4285F4)
        repeat(5) { i ->
            service.saveEvent("e$i", "Event $i", startLocal(0), endLocal = startLocal(60),
                calendarId = "work", timeZoneId = "Europe/Berlin")
            service.saveReminder("e$i", 10)
        }
        clock = due
        holder.reads = 0

        service.deliverDueReminders()

        assertEquals(5, presenter.posted.size)
        assertEquals(1, holder.reads, "the signal's one question, and none per reminder")
    }

    // --- over the wire -----------------------------------------------------------------------

    /**
     * ⚠ Every other test here calls the proxy in-process. This one serialises the request and
     * the answer the way a Binder frame does, which is what proves the plan and the alerts
     * nested in it are registered to cross it.
     */
    @Test
    fun the_plan_and_a_confirmation_cross_the_wire() = runTest {
        val proxy = createCalendarProxy(
            presenter = presenter,
            nowEpochMs = { clock },
            zoneId = { "Europe/Berlin" },
            reminderHolderState = holder,
            reminderPlanSignal = signal,
        )
        environmentFor(proxy).getService<CalendarService>(CalendarService.ID).saveStandup()
        val remote = serializingClientOf(proxy).calendarService

        val plan = remote.plan()

        val alert = plan.alerts.toList().single()
        assertEquals("Standup", alert.title.get())
        assertEquals(due, alert.fireAtEpochMs.get())
        assertTrue(remote.confirm(plan.revision.get()))
        val spent = remote.actOnReminderAlert(alert.tapPayload.get(), CalendarAlerts.ACTION_DISMISS)
        assertTrue(((spent as TResult.Success<*>).value as TBoolean).get())
    }

    private fun serializingClientOf(testProxy: TestProxy): DefaultTenshuClient {
        val wireExecutor = object : AsyncTaskExecutor {
            override fun execute(task: TList<Data>): TResult<Data> = error("wire test executes async only")

            override suspend fun executeAsync(task: TList<Data>): TResult<Data> {
                val requestBytes = testProxy.serializer.serialize(
                    task,
                    isTopLevel = true,
                    expectedType = Type.create(baseSchema = TList.Schema),
                )
                val responseBytes = testProxy.handleRequest(requestBytes)
                return testProxy.parser.parse(
                    data = responseBytes,
                    expectedType = Type.create(baseSchema = TResult.Schema),
                )
            }
        }
        return DefaultTenshuClient(
            TenshuEnvironment(
                taskExecutor = wireExecutor,
                schemaRegistry = testProxy.schemaRegistry,
                tContext = testProxy.tContext,
                requestChainFactory = { ctx -> LocalRequestChain(wireExecutor, ctx) },
            )
        )
    }

    // --- the signal --------------------------------------------------------------------------

    @Test
    fun the_signal_is_sent_on_every_run_until_the_holder_has_confirmed_the_plan() = runTest {
        val service = service()
        service.saveStandup()

        service.deliverDueReminders()
        service.deliverDueReminders()
        assertEquals(2, signal.sent, "sent again while the holder is behind")

        service.handOff()
        service.deliverDueReminders()
        assertEquals(2, signal.sent, "nothing to tell a holder that is current")

        service.saveStandup(title = "Stand-up")
        service.deliverDueReminders()
        assertEquals(3, signal.sent, "the plan changed")
    }

    @Test
    fun no_signal_is_sent_to_a_holder_that_cannot_hold() = runTest {
        holder.able = false
        val service = service()
        service.saveStandup()

        service.deliverDueReminders()

        assertEquals(0, signal.sent)
    }

    // --- the buttons -------------------------------------------------------------------------

    @Test
    fun a_dismiss_from_the_holder_is_written_and_the_reminder_does_not_come_back() = runTest {
        holder.able = false
        val service = service()
        service.saveStandup()
        val payload = service.plan().alerts.toList().single().tapPayload.get()

        val result = service.actOnReminderAlert(payload, CalendarAlerts.ACTION_DISMISS)

        assertTrue(((result as TResult.Success<*>).value as TBoolean).get())
        clock = due
        service.deliverDueReminders()
        assertTrue(presenter.posted.isEmpty(), "a dismissed reminder is not planned")
    }

    @Test
    fun an_action_on_a_payload_that_is_not_a_calendar_occurrence_is_not_spent() = runTest {
        val service = service()

        val result = service.actOnReminderAlert("routines/run/7", CalendarAlerts.ACTION_DISMISS)

        assertFalse(((result as TResult.Success<*>).value as TBoolean).get())
    }
}
