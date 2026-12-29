package org.tenshu.sync.proxy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The decisions behind restoring Android's punctual alarms ([PunctualAlarmLedger]), without
 * Android. `PunctualAlarmRestoreTest` covers the `AlarmManager` half.
 */
class PunctualAlarmLedgerTest {

    private fun alarm(key: String, at: Long) =
        PunctualAlarm(dedupKey = key, opId = "test/op/$key", triggerAtEpochMs = at)

    @Test
    fun anAlarmStillAheadIsSetAgain_andOneAlreadyPastRunsItsOp() {
        val ahead = alarm("ahead", at = 2_000)
        val past = alarm("past", at = 500)

        val plan = PunctualAlarmLedger.restore(listOf(ahead, past), nowEpochMs = 1_000)

        assertEquals(listOf(ahead), plan.rearm)
        assertEquals(listOf(past), plan.overdue)
    }

    @Test
    fun anAlarmDueExactlyNowCountsAsPast() {
        // Setting an alarm for the present instant would only run the op a moment later.
        val now = alarm("now", at = 1_000)

        val plan = PunctualAlarmLedger.restore(listOf(now), nowEpochMs = 1_000)

        assertEquals(emptyList(), plan.rearm)
        assertEquals(listOf(now), plan.overdue)
    }

    @Test
    fun nothingRecordedRestoresNothing() {
        val plan = PunctualAlarmLedger.restore(emptyList(), nowEpochMs = 1_000)

        assertEquals(emptyList(), plan.rearm)
        assertEquals(emptyList(), plan.overdue)
    }

    @Test
    fun anEntrySurvivesItsEncoding_evenWithTheSeparatorInItsOpId() {
        val entry = PunctualAlarm(dedupKey = "tenshu/calendar/nextReminder", opId = "a|b/c", triggerAtEpochMs = 42)

        assertEquals(entry, PunctualAlarmLedger.decode(entry.dedupKey, PunctualAlarmLedger.encode(entry)))
    }

    @Test
    fun aValueThisBuildCannotReadIsIgnored() {
        assertNull(PunctualAlarmLedger.decode("key", null))
        assertNull(PunctualAlarmLedger.decode("key", ""))
        assertNull(PunctualAlarmLedger.decode("key", "no-separator"))
        assertNull(PunctualAlarmLedger.decode("key", "soon|test/op"))
        assertNull(PunctualAlarmLedger.decode("key", "42|"))
    }
}
