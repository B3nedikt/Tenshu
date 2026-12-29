package org.tenshu.inference.proxy

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.tenshu.core.common.proxy.SessionContext

/** What pressing *Index now* for documents did (`drive-content-search.md` §17). */
enum class DocumentPassStart {
    /** A pass a person asked for is running — this press started it, or one was already going. */
    STARTED,

    /** This platform has no text index. ⚠ The screen offers no button there; a backstop. */
    NO_INDEX,

    /** Indexing is paused on this device: Resume is the answer, not a second press. */
    PAUSED,

    /** `TEXT_IN_DOCUMENTS` is off for this realm or this device. */
    NO_CONSENT,

    /** The device is in no state for it: a low battery ([IndexingConditions.allowManualIndexing]). */
    NOT_READY,
}

/**
 * **One document pass at a time on this device**, however it was asked for — the document
 * counterpart of [MediaIndexRunner] (`drive-content-search.md` §17), and smaller on purpose.
 *
 * ⚠⚠ **A press REPLACES a running scheduled pass and joins a running manual one** — the image
 * runner's rule, for its reason: the two are held to different bars. A scheduled pass stands down
 * the moment the device stops being idle, which is the moment someone picks it up to press the
 * button, so a press that merely joined it would report "started" over work about to stop.
 * Cancel AND join, so the outgoing pass has cleared [progress] before the new one publishes.
 *
 * ⚠⚠ **Both kinds take [exclusion]**, the slot the image runner holds (§14), for the whole pass.
 * A press while a photo pass holds it waits — published as running with no total yet, so the
 * screen says "looking for documents" rather than nothing. ⚠ Unbounded, as every wait for the slot
 * ([PassExclusion]): a scheduled photo pass stops at its next photo once the device is in use, but
 * a manual one is not stopped for this, and the press then waits for it to end.
 *
 * ⚠ The scheduled caller **waits** ([runScheduled]) and a press does **not** ([start]): a
 * scheduler holds its wake until the op returns, and a screen cannot be held open for a library.
 *
 * ⚠ **Nothing keeps the process alive for a press.** The image pass's *Index now* runs under its own
 * long-running worker on Android (`control-background-work-off-fgs.md` §5.6.1); this one runs in
 * [scope], and on Android it lasts as long as Control's process does. What it did is stamped as it
 * goes, so a pass cut short costs only the rest of it, which the next scheduled pass does.
 */
