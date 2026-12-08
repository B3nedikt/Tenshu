package org.tenshu.file.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.file.proxy.LargePreviewBackfill.Candidate
import org.tenshu.file.proxy.LargePreviewBackfill.Counts
import org.tenshu.file.proxy.LargePreviewBackfill.Fetch
import org.tenshu.file.proxy.LargePreviewBackfill.State
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The preview backfill's decisions (`suite-sync-status.md` §14.2, SS-4b): its gates, its budget, its
 * marker and its unavailable ledger — over fakes, so each rule is pinned on its own.
 */
class LargePreviewBackfillTest {

    private class World(
        stills: Int,
        presentAt: Set<Int> = emptySet(),
        unavailableAt: Set<Int> = emptySet(),
    ) {
        val candidates = (0 until stills).map { Candidate(path = "/p/$it.jpg", contentId = "c$it") }
        val present = presentAt.map { "c$it" }.toMutableSet()
        val unavailable = unavailableAt.map { "c$it" }.toMutableSet()
        val fetched = mutableListOf<String>()
        val published = mutableListOf<Pair<State, Counts?>>()
        val markers = mutableListOf<String>()
        var catchingUp = false
        var metered = false
        var lowOnSpace = false
        var publishThrows = false

        /** Failure records per content id; a failed fetch records [LargePreviewBackfill.Failure.RECENT]. */
        val failures = mutableMapOf<String, LargePreviewBackfill.Failure>()

        /** What the relay answers per content id; anything unlisted lands at [landedBytes]. */
        val answers = mutableMapOf<String, Fetch>()
        var landedBytes = 15_000L

        /** Flipped by a fetch, to model a network that changes under a run. */
        var afterFetch: (Int) -> Unit = {}

        fun pass(
            maxFiles: Int = LargePreviewBackfill.DEFAULT_MAX_FILES_PER_RUN,
            maxBytes: Long = LargePreviewBackfill.DEFAULT_MAX_BYTES_PER_RUN,
            maxFailures: Int = LargePreviewBackfill.DEFAULT_MAX_CONSECUTIVE_FAILURES,
            publishEvery: Int = LargePreviewBackfill.DEFAULT_PUBLISH_EVERY,
            enumerate: Boolean = true,
        ) = LargePreviewBackfill(
            candidates = { if (enumerate) candidates.asSequence() else null },
            present = { it.contentId in present },
            recordedUnavailable = { it.contentId in unavailable },
            fetch = { candidate ->
                fetched += candidate.contentId
                val answer = answers[candidate.contentId] ?: Fetch.Landed(landedBytes)
                if (answer is Fetch.Landed) present += candidate.contentId
                afterFetch(fetched.size)
                answer
            },
            recordUnavailable = { unavailable += it.contentId },
            failure = { failures[it.contentId] ?: LargePreviewBackfill.Failure.NONE },
            recordFailed = { failures[it.contentId] = LargePreviewBackfill.Failure.RECENT },
            catchingUp = { catchingUp },
            metered = { metered },
            lowOnSpace = { lowOnSpace },
            publish = { state, counts ->
                if (publishThrows) error("store busy")
                published += state to counts
            },
            writeMarker = { markers += it },
            maxFilesPerRun = maxFiles,
            maxBytesPerRun = maxBytes,
            maxConsecutiveFailures = maxFailures,
            publishEvery = publishEvery,
        )
    }

    // --- the gates --------------------------------------------------------------------------------

    @Test
    fun aMeteredNetworkFetchesNothingAndSaysWaitingForWifi() = runTest {
        val world = World(stills = 10).apply { metered = true }

        val outcome = world.pass().run()

        assertEquals(State.WAITING_WIFI, outcome.state)
        assertTrue(world.fetched.isEmpty(), "SS-D9: not one fetch on a metered network")
        assertEquals(listOf<Pair<State, Counts?>>(State.WAITING_WIFI to null), world.published, "the reason changes; the counts are kept")
        assertTrue(world.markers.isEmpty())
    }

    @Test
    fun aRunStopsTheMomentTheNetworkTurnsMetered() = runTest {
        val world = World(stills = 10)
        world.afterFetch = { n -> if (n == 3) world.metered = true }

        val outcome = world.pass().run()

        assertEquals(3, world.fetched.size, "the walk off Wi-Fi ends the run before the next fetch")
        assertEquals(State.WAITING_WIFI, outcome.state)
        assertEquals(State.WAITING_WIFI to Counts(total = 10, present = 3, unavailable = 0), world.published.last())
    }

    @Test
    fun aCatchUpWaitsBeforeTheWalkSoTheTotalIsNotMoving() = runTest {
        val world = World(stills = 10).apply { catchingUp = true }

        val outcome = world.pass().run()

        assertEquals(State.WAITING_CATCH_UP, outcome.state)
        assertTrue(world.fetched.isEmpty())
        assertEquals(listOf<Pair<State, Counts?>>(State.WAITING_CATCH_UP to null), world.published)
    }

