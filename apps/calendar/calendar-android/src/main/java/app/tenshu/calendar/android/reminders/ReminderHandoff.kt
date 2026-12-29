package app.tenshu.calendar.android.reminders

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log
import app.tenshu.calendar.data.ReminderHandoffRefresh
import app.tenshu.notify.AndroidHeldAlertPresenter
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * When this app refreshes the reminders it holds (`calendar-reminders-fire-in-calendar.md` §4.1,
 * and §7.1 for why a process start is on the list):
 *
 * - at **every process start**, after setting its alarms again from the record;
 * - when Control signals that the plan changed ([ReminderPlanChangedReceiver]);
 * - after a boot or an update ([ReminderHandoffBootReceiver]), which is a process start;
 * - twice a day ([ReminderRefreshJobService]), which is what renews the lease;
 * - when the app comes to the foreground (`MainActivity.onStart`).
 *
 * ⚠ All of them end in the one single-flight [ReminderHandoffRefresh], so they cannot overlap.
 */
class ReminderHandoff(
    private val context: Context,
    private val holder: AndroidHeldAlertPresenter,
    private val refresh: ReminderHandoffRefresh,
    private val scope: CoroutineScope,
) {

    /**
     * From `Application.onCreate`.
     *
     * ⚠⚠ The alarms are set again **here and synchronously**, before anything else can run in
     * the process. A reboot, an update and a force-stop all drop them, and after a force-stop
     * this is the only code that runs: Control restarts this process within milliseconds for
     * its own binding, which also clears the stopped flag, so nothing outside can see the loss
     * (§7.1).
     */
    fun onProcessStart() {
        runCatching { holder.restore() }
            .onFailure { Log.w(TAG, "Could not set the held alarms again", it) }
        ReminderRefreshJobService.schedule(context)
        scope.launch { refresh() }
    }

    /** Refreshes for a receiver and releases it, whatever happens. */
    fun refreshFor(pending: BroadcastReceiver.PendingResult) {
        scope.launch {
            try {
                withTimeoutOrNull(RECEIVER_BUDGET_MS) { refresh() }
            } finally {
                pending.finish()
            }
        }
    }

    /** Refreshes for the periodic job and calls [finished], whatever happens. */
    fun refreshThen(finished: () -> Unit) {
        scope.launch {
            try {
                refresh()
            } finally {
                finished()
            }
        }
    }

    /**
     * @return whether the plan ended confirmed. False also when Control did not answer: the
     *   alarms already held stay, and Control shows what this app's lease no longer covers.
     */
    suspend fun refresh(): Boolean = try {
        // ⚠ Off the caller's thread: a refresh writes the record and sets up to a plan's worth
        // of alarms, and the activity calls this from the main thread.
        withContext(Dispatchers.Default) { refresh.run() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Log.w(TAG, "Reminder refresh failed; the next signal or run retries", e)
        false
    }

    private companion object {
        const val TAG = "CalendarReminders"

        /** ⚠ Inside a receiver's ten seconds, so `finish()` always runs. */
        const val RECEIVER_BUDGET_MS = 8_000L
    }
}

/**
 * Control's "the plan changed". It carries nothing, and anything on the device can send it:
 * all it can cause is one fetch over this app's own authenticated session (§4.1).
 */
class ReminderPlanChangedReceiver : BroadcastReceiver(), KoinComponent {
    private val handoff: ReminderHandoff by inject()

    override fun onReceive(context: Context, intent: Intent) = handoff.refreshFor(goAsync())
}

/**
 * A boot or an update of this app. Receiving it starts the process, and the process start is
 * what sets the alarms again ([ReminderHandoff.onProcessStart]); this only keeps the process
 * alive until the refresh that follows has confirmed.
 */
class ReminderHandoffBootReceiver : BroadcastReceiver(), KoinComponent {
    private val handoff: ReminderHandoff by inject()

    override fun onReceive(context: Context, intent: Intent) = handoff.refreshFor(goAsync())
}

/**
 * The refresh that renews the lease when nothing else has run.
 *
 * ⚠ Every twelve hours against a lease of twenty-six, so one deferred run does not let the
 * lease lapse. If it does lapse, both sides read the same rule: Control shows the reminder and
 * this app drops its copy.
 */
class ReminderRefreshJobService : JobService(), KoinComponent {
    private val handoff: ReminderHandoff by inject()

    override fun onStartJob(params: JobParameters): Boolean {
        handoff.refreshThen { jobFinished(params, false) }
        return true
    }

    /** ⚠ `false`: a stopped run is not owed. The next period, or the next signal, does it. */
    override fun onStopJob(params: JobParameters): Boolean = false

    companion object {
        const val JOB_ID = 0x7CA10003
        private const val PERIOD_MS = 12 * 60 * 60_000L

        /** ⚠ Not re-scheduled when pending: that would restart the period at every launch. */
        fun schedule(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            if (scheduler.getPendingJob(JOB_ID) != null) return
            scheduler.schedule(
                JobInfo.Builder(JOB_ID, ComponentName(context, ReminderRefreshJobService::class.java))
                    .setPeriodic(PERIOD_MS)
                    .setPersisted(true)
                    .build()
            )
        }
    }
}