class DocumentPassRunner(
    private val indexer: DocumentIndexer,
    private val source: DocumentSource,
    /**
     * ⚠⚠ The SAME instance the image runner holds (`passSlot()` in Control's graph). Public so the
     * wiring can be checked against it.
     */
    val exclusion: PassExclusion,
    private val conditions: IndexingConditions,
    /** ⚠ Process-lifetime, never a request scope: a pressed pass outlives the call that started it. */
    private val scope: CoroutineScope,
    /**
     * Where a running document pass is published — ⚠ its OWN holder, never the image pass's: the
     * two passes take turns in one slot, and one holder would show the photo bar moving through
     * documents. The SAME instance handed to [indexer], which ticks it.
     */
    private val progress: IndexProgressHolder? = null,
) {

    private class Pass(val deferred: Deferred<DocumentPassResult>, val manual: Boolean)

    private val lock = Mutex()
    private var inFlight: Pass? = null

    private val lastNow = MutableStateFlow<DocumentPassResult?>(null)

    /**
     * What the last pass that **returned** did, in this process; `null` before one has. ⚠ A pass
     * that was cancelled (superseded by a press, or its scope ended) reports nothing.
     */
    val lastResult: StateFlow<DocumentPassResult?> = lastNow.asStateFlow()

    /** Whether a pass is in flight right now. */
    suspend fun isRunning(): Boolean = lock.withLock { inFlight?.deferred?.isActive == true }

    /**
     * *Index now* for documents: starts a pass and returns **at once**, or says why it cannot.
     *
     * ⚠⚠ Every refusal is asked HERE, before anything runs, as `StartMediaIndexPass` asks its own:
     * the pass refuses by counting, which is useless to a person who just pressed a button.
     * ⚠ An explicit withdrawal is honoured by the asking ([DocumentIndexer.readiness]).
     */
    suspend fun start(sessionContext: SessionContext): DocumentPassStart {
        val readiness = indexer.readiness(sessionContext)
        // ⚠⚠ A realm-wide off with published text still marked: a pass runs to withdraw it (CS3-D6),
        // and the answer is still the off. Here because on iOS this is the only way a pass starts.
        val withdrawing = readiness != DocumentPassReadiness.READY && indexer.owesWithdrawal(sessionContext)
        if (!withdrawing) {
            when (readiness) {
                DocumentPassReadiness.NO_INDEX -> return DocumentPassStart.NO_INDEX
                DocumentPassReadiness.PAUSED -> return DocumentPassStart.PAUSED
                DocumentPassReadiness.NO_CONSENT -> return DocumentPassStart.NO_CONSENT
                DocumentPassReadiness.READY -> Unit
            }
        }
        // ⚠⚠ The MANUAL bar, not the scheduled one: the person is holding the device. ⚠ Not for a
        // withdrawal, which reads no bytes and must not be answered "not ready" while the feature is off.
        if (!withdrawing && !conditions.allowManualIndexing()) return DocumentPassStart.NOT_READY
        lock.withLock {
            val running = inFlight?.takeIf { it.deferred.isActive }
            if (running != null && running.manual) {
                return if (withdrawing) DocumentPassStart.NO_CONSENT else DocumentPassStart.STARTED
            }
            running?.deferred?.let { outgoing ->
                outgoing.cancel()
                outgoing.join()
            }
            inFlight = Pass(launch(sessionContext, manual = true), manual = true)
        }
        return if (withdrawing) DocumentPassStart.NO_CONSENT else DocumentPassStart.STARTED
    }

    /**
     * The scheduled `documentIndexPass`: runs a pass and waits for it, or joins the one in flight.
     *
     * @return `null` when there is nothing to do here (no index, off, paused — [DocumentIndexer.hasWork],
     *   asked before anything is walked); a result with [DocumentPassResult.deferred] when the
     *   device is not idle and charging, or the pass was superseded by a press while this caller
     *   waited — either way the scheduler retries.
     */
    suspend fun runScheduled(sessionContext: SessionContext): DocumentPassResult? {
        // ⚠ First, and before the device's state: a device that never switched this on has nothing
        // to defer, and must not be woken again in fifteen minutes to be told so.
        if (!indexer.hasWork(sessionContext)) return null
        val pass = lock.withLock {
            inFlight?.takeIf { it.deferred.isActive }
                ?: run {
                    // ⚠ The bar is asked BEFORE anything is walked, and before the slot is taken.
                    if (!conditions.allowIndexing()) return DocumentPassResult(deferred = true)
                    Pass(launch(sessionContext, manual = false), manual = false).also { inFlight = it }
                }
        }
        return try {
            pass.deferred.await()
        } catch (cancellation: CancellationException) {
            // ⚠ The caller going away (an OS-woken job told to stop) ends a scheduled pass it
            // started; a pass superseded by a press is not this caller's failure — the press's
            // pass is indexing — and is reported as deferred, so the scheduler comes back.
            if (!currentCoroutineContext().isActive) {
                if (!pass.manual) pass.deferred.cancel()
                throw cancellation
            }
            DocumentPassResult(deferred = true)
        }
    }

    /** Stops the running pass and waits for it to let go. What a graph's teardown may call. */
    suspend fun cancelRunningPass() {
        val pass = lock.withLock { inFlight.also { inFlight = null } } ?: return
        pass.deferred.cancel()
        pass.deferred.join()
    }

    /** ⚠ Called under [lock]: the check and the launch must not interleave, or two passes start. */
    private fun launch(sessionContext: SessionContext, manual: Boolean): Deferred<DocumentPassResult> =
        scope.async {
            // ⚠⚠ Published BEFORE the slot is taken and before the walk: a screen that pressed
            // *Index now* reads "looking for documents" at once, not "idle" while a photo pass
            // finishes. The indexer sets the total once the walk is known.
            progress?.start(0)
            try {
                exclusion.around {
                    indexer.index(sessionContext, source.walk(sessionContext), manual)
                }.also { result ->
                    println(result.summaryLine() + " manual=$manual")
                    lastNow.value = result
                    if (result.wentThrough) progress?.completed()
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Throwable) {
                // ⚠ Said here: nobody awaits a pressed pass, and a `Deferred` keeps its failure.
                println("DocumentIndexPass -> failed (manual=$manual): $failure")
                throw failure
            } finally {
                // ⚠ Always, or the bar never clears.
                progress?.finish()
            }
        }
}
