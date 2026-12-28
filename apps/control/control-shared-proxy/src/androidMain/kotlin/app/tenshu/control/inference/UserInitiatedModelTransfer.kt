package app.tenshu.control.inference

import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PersistableBundle
import android.text.format.Formatter
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import app.tenshu.control.proxy.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import org.koin.core.component.inject
import org.tenshu.inference.proxy.catalog.BackgroundModelDownloader
import org.tenshu.inference.proxy.catalog.CurrentModelDownloader
import org.tenshu.inference.proxy.catalog.InProcessModelTransferPort
import org.tenshu.inference.proxy.catalog.ModelDeliveryComponents
import org.tenshu.inference.proxy.catalog.ModelTransferAttempts
import org.tenshu.inference.proxy.catalog.ModelTransferPort
import org.tenshu.inference.proxy.catalog.ModelTransferRequest
import org.tenshu.inference.proxy.catalog.ModelTransferRunner
import java.util.concurrent.ConcurrentHashMap

/**
 * The [ModelTransferPort] on Android 14+ (`photos-feature-onboarding.md` §12.4): a model the user
 * asked for downloads as a **user-initiated data transfer job**, one per ref, which the OS lets run
 * past the ten-minute job limit and with no foreground service, and shows in its Task Manager.
 *
 * - **Network:** the job's own, `UNMETERED` for Wi-Fi only and `ANY` with mobile data. ⚠⚠ As with
 *   WorkManager, the constraint **is** the Wi-Fi rule: the OS neither starts nor keeps the job on a
 *   network it does not allow, and a job stopped that way starts again from its partial.
 * - ⚠⚠ **Only an app the user can see may schedule one.** A download asked for from the
 *   background (the session start's `resume()` after a kill, or another app's call) is refused by
 *   the OS, and goes to [fallback], the WorkManager job under Control's `dataSync` service. A job
 *   that was scheduled keeps its kind across a kill or a reboot (it is persisted, and the OS
 *   reschedules it), so `resume()` finds it held and starts nothing.
 * - **One holder per ref across both:** [start] asks both transports, under one lock, before it
 *   schedules anything. ⚠ A WorkManager job that cannot be listed counts as possibly held: the
 *   ref then goes to WorkManager, whose `KEEP` refuses a second start by itself.
 * - **Held until settled:** the job is finished only once its attempt returned, and an attempt
 *   returns only after the downloader acted on its report ([ModelTransferAttempts]).
 * - ⚠ No [org.tenshu.inference.proxy.catalog.ModelTransferLiveness] here: holding
 *   `MODEL_DOWNLOAD` would start the `dataSync` service the job exists to do without.
 */
