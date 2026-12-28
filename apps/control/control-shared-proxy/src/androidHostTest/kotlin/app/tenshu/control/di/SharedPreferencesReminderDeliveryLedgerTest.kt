package app.tenshu.control.di

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tenshu.calendar.common.reminder.HeldAlert
import org.tenshu.calendar.common.reminder.ServedAlert

/**
 * The persisted delivery ledger: what a second instance over the same file sees is what a
 * restarted Control would see.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SharedPreferencesReminderDeliveryLedgerTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val now = Instant.fromEpochMilliseconds(1_785_000_000_000L)

    private fun ledger() = SharedPreferencesReminderDeliveryLedger(context)

    private fun storedKeys() = context
        .getSharedPreferences("tenshu_calendar_reminder_deliveries", Context.MODE_PRIVATE)
        .all.keys

    @Test
    fun aClaimedFiringIsStillKnownAfterARestart() {
        assertTrue(ledger().claim("standup|10@2026-08-03T09:00#1", keepUntil = now + 1.hours, now = now))

        assertTrue(ledger().wasPosted("standup|10@2026-08-03T09:00#1", now + 30.minutes))
    }

    @Test
    fun aFiringIsClaimedOnce() {
        assertTrue(ledger().claim("a#1", keepUntil = now + 1.hours, now = now))
        assertFalse(ledger().claim("a#1", keepUntil = now + 1.hours, now = now + 1.minutes))
    }

    @Test
    fun aFiringNobodyClaimedWasNotPosted() {
        ledger().claim("a#1", keepUntil = now + 1.hours, now = now)

        assertFalse(ledger().wasPosted("b#1", now))
    }

    @Test
    fun anExpectedFiringIsStillExpectedAfterARestart_andIsNotTherebyPosted() {
        ledger().expect(mapOf("a#1" to now + 1.hours), now)

        assertTrue(ledger().wasExpected("a#1", now + 30.minutes))
        assertFalse(ledger().wasPosted("a#1", now + 30.minutes))
        assertFalse(ledger().wasExpected("b#1", now))
    }

    @Test
    fun expectingAgainKeepsTheFirstEntry() {
        ledger().expect(mapOf("a#1" to now + 1.hours), now)
        ledger().expect(mapOf("a#1" to now + 9.hours), now)

        assertFalse(ledger().wasExpected("a#1", now + 2.hours))
    }

    @Test
    fun anEntryPastItsTimeNoLongerCounts_andTheNextWriteDropsIt() {
        ledger().claim("old#1", keepUntil = now + 1.hours, now = now)
        ledger().expect(mapOf("old#2" to now + 1.hours), now)

        assertFalse(ledger().wasPosted("old#1", now + 2.hours))
        assertFalse(ledger().wasExpected("old#2", now + 2.hours))

        ledger().claim("new#1", keepUntil = now + 4.hours, now = now + 2.hours)
        assertEquals(setOf("posted:new#1"), storedKeys())
    }

    // --- the handoff -----------------------------------------------------------------------

    private fun served(key: String, fingerprint: String = "f-$key", fireAt: Instant = now + 1.hours) =
        ServedAlert(deliveryKey = key, fingerprint = fingerprint, fireAt = fireAt, keepUntil = fireAt + 29.hours)

    @Test
    fun aConfirmedPlanIsHeldAfterARestart_withWhatItShowsAndWhen() {
        ledger().served("r1", listOf(served("a#1"), served("b|x@y#2")), now)

        assertTrue(ledger().confirm("r1", now + 1.minutes))

        assertEquals(HeldAlert("f-a#1", confirmedAt = now + 1.minutes), ledger().held("a#1", now + 2.hours))
        assertEquals("f-b|x@y#2", ledger().held("b|x@y#2", now + 2.hours)?.fingerprint)
        assertEquals("r1", ledger().confirmedRevision())
    }

    @Test
    fun aRevisionThatWasNotTheOneServedIsRefused_andHoldsNothing() {
        ledger().served("r1", listOf(served("a#1")), now)

        assertFalse(ledger().confirm("r0", now))

        assertNull(ledger().held("a#1", now))
        assertNull(ledger().confirmedRevision())
    }

    @Test
    fun nothingServedMeansNothingToConfirm() {
        assertFalse(ledger().confirm("r1", now))
    }

    @Test
    fun whatAnEarlierConfirmationHeldStaysHeldAfterALaterOne() {
        ledger().served("r1", listOf(served("a#1")), now)
        ledger().confirm("r1", now)
        ledger().served("r2", emptyList(), now + 1.hours)

        assertTrue(ledger().confirm("r2", now + 1.hours))

        assertEquals(now, ledger().held("a#1", now + 2.hours)?.confirmedAt)
        assertEquals("r2", ledger().confirmedRevision())
    }

    @Test
    fun confirmingAgainRenewsTheStamp() {
        ledger().served("r1", listOf(served("a#1")), now)
        ledger().confirm("r1", now)

        ledger().confirm("r1", now + 20.hours)

        assertEquals(now + 20.hours, ledger().held("a#1", now + 21.hours)?.confirmedAt)
    }

    @Test
    fun aHeldEntryPastItsTimeNoLongerCounts_andPruningLeavesThePlanAndTheRevision() {
        ledger().served("r1", listOf(served("a#1")), now)
        ledger().confirm("r1", now)

        assertNull(ledger().held("a#1", now + 31.hours))

        ledger().claim("new#1", keepUntil = now + 40.hours, now = now + 31.hours)
        assertEquals(setOf("posted:new#1", "served", "confirmed"), storedKeys())
        assertTrue(ledger().confirm("r1", now + 31.hours))
    }

    @Test
    fun aServedPlanThatDoesNotParseIsWrittenOver_notKeptForEver() {
        context.getSharedPreferences("tenshu_calendar_reminder_deliveries", Context.MODE_PRIVATE)
            .edit().putString("served", "{not json").commit()

        assertFalse(ledger().confirm("r1", now))
        ledger().served("r1", listOf(served("a#1")), now)

        assertTrue(ledger().confirm("r1", now))
    }

    @Test
    fun aNewerServedPlanDropsWhatIsStillAheadAndLeftIt_andKeepsWhatIsAlreadyDue() {
        ledger().served("r1", listOf(served("ahead#1", fireAt = now + 2.hours), served("soon#1", fireAt = now + 1.minutes)), now)
        assertTrue(ledger().confirm("r1", now))
        val later = now + 2.minutes

        ledger().served("r2", listOf(served("other#1", fireAt = later + 1.hours)), later)

        assertNull(ledger().held("ahead#1", later))
        assertEquals("f-soon#1", ledger().held("soon#1", later)?.fingerprint)
        assertNull(ledger().confirmedRevision())
    }

    @Test
    fun aFiringAlreadyDueWhenItsPlanIsConfirmedDoesNotBecomeHeld() {
        ledger().served("r1", listOf(served("late#1", fireAt = now + 1.minutes), served("ahead#1", fireAt = now + 1.hours)), now)

        assertTrue(ledger().confirm("r1", now + 2.minutes))

        assertNull(ledger().held("late#1", now + 2.minutes))
        assertEquals("f-ahead#1", ledger().held("ahead#1", now + 2.minutes)?.fingerprint)
    }
}
