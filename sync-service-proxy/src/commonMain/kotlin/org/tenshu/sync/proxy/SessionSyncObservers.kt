package org.tenshu.sync.proxy

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The [SyncObserver] of each client session that is still alive, with the scope its emit consumer
 * runs on. See `RealmRegistry.sessionObservers`.
 */
internal class SessionSyncObservers {
    /** A session's observer and the scope that ends with the session. */
    class Session(val observer: SyncObserver, val scope: CoroutineScope)

    /** The barrier placed behind the saves [observer] held at the unlock edge now being taken. */
    private class HeldSeal(val observer: SyncObserver, val barrier: SyncObserver.EmitBarrier)

    private val lock = reentrantLock()
    private val sessions = ArrayList<Session>()

    /**
     * One entry per observer the unlock edge in progress has handed its held saves over for. Empty
     * outside an edge: [sealHeldSaves] clears it when it answers `true`, [discardHeldSeals] on a
     * lock, and an entry goes with its session. Guarded by [lock].
     */
    private val heldSeals = ArrayList<HeldSeal>()

    /** How many barriers the unlock edge in progress is keeping. */
    internal val heldSealCount: Int get() = lock.withLock { heldSeals.size }

    fun add(observer: SyncObserver, scope: CoroutineScope) = lock.withLock {
        if (sessions.none { it.observer === observer }) sessions += Session(observer, scope)
    }

    /** A session that has ended has no emit consumer left, so its observer has nothing to replay into. */
    fun remove(observer: SyncObserver) = lock.withLock {
        heldSeals.removeAll { it.observer === observer }
        sessions.removeAll { it.observer === observer }
    }

    /** The realm locked: the edge the kept barriers belong to is over, and the next one places its own. */
    fun discardHeldSeals() = lock.withLock { heldSeals.clear() }

    /** Every listed session, answering or not. ⚠ `StrandApply` needs the ones that cannot answer: one of them refuses its pass. */
    fun all(): List<Session> = lock.withLock { sessions.toList() }

    /**
     * The sessions whose emit consumer can still answer.
     *
     * ⚠⚠ By `isActive`, not by membership. A session leaves the list when its Job COMPLETES, and a
     * cancelled Job stays incomplete for as long as a child holds it (an upload inside a
     * `NonCancellable` span, up to its timeout). In that window the consumer is gone, and a caller
     * that awaited it from another scope (the lease sweep, the fan-out of a shared wait) would wait
     * that long for nothing, holding up every other app's lane.
     */
    fun answering(): List<Session> = lock.withLock { sessions.filter { it.scope.isActive } }

    /** Seals and closes the lane [laneId] on whichever session staged into it; a no-op on the rest. */
    suspend fun closeLane(laneId: String) = answering().forEach { it.observer.closeSyncLane(laneId) }

