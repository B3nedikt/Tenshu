package org.tenshu.core.common.proxy

import org.tenshu.core.common.util.HlcStamp
import org.tenshu.core.Data
import org.tenshu.core.entity.DataId

/**
 * Interface for observing data changes in an [SessionContext].
 */
interface DataObserver {

    /**
     * Called when data has been saved to the database. [origin] carries why
     * the save happened — see [WriteOrigin]. Observers that want to short-
     * circuit on ingest-driven saves (e.g. `SyncObserver` skipping block
     * generation) read this parameter.
     */
    fun onDataSaved(data: Data, origin: WriteOrigin)

    /**
     * Called when data has been deleted from the database. [origin] mirrors
     * [onDataSaved] — `SyncProcessor` deletes during tombstone ingest pass
     * [WriteOrigin.SYNC_INGEST]; user-initiated deletes pass [WriteOrigin.USER].
     */
    fun onDataDeleted(dataId: DataId, origin: WriteOrigin)

    /**
     * Called inside [SessionContext.deleteData]'s transaction, **before** the row goes — the delete's
     * twin of the pre-write lane decision saves have ([LaneAwareDataObserver.admitsToLane]).
     *
     * ⚠⚠ The only moment the row being removed is still readable. CR-2 B4 is the first user:
     * `SyncObserver` records which content a removed holder named, so the drain can hold its removal
     * until every queued add of that content is acknowledged (`content-plane-cr2-b4-spec.md` §2.3).
     * Cascaded and reaped descendants pass through here too, each by its own `deleteData`.
     *
     * Default: nothing.
     */
    fun beforeDataDeleted(dataId: DataId, origin: WriteOrigin) = Unit
}

/**
 * A [DataObserver] that hears the rows of one [SessionContext.deleteAllData] batch **together**, once,
 * after every row of the batch is gone, instead of row by row.
 *
 * ⚠ For an observer whose per-row reaction rewrites something shared by every row, which a batch
 * then rewrites once. `RelationMaintainer` is the case: each member removed on its own rewrites its
 * relation's whole array, and row by row a file at `RETENTION_CAP` comes close to the iOS replica's
 * `HOLD_MAX` on the realm-wide `MODIFICATIONS` list alone.
 *
 * A single [SessionContext.deleteData] still reaches it through [onDataDeleted]. In a batch
 * [beforeDataDeleted] runs per row, for this observer too; then this one hears the batch, and then
 * every other observer hears each row. So by the first row's [onDataDeleted] every row of the batch
 * is gone, from the store and from its relations.
 */
interface BatchDeleteAwareDataObserver : DataObserver {

    /** [dataIds] were deleted, in this order, inside the transaction this runs in. */
    fun onDataDeletedBatch(dataIds: List<DataId>, origin: WriteOrigin)
}

/**
 * A [DataObserver] that is also told of a write another device made which lost against one made here.
 *
 * ⚠⚠ Only the device whose write stays can tell that the two were made without knowing of each other: the other
 * one sees a newer row arrive, as after any edit. So whatever is to be kept of the lost write is kept from here.
 */
interface LostWriteObserver : DataObserver {

    /**
     * [lost] was written at [lostAt] by the device that names, is older than the last write this device made of the row and newer than
     * anything it had taken in for it, so its writer had not seen [kept] and [kept]'s had not seen it. [kept] is
     * what stays stored.
     *
     * ⚠⚠ Called inside ingest's transaction: do little, and never throw.
     */
    fun onIncomingWriteLost(kept: Data, lost: Data, lostAt: HlcStamp)
}

/**
 * A [DataObserver] that additionally receives the **sync-lane id** a save was
 * issued under (task-scoped sync lane,
 * `docs/proposals/core-background-processing.md` §10.3 D3). The lane id is
 * threaded from [SessionContext.saveData]'s `syncLaneId` parameter; ordinary
 * observers never see it — [ObserverRegistry] dispatches the three-arg
 * overload only to implementors of this interface, so the 15+ existing
 * [DataObserver]s are untouched. `SyncObserver` is the intended (and v1 only)
 * implementor: a lane-tagged save stages into the lane's delta batch instead
 * of emitting a per-save `SyncBlock`.
 *
 * It is also the contract that carries a save's originating [Session] (SC-D3): `SyncObserver` keeps a
 * part per session and needs the session, the lane and the prepared token of one save together.
 */
