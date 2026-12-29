package org.tenshu.core.common.di

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.koin.dsl.koinApplication
import org.tenshu.core.common.proxy.ProxyGraphClosedException
import org.tenshu.core.core.TContext
import org.tenshu.core.request.RoProvider
import org.tenshu.core.request.roProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A component looked up on `coreCommonModule`'s Koin-backed [TContext] after its graph closed.
 *
 * The incident (2026-12-20, a real iPhone): Photos' graph was closed and rebuilt after a fenced
 * store, and work still running on the old graph (the feed's page load, the sync pill's heartbeat
 * tick) asked it for its `RoProvider`. A closed Koin answers null, the accessor's cast threw
 * `NullPointerException`, and the app aborted twice.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ClosedGraphLookupTest {

    private fun context(): Pair<org.koin.core.Koin, TContext> {
        val koin = koinApplication { modules(coreCommonModule()) }.koin
        return koin to koin.get<TContext>()
    }

    @Test
    fun aLiveGraphsUnboundComponentIsStillNull() {
        val (koin, ctx) = context()
        assertNull(ctx.components["not-a-component"])
        koin.close()
    }

    @Test
    fun aLookupOnAClosedGraphEndsAsTheGraphClosedCancellation() {
        val (koin, ctx) = context()
        koin.close()
        assertFailsWith<ProxyGraphClosedException> { ctx.roProvider() }
        assertFailsWith<ProxyGraphClosedException> { ctx.components[RoProvider.COMPONENT_ID] }
    }

    /** The shape of both aborts: a collector whose next element reaches the closed graph. */
    @Test
    fun workThatReachesAClosedGraphEndsQuietlyInsteadOfCrashing() = runTest {
        val (koin, ctx) = context()
        val uncaught = mutableListOf<Throwable>()
        val seen = mutableListOf<Int>()
        val job = launch(CoroutineExceptionHandler { _, t -> uncaught += t }) {
            flowOf(1, 2).flatMapLatest { n ->
                flow {
                    if (n == 2) {
                        koin.close()
                        ctx.roProvider()
                    }
                    emit(n)
                }
            }.collect { seen += it }
        }
        job.join()
        assertEquals(listOf(1), seen)
        assertTrue(job.isCompleted, "the collector ended")
        assertEquals(emptyList(), uncaught, "nothing reached the uncaught-exception handler")
    }
}