    /**
     * Hands the saves each answering session held while the realm was locked to that session's emit
     * consumer, and waits for every one of them to be sealed, for at most [boundMs] in all. [first]
     * is the runtime's own observer: it goes first, listed or not, and is awaited directly, its
     * consumer being on the runtime's scope like this caller.
     *
     * Returns `true` when every consumer that is still there has sealed. A session cancelled before
     * the call is not asked: its saves are handed to [first] instead
     * ([SyncObserver.handOverSavesTo]). One cancelled during the wait is not waited for; what it
     * still holds is adopted when its Job completes.
     *
     * ⚠⚠ `false` when [boundMs] ran out on a consumer that is alive and has not answered, or a
     * cancelled session's consumer has not stopped yet. The caller
     * is the scheduler's enable edge, under its tick lock: it must not publish held content yet (a
     * row is in the outbound queue before its bytes go), and it asks again on its next tick. Nothing
     * is lost and nothing is sealed twice: a held save is handed over exactly once, here, and stays
     * with the consumer it was handed to, which seals it whenever it gets its turn.
     *
     * ⚠⚠ Progress is kept across calls. The barrier that says "this observer's held saves are
     * sealed" is placed ONCE, right behind them, and every later call of the same edge waits on that
     * one ([heldSealFor]). A call that queued its own would put it behind everything saved since, and
     * a session that keeps saving with a consumer slower than the bound (a bulk import, a photo
     * backup) would never satisfy the edge. Once a barrier is reached its observer is done for this
     * edge, whatever newer work is queued behind it.
     *
     * ⚠⚠ Each other wait is a job on the session's OWN scope, joined from here. A session can be
     * cancelled while it is being waited for: its consumer is gone at once, while its Job may stay
     * incomplete for as long as a child runs uncancellably. A job on the session's scope is cancelled
     * with the session, so the join returns then, and returns at once for a scope that is already
     * cancelled. ⚠ Unconfined, so that ending the wait needs no turn of the session's dispatcher.
     */
    suspend fun sealHeldSaves(first: SyncObserver, boundMs: Long = SEAL_HELD_SAVES_BOUND_MS): Boolean {
        // A session cancelled and still listed (its Job held open by an uncancellable child)
        // answers nothing, and what it holds is adopted only when the Job completes. Its saves go
        // to [first] now, ahead of [first]'s barrier, so this edge seals them before any held
        // content goes. ⚠ Not before its consumer has stopped: until then the consumer may still
        // be sealing what is queued, so the edge waits for the next tick.
        for (session in all()) {
            if (session.observer === first || session.scope.isActive) continue
            if (!session.observer.consumerFinished) return false
            session.observer.handOverSavesTo(first)
        }
        val others = answering().filterNot { it.observer === first }
        // A session that stopped answering since the last call is not waited for any more.
        lock.withLock { heldSeals.removeAll { seal -> seal.observer !== first && others.none { it.observer === seal.observer } } }
        val firstBarrier = heldSealFor(first)
        val barriers = others.map { it to heldSealFor(it.observer) }
        val waits = mutableListOf<Job>()
        try {
            val sealed = withTimeoutOrNull(boundMs) {
                if (!firstBarrier.reached) first.awaitEmitBarrier(firstBarrier)
                barriers.forEach { (session, barrier) ->
                    if (barrier.reached) return@forEach
                    waits += session.scope.launch(Dispatchers.Unconfined) { session.observer.awaitEmitBarrier(barrier) }
                    waits.last().join()
                }
                true
            } ?: false
            if (sealed) discardHeldSeals()
            return sealed
        } finally {
            // A wait the bound cut short would otherwise stay parked on its session for that session's
            // life. ⚠ Only the wait: its barrier stays queued, for the next call to wait on.
            waits.forEach { if (!it.isCompleted) it.cancel() }
        }
    }

    /**
     * Hands [observer]'s held saves to its consumer and returns the barrier behind them: the one
     * this edge already placed, or a new one.
     *
     * ⚠⚠ A new one whenever a save was handed over just now, even with a barrier kept. Saves are only
     * held under a lock, so that is a second lock since the kept barrier was placed, one no tick saw
     * (a tick that sees it calls [discardHeldSeals]). The kept barrier is AHEAD of those saves and
     * says nothing about them.
     */
    private fun heldSealFor(observer: SyncObserver): SyncObserver.EmitBarrier = lock.withLock {
        val handed = observer.replayHeldSaves()
        val kept = heldSeals.firstOrNull { it.observer === observer }
        if (kept != null && handed == 0) return kept.barrier
        heldSeals.remove(kept)
        HeldSeal(observer, observer.placeEmitBarrier()).also { heldSeals += it }.barrier
    }

    companion object {
        /**
         * How long the unlock edge may hold the tick lock for consumers to seal their held saves. The
         * strand pass asks the same question under the same lock with the same bound
         * (`StrandApply.EMIT_IDLE_TIMEOUT_MS`). Short on purpose: running out loses nothing, it
         * only moves the held content to a later tick, while every tick of a process with one
         * wedged session pays the whole bound.
         */
        const val SEAL_HELD_SAVES_BOUND_MS: Long = 1_000
    }
}
