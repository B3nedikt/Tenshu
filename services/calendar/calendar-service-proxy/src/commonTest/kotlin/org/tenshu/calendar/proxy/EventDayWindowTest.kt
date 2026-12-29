package org.tenshu.calendar.proxy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import org.tenshu.calendar.CalendarService
import org.tenshu.calendar.Event
import org.tenshu.calendar.EventDays
import org.tenshu.calendar.endDay
import org.tenshu.calendar.eventId
import org.tenshu.calendar.oneOff
import org.tenshu.calendar.saveCalendar
import org.tenshu.calendar.saveEvent
import org.tenshu.calendar.startDay
import org.tenshu.calendar.test.createCalendarProxy
import org.tenshu.calendar.test.environmentFor
import org.tenshu.core.TResult
import org.tenshu.core.collection.list.fields
import org.tenshu.core.collection.list.filter
import org.tenshu.core.collection.list.getAll
import org.tenshu.core.collection.list.select
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TestProxy
import org.tenshu.core.equalTo
import org.tenshu.core.get
import org.tenshu.core.inRange

/**
 * The calendar window as a store read (`timeline-home-load-performance.md` §12): `Event.StartDay`,
 * `Event.EndDay` and `Event.OneOff` resolve per row inside the predicates, so a window ships only
 * the one-off events whose days overlap it, plus every series.
 *
 * ⚠ Through the real chain and the proxy's resolver, not [EventDays] alone: the property ids, the
 * client `roFactory` and the proxy implementation must all line up for a predicate to resolve, and
 * a miss shows up only here (as "Could not resolve property reference", or as zero rows).
 */
class EventDayWindowTest {

    private suspend fun service(p: TestProxy): CalendarService =
        environmentFor(p).getService(CalendarService.ID)

    private fun day(iso: String): Long = LocalDate.parse(iso).toEpochDays().toLong()

    private suspend fun CalendarService.seed() {
        saveCalendar("work", "Work", 0)
        saveEvent("before", "Before", "2026-12-01T10:00", "2026-12-01T11:00", calendarId = "work")
        saveEvent("inside", "Inside", "2026-12-15T10:00", "2026-12-15T11:00", calendarId = "work")
        saveEvent("after", "After", "2026-12-30T10:00", "2026-12-30T11:00", calendarId = "work")
        // Starts before the window and ends inside it: a start-only filter would drop it.
        saveEvent("long", "Long", "2026-12-05", "2026-12-16", calendarId = "work", allDay = true)
        // A series stores its FIRST occurrence, years before any window.
        saveEvent("weekly", "Weekly", "2024-01-01T09:00", "2024-01-01T09:30", calendarId = "work", recurrenceRule = "FREQ=WEEKLY")
    }

    private suspend fun CalendarService.window(fromIso: String, toIso: String): List<String> =
        events
            .filter<Event> { oneOff equalTo true }
            .filter<Event> { startDay.inRange(Long.MIN_VALUE, day(toIso) + 1) }
            .filter<Event> { endDay.inRange(day(fromIso) - 1, Long.MAX_VALUE) }
            .select { fields(Event.Field.EVENT_ID) }
            .getAll()
            .let { (it as? TResult.Success)?.value?.toList() }.orEmpty()
            .map { it.eventId.get() }.sorted()

    private suspend fun CalendarService.series(): List<String> =
        events
            .filter<Event> { oneOff equalTo false }
            .select { fields(Event.Field.EVENT_ID) }
            .getAll()
            .let { (it as? TResult.Success)?.value?.toList() }.orEmpty()
            .map { it.eventId.get() }.sorted()

    @Test
    fun aWindowServesTheOneOffEventsOverlappingIt() = runTest {
        val p = createCalendarProxy(coroutineScope = backgroundScope)
        val s = service(p)
        s.seed()

        assertEquals(listOf("inside", "long"), s.window("2026-12-14", "2026-12-20"))
    }

    @Test
    fun theWindowsEdgesAreInclusiveDays() = runTest {
        val p = createCalendarProxy(coroutineScope = backgroundScope)
        val s = service(p)
        s.seed()

        // "long" ends on the 16th and "after" starts on the 30th: both edges are whole days, and
        // the end reaches one day back ("inside", on the 15th), as the repository's read does.
        assertEquals(listOf("inside", "long"), s.window("2026-12-16", "2026-12-16"))
        assertEquals(listOf("long"), s.window("2026-12-17", "2026-12-17"))
        assertEquals(listOf("after"), s.window("2026-12-30", "2026-12-31"))
    }

    @Test
    fun everySeriesIsReadWhateverItsFirstDay() = runTest {
        val p = createCalendarProxy(coroutineScope = backgroundScope)
        val s = service(p)
        s.seed()

        assertEquals(listOf("weekly"), s.series())
        assertEquals(emptyList(), s.window("2024-01-01", "2024-01-31"))
    }

    @Test
    fun anUnparseableRowIsInEveryWindowSoTheClientStillDecides() {
        assertEquals(EventDays.UNKNOWN_START, EventDays.startDay("not a date"))
        assertEquals(EventDays.UNKNOWN_END, EventDays.endDay("not a date", "2026-12-15T10:00"))
        // An end before its start is clamped to the start day, never earlier.
        assertEquals(day("2026-12-15"), EventDays.endDay("2026-12-15T10:00", "2026-12-14T10:00"))
        assertEquals(day("2026-12-15"), EventDays.endDay("2026-12-15T10:00", ""))
    }
}
