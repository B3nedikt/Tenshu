package org.tenshu.sync.proxy

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.proxy.SchemaRegistry
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.common.proxy.db.DbEntryMapper
import org.tenshu.core.common.proxy.db.ObjectStore
import org.tenshu.core.common.util.compare
import org.tenshu.core.common.util.runCatchingCancellable
import org.tenshu.core.entity.DataId
import org.tenshu.core.schema.hasTrait
import org.tenshu.core.time.HybridLogicalClock
import org.tenshu.core.trait.Syncable
import org.tenshu.identity.DeviceRecord
import org.tenshu.identity.MembershipRecord
import org.tenshu.sync.common.SyncManager

/**
 * What the strand test says about one row that has a recorded tombstone and no index entry
 * (`docs/proposals/sync-stranded-row-recovery.md` §1).
 */
internal sealed interface StrandDecision {
    /** The tombstone is not older than the row's last write, and that write can be trusted: delete the row. */
    data object Apply : StrandDecision

    /** The row was written after the tombstone, so it wins: give it its index entry. */
    data object Index : StrandDecision

    /** Left exactly as it is, for [reason]. */
    data class Keep(val reason: Reason) : StrandDecision

    enum class Reason {
        /** Its stored type is not one the pass may act on ([StrandApplyTypes]). */
        NOT_LISTED,

        /** A save of it is under way, or one was made in this process that no stamp shows. */
        QUEUED,

        /** A `SyncMetadata` row exists: the row was ingested once, and its recorded age may be its first life's. */
        ONCE_INGESTED,

        /** No recorded write: its age is unknown, which is never read as "older". */
        UNSTAMPED,
    }

    /** The reads the decision rests on, all made in the transaction that carries it out. */
    data class Facts(
        val tombstone: HybridLogicalClock,
        val listed: Boolean,
        val queued: Boolean,
        val onceIngested: Boolean,
        val stamp: HybridLogicalClock?,
    )

    companion object {
        /**
         * ⚠⚠ The only code that may answer [Apply], and the same for every type. A missing version
         * is *unknown* here; `SyncProcessor.supersedes` reads it as older, which is right for a
         * tombstone arriving on time and wrong for one applied long after.
         */
        fun of(facts: Facts): StrandDecision = when {
            // ⚠⚠ First, and before "the row wins" too: an unlisted row is neither deleted nor indexed.
            !facts.listed -> Keep(Reason.NOT_LISTED)
            facts.queued -> Keep(Reason.QUEUED)
            facts.onceIngested -> Keep(Reason.ONCE_INGESTED)
            facts.stamp == null -> Keep(Reason.UNSTAMPED)
            facts.stamp.compare(facts.tombstone) > 0 -> Index
            else -> Apply
        }
    }
}

/**
 * The stored type ids [StrandApply] may act on. **Default-deny:** a row of any other type is kept
 * and counted, whatever the strand test would say.
 *
 * ## What qualifies a type
 *
 * A delete of one row with [WriteOrigin.SYNC_INGEST] must do nothing beyond that row: its relation
 * memberships (`RelationMaintainer`), and local derived state recomputed from the rows that remain.
 * Before a type is listed, every `DataObserver.beforeDataDeleted` / `onDataDeleted` in the
 * repository that reacts to it is read, and so is every row type that refers to it:
 *
 *  - **No observer may cascade to another row or start work elsewhere.** That is why the file
 *    family is absent (a file's delete removes its `FileModification` history, notes its path for
 *    plaintext collection, and wakes `ShareReconciler`, which can take the file out of a shared
 *    folder for every member), and why nothing of the shared-realm machinery is here
 *    (`SharedRealmEndObserver` tears a whole realm down on an ingested delete of a membership).
 *  - **No other row may hang off it.** A row that others refer to (an album and its entries, a
 *    person and their sources, an event and its overrides, a message and its attachments, a
 *    routine and its runs, a reminder and its states) may have gained dependants after its
 *    tombstone, and deleting it would orphan them. Only leaves are listed.
 *
 * ⚠ Strings, because `:sync-service-proxy` cannot depend on the feature modules.
 * `StrandApplyTypesTest` (`:system-test-utils`) checks each id against the full registry and pins
 * every `Syncable` type as listed or not, so a new one fails until it is classified.
 */
