package org.tenshu.file.proxy

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * ⭐ **The receiving device's `LARGE` preview backfill** (`suite-sync-status.md` §14.2, SS-4b) —
 * pure, so it is testable without a proxy; every collaborator is injected, in
 * [ThumbnailClassBackfill]'s shape.
 *
 * ```
 * if a catch-up is running                           → wait (the rows come first)
 * if the network is metered                          → wait (SS-D9: unmetered only)
 * if the device is below its free-disk floor         → wait
 * for each photo or video row:
 *     LARGE here?                → present
 *     recorded unavailable?      → unavailable  (the record expires: the relay may mint it later)
 *     failed recently?           → deferred     (not asked this run, not counted done)
 *     otherwise                  → missing      (the first maxFilesPerRun; ones that failed before go last)
 * publish the counts
 * for each remembered missing still, within the budget:
 *     pull LARGE through the on-demand path a tile uses
 *         landed                 → present
 *         the relay has none     → RECORD it unavailable, so it is counted once, not retried for ever
 *         anything else          → RECORD the failure (deferred next run); enough in a row ends this one
 * write the marker when nothing is left to ask; publish the counts
 * ```
 *
 * ## ⚠⚠ Done means `LARGE` present — never "`LARGE` or `XLARGE`"
 *
 * The cache keeper evicts every rung above `LARGE` and never `LIST`/`LARGE`
 * (`ThumbnailCacheSidecars.isEvictable`). A count that accepted an `XLARGE` the index pass pulled
 * would go backwards, or never finish on a library larger than the cache; a `LARGE` counted once
 * stays counted.
 *
 * ## ⚠⚠ The walk runs every tick; the marker is a report (as [ThumbnailClassBackfill])
 *
 * Rows keep arriving after a latch — a new photo from another device has no `LARGE` here — so a
 * marker that skipped the walk would leave it grey. The walk is one stat per row (two for a missing
 * one), cheap next to a single fetch. The marker says only *"every still was accounted for once"*,
 * and is what lets the index pass start pulling its `XLARGE` rungs (SS-D12).
 *
 * ## The total is fixed for a run
 *
 * It is counted at the run's start and every publish within the run divides by it, so the line never
 * shows a denominator growing under its own count (`SyncBanner.Syncing`'s lesson). A library that
 * grew between runs shows the larger total on the next one, which is true.
 *
 * ## ⚠⚠ A failure must not starve the rest
 *
 * A still whose fetch fails for good (a realm this device lost, a manifest it cannot read) would
 * otherwise sit at the head of every run's list, and five of them in a row would end every run
 * before it reached the rest — and the marker, which opens the index pass (SS-D12), would never be
 * written. So a failure is recorded: for [Failure.RECENT] it is skipped, and once that record has
 * aged to [Failure.STALE] it is asked again, **after** every still that never failed.
 *
 * The marker is written when the run **settles** — every still is present, unavailable or deferred —
 * and only over a non-empty walk: an empty one is a store whose rows have not arrived yet.
 *
 * ## ⚠⚠ Never correctness-bearing
 *
 * A device that never runs this has today's on-demand grid. Every outcome is a report.
 */
class LargePreviewBackfill(
    /** Every photo and video row, untrashed; `null` when the store cannot enumerate. */
    private val candidates: () -> Sequence<Candidate>?,
    /** Whether [Candidate]'s `LARGE` rung is on this device — one stat. */
    private val present: (Candidate) -> Boolean,
    /** Whether a run recorded [Candidate] as having no `LARGE` on the relay, and the record still stands. */
    private val recordedUnavailable: (Candidate) -> Boolean,
    /** Pull [Candidate]'s `LARGE` through the on-demand path. */
    private val fetch: suspend (Candidate) -> Fetch,
    /** Persist that [Candidate] has no `LARGE` to give, so it is counted, not asked every run. */
    private val recordUnavailable: suspend (Candidate) -> Unit,
    /** Whether, and how long ago, a fetch of [Candidate] failed. */
    private val failure: (Candidate) -> Failure = { Failure.NONE },
    /** Persist that a fetch of [Candidate] failed, so the next run defers it instead of starting with it. */
    private val recordFailed: suspend (Candidate) -> Unit = {},
    /** Whether a catch-up is bringing rows in — the pass then waits, so its total is not moving. */
    private val catchingUp: () -> Boolean,
    /** Whether this device is on a metered network. SS-D9: the pass never fetches on one. */
    private val metered: () -> Boolean,
    /** Whether the device is below its free-disk floor. Asked before the walk and before each fetch. */
    private val lowOnSpace: () -> Boolean,
    /** The figures for the status line (SS-4c). `counts == null` keeps the last published counts. */
    private val publish: suspend (state: State, counts: Counts?) -> Unit,
    /** Written when the run settles (above) — a report, never read by this pass. */
    private val writeMarker: suspend (String) -> Unit,
    private val maxFilesPerRun: Int = DEFAULT_MAX_FILES_PER_RUN,
    private val maxBytesPerRun: Long = DEFAULT_MAX_BYTES_PER_RUN,
    private val maxConsecutiveFailures: Int = DEFAULT_MAX_CONSECUTIVE_FAILURES,
    private val publishEvery: Int = DEFAULT_PUBLISH_EVERY,
    private val report: (String) -> Unit = {},
) {

    /** One photo or video row as the pass sees it. */
    data class Candidate(val path: String, val contentId: String)

    /** A candidate's failure record: none, one young enough to defer it, or one old enough to retry. */
    enum class Failure { NONE, RECENT, STALE }

    sealed interface Fetch {
        /** The rung is on disk now; [bytes] counts against the run's byte budget. */
        data class Landed(val bytes: Long) : Fetch

        /** The relay definitely has no `LARGE` for this still — terminal, recorded. */
        data object Absent : Fetch

        /** Anything else: offline, a locked realm, an undecryptable manifest. Recorded, retried later. */
        data object Failed : Fetch
    }

    /**
     * What the status line says. ⚠ The pass's own vocabulary; the writer maps it onto
     * `PreviewBackfillStatus.STATE_*`, because `:file-service-proxy` knows nothing of Photos.
     */
    enum class State { DOWNLOADING, WAITING_WIFI, WAITING_CATCH_UP, LOW_SPACE, WAITING_CONNECTION, DONE }

    data class Counts(val total: Long, val present: Long, val unavailable: Long) {
        val done: Long get() = present + unavailable
    }

    /**
     * @property state what the run left on the status line.
     * @property complete the run settled — nothing left to ask — and the marker was written.
     * @property deferred stills skipped because a fetch of theirs failed recently.
     */
    data class Outcome(
        val state: State,
        val counts: Counts? = null,
        val fetched: Int = 0,
        val bytesFetched: Long = 0,
        val newlyUnavailable: Int = 0,
        val failed: Int = 0,
        val stoppedBy: String? = null,
        val skipped: String? = null,
        val complete: Boolean = false,
        val deferred: Long = 0,
    )

    suspend fun run(): Outcome {
        // ⚠ Order matters only for what the line says when several hold at once: the catch-up
        // first (it ends by itself, and the rows come first), then the network, then the disk.
        blocked()?.let { (state, why) ->
            safePublish(state, null)
            return Outcome(state = state, skipped = why).also(::log)
        }

        val rows = candidates()
            ?: return Outcome(state = State.DOWNLOADING, skipped = "the store cannot enumerate files").also(::log)

        var total = 0L
        var present = 0L
        var unavailable = 0L
        var deferred = 0L
        var missingCount = 0L
        val fresh = ArrayList<Candidate>()
        val retried = ArrayList<Candidate>()
        for (candidate in rows) {
            currentCoroutineContext().ensureActive()
            total++
            if (present(candidate)) {
                present++
                continue
            }
            if (recordedUnavailable(candidate)) {
                unavailable++
                continue
            }
            // ⚠ Only a run's worth of each kind is kept, so a library of 100 000 missing stills
            // costs the walk's stats and two bounded lists, never a list of the whole library.
            when (failure(candidate)) {
                Failure.RECENT -> deferred++
                Failure.STALE -> {
                    missingCount++
                    if (retried.size < maxFilesPerRun) retried += candidate
                }
                Failure.NONE -> {
                    missingCount++
                    if (fresh.size < maxFilesPerRun) fresh += candidate
                }
            }
        }
        // A still that never failed always goes before one that did.
        val missing = (fresh + retried).take(maxFilesPerRun)

        if (missingCount == 0L) {
            val counts = Counts(total, present, unavailable)
            // ⚠ An empty walk is not a finished library: it is a store whose rows are not here yet.
            val settled = total > 0
            if (settled) writeMarker(MARKER)
            safePublish(State.DONE, counts)
            return Outcome(state = State.DONE, counts = counts, complete = settled, deferred = deferred).also(::log)
        }
        safePublish(State.DOWNLOADING, Counts(total, present, unavailable))

        var fetched = 0
        var bytes = 0L
        var newlyUnavailable = 0
        var failed = 0
        var consecutiveFailures = 0
        var stoppedBy: String? = null
        var endState = State.DOWNLOADING
        var sincePublish = 0

        for (candidate in missing) {
            currentCoroutineContext().ensureActive()
            if (bytes >= maxBytesPerRun) {
                stoppedBy = "budget"
                break
            }
            // ⚠ Asked again per fetch: the network can change under a run, and a phone walking off
            // Wi-Fi must stop here, not after the budget.
            if (metered()) {
                stoppedBy = "metered network"
                endState = State.WAITING_WIFI
                break
            }
            if (lowOnSpace()) {
                stoppedBy = "free-disk floor"
                endState = State.LOW_SPACE
                break
            }
            when (val result = fetch(candidate)) {
                is Fetch.Landed -> {
                    fetched++
                    present++
                    bytes += result.bytes
                    consecutiveFailures = 0
                }
                Fetch.Absent -> {
                    recordUnavailable(candidate)
                    newlyUnavailable++
                    unavailable++
                    consecutiveFailures = 0
                }
                Fetch.Failed -> {
                    recordFailed(candidate)
                    failed++
                    deferred++
                    consecutiveFailures++
                }
            }
            if (consecutiveFailures >= maxConsecutiveFailures) {
                stoppedBy = "no connection"
                endState = State.WAITING_CONNECTION
                break
            }
            if (++sincePublish >= publishEvery) {
                sincePublish = 0
                safePublish(State.DOWNLOADING, Counts(total, present, unavailable))
            }
        }
        // The list was capped at the per-run file budget; one that held fewer than were missing
        // means more wait for the next run.
        if (stoppedBy == null && missing.size < missingCount) stoppedBy = "budget"

        val counts = Counts(total, present, unavailable)
        // Settled: every still asked this run got an answer, and none was left unasked.
        val complete = stoppedBy == null
        if (complete) {
            endState = State.DONE
            writeMarker(MARKER)
        }
        safePublish(endState, counts)
        return Outcome(
            state = endState,
            counts = counts,
            fetched = fetched,
            bytesFetched = bytes,
            newlyUnavailable = newlyUnavailable,
            failed = failed,
            stoppedBy = stoppedBy,
            complete = complete,
            deferred = deferred,
        ).also(::log)
    }

    /**
     * ⚠ The line is a report: a status write that throws (a busy store) must not end the run that
     * would have fetched, or withhold the marker. Cancellation still ends it.
     */
    private suspend fun safePublish(state: State, counts: Counts?) {
        try {
            publish(state, counts)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            report("LargePreviewBackfill -> could not publish $state — $e")
        }
    }

    private fun blocked(): Pair<State, String>? = when {
        catchingUp() -> State.WAITING_CATCH_UP to "a catch-up is running"
        metered() -> State.WAITING_WIFI to "the network is metered"
        lowOnSpace() -> State.LOW_SPACE to "the device is below its free-disk floor"
        else -> null
    }

    private fun log(outcome: Outcome) {
        report(
            "LargePreviewBackfill -> " +
                (outcome.skipped?.let { "waiting: $it" }
                    ?: ("fetched ${outcome.fetched} LARGE (${outcome.bytesFetched} B)" +
                        (if (outcome.newlyUnavailable > 0) ", ${outcome.newlyUnavailable} unavailable (recorded)" else "") +
                        (if (outcome.failed > 0) ", ${outcome.failed} failed" else "") +
                        (if (outcome.deferred > 0) ", ${outcome.deferred} deferred" else "") +
                        (outcome.counts?.let { ", ${it.done} of ${it.total} accounted for" } ?: "") +
                        (outcome.stoppedBy?.let { ", stopped by $it" } ?: ""))) +
                (if (outcome.complete) " — complete" else ""),
        )
    }

    companion object {
        /**
         * Bump to make every device ask again for what it recorded as unavailable — a relay fix, a
         * mint that now succeeds. Also the marker's value, so a bump re-arms that too.
         */
        const val FORMAT = "v1"

        /** The completion marker's value. */
        const val MARKER = "large-$FORMAT"

        /**
         * How long a recorded "unavailable" stands before the relay is asked again. ⚠ PROVISIONAL.
         * ABSENT is often a *not yet*: a legacy upload the byte holder mints overnight
         * (`BackfillThumbnailClasses`), a thumbnail PUT trailing its row. A day lets the line say
         * "has no preview" today and still pick the rung up tomorrow.
         */
        const val UNAVAILABLE_REVALIDATE_INTERVAL_MS = 24L * 60 * 60 * 1000

        /** How long a failed fetch defers its still before it is asked again (last). ⚠ PROVISIONAL. */
        const val FAILED_RETRY_INTERVAL_MS = 24L * 60 * 60 * 1000

        /**
         * Stills fetched per run. ⚠⚠ **PROVISIONAL — §14's estimate, not a measurement** (SS-4a owes
         * it): a `LARGE` is ~15 KB, so 500 is ~7.5 MB and a few minutes on Wi-Fi. A 5,000-photo
         * library drains in ten runs.
         */
        const val DEFAULT_MAX_FILES_PER_RUN = 500

        /**
         * Bytes fetched per run. ⚠⚠ **PROVISIONAL** as above: 500 stills at the 15 KB estimate,
         * with headroom for the 48 KB cap (`MAX_LARGE_THUMBNAIL_BYTES`) on a library of busy frames.
         */
        const val DEFAULT_MAX_BYTES_PER_RUN = 16L * 1024 * 1024

        /**
         * Failed fetches in a row before the run gives up and says it is waiting for a connection.
         * ⚠ PROVISIONAL. Low on purpose: an offline phone must not walk its whole budget of
         * timeouts, and a real gap in the library is an `Absent`, which resets the streak.
         */
        const val DEFAULT_MAX_CONSECUTIVE_FAILURES = 5

        /** Fetches between two progress writes, so the line moves while a run is going. */
        const val DEFAULT_PUBLISH_EVERY = 25
    }
}