@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
class UserInitiatedModelTransferPort(
    private val context: Context,
    private val attempts: ModelTransferAttempts,
    private val runner: ModelTransferRunner,
    private val fallback: WorkManagerModelTransferPort,
    private val scope: CoroutineScope,
    private val partialGraceMs: Long = InProcessModelTransferPort.PARTIAL_GRACE_MS,
    private val scheduler: JobScheduler = modelTransferScheduler(context),
    private val idOf: (ref: String) -> Int = ::jobId,
) : ModelTransferPort {

    private val lock = Any()

    override fun start(request: ModelTransferRequest) {
        synchronized(lock) {
            val id = idOf(request.ref)
            val existing: JobInfo? = scheduler.getPendingJob(id)
            if (existing != null) {
                if (refOf(existing) == request.ref) return
                // ⚠ Another ref with the same id: scheduling would replace (and stop) its job.
                fallback.start(request)
                return
            }
            val inWork: Boolean? = try {
                request.ref in fallback.workRefs()
            } catch (e: Exception) {
                println("UserInitiatedModelTransferPort -> WorkManager could not be asked: $e")
                null
            }
            if (inWork != false) {
                fallback.start(request)
                return
            }
            val scheduled = try {
                scheduler.schedule(jobInfo(context, id, request)) == JobScheduler.RESULT_SUCCESS
            } catch (e: Exception) {
                // ⚠ What a refusal looks like depends on the release: a result, or an exception.
                println("UserInitiatedModelTransferPort -> not scheduled as user-initiated: $e")
                false
            }
            if (!scheduled) fallback.start(request)
        }
    }

    override suspend fun liveRefs(): Set<String>? {
        val jobs: Set<String> = try {
            withContext(Dispatchers.IO) { scheduler.allPendingJobs.mapNotNullTo(mutableSetOf(), ::refOf) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            println("UserInitiatedModelTransferPort -> jobs could not be listed: $e")
            return null
        }
        val work: Set<String> = fallback.liveRefs() ?: return null
        return jobs + work
    }

    override fun cancel(ref: String) {
        attempts.cancelled(ref)
        synchronized(lock) {
            val id = idOf(ref)
            if (scheduler.getPendingJob(id)?.let(::refOf) == ref) scheduler.cancel(id)
            fallback.cancelWork(ref)
        }
        scope.launch {
            delay(partialGraceMs)
            dropPartialUnlessTakenUp(ref)
        }
    }

    /** Drops [ref]'s partial unless a live ref of the same artifact, in either transport, holds it. ⚠ Unknown keeps it. */
    internal suspend fun dropPartialUnlessTakenUp(ref: String) =
        WorkManagerModelTransferPort.dropPartialUnlessTakenUp(ref, runner, liveRefs())

    internal companion object {
        /** The jobs' own namespace: their ids cannot meet WorkManager's, which share Control's scheduler. */
        const val NAMESPACE = "model-transfer"

        const val KEY_REF = "ref"
        const val KEY_URL = "url"
        const val BACKOFF_MS = 30_000L

        fun modelTransferScheduler(context: Context): JobScheduler =
            context.getSystemService(JobScheduler::class.java).forNamespace(NAMESPACE)

        /** ⚠ Not unique by itself: [start] checks the job it finds under an id is the ref's. */
        fun jobId(ref: String): Int = ref.hashCode()

        fun refOf(job: JobInfo): String? = job.extras.getString(KEY_REF)

        fun jobInfo(context: Context, id: Int, request: ModelTransferRequest): JobInfo =
            JobInfo.Builder(id, ComponentName(context, ModelTransferJobService::class.java))
                .setUserInitiated(true)
                .setRequiredNetworkType(if (request.allowsCellular) JobInfo.NETWORK_TYPE_ANY else JobInfo.NETWORK_TYPE_UNMETERED)
                .setBackoffCriteria(BACKOFF_MS, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                // ⚠ Across a reboot too, as WorkManager's job is.
                .setPersisted(true)
                .setExtras(PersistableBundle().apply {
                    putString(KEY_REF, request.ref)
                    putString(KEY_URL, request.url)
                })
                .build()
    }
}

/**
 * Runs one [UserInitiatedModelTransferPort] job: the same attempt as [ModelTransferWorker], with
 * the notification a user-initiated job must show from its start.
 *
 * ⚠ A stop by the OS (its network went, or the user stopped it in the Task Manager) cancels the
 * attempt, which reports nothing, and asks for the job again; the next run resumes from the partial.
 * A failed fetch worth another try finishes the job with a reschedule, at the job's backoff.
 */
@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
class ModelTransferJobService : JobService(), KoinComponent {

    private val attempts: ModelTransferAttempts by inject()
    private val current: CurrentModelDownloader by inject()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val running = ConcurrentHashMap<Int, Job>()

    /**
     * ⚠⚠ Held by every notification update and by a run's end: an update checks that a job still runs
     * under it, and the last run stops [watcher] under it before the job is finished. Otherwise an update
     * racing the last run's end posts an ongoing notification after the OS took the job's down, and
     * nothing would ever remove it.
     */
    private val noticeLock = Any()
    private var watcher: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        setNotification(
            params,
            MODEL_TRANSFER_NOTIFICATION_ID,
            modelTransferNotification(this),
            JobService.JOB_END_NOTIFICATION_POLICY_REMOVE,
        )
        val ref = params.extras.getString(UserInitiatedModelTransferPort.KEY_REF)
        val url = params.extras.getString(UserInitiatedModelTransferPort.KEY_URL)
        if (ref == null || url == null || !BackgroundModelDownloader.isRef(ref)) return false
        val id = params.jobId
        // ⚠ Registered before it runs, and removed only as itself: every run of a ref reuses the job id,
        // so a finishing run must not take the entry of the run the OS started after it.
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext.job
            val again: Boolean = try {
                if (!ModelTransferWorker.awaitDownloader(getKoin(), current)) {
                    true
                } else {
                    ModelTransferWorker.attemptCounted(attempts, ref, url) == ModelTransferAttempts.Next.TRY_AGAIN
                }
            } catch (e: CancellationException) {
                // ⚠ Stopped by the OS or torn down: the job is not ours to finish. A cancellation from
                // below while this run is still live is a failed attempt, and the job must still end.
                if (!self.isActive) throw e
                println("ModelTransferJobService -> attempt of $ref cancelled from below: $e")
                true
            } catch (e: Exception) {
                println("ModelTransferJobService -> attempt of $ref failed: $e")
                true
            }
            synchronized(noticeLock) {
                running.remove(id, self)
                if (running.isEmpty()) stopWatching()
            }
            jobFinished(params, again)
        }
        running[id] = job
        job.start()
        watchProgress()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        val stopped = synchronized(noticeLock) {
            running.remove(params.jobId).also { if (running.isEmpty()) stopWatching() }
        }
        stopped?.cancel()
        return true
    }

    /**
     * §20: the notification follows the progress of every download this process watches, once each
     * whole percent, while any job runs. One watcher for all jobs: they share one notification.
     */
    private fun watchProgress(): Unit = synchronized(noticeLock) {
        if (watcher?.isActive == true) return
        watcher = scope.launch {
            if (!ModelTransferWorker.awaitDownloader(getKoin(), current)) return@launch
            // ⚠ Known limit: the graph's holder as it is now; a graph rebuilt while jobs run freezes the
            // bar until they end (the downloads themselves report to the new graph).
            val progress = getKoin().get<ModelDeliveryComponents>().progress.progress
            progress
                .map { modelTransferShare(it.values) }
                .distinctUntilChangedBy { it?.percent }
                .collect { share ->
                    val notice = modelTransferNotification(this@ModelTransferJobService, share)
                    synchronized(noticeLock) {
                        if (running.isNotEmpty()) notify(notice)
                    }
                }
        }
    }

    /** Under [noticeLock]. */
    private fun stopWatching() {
        watcher?.cancel()
        watcher = null
    }

    // notify() no-ops when POST_NOTIFICATIONS is denied: the job's own notification stays as posted.
    @SuppressLint("MissingPermission")
    private fun notify(notice: Notification) {
        runCatching { NotificationManagerCompat.from(this).notify(MODEL_TRANSFER_NOTIFICATION_ID, notice) }
    }

    /** Nothing to do: the job's network constraint is the rule, and the OS stops the job when it no longer holds. */
    override fun onNetworkChanged(params: JobParameters) = Unit

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}