object StrandApplyTypes {
    val ELIGIBLE: Set<String> = setOf(
        // Mail: no delete observer in `:mail-service-proxy`.
        "tenshu/mail/outboxEntry",
        // Photos: no delete observer in `:photo-service-proxy`.
        "tenshu/photo/trashedPhoto",
        "tenshu/photo/edit",
        // Health: `WorkoutRollup` drops the workout's own attribution; an import run owns no other row.
        "tenshu/health/workout",
        "tenshu/health/importRun",
        // Notifications, stored under their concrete kinds: `NotificationRetention.onDataDeleted` does nothing.
        "tenshu/notifications/notification",
        "tenshu/notifications/app/registered",
        "tenshu/notifications/app/removed",
        "tenshu/notifications/file/added",
        "tenshu/notifications/file/changeLost",
        "tenshu/notifications/file/deleted",
        "tenshu/notifications/folder/added",
        "tenshu/notifications/folder/deleted",
        // ⚠⚠ NOT here, although nothing reacts to their own delete: a row whose tombstone comes from
        // its PARENT's delete. The parent was written through the same session, so it is stranded
        // too, and it is not on this list. Removing the child alone half-applies the delete: a
        // dismissed reminder can alert again (`calendar/reminderState`), a moved occurrence goes
        // back to its base time (`calendar/eventOverride`), a contact loses its sources and then
        // its photo (`contact/contactSource`), an album is emptied (`photo/albumEntry`), a message
        // no longer has the attachments it counts (`mail/attachment`).
    )
}

/**
 * Runs the tombstone rule for rows it was never run for (`docs/proposals/sync-stranded-row-recovery.md`;
 * `docs/sync/design.md` §2.6).
 *
 * A **stranded row** has a recorded tombstone and no entry in the tombstone index: the tombstone
 * arrived, was verified and recorded, and resolved to nothing. The pass walks every syncable row
 * once, and for each stranded one asks [StrandDecision]:
 *
 *  - **Apply**: the row is deleted locally with [WriteOrigin.SYNC_INGEST], the delete ingest makes
 *    when a tombstone wins. Nothing is recorded, no clock moves, nothing is queued for the relay.
 *  - **Index**: the row is newer than the tombstone, so it gets its index entry and a later delete
 *    finds it. The same tombstone served again loses to it.
 *  - **Keep**: left unindexed and inert, and counted by reason.
 *
 * ## ⚠⚠ Only listed types
 *
 * The pass acts on a row only when its stored concrete type is in [eligibleTypes]
 * ([StrandApplyTypes.ELIGIBLE] in production). Every other stranded row, files and folders
 * included, is kept and counted as not listed: a delete can do more than remove its row, and only
 * a type whose observers were read is known not to.
 *
 * ## Nothing queued for the row (condition 4)
 *
 * The stamp the test reads must be the row's *last* write. Two things settle that, both checked
 * before a page and neither needing anything of `SyncObserver` but `awaitEmitIdle`:
 *
 *  - **A save is marked from before its write until it is recorded.** `ExecutionContext.saveData`
 *    writes the row, releases the lock and only then tells its observers, so for a moment the row
 *    is new and its stamp is old. [TombstoneRegistry] observes every session and marks the row in
 *    its pre-write hook ([TombstoneRegistry.saveInFlight]); the pass reads the mark in the
 *    transaction it deletes in, and keeps a marked row. When the save is recorded it either stamps
 *    and indexes the row (it is then not stranded), or could not name it because the realm had no
 *    keys, and the row is then remembered ([TombstoneRegistry.savedUnnamed]) and kept for the life
 *    of the process: its write waits in a session's held-saves queue, which nothing outside the
 *    observer can read. If the registry lost track of either, the pass does not run at all.
 *  - **Every live session's emit consumer is idle.** An emit raises a row's stamp
 *    ([TombstoneRegistry.recordEmittedWrite]), so a page waits for each session's queue to drain,
 *    each wait on that session's own scope and all of them under [EMIT_IDLE_TIMEOUT_MS]. A session
 *    that does not answer in time, or has ended while still listed, refuses the page.
 *
 * ⚠ A write made by an earlier process that never reached `recordEmittedWrite` is not covered and
 * cannot be: nothing of that process is left to ask. That is the accepted cost (§1.3 of the
 * proposal, which lists the ways there). So is a sibling process over the same store, which is why
 * the pass is off on iOS.
 *
 * ## When a pass refuses
 *
 * It stores no position and deletes nothing when: it is switched off (a build-time choice of the
 * host, `SyncEngineHolder.strandApplyEnabled`); the realm has no keys before the
 * page, or lost them for any row of it; the store has not pulled its realm's history ([historyPulled]); the
 * store cannot enumerate; or condition 4 is not met.
 *
 * ## Its marker
 *
 * [ObjectStore.loadStrandApplyCursor], its own reserved row. It never reads the index backfill's,
 * and the two passes need no order: the backfill leaves every row with a recorded tombstone out of
 * the index, which is the state this pass reads, and a row this pass keeps is one the backfill
 * keeps out as well.
 */
