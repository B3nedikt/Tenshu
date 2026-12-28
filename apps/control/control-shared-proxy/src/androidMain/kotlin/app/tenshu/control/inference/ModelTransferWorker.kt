package app.tenshu.control.inference

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.tenshu.inference.proxy.catalog.BackgroundModelDownloader
import org.tenshu.inference.proxy.catalog.CurrentModelDownloader
import org.tenshu.inference.proxy.catalog.InProcessModelTransferPort
import org.tenshu.inference.proxy.catalog.ModelTransferAttempts
import org.tenshu.inference.proxy.catalog.ModelTransferLiveness
import org.tenshu.inference.proxy.catalog.ModelTransferPort
import org.tenshu.inference.proxy.catalog.ModelTransferRequest
import org.tenshu.inference.proxy.catalog.ModelTransferRunner
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * One model artifact's transfer on Android (`photos-feature-onboarding.md` OB-1): a WorkManager
 * job per ref, so a download outlives the screen, the process and a reboot. ⚠ On API 34+ only the
 * fallback: a download asked for while Control is in front is a user-initiated job
 * ([UserInitiatedModelTransferPort], `photos-feature-onboarding.md` §12.4).
 *
 * - **Network:** the job's own constraint, `UNMETERED` for a Wi-Fi-only download and `CONNECTED`
 *   for one the user let use mobile data. ⚠⚠ That is where the rule is **enforced**: WorkManager
 *   neither starts nor keeps the job on a network it does not allow, and a job stopped that way
 *   starts again from its partial file.
 * - **Liveness:** none of its own. While it runs, [ModelTransferLiveness] holds
 *   `MODEL_DOWNLOAD`, which keeps Control's `dataSync` service up
 *   (`control-background-work-off-fgs.md` §2). ⚠ After a kill the job starts again in the
 *   background, where the OS refuses that promotion: the job then runs as a plain job, and when
 *   the OS stops it, the next run resumes from the partial.
 * - **Retries:** WorkManager's backoff, exponential from 30 s. ⚠ The attempt index is counted
 *   here, per ref and per process, not from `runAttemptCount`: a job stopped for its network or
 *   its time limit is not a failed fetch, and must not use up the tries.
 */
class ModelTransferWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params), KoinComponent {

    private val attempts: ModelTransferAttempts by inject()
    private val current: CurrentModelDownloader by inject()
    private val transfers: ModelTransferLiveness by inject()

    override suspend fun doWork(): Result {
        val ref = inputData.getString(KEY_REF)
        val url = inputData.getString(KEY_URL)
        if (ref == null || url == null || !BackgroundModelDownloader.isRef(ref)) return Result.failure()
        if (!awaitDownloader(getKoin(), current)) return Result.retry()
        return when (transfers.during { attemptCounted(attempts, ref, url) }) {
            ModelTransferAttempts.Next.DONE -> Result.success()
            ModelTransferAttempts.Next.TRY_AGAIN -> Result.retry()
        }
    }

    companion object {
        internal const val KEY_REF = "ref"
        internal const val KEY_URL = "url"

        /** Every model transfer's tag: what [WorkManagerModelTransferPort.liveRefs] lists by. */
        internal const val TAG = "model-transfer"

        /** The tag that says which ref a job carries. */
        internal const val REF_TAG_PREFIX = "model-transfer-ref:"

        private const val GRAPH_WAIT_MS = 10_000L

        /** Failed fetches per ref, in this process, whichever job ran them. ⚠ Lost with the process, which only allows more tries. */
        private val failedAttempts = ConcurrentHashMap<String, Int>()

        /**
         * ⚠⚠ Cold start (a reboot, a kill): nothing else may have built the downloader yet, and a
         * job that only waited for it would back off for hours. It is the proxy graph's own
         * delivery single, so asking for it builds it, and with it the downloader. `false` when
         * none came up in time.
         */
        internal suspend fun awaitDownloader(koin: org.koin.core.Koin, current: CurrentModelDownloader): Boolean {
            if (current.current == null) {
                runCatching { koin.get<org.tenshu.inference.proxy.catalog.ModelDeliveryComponents>() }
                    .onFailure { println("ModelTransferWorker -> delivery not built: $it") }
            }
            var waited = 0L
            while (current.current == null && waited < GRAPH_WAIT_MS) {
                delay(100)
                waited += 100
            }
            return current.current != null
        }

        /** One attempt of [ref], numbered by this process's count of its failed fetches. */
        internal suspend fun attemptCounted(attempts: ModelTransferAttempts, ref: String, url: String): ModelTransferAttempts.Next {
            val attempt = failedAttempts[ref] ?: 0
            val next = attempts.attempt(ref, url, attempt)
            when (next) {
                ModelTransferAttempts.Next.DONE -> failedAttempts.remove(ref)
                ModelTransferAttempts.Next.TRY_AGAIN -> failedAttempts[ref] = attempt + 1
            }
            return next
        }

        internal fun uniqueName(ref: String): String = "model-transfer/$ref"
    }
}

