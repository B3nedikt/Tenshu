package org.tenshu.core.common.proxy

import org.tenshu.core.entity.DataId

/**
 * A [DataObserver] whose delete cascade can be run **ahead of the delete, one bounded slice at a
 * time**, so that a big cascade never has to fit in the delete's own transaction.
 *
 * ⚠⚠ Why: [ExecutionContext.deleteData] runs the row removal and the observer fanout as one
 * transaction, and a cascading observer deletes its whole dependent set inside it. On the iOS
 * SQLite replica every transaction must commit within `HOLD_MAX` (1 s), so one pulled tombstone
 * for a folder of a few thousand files ran past it. The replica fenced, the pull retried the same
 * tombstone, and the store fenced again on every pull, for good.
 *
 * A caller that may delete something big calls [ExecutionContext.drainDeleteCascade] first. That
 * runs [drainAhead] in its own transactions until nothing is left, so the final [deleteData] finds
 * an empty cascade. Callers that never drain keep the old one-transaction behaviour unchanged.
 *
 * ⚠ The rows a slice removes must be exactly the rows the delete's own cascade would have
 * removed, by the same rules. Draining ahead changes **when** they go, never **which**.
 */
interface StagedDeleteCascade {

    /**
     * Deletes at most [maxRows] of the rows [dataId]'s delete would cascade to, inside the caller's
     * transaction, and leaves [dataId] itself in place.
     *
     * @return how many rows it deleted. Fewer than [maxRows] means nothing is left.
     */
    fun drainAhead(dataId: DataId, origin: WriteOrigin, maxRows: Int): Int
}

/**
 * The most rows one [StagedDeleteCascade.drainAhead] slice deletes.
 *
 * ⚠ A placeholder, not a measurement. Each row is a delete plus its own fanout: its history, its
 * reap point, a parent-array rewrite. The figure that settles it is a phone's time per reaped file
 * against `HOLD_MAX`. Smaller only costs more commits, so err low.
 */
const val DELETE_CASCADE_SLICE_ROWS: Int = 64
