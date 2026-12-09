package app.tenshu.macos

import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/**
 * A Vision request that may never return, made so that its **caller** always does, and always
 * with an answer or a throw.
 *
 * `performRequests:error:` is synchronous and, like every downcall, cannot be interrupted: a
 * request that wedges (an XPC to the Neural Engine service that never answers) would hold its
 * caller, an indexing pass, forever. [BoundedNativeCall] solves the same problem for probes, but
 * answers `null` and shares one call between callers; a Vision request has its own pixels and must
 * fail loudly (a result is remembered against the file), so this is the throwing variant:
 * - each call runs on a daemon thread of its own, and an answer in time is returned;
 * - a throw from the request is rethrown as it is;
 * - no answer within [timeoutMs] throws [IllegalStateException], and the request counts as stuck;
 * - an interrupted caller throws [IllegalStateException] too, but its request is only slow, not
 *   stuck, so it holds nobody else up;
 * - ⚠ while any request is stuck, every later call throws at once rather than starting another
 *   behind it, so a wedged Vision costs the threads of the callers already waiting when it wedged,
 *   never one more per page;
 * - once the stuck calls return, the next call asks Vision again.
 */
internal class BoundedVisionCall(
    private val name: String,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
) {
    private val threads = AtomicInteger(0)

    private val executor: ExecutorService = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "tenshu-vision-$name-${threads.incrementAndGet()}").apply { isDaemon = true }
    }

    /** Calls whose caller gave up on them and that have not returned yet. */
    private val stuck = AtomicInteger(0)

    /** One call's hand-off: whichever of the worker and the caller gets here second settles [stuck]. */
    private class Call {
        var finished = false
        var abandoned = false
    }

    operator fun <T> invoke(request: () -> T): T {
        check(stuck.get() == 0) { "an earlier Vision $name request is still running past its ${timeoutMs}ms bound" }
        val call = Call()
        val future = executor.submit<T> {
            try {
                request()
            } finally {
                synchronized(call) {
                    call.finished = true
                    if (call.abandoned) stuck.decrementAndGet()
                }
            }
        }
        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            abandon(call)
            throw IllegalStateException("Vision $name did not answer within ${timeoutMs}ms")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IllegalStateException("interrupted while waiting on Vision $name")
        } catch (failure: ExecutionException) {
            // The cause carries only the worker's stack; the caller's frames ride along suppressed.
            val cause = failure.cause ?: throw failure
            cause.addSuppressed(IllegalStateException("waited on by ${Thread.currentThread().name}"))
            throw cause
        }
    }

    private fun abandon(call: Call) {
        synchronized(call) {
            if (!call.finished) {
                call.abandoned = true
                stuck.incrementAndGet()
            }
        }
    }

    companion object {
        /**
         * A page takes about a second (`drive-content-search.md` §18.2) and a cold first request a few
         * more while the model loads: this bounds a hang, not a slow page.
         */
        const val DEFAULT_TIMEOUT_MS = 60_000L
    }
}
