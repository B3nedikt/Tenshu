package org.tenshu.sync.common

import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.time.HybridLogicalClock

/**
 * Interface for implementing custom semantic merging logic for specific data types.
 */
interface SemanticMerger {
    /**
     * The ID of the data type this merger handles (e.g., Folder.ID).
     */
    val typeId: String

    /**
     * Merges two instances of the data type.
     * 
     * @param executionContext The ExecutionContext for resolving lazy references and creating objects.
     * @param existing The current local state of the data (often contains lazy database references).
     * @param incoming The incoming remote state of the data (usually fully materialized from wire).
     * @return The merged result.
     */
    fun merge(executionContext: ExecutionContext, existing: Data, incoming: Data): Data

    /**
     * Whether [merge] may be handed an `incoming` state that is **older** than the stored one.
     * Default `false`: the ingest path then drops a block that is not newer than the last one it
     * **ingested** for the row, so `incoming` is always newer than every state ingested before it.
     * ⚠ That is not "newer than `existing`": the mark does not see this device's own writes, so
     * `incoming` can still be older than a local write the stored row already holds.
     *
     * `true` is a claim that [merge] is a **join**: over every pair of states of one row, whichever
     * representation each arrives in,
     *  - **commutative**: `merge(a, b)` and `merge(b, a)` hold the same content;
     *  - **associative**: folding three states gives the same content in every order;
     *  - **idempotent and absorbing**: `merge(a, a)` is `a`, and merging the result with either
     *    input again changes nothing;
     *  - **keyed like its inputs**: the result has the same `DataId` as `existing`.
     *
     * The ingest path then merges an older block into the stored row instead of dropping it, so
     * every device that receives the same blocks ends on the same row whatever order they arrive
     * in. It saves the result only when saving it would change what is stored (an `Entity` and a
     * bare composite holding the same row count as the same), as an ingest write (never sent on),
     * and leaves the row's last-ingested mark where it was.
     *
     * ⚠⚠ **A merger must not claim this if it does either of these:**
     *  - **takes any field from `incoming` because it is the incoming side** ("the newer state's
     *    title wins"). Under this flag `incoming` can be the older state, and the rule would put an
     *    old value back over a newer one. Every field must be decided by comparing the two values
     *    themselves (a maximum, a minimum, an `or`, a stamp carried in the row with a tie-break on
     *    the value), never by argument position.
     *  - **unions a collection that can lose members.** A union re-adds whatever the older state
     *    still listed. [purgeDeadMembers] only removes a member that is tombstoned and gone; a
     *    member taken out of the collection without a tombstone of its own would come back.
     *
     * A merger that claims it needs a test that runs its cases with the arguments swapped and in
     * every order of three. `MergesOlderStatesContractTest` pins the claimants by name and runs
     * those checks over sample states each one has to supply.
     */
    val mergesOlderStates: Boolean get() = false

    /**
     * Drop references to entities that are **dead** — tombstoned and absent from the
     * local store — from [data]'s collection fields. Default: identity.
     *
     * ⚠⚠ **A union merge has no removal semantics, and this is the only thing that
     * supplies them.** A merger that combines two states of a collection (`FolderMerger`
     * is the canonical one) can express "these two lists both contribute members"; it
     * cannot express "this member was deleted", because a member missing from one side
     * is indistinguishable from a member the other side simply hasn't learned about yet.
     * So a device that writes to a container *before* it learns of a child's deletion
     * emits a legitimately-newer block that still lists the child, and the union puts
     * the child back — as a reference to an entity every device has already deleted.
     * The result is a row that lists but cannot be opened: `drive-synced-folders.md`
     * §3.9 (a backup destination folder that came back empty on a peer).
     *
     * The tombstone is the only durable statement that a removal happened, which is why
     * this hook exists at all rather than the merger inferring removal from absence.
     *
     * ⚠ [isDead] is deliberately *tombstoned **and** absent locally*, not merely
     * tombstoned: a tombstone does not retire an id. Standard CRDT semantics let a
     * higher-HLC create resurrect the entity for real (Drive's own auto-backup does
     * exactly this — `ensureBackupDestination` re-creates a destination chain a peer
     * deleted), and purging a member whose entity is present again would hide a live
     * row instead of a dead one.
     *
     * Called by the sync ingest path, which owns the tombstone registry; implementors
     * never look tombstones up themselves.
     */
    fun purgeDeadMembers(
        executionContext: ExecutionContext,
        data: Data,
        isDead: (DataId) -> Boolean,
    ): Data = data