    @Test
    fun theCatchUpIsNamedBeforeTheNetworkWhenBothHold() = runTest {
        val world = World(stills = 1).apply { catchingUp = true; metered = true; lowOnSpace = true }
        assertEquals(State.WAITING_CATCH_UP, world.pass().run().state)
    }

    @Test
    fun theFreeDiskFloorStopsTheRunAndSaysSo() = runTest {
        val before = World(stills = 5).apply { lowOnSpace = true }
        assertEquals(State.LOW_SPACE, before.pass().run().state)
        assertTrue(before.fetched.isEmpty())

        val during = World(stills = 5)
        during.afterFetch = { n -> if (n == 2) during.lowOnSpace = true }
        val outcome = during.pass().run()
        assertEquals(2, during.fetched.size)
        assertEquals(State.LOW_SPACE, outcome.state)
        assertFalse(outcome.complete)
    }

    // --- the budget -------------------------------------------------------------------------------

    @Test
    fun theFileBudgetBoundsARunAndTheNextRunResumes() = runTest {
        val world = World(stills = 12)

        val first = world.pass(maxFiles = 5).run()
        assertEquals(5, first.fetched)
        assertEquals("budget", first.stoppedBy)
        assertEquals(State.DOWNLOADING, first.state, "a budget stop is progress, not a reason to wait")
        assertTrue(world.markers.isEmpty())

        world.pass(maxFiles = 5).run()
        val third = world.pass(maxFiles = 5).run()
        assertEquals(12, world.fetched.size, "each still is fetched exactly once across runs")
        assertEquals(12, world.fetched.toSet().size)
        assertTrue(third.complete)
    }

    @Test
    fun theByteBudgetBoundsARun() = runTest {
        val world = World(stills = 10).apply { landedBytes = 40_000 }

        val outcome = world.pass(maxBytes = 100_000).run()

        // 40 + 40 + 40 crosses 100 KB; the check before the fourth fetch stops the run.
        assertEquals(3, outcome.fetched)
        assertEquals(120_000, outcome.bytesFetched)
        assertEquals("budget", outcome.stoppedBy)
    }

    @Test
    fun theDefaultBudgetIsTheProvisionalEstimate() {
        // ⚠ PROVISIONAL (SS-4a owes the measurement). Pinned so a change is a decision, not a drift.
        assertEquals(500, LargePreviewBackfill.DEFAULT_MAX_FILES_PER_RUN)
        assertEquals(16L * 1024 * 1024, LargePreviewBackfill.DEFAULT_MAX_BYTES_PER_RUN)
        assertEquals(30L * 60 * 1000, LARGE_PREVIEW_BACKFILL_PERIOD_MS)
        assertEquals(24L * 60 * 60 * 1000, LargePreviewBackfill.UNAVAILABLE_REVALIDATE_INTERVAL_MS)
        assertEquals(24L * 60 * 60 * 1000, LargePreviewBackfill.FAILED_RETRY_INTERVAL_MS)
    }

    // --- the marker and the count -----------------------------------------------------------------

    @Test
    fun theMarkerIsWrittenOnlyWhenEveryStillIsAccountedFor() = runTest {
        val world = World(stills = 4, presentAt = setOf(0), unavailableAt = setOf(1))

        val outcome = world.pass().run()

        assertTrue(outcome.complete)
        assertEquals(State.DONE, outcome.state)
        assertEquals(listOf(LargePreviewBackfill.MARKER), world.markers)
        assertEquals(State.DONE to Counts(total = 4, present = 3, unavailable = 1), world.published.last())
        assertEquals(listOf("c2", "c3"), world.fetched, "present and recorded stills are never fetched")
    }

    @Test
    fun aServedLibraryFetchesNothingAndStillReportsDone() = runTest {
        val world = World(stills = 3, presentAt = setOf(0, 1, 2))

        val outcome = world.pass().run()

        assertTrue(world.fetched.isEmpty())
        assertTrue(outcome.complete)
        assertEquals(listOf<Pair<State, Counts?>>(State.DONE to Counts(3, 3, 0)), world.published)
    }

    @Test
    fun aFailedFetchIsRecordedAndDeferredSoTheRunSettlesWithoutCountingIt() = runTest {
        val world = World(stills = 3).apply { answers["c1"] = Fetch.Failed }

        val outcome = world.pass().run()

        assertTrue(outcome.complete, "nothing is left to ask: the marker opens the index pass (SS-D12)")
        assertEquals(listOf(LargePreviewBackfill.MARKER), world.markers)
        assertEquals(1, outcome.deferred)
        assertEquals(Counts(total = 3, present = 2, unavailable = 0), outcome.counts, "a failure is never counted done")
        assertEquals(LargePreviewBackfill.Failure.RECENT, world.failures["c1"])

        world.fetched.clear()
        world.pass().run()
        assertTrue(world.fetched.isEmpty(), "a recent failure is deferred, not asked again at once")
    }

