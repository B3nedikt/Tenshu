package org.tenshu.calendar.common.ics

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The calendar the App Store review notes link (`store/calendar/review/notes.txt`), for both
 * "Subscribe to a calendar" and the .ics import: it is how a reviewer reaches the subscribed
 * calendar and the import the listing shows, so it has to read whole.
 */
class HostedSampleCalendarTest {

    @Test
    fun theHostedSampleReadsAsEightYearlyAllDayEvents() {
        val file = File("../../../web/apex/public/samples/tenshu-calendar-sample-holidays.ics")
        assertTrue(file.exists(), "missing ${file.absolutePath}")

        val calendar = IcsImport.read(file.readText())

        assertEquals("Sample holidays", calendar.name)
        assertEquals(0, calendar.skipped)
        assertEquals(8, calendar.events.size)
        assertTrue(calendar.events.all { it.allDay })
        assertTrue(calendar.events.all { it.recurrenceRule.contains("FREQ=YEARLY") })
    }
}
