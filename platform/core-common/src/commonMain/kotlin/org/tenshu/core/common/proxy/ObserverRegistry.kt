package org.tenshu.core.common.proxy

import org.tenshu.core.common.util.HlcStamp
import org.tenshu.core.Data
import org.tenshu.core.entity.DataId
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Where an observer sits in a registry's dispatch order (`core-session-proxy-context.md` §2).
 *
 * A registry dispatches every observer of an earlier phase before any of a later one, and within a
 * phase in registration order. The proxy's registry relies on it: relation maintenance first, so a
 * later observer reading a relation sees the saved row in it; then the sync core, which records the
 * write (`TombstoneRegistry` stamps it, a delete's tombstone completes it); then feature policy,
 * whose cascades and derived writes come after both. ⚠ The order is pinned here rather than taken
 * from whichever init hook happens to register first.
 */
enum class ObserverPhase { RELATION_MAINTENANCE, SYNC_CORE, POLICY }

/**
 * Owns a set of [DataObserver]s and the snapshot-then-iterate dispatch on `saveData` /
 * `deleteData`.
 *
 * One exists per proxy ([ProxyContext.observerRegistry]), and every save, delete and cascade drain
 * through any of its contexts dispatches it, whoever made the write. A context has no registry of
 * its own, so an observer is reached once per write by construction; [add] refuses an instance that
 * is already registered (`core-session-proxy-context.md` §2).
 *
 * The snapshot-then-iterate invariant is the only subtle
 * behaviour: an observer's `onDataSaved` can transitively call [add] (e.g. via
 * a stream emission whose materialiser dispatches an
 * `OnDemandResolution.resolve` that constructs a new
 * `SyncProcessor`/`TombstoneRegistry`, the latter registers itself). Without
 * the snapshot that mutation lands on the underlying list mid-iteration
 * and throws `ConcurrentModificationException`.
 *
 * Storage is an [AtomicReference] over an immutable [List]: dispatch reads a
 * snapshot via `load()`, mutators CAS to a new immutable list. The same-thread
 * reentrant-add case is covered (the in-flight iteration uses the
 * `load()`ed snapshot taken before the transitive `add` swung in) and the
 * cross-thread case (observer fanout running on one `Dispatchers.Default`
 * worker while another registers an observer or dispatches a parallel save)
 * is safe too. Read path is allocation-free; mutations are rare so the
 * CAS-rebuild cost is fine.
 */
@OptIn(ExperimentalAtomicApi::class)
class ObserverRegistry internal constructor() {

    private class Entries(val observers: List<DataObserver>, val phases: List<ObserverPhase>)

    private val entries = AtomicReference(Entries(emptyList(), emptyList()))

    /**
     * Adds [observer] after every observer of [phase] or an earlier phase, so before any of a later one.
     * ⚠ Refuses an [observer] already registered here: it would see every write twice.
     */
    fun add(observer: DataObserver, phase: ObserverPhase = ObserverPhase.POLICY) {
        while (true) {
            val current = entries.load()
            require(current.observers.none { it === observer }) { "$observer is already registered" }
            if (entries.compareAndSet(current, current.plus(observer, phase))) return
        }
    }

    /**
     * Adds what [create] builds unless an observer matching [present] is registered, atomically:
     * two threads installing the same singleton add one. [create] may run and be thrown away when
     * the other thread wins, so it must have no side effects. Returns the observer that is
     * registered.
     */
    fun addIfAbsent(
        phase: ObserverPhase,
        present: (DataObserver) -> Boolean,
        create: () -> DataObserver,
    ): DataObserver {
        var built: DataObserver? = null
        while (true) {
            val current = entries.load()
            current.observers.firstOrNull(present)?.let { return it }
            val observer = built ?: create().also { built = it }
            if (entries.compareAndSet(current, current.plus(observer, phase))) return observer
        }
    }

    /** Removes [observer] (by identity), if registered. */
    fun remove(observer: DataObserver) {
        while (true) {
            val current = entries.load()
            val index = current.observers.indexOfFirst { it === observer }
            if (index < 0) return
            val next = Entries(
                current.observers.filterIndexed { i, _ -> i != index },
                current.phases.filterIndexed { i, _ -> i != index },
            )
            if (entries.compareAndSet(current, next)) return
        }
    }

    private fun Entries.plus(observer: DataObserver, phase: ObserverPhase): Entries {
        val at = phases.indexOfFirst { it > phase }.let { if (it < 0) phases.size else it }
        return Entries(
            observers.toMutableList().apply { add(at, observer) },
            phases.toMutableList().apply { add(at, phase) },
        )
    }

    private val observers: List<DataObserver> get() = entries.load().observers

    /**
     * Whether any registered observer matches [predicate]. Used for idempotent
     * installation of a singleton observer.
     */
    fun any(predicate: (DataObserver) -> Boolean): Boolean = observers.any(predicate)

    /**
     * The registered observers that are a [T], e.g. the session's own sync emitter, which a caller must drain
     * rather than a process-wide holder that names whichever session registered last.
     */
    inline fun <reified T> ofType(): List<T> = snapshot().filterIsInstance<T>()

    /** The observers registered now, in dispatch order (a snapshot; later [add]s are not reflected). */
    fun snapshot(): List<DataObserver> = observers

    fun onDataSaved(data: Data, origin: WriteOrigin) = onDataSaved(data, origin, syncLaneId = null)

    /**
     * Lane-aware dispatch (task-scoped sync lane §10.3 D3): the three-arg
     * overload reaches only [LaneAwareDataObserver]s; every other observer
     * keeps the two-arg contract untouched.
     */
    fun onDataSaved(data: Data, origin: WriteOrigin, syncLaneId: String?) =
        onDataSaved(data, origin, syncLaneId, redundant = false)

    /**
     * [redundant] reaches only [SaveOutcomeAwareDataObserver]s; see its KDoc. Defaulting to `false`
     * everywhere else is the safe direction — a save not known to be redundant is news.
     */
    fun onDataSaved(data: Data, origin: WriteOrigin, syncLaneId: String?, redundant: Boolean) {
        observers.forEach {
            when (it) {
                is LaneAwareDataObserver -> it.onDataSaved(data, origin, syncLaneId)
                is SaveOutcomeAwareDataObserver -> it.onDataSaved(data, origin, redundant)
                else -> it.onDataSaved(data, origin)
            }
        }
    }

    /**
     * Whether any registered observer wants [SaveOutcomeAwareDataObserver]'s redundancy bit for
     * [data] — the store comparison costs a read per written entry, so a save skips it when nobody
     * would act on the answer ([SaveOutcomeAwareDataObserver.wantsSaveOutcome]).
     */
    fun wantsSaveOutcome(data: Data): Boolean =
        observers.any { it is SaveOutcomeAwareDataObserver && it.wantsSaveOutcome(data) }

    /**
     * The lane a save tagged with [syncLaneId] may stage into: [syncLaneId] itself, or `null` (an
     * ordinary save) when any [LaneAwareDataObserver] refuses it ([LaneAwareDataObserver.admitsToLane]).
     * ⚠ Must be asked BEFORE the write — see that method.
     */
    fun laneFor(data: Data, origin: WriteOrigin, syncLaneId: String?, source: Session? = null): String? =
        syncLaneId?.takeIf { !refusesLane(data, origin, it, source) }

    /** Whether a lane-aware observer here refuses [syncLaneId] for this save; see [laneFor]. */
    private fun refusesLane(data: Data, origin: WriteOrigin, syncLaneId: String, source: Session?): Boolean = observers.any {
        it is LaneAwareDataObserver && !it.admitsToLane(data, origin, syncLaneId, source)
    }

    private fun tokens(data: Data, origin: WriteOrigin, source: Session?): List<Pair<LaneAwareDataObserver, Any>> =
        observers.mapNotNull { observer ->
            if (observer !is LaneAwareDataObserver) return@mapNotNull null
            observer.prepareSave(data, origin, source)?.let { observer to it }
        }

    /**
     * Everything a save decides before its write: the lane ([laneFor]) and each lane-aware observer's
     * [LaneAwareDataObserver.prepareSave] token. ⚠ Must be asked BEFORE the write.
     *
     * [source] is the session that made the save, `null` for a write no app made (SC-D3); it is
     * handed to every lane-aware observer with the lane.
     */
    fun prepareSave(data: Data, origin: WriteOrigin, syncLaneId: String?, source: Session? = null): PreparedSave =
        PreparedSave(laneFor(data, origin, syncLaneId, source), tokens(data, origin, source), source)

    /**
     * Dispatch for a save [prepareSave] prepared: each lane-aware observer gets its own token back,
     * and each [SaveOutcomeAwareDataObserver] whether the save was [redundant].
     */
    fun onDataSaved(data: Data, origin: WriteOrigin, prepared: PreparedSave, redundant: Boolean = false) {
        observers.forEach { observer ->
            when (observer) {
                is LaneAwareDataObserver -> {
                    val token = prepared.tokens.firstOrNull { it.first === observer }?.second
                    observer.onDataSaved(data, origin, prepared.lane, token, prepared.source)
                }
                is SaveOutcomeAwareDataObserver -> observer.onDataSaved(data, origin, redundant)
                else -> observer.onDataSaved(data, origin)
            }
        }
    }

    /** The pre-delete fanout ([DataObserver.beforeDataDeleted]), inside the delete's transaction. */
    fun beforeDataDeleted(dataId: DataId, origin: WriteOrigin) {
        observers.forEach { it.beforeDataDeleted(dataId, origin) }
    }

    fun onDataDeleted(dataId: DataId, origin: WriteOrigin) {
        observers.forEach { it.onDataDeleted(dataId, origin) }
    }

    /**
     * One row of a [SessionContext.deleteAllData] batch: every observer but a
     * [BatchDeleteAwareDataObserver], which hears the whole batch in [onDataDeletedBatch].
     */
    fun onDataDeletedInBatch(dataId: DataId, origin: WriteOrigin) {
        observers.forEach { if (it !is BatchDeleteAwareDataObserver) it.onDataDeleted(dataId, origin) }
    }

    /** A whole [SessionContext.deleteAllData] batch, before its rows are dispatched one by one, to each [BatchDeleteAwareDataObserver]. */
    fun onDataDeletedBatch(dataIds: List<DataId>, origin: WriteOrigin) {
        observers.forEach { (it as? BatchDeleteAwareDataObserver)?.onDataDeletedBatch(dataIds, origin) }
    }

    /** [LostWriteObserver.onIncomingWriteLost], to those who asked for it. ⚠ One that throws must not end ingest. */
    fun onIncomingWriteLost(kept: Data, lost: Data, lostAt: HlcStamp) {
        observers.forEach { observer ->
            if (observer is LostWriteObserver) runCatching { observer.onIncomingWriteLost(kept, lost, lostAt) }
        }
    }

    fun clear() {
        entries.store(Entries(emptyList(), emptyList()))
    }
}

/** What [ObserverRegistry.prepareSave] decided before a write. */
class PreparedSave internal constructor(
    /** The lane the save stages into, or null for an ordinary save. */
    val lane: String?,
    internal val tokens: List<Pair<LaneAwareDataObserver, Any>>,
    /** The session that made the save, `null` for a write no app made (SC-D3). */
    val source: Session? = null,
)
