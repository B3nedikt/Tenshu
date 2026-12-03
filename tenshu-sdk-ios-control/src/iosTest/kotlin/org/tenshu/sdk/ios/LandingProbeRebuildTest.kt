package org.tenshu.sdk.ios

import app.tenshu.control.data.SyncRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.tenshu.core.TResult
import org.tenshu.core.common.proxy.ProxyGraphClosedException
import org.tenshu.sync.UnlockStatus
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Pins `ios-shared-store-sqlite.md` B.25 (443): Control's launch-time landing probe answers from
 * the graph that serves when it returns. On the first launch of a migrating upgrade the shared
 * store's host rebuilt Control's graph (JOB_FINISHED) while `ControlRootView`'s
 * `landingStateKey()` was in flight on the old one; the old graph's answer must not stand, and
 * its teardown must not escape to the Swift caller.
 *
 * The rebuild is what [ControlSurface.installSyncRepository] stands in for: `rebuildRealRuntime`
 * reinstalls every `installed*` seam over the new graph.
 */
class LandingProbeRebuildTest {

    /** A sync repository whose unlock-status read waits at [gate], then runs [whenReleased]. */
    private class GatedSyncRepository(
        private val gate: CompletableDeferred<Unit>? = null,
        private val whenReleased: () -> Unit = {},
    ) : SyncRepository by NotConnectedControlSyncRepository() {
        val started = CompletableDeferred<Unit>()
        var unlockReads = 0
        private val notConnected = NotConnectedControlSyncRepository()

        override suspend fun getUnlockStatus(): TResult<UnlockStatus> {
            unlockReads++
            started.complete(Unit)
            gate?.await()
            whenReleased()
            return notConnected.getUnlockStatus()
        }
    }

    private fun <T> withSeam(body: () -> T): T = try {
        body()
    } finally {
        ControlSurface.installSyncRepository(NotConnectedControlSyncRepository())
    }

    @Test
    fun aProbeWhoseGraphWasClosedUnderIt_isAskedAgainOverTheRebuiltGraph_notThrownToSwift() = withSeam {
        runTest {
            val gate = CompletableDeferred<Unit>()
            // The closed graph's last resort (`LocalTaskExecutor.buildResult`): a cancellation.
            val old = GatedSyncRepository(gate) { throw ProxyGraphClosedException(null) }
            val rebuilt = GatedSyncRepository()
            ControlSurface.installSyncRepository(old)

            val probe = async { runCatching { ControlSurface.landingStateKey() } }
            old.started.await()
            ControlSurface.installSyncRepository(rebuilt)
            gate.complete(Unit)

            val outcome = probe.await()
            assertEquals(null, outcome.exceptionOrNull(), "the old graph's teardown must not reach the caller")
            assertEquals(1, rebuilt.unlockReads, "the probe is asked again over the rebuilt graph")
        }
    }

    @Test
    fun anAnswerFromTheGraphThatWasReplaced_doesNotStand() = withSeam {
        runTest {
            val gate = CompletableDeferred<Unit>()
            val old = GatedSyncRepository(gate)
            val rebuilt = GatedSyncRepository()
            ControlSurface.installSyncRepository(old)

            val probe = async { ControlSurface.isRealmDevice() }
            old.started.await()
            ControlSurface.installSyncRepository(rebuilt)
            gate.complete(Unit)
            probe.await()

            assertEquals(1, rebuilt.unlockReads, "the rebuilt graph is the one that answers")
        }
    }

    @Test
    fun withNoRebuild_theProbeIsAskedOnce() = withSeam {
        runTest {
            val only = GatedSyncRepository()
            ControlSurface.installSyncRepository(only)

            assertEquals("first_time", ControlSurface.landingStateKey())
            assertEquals(1, only.unlockReads)
        }
    }
}
