package org.tenshu.core.common.proxy

import org.tenshu.core.entity.DataId
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark

/**
 * A [DataObserver] whose delete cascade can be run **ahead of the delete, one bounded slice at a
 * time**, so that a big cascade never has to fit in the delete's own transaction.
 *
 * ⚠⚠ Why: [SessionContext.deleteData] runs the row removal and the observer fanout as one
 * transaction, and a cascading observer deletes its whole dependent set inside it. On the iOS
 * SQLite replica every transaction must commit within `HOLD_MAX` (1 s), so one pulled tombstone
 * for a folder of a few thousand files ran past it. The replica fenced, the pull retried the same
 * tombstone, and the store fenced again on every pull, for good.
 *
 * A caller that may delete something big calls [SessionContext.drainDeleteCascade] first. That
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
     * ⚠⚠ Stops once [deadline] has passed, as soon as it has deleted something, and then returns
     * [maxRows] as if the rows had run out, so the caller runs another slice. A row is a unit of the
     * cascade's own walk, but its delete fans out to observers this cascade does not see (a file's
     * whole history, each history row rewriting a realm-wide relation), so rows alone do not bound
     * what a slice costs. The deadline does: it is what `HOLD_MAX` measures.
     *
     * @return how many rows it deleted. Fewer than [maxRows] means nothing is left.
     */
    fun drainAhead(dataId: DataId, origin: WriteOrigin, maxRows: Int, deadline: TimeMark? = null): Int
}

/**
 * The most rows one [StagedDeleteCascade.drainAhead] slice deletes.
 *
 * ⚠ A backstop, not the bound: each row's own fanout (its history, its reap point, a parent-array
 * rewrite) is not counted here, and on a phone 64 reaped photos held the lock for 1,022 ms.
 * [DELETE_CASCADE_SLICE_TIME] is what keeps a slice under `HOLD_MAX`.
 */
const val DELETE_CASCADE_SLICE_ROWS: Int = 64

/**
 * The time after which a [StagedDeleteCascade.drainAhead] slice stops, once it has deleted something.
 *
 * ⚠⚠ A quarter of the iOS replica's `HOLD_MAX` (1 s): the deadline is checked between reaped rows,
 * so one row's whole fanout and the commit still land after it, on a phone whose CPU model downloads
 * and indexing may be sharing. Measured 2026-12-20 on an iPhone right after pairing: 64 reaped photos
 * with their histories held the lock 1,000–1,022 ms, ~16 ms a photo, and every launch fenced. Smaller
 * only costs more commits.
 */
val DELETE_CASCADE_SLICE_TIME: Duration = 250.milliseconds