interface LaneAwareDataObserver : DataObserver {

    /** Lane-aware variant; `syncLaneId == null` is an ordinary save. */
    fun onDataSaved(data: Data, origin: WriteOrigin, syncLaneId: String?)

    /**
     * Asked on the **saving thread, before [data] is written**, and only for a save tagged with a
     * lane: may it be staged into [syncLaneId]'s batch? `false` turns it into an ordinary
     * standalone save, which [onDataSaved] then receives with a `null` lane.
     *
     * ⚠⚠ Before the write, because the answer may depend on the row this save **replaces**, which
     * is unreadable once [data] lands. CR-2's §10.12 Q7 is the first user: a save that names content,
     * or clears content the stored row named, must reach the relay standalone with its edges, never
     * inside an opaque `DeltaBatchPayload` (`content-plane-cr2-quorumless.md` §10.12).
     *
     * [source] is the session that made the save, `null` for a write no app made (the proxy caller,
     * and the sync engine's own writes); see [onDataSaved].
     *
     * Default: yes — lanes stage exactly as before.
     */
    fun admitsToLane(data: Data, origin: WriteOrigin, syncLaneId: String, source: Session?): Boolean = true

    /**
     * Asked on the **saving thread, before [data] is written**, for every save: what this observer
     * wants to know about the row the save **replaces**, handed back to the four-argument [onDataSaved].
     *
     * ⚠⚠ A token rather than observer state, because saves of one row on two threads would otherwise
     * pair one save's observation with the other's write. CR-2 B4 is the first user: the content ids a
     * save clears go into its block's edge sidecar (`content-plane-cr2-b4-spec.md` §2.3).
     *
     * Default: nothing to observe.
     */
    fun prepareSave(data: Data, origin: WriteOrigin, source: Session?): Any? = null

    /**
     * [onDataSaved] with the [prepared] token [prepareSave] returned for this save, and the [source]
     * session that made it (`core-session-proxy-context.md` SC-D3).
     *
     * ⚠⚠ [source] is the [Session], never the saving [SessionContext]: an operation saves through a
     * per-request context, a new object per request, while the [Session] is shared by all of them.
     * `null` is a write no app made: the proxy caller, and the sync engine's own writes. A
     * context built outside a registry without a client id has no [Session] either.
     */
    fun onDataSaved(data: Data, origin: WriteOrigin, syncLaneId: String?, prepared: Any?, source: Session?) =
        onDataSaved(data, origin, syncLaneId)

    override fun onDataSaved(data: Data, origin: WriteOrigin) =
        onDataSaved(data, origin, syncLaneId = null)
}

/**
 * A [DataObserver] that is additionally told whether a save was **redundant** — every entry it
 * wrote was already stored with identical content ([Database.saveDataReportingChange];
 * `docs/proposals/core-deterministic-invalidation.md` §8).
 *
 * Opt-in exactly like [LaneAwareDataObserver]: [ObserverRegistry] dispatches the three-arg overload
 * only to implementors, and [SessionContext.saveData] pays for the comparison only while at least
 * one is registered. The intended consumer is the reactive-notification side of relation
 * maintenance, which has no reason to re-evaluate a listing over bytes that did not change.
 *
 * ⚠ **Redundant is not "from sync", and not "my own echo".** It is store equality, nothing more —
 * a peer's write, a rehydrating store's first sight of its own history, and a slice-snapshot row are
 * all non-redundant by construction, because the stored row differs or is absent.
 *
 * ⚠ Not combinable with [LaneAwareDataObserver] today: the registry picks the lane-aware overload
 * first, so an observer implementing both would never see [redundant].
 */
interface SaveOutcomeAwareDataObserver : DataObserver {

    /** [redundant] `== true` only when the store provably did not change; unknown is `false`. */
    fun onDataSaved(data: Data, origin: WriteOrigin, redundant: Boolean)

    /**
     * Whether this observer would act on [redundant] for [data] at all. The store comparison costs a
     * read per written entry, so a save is compared only when some observer answers `true` here;
     * otherwise it is dispatched with `redundant = false`. Defaulted to `true` — the safe direction.
     */
    fun wantsSaveOutcome(data: Data): Boolean = true

    override fun onDataSaved(data: Data, origin: WriteOrigin) =
        onDataSaved(data, origin, redundant = false)
}