    @Test
    fun stillsThatFailForGoodNeverStarveTheRest() = runTest {
        // Five stills at the head of the store that can never be fetched (a realm this device lost).
        val world = World(stills = 20)
        (0 until 5).forEach { world.answers["c$it"] = Fetch.Failed }

        val first = world.pass(maxFailures = 5).run()
        assertEquals(State.WAITING_CONNECTION, first.state)
        assertEquals(5, world.fetched.size)

        val second = world.pass(maxFailures = 5).run()
        assertTrue(second.complete, "the next run skips them and reaches the other fifteen")
        assertEquals(Counts(total = 20, present = 15, unavailable = 0), second.counts)
        assertEquals(listOf(LargePreviewBackfill.MARKER), world.markers)
    }

    @Test
    fun aStaleFailureIsAskedAgainButAfterEveryStillThatNeverFailed() = runTest {
        val world = World(stills = 4)
        world.failures["c0"] = LargePreviewBackfill.Failure.STALE
        world.failures["c1"] = LargePreviewBackfill.Failure.STALE

        world.pass().run()

        assertEquals(listOf("c2", "c3", "c0", "c1"), world.fetched)
    }

    @Test
    fun aStaleFailureDoesNotTakeABudgetSlotFromAStillThatNeverFailed() = runTest {
        val world = World(stills = 4)
        world.failures["c0"] = LargePreviewBackfill.Failure.STALE

        val outcome = world.pass(maxFiles = 2).run()

        assertEquals(listOf("c1", "c2"), world.fetched)
        assertEquals("budget", outcome.stoppedBy)
        assertFalse(outcome.complete)
    }

    @Test
    fun anEmptyWalkWritesNoMarker() = runTest {
        val world = World(stills = 0)

        val outcome = world.pass().run()

        assertFalse(outcome.complete, "a store whose rows have not arrived is not a finished library")
        assertTrue(world.markers.isEmpty(), "or the index pass would start before the LARGE pass (SS-D12)")
    }

    @Test
    fun aStatusWriteThatThrowsDoesNotEndTheRunOrWithholdTheMarker() = runTest {
        val world = World(stills = 3).apply { publishThrows = true }

        val outcome = world.pass().run()

        assertEquals(3, world.fetched.size)
        assertTrue(outcome.complete)
        assertEquals(listOf(LargePreviewBackfill.MARKER), world.markers)
    }

    @Test
    fun theTotalIsFixedForTheRun() = runTest {
        val world = World(stills = 60)

        world.pass(publishEvery = 10).run()

        val totals = world.published.mapNotNull { it.second?.total }.toSet()
        assertEquals(setOf(60L), totals, "every publish in a run divides by the same total")
        val dones = world.published.mapNotNull { it.second?.done }
        assertEquals(dones.sorted(), dones, "the count only moves forward within a run")
        assertTrue(world.published.size > 2, "progress is published while the run goes")
    }

    // --- the unavailable ledger -------------------------------------------------------------------

    @Test
    fun aStillTheRelayHasNoLargeForIsRecordedOnceAndCounted() = runTest {
        val world = World(stills = 3).apply { answers["c1"] = Fetch.Absent }

        val first = world.pass().run()

        assertEquals(1, first.newlyUnavailable)
        assertTrue("c1" in world.unavailable)
        assertTrue(first.complete, "an unavailable still counts as accounted for, so 'All' is reachable")

        val second = world.pass().run()
        assertEquals(listOf("c0", "c1", "c2"), world.fetched, "never asked again")
        assertEquals(Counts(total = 3, present = 2, unavailable = 1), second.counts)
    }

    @Test
    fun anOfflineRunGivesUpAfterAFewFailuresAndSaysWaitingForAConnection() = runTest {
        val world = World(stills = 50)
        world.candidates.forEach { world.answers[it.contentId] = Fetch.Failed }

        val outcome = world.pass(maxFailures = 5).run()

        assertEquals(5, world.fetched.size, "an offline phone does not walk its whole budget of timeouts")
        assertEquals(State.WAITING_CONNECTION, outcome.state)
        assertTrue(world.unavailable.isEmpty(), "a failure is never recorded as unavailable")
    }

    @Test
    fun anAbsentAnswerResetsTheFailureStreak() = runTest {
        val world = World(stills = 6)
        listOf("c0", "c1", "c3", "c4").forEach { world.answers[it] = Fetch.Failed }
        world.answers["c2"] = Fetch.Absent

        val outcome = world.pass(maxFailures = 3).run()

        assertEquals(6, world.fetched.size, "two failures, an answer, two failures: never three in a row")
        assertEquals(State.DONE, outcome.state, "every still answered or deferred: the run settled")
        assertEquals(4, outcome.deferred)
    }

    @Test
    fun aStoreThatCannotEnumerateWritesNothing() = runTest {
        val world = World(stills = 3)

        val outcome = world.pass(enumerate = false).run()

        assertTrue(world.published.isEmpty())
        assertTrue(world.markers.isEmpty())
        assertNull(outcome.counts)
    }
}
