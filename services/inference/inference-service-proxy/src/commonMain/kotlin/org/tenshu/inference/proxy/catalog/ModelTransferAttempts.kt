package org.tenshu.inference.proxy.catalog

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.tenshu.core.common.proxy.BackgroundLiveness

/**
 * One attempt at one transfer, and what the scheduler does next: the part of a port that Android's
 * WorkManager job and desktop's in-process run share (`photos-feature-onboarding.md` OB-1).
 *
 * ⚠⚠ **A dropped connection is not a failed download.** An attempt that got no answer, or a
 * 5xx/408/429, is tried again ([Next.TryAgain]) and resumes from its partial; only a final answer
 * (delivered, a 4xx, or [maxAttempts] spent) is reported to the downloader, which then installs or
 * fails the download. iOS's session does the same inside `nsurlsessiond`.
 *
 * ⚠⚠ **A report stands only if no cancel of its ref was asked for since the attempt began**
 * ([ModelTransferReport.stands]), and the attempt waits until the downloader has acted on it, so
 * the ref stays held ([ModelTransferPort.liveRefs]) until then.
 */
class ModelTransferAttempts(
    private val runner: ModelTransferRunner,
    /** The graph's downloader, or `null` when none is up: the delivered file then waits for [BackgroundModelDownloader.resume]. */
    private val downloader: () -> BackgroundModelDownloader?,
    val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
) {
    private val lock = SynchronizedObject()
    private val cancels = HashMap<String, Long>()

    enum class Next { DONE, TRY_AGAIN }

    /** A cancel of [ref] was asked for: whatever an attempt of it reports from here on is nobody's. */
    fun cancelled(ref: String) = synchronized(lock) { cancels[ref] = (cancels[ref] ?: 0L) + 1L }

    private fun cancelsOf(ref: String): Long = synchronized(lock) { cancels[ref] ?: 0L }

    /** Runs attempt number [attempt] (from 0) of [ref]. ⚠ A cancellation propagates and reports nothing. */
    suspend fun attempt(ref: String, url: String, attempt: Int): Next {
        val before = cancelsOf(ref)
        val end = runner.run(ref, url) { written -> downloader()?.transferProgressed(ref, written) }
        if (!end.delivered && isWorthAnotherTry(end.statusCode) && attempt + 1 < maxAttempts) return Next.TRY_AGAIN
        val report = object : ModelTransferReport {
            override fun stands(): Boolean = cancelsOf(ref) == before
            override fun settled() = Unit
        }
        downloader()?.transferFinished(ref, end.statusCode, end.errorMessage, report)?.join()
        return Next.DONE
    }

    companion object {
        const val DEFAULT_MAX_ATTEMPTS: Int = 8

        /** No answer at all, a server error, a timeout or a throttle: the next attempt may get the tail. */
        fun isWorthAnotherTry(statusCode: Int): Boolean =
            statusCode == 0 || statusCode >= 500 || statusCode == 408 || statusCode == 429
    }
}

/**
 * The [ModelTransferPort] for a process that lives as long as its user wants it to — **desktop**:
 * each transfer is a coroutine on [scope], retried with a growing pause, under
 * [BackgroundLiveness.MODEL_DOWNLOAD] while any runs.
 *
 * ⚠ Desktop has no network that costs money to tell apart, so a request's `allowsCellular` changes
 * nothing here. ⚠ A transfer ends with the process; the journal starts it again at the next
 * [BackgroundModelDownloader.resume], from its partial.
 *
 * ⚠⚠ A cancel keeps the partial for [partialGraceMs]: stopping a download and starting it again
 * under the other mobile-data choice is a cancel and a start of two refs of one artifact, and the
 * bytes are the artifact's. A partial no transfer took up by then is deleted.
 */
class InProcessModelTransferPort(
    private val attempts: ModelTransferAttempts,
    private val runner: ModelTransferRunner,
    private val scope: CoroutineScope,
    private val liveness: BackgroundLiveness?,
    private val pauseMs: (attempt: Int) -> Long = ::defaultPauseMs,
    private val partialGraceMs: Long = PARTIAL_GRACE_MS,
) : ModelTransferPort {

    private val lock = SynchronizedObject()
    private val live = HashMap<String, Job>()

    override fun start(request: ModelTransferRequest) {
        synchronized(lock) {
            if (live.containsKey(request.ref)) return
            val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                try {
                    var attempt = 0
                    while (attempts.attempt(request.ref, request.url, attempt) == ModelTransferAttempts.Next.TRY_AGAIN) {
                        delay(pauseMs(attempt))
                        attempt++
                    }
                } finally {
                    released(request.ref, kotlinx.coroutines.currentCoroutineContext()[Job])
                }
            }
            live[request.ref] = job
            liveness?.setActive(true, BackgroundLiveness.MODEL_DOWNLOAD)
            job.start()
        }
    }

    override suspend fun liveRefs(): Set<String> = synchronized(lock) { live.keys.toSet() }

    override fun cancel(ref: String) {
        attempts.cancelled(ref)
        val job: Job? = synchronized(lock) { live.remove(ref).also { lowerIfIdle() } }
        job?.cancel()
        scope.launch {
            delay(partialGraceMs)
            val artifact = ModelTransferRunner.artifactOf(ref)
            val takenUp = synchronized(lock) { live.keys.any { ModelTransferRunner.artifactOf(it) == artifact } }
            if (!takenUp) runner.discardPartial(ref)
        }
    }

    private fun released(ref: String, job: Job?) = synchronized(lock) {
        if (live[ref] === job) live.remove(ref)
        lowerIfIdle()
    }

    private fun lowerIfIdle() {
        if (live.isEmpty()) liveness?.setActive(false, BackgroundLiveness.MODEL_DOWNLOAD)
    }

    companion object {
        /** Long enough to stop a download and start it again with the other choice; short enough not to keep a stopped one's bytes. */
        const val PARTIAL_GRACE_MS: Long = 2 * 60_000L

        /** 5 s, doubling, at most 5 min. */
        fun defaultPauseMs(attempt: Int): Long = (5_000L shl attempt.coerceIn(0, 6)).coerceAtMost(300_000L)
    }
}
