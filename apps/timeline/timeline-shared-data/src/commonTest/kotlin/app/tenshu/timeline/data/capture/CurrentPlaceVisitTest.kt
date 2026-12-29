package app.tenshu.timeline.data.capture

import kotlin.math.roundToLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * §41: a stay opened because the user asked is one row, and the platform's own report of that stay
 * lands on it instead of beside it.
 */
class CurrentPlaceVisitTest {

    private val t0 = 1_800_000_000_000L
    private val lat = 481_400_000L
    private val lng = 115_800_000L
    private val minute = 60_000L

    private fun north(m: Double): Long = lat + (m / 0.011132).roundToLong()

    private fun fix(northM: Double = 0.0, atMs: Long = t0, accuracyM: Int = 12) =
        CapturedFix(latE7 = north(northM), lngE7 = lng, timestampMs = atMs, accuracyM = accuracyM)

    private fun visit(northM: Double, arrivalMs: Long, departureMs: Long) =
        CapturedVisit(latE7 = north(northM), lngE7 = lng, arrivalMs = arrivalMs, departureMs = departureMs, accuracyM = 30)

    private class MemoryJournal : OpenMoveJournal {
        var path: List<CapturedFix> = emptyList()
        override fun read() = path
        override fun checkpoint(path: List<CapturedFix>) { this.path = path }
        override fun clear() { path = emptyList() }
    }

    private val journal = MemoryJournal()
    private fun tracker() = CurrentPlaceVisit(journal = journal)

    /** The id the write path derives, so "same row" is asserted on what the store keys by. */
    private fun rowOf(v: CapturedVisit) = VisitDetector.capturedVisitsToTimeline(listOf(v)).moments.single().momentId

    @Test
    fun askingOpensAVisitWhereTheDeviceIsAtTheMomentOfAsking() {
        // A fix iOS had cached from a minute earlier: the arrival is still the asking.
        val opened = tracker().begin(fix(atMs = t0 - minute), nowMs = t0).single()

        assertEquals(t0, opened.arrivalMs)
        assertEquals(t0, opened.departureMs, "nothing has reported a departure yet")
        assertEquals(lat, opened.latE7)
        assertEquals(OngoingVisit(lat, lng, t0), tracker().ongoing, "and it is the live row, in a later process too")
    }

    @Test
    fun askingAgainAtTheSamePlaceWritesTheSameRowAgain() {
        // The journal is written before the row: a first write that never landed leaves an open
        // stay with no row, and asking again is the only thing that can put it there.
        val opened = tracker().begin(fix(), nowMs = t0).single()

        val again = tracker().begin(fix(northM = 20.0), nowMs = t0 + 10 * minute).single()

        assertEquals(opened.arrivalMs, again.arrivalMs, "the same (place, arrival): the same row")
        assertEquals(opened.latE7, again.latE7)
        assertEquals(opened.lngE7, again.lngE7)
        assertEquals(t0 + 10 * minute, again.departureMs)
        assertEquals(t0, tracker().ongoing?.arrivalMs)
    }

    @Test
    fun thePlatformsReportOfTheSameStayLandsOnTheOpenedRow() {
        val opened = tracker().begin(fix(), nowMs = t0).single()

        // iOS reports the stay after the user left: its own centroid, and an arrival from before
        // capture was on.
        val written = tracker().onPlatformVisit(
            visit(northM = 40.0, arrivalMs = t0 - 90 * minute, departureMs = t0 + 45 * minute),
            arrivalKnown = true,
            ongoing = false,
        ).single()

        assertEquals(rowOf(opened), rowOf(written), "one stay, one row")
        assertEquals(45 * minute, written.durationMs, "with the reported departure")
        assertNull(tracker().ongoing)
        assertTrue(journal.path.isEmpty(), "the stay is closed")
    }

    @Test
    fun aReportWithNoArrivalLandsOnTheOpenedRowToo() {
        val opened = tracker().begin(fix(), nowMs = t0).single()

        // Monitoring began mid-stay: the capture stands the arrival in at `departure - minDwell`,
        // hours after the stay was opened.
        val written = tracker().onPlatformVisit(
            visit(northM = 0.0, arrivalMs = t0 + 175 * minute, departureMs = t0 + 180 * minute),
            arrivalKnown = false,
            ongoing = false,
        ).single()

        assertEquals(rowOf(opened), rowOf(written))
        assertEquals(180 * minute, written.durationMs)
    }

    @Test
    fun anArrivalReportKeepsTheStayOpen() {
        tracker().begin(fix(), nowMs = t0)

        val written = tracker().onPlatformVisit(
            visit(northM = 10.0, arrivalMs = t0 - 5 * minute, departureMs = t0 + 5 * minute),
            arrivalKnown = true,
            ongoing = true,
        ).single()

        assertEquals(t0, written.arrivalMs)
        assertEquals(t0, tracker().ongoing?.arrivalMs)
    }

