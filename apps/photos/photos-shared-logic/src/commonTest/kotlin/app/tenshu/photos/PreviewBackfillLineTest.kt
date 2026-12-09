package app.tenshu.photos

import app.tenshu.photos.settings.PreviewBackfillLine
import app.tenshu.photos.settings.PreviewBackfillLine.Reason
import org.tenshu.photo.PreviewBackfillFigures
import org.tenshu.photo.PreviewBackfillStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The status line's states (`suite-sync-status.md` §14.2 (2), SS-4c): every reason the pass can give
 * when it is not moving, "All", the stills with no preview, and the cases where there is no line.
 */
class PreviewBackfillLineTest {

    private fun figures(state: String, total: Long, present: Long, unavailable: Long = 0) =
        PreviewBackfillFigures(state = state, total = total, present = present, unavailable = unavailable)

    @Test
    fun noRowMeansNoLine() {
        assertNull(PreviewBackfillLine.of(null))
    }

    @Test
    fun eachWaitingStateNamesItsReason() {
        val cases = mapOf(
            PreviewBackfillStatus.STATE_DOWNLOADING to Reason.DOWNLOADING,
            PreviewBackfillStatus.STATE_WAITING_WIFI to Reason.WAITING_WIFI,
            PreviewBackfillStatus.STATE_WAITING_CATCH_UP to Reason.WAITING_CATCH_UP,
            PreviewBackfillStatus.STATE_LOW_SPACE to Reason.LOW_SPACE,
            PreviewBackfillStatus.STATE_WAITING_CONNECTION to Reason.WAITING_CONNECTION,
        )
        for ((state, reason) in cases) {
            val line = PreviewBackfillLine.of(figures(state, total = 5_000, present = 1_240))!!
            assertEquals(reason, line.reason, state)
            assertEquals(1_240, line.done)
            assertEquals(5_000, line.total)
            assertFalse(line.complete, state)
        }
    }

    @Test
    fun aDownloadingRowNoRunHasRefreshedReadsPausedNotDownloading() {
        val updated = 1_000_000L
        val row = PreviewBackfillFigures(
            state = PreviewBackfillStatus.STATE_DOWNLOADING, total = 5_000, present = 1_240, unavailable = 0,
            updatedAtMillis = updated,
        )
        val stale = updated + PreviewBackfillLine.STALE_DOWNLOADING_MS + 1
        assertEquals(Reason.PAUSED, PreviewBackfillLine.of(row, nowMillis = stale)!!.reason)
        assertEquals(
            Reason.DOWNLOADING,
            PreviewBackfillLine.of(row, nowMillis = updated + PreviewBackfillLine.STALE_DOWNLOADING_MS)!!.reason,
            "within the window a run is still expected",
        )
        val waiting = row.copy(state = PreviewBackfillStatus.STATE_WAITING_CATCH_UP)
        assertEquals(Reason.WAITING_CATCH_UP, PreviewBackfillLine.of(waiting, nowMillis = stale)!!.reason, "a named reason stands")
        val finished = row.copy(present = 5_000)
        assertNull(PreviewBackfillLine.of(finished, nowMillis = stale)!!.reason, "a finished pass is never 'paused'")
    }

    @Test
    fun theStaleWindowIsFourSchedulePeriods() {
        assertEquals(2L * 60 * 60 * 1000, PreviewBackfillLine.STALE_DOWNLOADING_MS)
    }

    @Test
    fun theCountIncludesTheStillsWithNoPreview() {
        val line = PreviewBackfillLine.of(figures(PreviewBackfillStatus.STATE_DOWNLOADING, 100, 40, unavailable = 10))!!
        assertEquals(50, line.done)
        assertEquals(10, line.unavailable)
    }

    @Test
    fun everyStillAccountedForReadsAllAndGivesNoReason() {
        val line = PreviewBackfillLine.of(figures(PreviewBackfillStatus.STATE_DONE, 5_000, 4_988, unavailable = 12))!!
        assertTrue(line.complete)
        assertNull(line.reason)
        assertEquals(12, line.unavailable, "named, so 'All 5,000' stays true")
    }

    @Test
    fun countsThatCoverTheTotalReadAllWhateverReasonAWaitingRunLeft() {
        // A run that waited on the catch-up keeps the last counts — which were already complete.
        val line = PreviewBackfillLine.of(figures(PreviewBackfillStatus.STATE_WAITING_CATCH_UP, 10, 10))!!
        assertTrue(line.complete)
        assertNull(line.reason, "nothing to wait for: everything is here")
    }

    @Test
    fun aFinishedPassOverNoPhotosShowsNoLine() {
        assertNull(PreviewBackfillLine.of(figures(PreviewBackfillStatus.STATE_DONE, 0, 0)))
    }

    @Test
    fun beforeTheFirstWalkTheReasonStandsAloneWithoutACount() {
        val line = PreviewBackfillLine.of(figures(PreviewBackfillStatus.STATE_WAITING_WIFI, 0, 0))!!
        assertFalse(line.counted, "no '0 of 0'")
        assertEquals(Reason.WAITING_WIFI, line.reason)
    }

    @Test
    fun aStateFromANewerWriterIsNoReasonNeverAnError() {
        val line = PreviewBackfillLine.of(figures("paused_for_reasons_unknown", 10, 3))!!
        assertNull(line.reason)
        assertEquals(3, line.done)
        assertNull(PreviewBackfillLine.of(figures("paused_for_reasons_unknown", 0, 0)), "and with no count, no line")
    }

    @Test
    fun aDoneCountAboveTheTotalIsClamped() {
        val line = PreviewBackfillLine.of(figures(PreviewBackfillStatus.STATE_DOWNLOADING, 10, 12))!!
        assertEquals(10, line.done)
        assertTrue(line.complete)
    }

    @Test
    fun theNewestWriterWins() {
        val old = figures(PreviewBackfillStatus.STATE_DOWNLOADING, 10, 1).copy(updatedAtMillis = 1)
        val new = figures(PreviewBackfillStatus.STATE_WAITING_WIFI, 10, 2).copy(updatedAtMillis = 2)
        assertEquals(new, PreviewBackfillFigures.newest(listOf(old, new)))
        assertEquals(new, PreviewBackfillFigures.newest(listOf(new, old)))
        assertNull(PreviewBackfillFigures.newest(emptyList()))
    }

    @Test
    fun numbersAreGroupedByTheCataloguesSeparator() {
        assertEquals("1,240", PreviewBackfillLine.grouped(1_240, ","))
        assertEquals("1.240", PreviewBackfillLine.grouped(1_240, "."))
        assertEquals("5,000", PreviewBackfillLine.grouped(5_000, ","))
        assertEquals("999", PreviewBackfillLine.grouped(999, ","))
        assertEquals("0", PreviewBackfillLine.grouped(0, ","))
        assertEquals("1,234,567", PreviewBackfillLine.grouped(1_234_567, ","))
        assertEquals("100,000", PreviewBackfillLine.grouped(100_000, ","))
    }
}
