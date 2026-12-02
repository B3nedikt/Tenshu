package org.tenshu.sync.proxy

import org.tenshu.sync.common.EmitWaitResult
import org.tenshu.sync.common.SyncBlockEmitter

/**
 * The [SyncBlockEmitter] a process hands to code that cannot name the session it runs for: the
 * process-wide `SyncBlockEmitterHolder`, and through it every operation factory and sweep.
 *
 * A process has one sync engine and one [SyncObserver] per client session ([SyncEngineHolder]).
 * The outbound queues are relations in the one store, so a block may be queued through any
 * observer. What belongs to a session is its emit consumer: the saves it has taken and not yet
 * sealed, and the task lanes it stages into. So:
 *
 *  - a block is emitted through [runtime], the observer of the session that built the runtime,
 *    which lives as long as the runtime does;
 *  - a wait or a lane event goes to **every** live session, because the session whose saves the
 *    caller means is not known here and one of them is it.
 *
 * ⚠⚠ Never a single "current" session's observer. That one stops consuming when its app
 * disconnects, and while it lives its queue is not the caller's.
 *
 * ⚠ A caller that does know its session asks that session alone
 * (`SyncBlockEmitterHolder.awaitEmitIdle(executionContext)`): this covers the others' backlog too.
 */
internal class RuntimeSyncBlockEmitter(
    private val runtime: SyncObserver,
    private val sessions: SessionSyncObservers,
) : SyncBlockEmitter by runtime {

    override suspend fun awaitEmitIdle() {
        awaitEmitIdleResult()
    }

    /**
     * ⚠ Sealed only when every session asked says so. Which session the caller's saves went through
     * is not known here, so one consumer that went away during the wait leaves the answer open.
     */
    override suspend fun awaitEmitIdleResult(): EmitWaitResult = everySessionResult { it.awaitEmitIdleResult() }

    override suspend fun openSyncLane(laneId: String) = everySession { it.openSyncLane(laneId) }

    override suspend fun checkpointSyncLane(laneId: String) = everySession { it.checkpointSyncLane(laneId) }

    override suspend fun closeSyncLane(laneId: String) {
        closeSyncLaneResult(laneId)
    }

    override suspend fun closeSyncLaneResult(laneId: String): EmitWaitResult = everySessionResult { it.closeSyncLaneResult(laneId) }

    private suspend inline fun everySession(event: (SyncObserver) -> Unit) = asked().forEach { event(it) }

    private suspend inline fun everySessionResult(event: (SyncObserver) -> EmitWaitResult): EmitWaitResult =
        EmitWaitResult.of(asked().map { event(it) })

    /** [runtime] too, listed or not: a wiring that registers no session still has its own observer. */
    private fun asked(): List<SyncObserver> {
        val live = sessions.answering().map { it.observer }
        return if (live.any { it === runtime }) live else live + runtime
    }
}