/** One notification for every model transfer job: the OS keeps it while any of them runs. */
internal const val MODEL_TRANSFER_NOTIFICATION_ID = 0xC04A
private const val MODEL_TRANSFER_CHANNEL_ID = "tenshu_model_download"

/**
 * The jobs' notification (`photos-feature-onboarding.md` §20): the bar is every download this process
 * watches ([modelTransferShare]), indeterminate while none states its size, and **Stop** ends them all
 * ([ModelTransferStopReceiver]), as the Models row's cancel ends one.
 */
internal fun modelTransferNotification(context: Context, share: ModelTransferShare? = null): Notification {
    val channel = NotificationChannelCompat.Builder(MODEL_TRANSFER_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
        .setName(context.getString(R.string.model_download_channel))
        .build()
    NotificationManagerCompat.from(context).createNotificationChannel(channel)
    val open: PendingIntent? = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
        PendingIntent.getActivity(context, 0, it, PendingIntent.FLAG_IMMUTABLE)
    }
    val stop = PendingIntent.getBroadcast(
        context,
        MODEL_TRANSFER_STOP_REQUEST,
        Intent(context, ModelTransferStopReceiver::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
    return NotificationCompat.Builder(context, MODEL_TRANSFER_CHANNEL_ID)
        .setContentTitle(context.getString(R.string.model_download_running))
        .apply {
            if (share == null) {
                setProgress(0, 0, true)
            } else {
                setProgress(100, share.percent, false)
                setContentText(
                    context.getString(
                        R.string.model_download_progress,
                        Formatter.formatShortFileSize(context, share.writtenBytes),
                        Formatter.formatShortFileSize(context, share.totalBytes),
                    ),
                )
            }
        }
        .setSmallIcon(android.R.drawable.stat_sys_download)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setContentIntent(open)
        .addAction(0, context.getString(R.string.model_download_stop), stop)
        .build()
}

private const val MODEL_TRANSFER_STOP_REQUEST = 0xC04B

/**
 * The notification's **Stop** (`photos-feature-onboarding.md` §20): [stopEveryModelDownload] on the
 * current graph's downloader. Each ended download ends its job through the downloader, as a cancel
 * from the Models row does, and the OS takes the notification down with the last job.
 *
 * ⚠ Not exported: only Control's own notification can send it. No graph up (a process the OS has just
 * started for the tap) builds none for this: with no downloader there is no download of this process's
 * to stop, and a job that starts later is the user's next press.
 */
class ModelTransferStopReceiver : BroadcastReceiver(), KoinComponent {
    private companion object {
        const val STOP_BUDGET_MS = 8_000L
    }

    override fun onReceive(context: Context, intent: Intent) {
        val downloader = runCatching { get<CurrentModelDownloader>().current }.getOrNull() ?: return
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            try {
                // ⚠ Under the broadcast's time limit: the journal wait and each cancel's step lock can
                // each take seconds. Anything that throws is logged, never left to kill the process.
                val stopped = withTimeoutOrNull(STOP_BUDGET_MS) { stopEveryModelDownload(downloader) }
                println("ModelTransferStopReceiver -> stopped ${stopped ?: "some (timed out)"} download(s)")
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                println("ModelTransferStopReceiver -> stop failed: $e")
            } finally {
                pending.finish()
            }
        }
    }
}
