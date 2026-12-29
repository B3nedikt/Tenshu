package app.tenshu.control.di

import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager
import org.tenshu.calendar.DeliverDueReminders
import org.tenshu.routine.EvaluateDueRoutines
import org.tenshu.sync.proxy.PunctualAlarmBootReceiver
import org.tenshu.sync.proxy.PunctualAlarmReceiver
import org.tenshu.sync.proxy.PunctualAlarmScheduler
import org.tenshu.sync.proxy.TenshuOperationWorker

/**
 * Pins that a punctual alarm the OS dropped comes back, and that its op still runs once.
 * `AlarmManager` clears every alarm at a reboot and at a force-stop.
 *
 * Each test drops the alarm the way the OS does, by cancelling it behind the scheduler's back, so
 * what brings it back can only be the scheduler's own record.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PunctualAlarmRestoreTest {

    private lateinit var context: Context
    private lateinit var scheduler: PunctualAlarmScheduler
    private lateinit var alarms: ShadowAlarmManager

    private val now = 1_000_000L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build(),
        )
        scheduler = PunctualAlarmScheduler(context)
        alarms = shadowOf(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
    }

    /** What a reboot or a force-stop does to the alarms, and returns the intents they carried. */
    private fun osDropsEveryAlarm(): List<Intent> {
        val manager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val dropped = alarms.scheduledAlarms.mapNotNull { @Suppress("DEPRECATION") it.operation }
        dropped.forEach { manager.cancel(it) }
        assertTrue(alarms.scheduledAlarms.isEmpty())
        return dropped.map { shadowOf(it).savedIntent }
    }

    private fun triggers(): List<Long> = alarms.scheduledAlarms.map { it.triggerAtMs }.sorted()

    /**
     * How many op runs have been queued, of any op. ⚠ Counted by tag, not by the unique name: a
     * second enqueue under a name replaces the first, and both stay listed under the tag.
     */
    private fun queuedRuns(): Int =
        WorkManager.getInstance(context).getWorkInfosByTag(TenshuOperationWorker.TAG).get().size

    @Test
    fun anAlarmStillAheadIsSetAgainAtItsOwnInstant() {
        scheduler.schedule(KEY, OP, triggerAtEpochMs = now + 60_000)
        scheduler.schedule(OTHER_KEY, OTHER_OP, triggerAtEpochMs = now + 90_000)
        osDropsEveryAlarm()

        scheduler.restore(nowEpochMs = now)

        assertEquals(listOf(now + 60_000, now + 90_000), triggers())
        assertEquals(0, queuedRuns())
    }

    @Test
    fun aSchedulerThatNeverSawTheAlarmRestoresItFromTheRecord() {
        // A new process: nothing is held in memory.
        scheduler.schedule(KEY, OP, triggerAtEpochMs = now + 60_000)
        osDropsEveryAlarm()

        PunctualAlarmScheduler(context).restore(nowEpochMs = now)

        assertEquals(listOf(now + 60_000), triggers())
    }

    @Test
    fun anAlarmWhoseInstantPassedWhileItWasGoneRunsItsOpOnce() {
        scheduler.schedule(KEY, OP, triggerAtEpochMs = now + 60_000)
        osDropsEveryAlarm()

        scheduler.restore(nowEpochMs = now + 120_000)

        assertTrue(alarms.scheduledAlarms.isEmpty())
        assertEquals(1, queuedRuns())

        // Its entry is gone with it: a second restore sets nothing and runs nothing.
        scheduler.restore(nowEpochMs = now + 120_000)
        assertTrue(alarms.scheduledAlarms.isEmpty())
        assertEquals(1, queuedRuns())
    }

    @Test
    fun aProcessStartedByTheAlarmRunsTheOpOnce_restoreFirst() {
        // Control was not running: the restore at process start runs before the alarm's receiver.
        scheduler.schedule(KEY, OP, triggerAtEpochMs = now + 60_000)
        val firing = osDropsEveryAlarm().single()

        scheduler.restore(nowEpochMs = now + 60_500)
        PunctualAlarmReceiver().onReceive(context, firing)

        assertEquals(1, queuedRuns())
    }

    @Test
    fun aFiringThatArrivesAfterItsKeyWasReArmedLeavesTheNewEntryAlone() {
        scheduler.schedule(KEY, OP, triggerAtEpochMs = now + 60_000)
        // A copy: the broadcast already in flight keeps the extras it was sent with.
        val firing = Intent(osDropsEveryAlarm().single())
        scheduler.schedule(KEY, OP, triggerAtEpochMs = now + 90_000)
        osDropsEveryAlarm()

        PunctualAlarmReceiver().onReceive(context, firing)
        assertEquals(0, queuedRuns())

        scheduler.restore(nowEpochMs = now + 61_000)
        assertEquals(listOf(now + 90_000), triggers())
    }

    @Test
    fun anAlarmWithNoRecordedInstantStillRunsItsOp() {
        // One set by a build without the record: nothing to take, and it must not be dropped.
        scheduler.schedule(KEY, OP, triggerAtEpochMs = now + 60_000)
        val firing = Intent(osDropsEveryAlarm().single()).apply { removeExtra(RECORDED_TRIGGER_AT) }
        scheduler.cancel(KEY)

        PunctualAlarmReceiver().onReceive(context, firing)

        assertEquals(1, queuedRuns())
    }

    @Test
    fun aLateAlarmWhoseOpWasRunByARestoreIsCancelled() {
        // An inexact alarm that is only late is still set. It must not run the op a second time.
        scheduler.schedule(KEY, OP, triggerAtEpochMs = now + 60_000)

        scheduler.restore(nowEpochMs = now + 120_000)

        assertTrue(alarms.scheduledAlarms.isEmpty())
    }

    @Test
    fun anAlarmThatFiredIsNotRestored() {
        scheduler.schedule(KEY, OP, triggerAtEpochMs = now + 60_000)
        val fired = osDropsEveryAlarm().single()

        PunctualAlarmReceiver().onReceive(context, fired)
        assertEquals(1, queuedRuns())

        scheduler.restore(nowEpochMs = now + 120_000)
        assertTrue(alarms.scheduledAlarms.isEmpty())
        assertEquals(1, queuedRuns())
    }

    @Test
    fun aCancelledAlarmIsNotRestored() {
        scheduler.schedule(KEY, OP, triggerAtEpochMs = now + 60_000)
        scheduler.cancel(KEY)

        scheduler.restore(nowEpochMs = now)

        assertTrue(alarms.scheduledAlarms.isEmpty())
        assertEquals(0, queuedRuns())
    }

    @Test
    fun reArmingAKeyRestoresOnlyItsLatestInstant() {
        scheduler.schedule(KEY, OP, triggerAtEpochMs = now + 60_000)
        scheduler.schedule(KEY, OP, triggerAtEpochMs = now + 30_000)
        osDropsEveryAlarm()

        scheduler.restore(nowEpochMs = now)

        assertEquals(listOf(now + 30_000), triggers())
    }

    @Test
    fun theBootAndUpdateBroadcastsRestore_andAnyOtherBroadcastDoesNot() {
        val ahead = System.currentTimeMillis() + 3_600_000
        scheduler.schedule(KEY, OP, triggerAtEpochMs = ahead)
        osDropsEveryAlarm()

        PunctualAlarmBootReceiver().onReceive(context, Intent(Intent.ACTION_USER_PRESENT))
        assertTrue(alarms.scheduledAlarms.isEmpty())

        PunctualAlarmBootReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertEquals(listOf(ahead), triggers())

        osDropsEveryAlarm()
        PunctualAlarmBootReceiver().onReceive(context, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        assertEquals(listOf(ahead), triggers())
    }

    private companion object {
        // The production keys: both contain slashes, and the receiver reads the key back out of a URI.
        const val KEY = "tenshu/calendar/nextReminder"
        const val OTHER_KEY = "tenshu/routine/nextWake"
        val OP = DeliverDueReminders.ID
        val OTHER_OP = EvaluateDueRoutines.ID
        const val RECORDED_TRIGGER_AT = "tenshu.punctual.recordedTriggerAt"
    }
}