internal class StrandApply(
    private val executionContext: ExecutionContext,
    private val syncManager: SyncManager,
    private val tombstoneRegistry: TombstoneRegistry,
    private val wireIds: WireIdResolver,
    private val sessions: SessionSyncObservers,
    private val objectStore: ObjectStore?,
    /** Whether the store has pulled its realm's whole history: `SyncScheduler.storeHistoryPulled`. */
    private val historyPulled: () -> Boolean,
    /** The stored type ids the pass may act on; everything else is kept. */
    private val eligibleTypes: Set<String> = StrandApplyTypes.ELIGIBLE,
    /** The kill switch: `false` and no pass ever runs. */
    private val enabled: Boolean = true,
    /** Rows per pass; overridable so a test can stop a walk part-way cheaply. */
    private val pageRows: Int = PAGE,
    /** Types per pass; overridable for the same reason. */
    private val typesPerPass: Int = TYPES_PER_PASS,
) {

    /** Set once the walk has reached its end, or the store has said it cannot be walked. */
    private var finished: Boolean = false
        set(value) {
            field = value
            // Nothing reads the marks once the walk is over; see `TombstoneRegistry.trackSavesInFlight`.
            if (value) tombstoneRegistry.trackSavesInFlight = false
        }

    init {
        // ⚠ Here and not at the first pass: a save already past its pre-write hook when marking
        // starts would be unmarked, so marking has to start before any client session can save.
        if (enabled && objectStore != null) tombstoneRegistry.trackSavesInFlight = true
    }

    /** Rows the running pass could not name; see where it is read. */
    private var unnamed = 0

    /** Per concrete type id, for the closing line. In memory: a walk that spans launches reports its last process's share. */
    private val totals = mutableMapOf<String, Counts>()

    /** What one pass did. [done] is the whole walk reaching its end. [kept] is by [StrandDecision.Reason]. */
    data class Pass(
        val examined: Int,
        val applied: Int,
        val indexed: Int,
        val kept: Map<StrandDecision.Reason, Int>,
        val done: Boolean,
    )

    private class Counts {
        var examined = 0
        var applied = 0
        var indexed = 0
        val kept = mutableMapOf<StrandDecision.Reason, Int>()

        fun add(other: Counts) {
            examined += other.examined
            applied += other.applied
            indexed += other.indexed
            other.kept.forEach { (reason, n) -> kept[reason] = (kept[reason] ?: 0) + n }
        }

        fun line(): String = buildString {
            append("examined=$examined applied=$applied indexed=$indexed")
            StrandDecision.Reason.entries.forEach { append(" ${it.label}=${kept[it] ?: 0}") }
        }
    }

    /** One bounded pass, or null when the walk is finished or refuses now (see the class KDoc). */
    suspend fun runOnce(): Pass? {
        if (!enabled || finished) return null
        val store = objectStore ?: return null
        val registry = executionContext.schemaProvider as? SchemaRegistry ?: return null
        // ⚠⚠ Before anything is read: with no realm there is no wire name, so no row could be told
        // stranded from ordinary, and a pass that moved on would walk past all of them.
        if (syncManager.currentRealmContext() == null) return null

        var position = executionContext.database.transaction { store.loadStrandApplyCursor() } ?: START
        if (position.afterHash == ObjectStore.SWEEP_COMPLETE) {
            finished = true
            return null
        }
        // ⚠⚠ A store still catching up may hold a row whose newer write, or whose first ingest, has
        // not arrived: the test would read it as it was.
        if (!historyPulled()) return null
        if (tombstoneRegistry.unnamedSavesUnknown || tombstoneRegistry.savesInFlightUnknown) return null
        if (!everySessionIsIdle()) return null

        val types = syncableTypes(registry)
        val mapper = DbEntryMapper(executionContext.context, registry, registry, executionContext.traitResolver)
        val counts = mutableMapOf<String, Counts>()
        var examined = 0
        var scans = 0
        unnamed = 0
        // The index backfill's walk: types in id order, each paged by hash.
        while (true) {
            val typeId = types.firstOrNull { it >= position.typeId }
            if (typeId == null) {
                position = COMPLETE
                break
            }
            val after = if (typeId == position.typeId) position.afterHash else Long.MIN_VALUE
            val page = store.scanRowsOfType(typeId, after, pageRows - examined, EXAMINE_PAGE)
            if (page == null) {
                // ⚠ In memory only: "cannot enumerate" is this store's answer, not a finished walk.
                finished = true
                println("StrandApply: this store cannot enumerate rows; the pass does not run here")
                return null
            }
            scans++
            val ofType = counts.getOrPut(typeId) { Counts() }
            page.rows.forEach { row -> judge(row, store, mapper, ofType) }
            examined += page.rows.size
            // ⚠ `exhausted`, never a short page: a scan that stopped on a budget has rows left.
            position = if (page.exhausted) {
                types.firstOrNull { it > typeId }?.let { ObjectStore.TypeScanCursor(it, Long.MIN_VALUE) } ?: COMPLETE
            } else {
                ObjectStore.TypeScanCursor(typeId, page.nextCursor)
            }
            if (position == COMPLETE) break
            if (!page.exhausted || examined >= pageRows || scans >= typesPerPass) break
        }

        // ⚠⚠ The realm can lock while a pass runs, and a row that cannot be named reads as ordinary.
        // Storing the position would walk past it for good, so a pass that met one stores nothing.
        // ⚠ Counted per row and not asked of the realm afterwards: it may have keys again by then.
        if (unnamed > 0) return null

        executionContext.database.transaction { store.storeStrandApplyCursor(position) }
        counts.forEach { (typeId, ofType) -> totals.getOrPut(typeId) { Counts() }.add(ofType) }
        val done = position == COMPLETE
        if (done) {
            finished = true
            printClosingLine()
        }
        val all = Counts().also { sum -> counts.values.forEach(sum::add) }
        return Pass(all.examined, all.applied, all.indexed, all.kept.toMap(), done)
    }

    /**
     * Whether every live session's emit consumer has handled everything queued before this call.
     *
     * ⚠⚠ Each wait runs on its session's own scope and is never awaited directly: this is called
     * under the scheduler's tick lock, and a session that ended while still listed has no consumer
     * to answer. On its own scope the wait ends with the session, and reads here as "not idle".
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun everySessionIsIdle(): Boolean {
        val waits = sessions.all().map { session ->
            session.scope.async {
                runCatchingCancellable { session.observer.awaitEmitIdleResult() }.getOrNull() == org.tenshu.sync.common.EmitWaitResult.Sealed
            }
        }
        withTimeoutOrNull(EMIT_IDLE_TIMEOUT_MS) { waits.forEach { it.join() } }
        val idle = waits.all { it.isCompleted && !it.isCancelled && it.getCompleted() }
        waits.forEach { if (!it.isCompleted) it.cancel() }
        return idle
    }

    /** Puts [row] to the strand test if it is stranded, and does what the test says. One transaction. */
    private fun judge(row: ObjectStore.DbEntry, store: ObjectStore, mapper: DbEntryMapper, counts: Counts) {
        counts.examined++
        // ⚠⚠ One transaction for the reads AND the delete: the row, its tombstone, its ingest record
        // and its stamp are read under the lock the delete is made under, so nothing the decision
        // rested on can change before it is carried out.
        executionContext.database.transaction {
            val scanned = runCatching {
                mapper.deSerialize(row) { hash -> store.getObject(hash) ?: error("missing nested row $hash") }
            }.getOrNull()
            val dataId = scanned?.let { executionContext.getDataId(it) } ?: return@transaction
            // ⚠⚠ Read again, under the lock: the scan ran before it, and the scanned entry may be a
            // row that has since been deleted, or saved again.
            if (executionContext.database.getData(dataId) == null) return@transaction
            // Append-only records are never deleted by a tombstone (`SyncProcessor.recordAndDecide`).
            val type = dataId.type.get()
            if (type == DeviceRecord.ID || type == MembershipRecord.ID) return@transaction
            // ⚠ A shared realm's rows cannot be stranded this way (tombstones travel on the personal
            // stream), and one whose realm is not open would be named under the wrong key.
            val key = (dataId as? DataId.StringDataId)?.keyValue?.get()
            if (key != null && RealmRegistry.namespaceOf(key).isNotEmpty()) return@transaction
            val wireName = wireIds.ofOrNull(dataId) ?: run {
                unnamed++
                return@transaction
            }
            if (tombstoneRegistry.resolveDataId(wireName) != null) return@transaction
            val tombstone = tombstoneRegistry.recordedTombstoneHlc(wireName) ?: return@transaction

            val facts = StrandDecision.Facts(
                tombstone = tombstone,
                listed = row.type in eligibleTypes,
                queued = tombstoneRegistry.saveInFlight(dataId) || tombstoneRegistry.savedUnnamed(dataId),
                // ⚠⚠ Keyed by the wire name, as ingest writes it. `DataIdMigrator.sweepSyncMetadata`
                // deletes `SyncMetadata` by the LOCAL hash, which matches no row since entities were
                // named for the wire, so today nothing removes this record and "none" means "never
                // ingested". If that sweep is ever given the right key, a migrated row loses its
                // record here and this condition stops holding for it.
                onceIngested = tombstoneRegistry.ingestedHlc(wireName) != null,
                stamp = tombstoneRegistry.localWriteHlc(wireName),
            )
            when (val decision = StrandDecision.of(facts)) {
                StrandDecision.Apply -> {
                    // ⚠ Ingest's own delete (`SyncProcessor.applyVerifiedDeleteBlock`). With this
                    // origin the registry stamps no local-delete marker, and no observer emits.
                    // Nothing is drained ahead of it: only listed types reach here.
                    executionContext.deleteData(dataId, origin = WriteOrigin.SYNC_INGEST)
                    counts.applied++
                }
                StrandDecision.Index -> {
                    tombstoneRegistry.rememberDataId(dataId)
                    counts.indexed++
                }
                is StrandDecision.Keep -> counts.kept[decision.reason] = (counts.kept[decision.reason] ?: 0) + 1
            }
        }
    }

    private fun printClosingLine() {
        val byType = totals.entries
            .filter { (_, c) -> c.applied > 0 || c.indexed > 0 || c.kept.isNotEmpty() }
            .sortedBy { it.key }
            .joinToString("; ") { (typeId, c) -> "$typeId: ${c.line()}" }
        val all = Counts().also { sum -> totals.values.forEach(sum::add) }
        println("StrandApply: walk complete — ${all.line()} (this process's passes)" + if (byType.isEmpty()) "" else " — $byType")
    }

    /** Every registered type a tombstone can address, sorted so the walk has one order (as the index backfill's). */
    private fun syncableTypes(registry: SchemaRegistry): List<String> =
        registry.allSchemas()
            .filter { it.hasTrait(Syncable.ID) }
            .map { it.id.get() }
            .distinct()
            .sorted()

    companion object {
        /** Rows per pass, as `TombstoneIndexBackfill.PAGE`: a row costs at most one delete or one index write. */
        const val PAGE: Int = 250

        /** Rows examined per scan, for a store whose only index is the hash. */
        const val EXAMINE_PAGE: Int = 2_000

        /** Types scanned per pass; most hold no rows on a given device. */
        const val TYPES_PER_PASS: Int = 64

        /**
         * How long a page waits for every session's emit consumer. Short: the pass runs under the
         * scheduler's tick lock, and a session busy for longer is simply asked again next cycle.
         */
        const val EMIT_IDLE_TIMEOUT_MS: Long = 1_000

        private val START = ObjectStore.TypeScanCursor(typeId = "", afterHash = Long.MIN_VALUE)
        private val COMPLETE = ObjectStore.TypeScanCursor(typeId = "", afterHash = ObjectStore.SWEEP_COMPLETE)

        private val StrandDecision.Reason.label: String
            get() = when (this) {
                StrandDecision.Reason.NOT_LISTED -> "notListed"
                StrandDecision.Reason.QUEUED -> "queued"
                StrandDecision.Reason.ONCE_INGESTED -> "onceIngested"
                StrandDecision.Reason.UNSTAMPED -> "unstamped"
            }
    }
}

/**
 * Runs [StrandApply] at the end of each sync cycle: one bounded pass, after the pulls. A cycle only
 * reaches its hooks with the realm enabled. [enabled] is the host's kill switch.
 */
internal fun ExecutionContext.installStrandApply(
    scheduler: SyncScheduler,
    syncManager: SyncManager,
    tombstoneRegistry: TombstoneRegistry,
    wireIds: WireIdResolver,
    realmRegistry: RealmRegistry,
    objectStore: ObjectStore?,
    enabled: Boolean,
) {
    if (objectStore == null || !enabled) return
    val pass = StrandApply(
        executionContext = this,
        syncManager = syncManager,
        tombstoneRegistry = tombstoneRegistry,
        wireIds = wireIds,
        sessions = realmRegistry.sessionObservers,
        objectStore = objectStore,
        historyPulled = scheduler::storeHistoryPulled,
    )
    scheduler.addSyncCycleHook { pass.runOnce() }
}
