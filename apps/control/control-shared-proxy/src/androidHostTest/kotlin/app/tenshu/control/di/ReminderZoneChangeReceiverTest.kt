package app.tenshu.control.di

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import kotlin.test.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tenshu.sync.proxy.TenshuOperationWorker

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReminderZoneChangeReceiverTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build(),
        )
    }

    private fun queuedRuns(): Int =
        WorkManager.getInstance(context).getWorkInfosByTag(TenshuOperationWorker.TAG).get().size

    @Test
    fun aZoneChangeQueuesOneReminderRun_andAnyOtherBroadcastQueuesNone() {
        ReminderZoneChangeReceiver().onReceive(context, Intent(Intent.ACTION_TIME_CHANGED))
        assertEquals(0, queuedRuns())

        ReminderZoneChangeReceiver().onReceive(context, Intent(Intent.ACTION_TIMEZONE_CHANGED))
        assertEquals(1, queuedRuns())
    }

    /** The run is unique per op, so a second change replaces the first instead of stacking. */
    @Test
    fun twoZoneChangesInARowLeaveOneLiveRun() {
        ReminderZoneChangeReceiver().onReceive(context, Intent(Intent.ACTION_TIMEZONE_CHANGED))
        ReminderZoneChangeReceiver().onReceive(context, Intent(Intent.ACTION_TIMEZONE_CHANGED))

        val live = WorkManager.getInstance(context).getWorkInfosByTag(TenshuOperationWorker.TAG).get()
            .count { !it.state.isFinished }
        assertEquals(1, live)
    }
}
