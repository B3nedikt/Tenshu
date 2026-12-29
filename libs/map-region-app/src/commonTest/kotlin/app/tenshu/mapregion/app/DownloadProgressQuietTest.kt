package app.tenshu.mapregion.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A failed progress stream must never fail the download it is collected beside: every caller launches
 * the collector as a sibling of the `downloadRegion` call in one scope, so a throw there cancelled the
 * call while Control landed the bytes, and Photos' setup said the map had not downloaded.
 */
class DownloadProgressQuietTest {

    private fun failingProgress(): Flow<Long> = flow {
        emit(1_000L)
        throw IllegalStateException("stream ended with an error")
    }

    /** The callers' shape: the collector and the download share one scope. */
    private suspend fun downloadBeside(progress: Flow<Long>, landed: CompletableDeferred<Boolean>, seen: MutableList<Long>): Boolean =
        coroutineScope {
            val ticks = launch { progress.collect { seen += it } }
            try {
                landed.await()
            } finally {
                ticks.cancel()
            }
        }

    @Test
    fun aFailedProgressStreamLeavesTheDownloadsAnswer() = runTest {
        val landed = CompletableDeferred<Boolean>()
        val seen = mutableListOf<Long>()
        launch { landed.complete(true) }
        val result = downloadBeside(failingProgress().quietOnFailure(), landed, seen)
        assertTrue(result, "the download's own answer, not the progress stream's failure")
        assertEquals(listOf(1_000L), seen, "the ticks before the failure still arrive")
    }

    /** ...but the caller's own cancellation is never swallowed: a screen that leaves stops collecting. */
    @Test
    fun aCancelledCallerStillStopsTheProgress() = runTest {
        var finished = false
        val collector = launch {
            try {
                flow<Long> { emit(1L); awaitCancellation() }.quietOnFailure().collect { }
            } catch (e: CancellationException) {
                throw e
            }
            finished = true
        }
        runCurrent()
        collector.cancel()
        runCurrent()
        assertTrue(collector.isCancelled)
        assertFalse(finished, "the cancellation propagated instead of ending the flow quietly")
    }
}