    @Test
    fun aFixElsewhereEndsTheLiveRowAndTheLaterReportStillClosesTheStay() {
        val opened = tracker().begin(fix(), nowMs = t0).single()

        assertFalse(tracker().onFix(fix(northM = 30.0, atMs = t0 + 10 * minute)), "still inside the place")
        assertTrue(tracker().onFix(fix(northM = 600.0, atMs = t0 + 20 * minute)))
        assertFalse(tracker().onFix(fix(northM = 1200.0, atMs = t0 + 22 * minute)), "said once")
        assertNull(tracker().ongoing)

        val written = tracker().onPlatformVisit(
            visit(northM = 0.0, arrivalMs = t0 - minute, departureMs = t0 + 14 * minute),
            arrivalKnown = true,
            ongoing = false,
        ).single()
        assertEquals(rowOf(opened), rowOf(written))
        assertEquals(14 * minute, written.durationMs, "the platform's departure, not the far fix's time")
    }

    @Test
    fun aVisitSomewhereElseClosesTheOpenedStayAndIsWrittenAsItCame() {
        val opened = tracker().begin(fix(), nowMs = t0).single()
        tracker().onFix(fix(northM = 900.0, atMs = t0 + 30 * minute))
        val elsewhere = visit(northM = 2000.0, arrivalMs = t0 + 40 * minute, departureMs = t0 + 70 * minute)

        val written = tracker().onPlatformVisit(elsewhere, arrivalKnown = true, ongoing = false)

        assertEquals(2, written.size)
        assertEquals(rowOf(opened), rowOf(written.first()))
        assertEquals(t0 + 30 * minute, written.first().departureMs, "left by the first fix that was elsewhere")
        assertEquals(elsewhere, written.last())
        assertTrue(journal.path.isEmpty())
    }

    @Test
    fun withNoFixInBetweenAKnownArrivalElsewhereBoundsTheDeparture() {
        tracker().begin(fix(), nowMs = t0)
        val nextDoor = visit(northM = 400.0, arrivalMs = t0 + 25 * minute, departureMs = t0 + 50 * minute)

        val written = tracker().onPlatformVisit(nextDoor, arrivalKnown = true, ongoing = false)

        assertEquals(t0 + 25 * minute, written.first().departureMs)
        assertEquals(nextDoor, written.last())
    }

    @Test
    fun aReturnAfterLeavingIsItsOwnVisit() {
        tracker().begin(fix(), nowMs = t0)
        tracker().onFix(fix(northM = 800.0, atMs = t0 + 20 * minute))
        val back = visit(northM = 0.0, arrivalMs = t0 + 60 * minute, departureMs = t0 + 90 * minute)

        val written = tracker().onPlatformVisit(back, arrivalKnown = true, ongoing = false)

        assertEquals(listOf(t0, t0 + 60 * minute), written.map { it.arrivalMs })
        assertEquals(t0 + 20 * minute, written.first().departureMs)
    }

    @Test
    fun aVisitThatEndedBeforeTheStayWasOpenedLeavesItAlone() {
        tracker().begin(fix(), nowMs = t0)
        val earlier = visit(northM = 0.0, arrivalMs = t0 - 120 * minute, departureMs = t0 - 60 * minute)

        assertEquals(listOf(earlier), tracker().onPlatformVisit(earlier, arrivalKnown = true, ongoing = false))
        assertNotNull(tracker().ongoing)
    }

    @Test
    fun askingSomewhereNewReplacesTheOpenStay() {
        tracker().begin(fix(), nowMs = t0)
        tracker().onFix(fix(northM = 700.0, atMs = t0 + 15 * minute))

        val written = tracker().begin(fix(northM = 3000.0), nowMs = t0 + 40 * minute)

        assertEquals(listOf(t0, t0 + 40 * minute), written.map { it.arrivalMs })
        assertEquals(t0 + 15 * minute, written.first().departureMs)
        assertEquals(t0 + 40 * minute, tracker().ongoing?.arrivalMs)
    }

    @Test
    fun stoppingCaptureClosesTheStayAtThatMoment() {
        val opened = tracker().begin(fix(), nowMs = t0).single()

        val closed = tracker().end(nowMs = t0 + 8 * minute).single()

        assertEquals(rowOf(opened), rowOf(closed))
        assertEquals(8 * minute, closed.durationMs)
        assertTrue(tracker().end(nowMs = t0 + 9 * minute).isEmpty())
    }

    @Test
    fun withNothingOpenAPlatformVisitPassesThrough() {
        val v = visit(northM = 0.0, arrivalMs = t0, departureMs = t0 + 30 * minute)
        assertEquals(listOf(v), tracker().onPlatformVisit(v, arrivalKnown = true, ongoing = false))
        assertFalse(tracker().onFix(fix(northM = 900.0, atMs = t0 + minute)))
    }
}