    /**
     * [data]'s entity was deleted at [point] (a tombstone's HLC) and **re-created after it**, so the
     * entity itself survives the tombstone — but what it *contained* at [point] does not. Remove every
     * member written at or before [point], through [ordering], and keep every member written after it.
     * Default: a type with no members has nothing to remove.
     *
     * ⚠⚠ Without this a delete-then-recreate at the same key resurrects the old members on every peer
     * that applies the tombstone after the re-create (incident 2026-11-20: `rm -rf` + `rsync` of a
     * folder through the macOS File Provider). The deleting device cascades locally and emits **one**
     * tombstone, for the container (ADR 0006 #7); peers replay that cascade only when the tombstone
     * deletes something, and a superseded one deleted nothing — while the union [merge] had already
     * listed the old members in the new container.
     *
     * Called by the sync ingest path, inside the tombstone's transaction, for an incoming tombstone
     * whose target is present and newer than it. [ordering] gives each member's version and records a
     * reap point before a member's delete, exactly as for a deleted container's subtree.
     */
    fun reapMembersDeletedAt(
        executionContext: ExecutionContext,
        data: Data,
        point: HybridLogicalClock,
        ordering: SubtreeReapOrdering,
    ) = Unit

    /**
     * One bounded slice of [reapMembersDeletedAt], inside the caller's transaction: at most about
     * [maxRows] units of work (a member examined, a member deleted, a row of the cascade that delete
     * sets off), resuming from [cursor].
     *
     * ⚠⚠ Why a slice: the ingest path used to run the whole reap inside the tombstone's transaction, and
     * a container of thousands of members, or an old subfolder whose delete cascades through its whole
     * subtree, runs past the iOS replica's `HOLD_MAX`. The caller loops, one transaction per slice.
     *
     * @param cursor `null` on the first slice, then whatever the previous slice returned.
     * @return `null` when the reap is finished, else the cursor to resume from. Opaque to the caller,
     *   and only good in this process. A cursor lost to a restart is not lost work: the tombstone is
     *   re-served and the reap starts again.
     *
     * Default: the whole of [reapMembersDeletedAt] in one slice.
     */
    fun reapMembersDeletedAtSlice(
        executionContext: ExecutionContext,
        data: Data,
        point: HybridLogicalClock,
        ordering: SubtreeReapOrdering,
        maxRows: Int,
        cursor: Any?,
    ): Any? {
        reapMembersDeletedAt(executionContext, data, point, ordering)
        return null
    }
}

/**
 * Registry for [SemanticMerger] implementations.
 */
class SemanticMergerRegistry {
    private val mergers = mutableMapOf<String, SemanticMerger>()

    fun register(merger: SemanticMerger) {
        mergers[merger.typeId] = merger
    }

    fun getMerger(typeId: String): SemanticMerger? = mergers[typeId]

    /** Every registered merger. */
    fun all(): List<SemanticMerger> = mergers.values.toList()
}

/**
 * Utility to resolve a list field that might be either a [TList] or a database reference.
 */
fun ExecutionContext.resolveListField(data: Data, fieldId: String): List<Data> {
    val raw = when (data) {
        is Entity<*> -> data.getFieldValue<Data>(fieldId)
        is Composite -> data.getField<Data>(fieldId)
        else -> null
    }
    return resolveList(raw)?.toList() ?: emptyList()
}