/**
 * The [ModelTransferPort] over [ModelTransferWorker] (OB-1).
 *
 * - `start`: unique work per ref, `KEEP`, so a ref already held is never started twice. A ref
 *   whose job has finished is started anew.
 * - `liveRefs`: the refs of every model transfer job not yet finished. ⚠ A job finishes only once
 *   its report has been settled, which is the contract's *held*. `null` when WorkManager could not
 *   be asked.
 * - `cancel`: the job is cancelled, and its report, if one was on the way, does not stand
 *   ([ModelTransferAttempts.cancelled]). ⚠⚠ The partial is kept for [partialGraceMs], as on desktop
 *   ([InProcessModelTransferPort]): the other mobile-data choice is another ref of the same file.
 */
class WorkManagerModelTransferPort(
    private val context: Context,
    private val attempts: ModelTransferAttempts,
    private val runner: ModelTransferRunner,
    private val scope: CoroutineScope,
    private val partialGraceMs: Long = InProcessModelTransferPort.PARTIAL_GRACE_MS,
) : ModelTransferPort {

    private val workManager: WorkManager get() = WorkManager.getInstance(context)

    override fun start(request: ModelTransferRequest) {
        val network = if (request.allowsCellular) NetworkType.CONNECTED else NetworkType.UNMETERED
        val work = OneTimeWorkRequestBuilder<ModelTransferWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(network).build())
            .setInputData(workDataOf(ModelTransferWorker.KEY_REF to request.ref, ModelTransferWorker.KEY_URL to request.url))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_SECONDS, TimeUnit.SECONDS)
            .addTag(ModelTransferWorker.TAG)
            .addTag(ModelTransferWorker.REF_TAG_PREFIX + request.ref)
            .build()
        workManager.enqueueUniqueWork(ModelTransferWorker.uniqueName(request.ref), ExistingWorkPolicy.KEEP, work)
    }

    override suspend fun liveRefs(): Set<String>? = try {
        withContext(Dispatchers.IO) { workRefs() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        println("WorkManagerModelTransferPort -> transfers could not be listed: $e")
        null
    }

    /** The refs of the model transfer jobs not yet finished. ⚠ Blocks on WorkManager's database; throws when it cannot be read. */
    internal fun workRefs(): Set<String> =
        workManager.getWorkInfosByTag(ModelTransferWorker.TAG).get()
            .filterNot { it.state.isFinished }
            .flatMap { it.tags }
            .filter { it.startsWith(ModelTransferWorker.REF_TAG_PREFIX) }
            .mapTo(mutableSetOf()) { it.removePrefix(ModelTransferWorker.REF_TAG_PREFIX) }

    override fun cancel(ref: String) {
        attempts.cancelled(ref)
        cancelWork(ref)
        scope.launch {
            delay(partialGraceMs)
            dropPartialUnlessTakenUp(ref)
        }
    }

    /** Cancels [ref]'s job, and nothing else: no cancel is recorded and the partial is left alone. */
    internal fun cancelWork(ref: String) {
        workManager.cancelUniqueWork(ModelTransferWorker.uniqueName(ref))
    }

    /** Drops [ref]'s partial unless a live ref of the same artifact holds it. ⚠ Unknown keeps it. */
    internal suspend fun dropPartialUnlessTakenUp(ref: String) = dropPartialUnlessTakenUp(ref, runner, liveRefs())

    internal companion object {
        const val BACKOFF_SECONDS = 30L

        /** Drops [ref]'s partial unless one of [live] is a ref of the same artifact. ⚠ `null` (unknown) keeps it. */
        suspend fun dropPartialUnlessTakenUp(ref: String, runner: ModelTransferRunner, live: Set<String>?) {
            val artifact = ModelTransferRunner.artifactOf(ref)
            if (live == null) return
            if (live.none { ModelTransferRunner.artifactOf(it) == artifact }) runner.discardPartial(ref)
        }
    }
}
