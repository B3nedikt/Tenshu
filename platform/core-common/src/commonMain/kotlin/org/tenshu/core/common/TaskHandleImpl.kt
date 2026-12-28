package org.tenshu.core.common

import kotlinx.coroutines.Deferred
import org.tenshu.core.Data
import org.tenshu.core.TResult
import org.tenshu.core.TaskHandle

/**
 * Default [TaskHandle] — wraps the in-flight client-side [Deferred] that drives
 * the IPC round-trip plus the wire-cancel hook. Built by
 * [DefaultInteractorProvider] for [org.tenshu.core.trait.BackgroundOperation]
 * ops (Phase L2, `docs/proposals/core-background-processing.md` §8).
 */
class TaskHandleImpl<T : Data?>(
    override val taskId: String,
    private val deferred: Deferred<TResult<T>>,
    private val onWireCancel: () -> Unit,
) : TaskHandle<T> {

    override suspend fun await(): TResult<T> = deferred.await()

    override fun cancel() {
        // The wait first: Android answers a stopped call with nothing, which must not reach an
        // awaiter as a reply. In-process, cancelling the Deferred *is* the cancel (it unwinds
        // LocalTaskExecutor's suspending IO loop) and the wire cancel is a no-op.
        deferred.cancel()
        onWireCancel()
    }
}
