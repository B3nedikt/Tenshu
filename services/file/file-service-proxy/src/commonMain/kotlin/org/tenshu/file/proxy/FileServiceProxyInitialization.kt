package org.tenshu.file.proxy

import org.tenshu.core.time.clock
import org.tenshu.file.impl.UploadFileImplementation
import org.tenshu.core.common.util.bestEffort
import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.TString
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.proxy.DataObserver
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.proxy.StagedDeleteCascade
import org.tenshu.core.common.proxy.db.ObjectStore
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.common.proxy.ObserverPhase
import org.tenshu.core.common.relation.installRelationMaintainer
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.optionalFieldValue
import org.tenshu.core.entity.Entity
import org.tenshu.core.file.CreatedFileModification
import org.tenshu.core.file.File
import org.tenshu.core.file.FileModification
import org.tenshu.core.file.FileService
import org.tenshu.core.file.Folder
import org.tenshu.core.file.isStructuralFolderId
import org.tenshu.core.file.sync.FileSyncPreferences
import org.tenshu.core.file.sync.FileSyncSetting
import org.tenshu.core.file.sync.PathSyncOverrideSetAdapter
import org.tenshu.core.file.sync.SyncPolicy
import org.tenshu.core.file.system.OfflineKeeper
import org.tenshu.core.id
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.time.HybridLogicalClock
import org.tenshu.core.time.Instant
import org.tenshu.file.impl.collectFilePaths
import org.tenshu.file.impl.deleteBytesOfRow
import org.tenshu.preference.DeviceSetting
import org.tenshu.preference.Setting
import org.tenshu.core.common.util.compare
import org.tenshu.sync.common.SubtreeReapOrdering
import org.tenshu.sync.common.TombstoneEmitterHolder
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.toList
import org.tenshu.core.file.CreatedAt
import org.tenshu.core.file.FileHistory
import org.tenshu.core.file.LastModifiedAt
import org.tenshu.core.file.Size
import org.tenshu.core.entity.getDataIdHash
import org.tenshu.core.schema.isSubtypeOf
import org.tenshu.file.common.FileHistoryMembership
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.TimeMark

/**
 * Initialises the file service's proxy-side observers.
 *
 * Six of the service's seven derived relations are **declared**, not written
 * (`core-relation-system.md` §9.2.1 / R2), and served by the one generic
 * `RelationMaintainer` [installRelationMaintainer] installs:
 *
 *  - `MODIFICATIONS` / `SHARES` / `PLACEMENTS` on [FileService.Schema]
 *    (`serviceDataRelation(id, type, maintained = true)`);
 *  - `Folder.FILES`, `File.FileHistory` and the shared-realm children tree as
 *    `relationMembership(...)` specs in `fileServiceCommonModule` — the
 *    entity-scoped shapes no service schema can carry.
 *
 * What is left here is the pair of **policies** that are not membership at all: the history **retention cap** (§4.6) and the **tombstone cascade**
 * (§4.4). They keep their own observer, [FileHistoryPolicyObserver].
 *
 * `FileSyncSettingsRelationMaintainer` is the seventh: a 2→1 *fold* that mints
 * a projection row from two `DeviceSetting` siblings, not a mirror of a saved
 * entity — see its KDoc.
 *
 * @param tombstoneEmitterHolder source of the [org.tenshu.sync.common.TombstoneEmitter]
 *   used by the retention cap (§4.6) to propagate trims of over-cap history. Read
 *   lazily at trim time (the emitter is set later in the same DI init lambda).
 *   `null` (test harnesses / pre-sync wirings) still trims the **local** store —
 *   only the cross-device tombstone propagation is skipped.
 */
fun SessionContext.initFileService(
    tombstoneEmitterHolder: TombstoneEmitterHolder? = null,
    /**
     * Source of the plaintext dropped by [DeletedFolderSubtreeReaper] when a folder's
     * descendants are reaped. `null` (test harnesses / pre-sync wirings) still deletes the
     * descendant **entities** — only their bytes are left behind.
     */
    fileDatabase: FileDatabase? = null,
    /**
     * Store handle for the orphaned-file sweep ([OrphanedFileSweeper]). `null` (test harnesses / wirings with no store
     * to sweep) simply returns no sweeper, and the caller has nothing to schedule.
     */
    objectStore: ObjectStore? = null,
    /**
     * Notes the paths an **ingested** delete strands plaintext at, for `OrphanedBytesSweep`
     * (`docs/tech-debt.md`). `null` — the default — records nothing: a delete received from another
     * device then frees that device's disk and nobody else's.
     *
     * ⚠ Best-effort by contract: ingest must not acquire a failure mode for a housekeeping note.
     */
    orphanedBytesRecorder: OrphanedBytesRecorder? = null,
    /**
     * Rows the orphaned-file sweep may *examine* per pass. `null` takes
     * [OrphanedFileSweeper.EXAMINE_PAGE], which suits a store with a by-type index (see that
     * constant).
     */
    sweepExamineLimit: Int? = null,
    /**
     * Drops this device's copy of a file another device replaced ([ReplacedCopies]). `null` (a runtime without sync, test
     * harnesses) drops none: such a copy is then served for good. ⚠ Needs [fileDatabase].
     */
    replacedCopies: ReplacedCopiesWiring? = null,
): OrphanedFileSweeper? {
    ensureRootFolder()
    // What a streamed upload that died with its process left (`file-streaming-upload.md` D2).
    // ⚠ By age, never all of it: on iPhone another app may be writing there right now.
    bestEffort("FileService -> clearing files no upload finished") {
        fileDatabase?.incomingFiles()?.deleteWrittenBefore(
            context.clock().nowEpochMillis() - UploadFileImplementation.ABANDONED_AFTER_MS,
        )
    }
    installRelationMaintainer()
    val store = proxy
    // The history policy dispatches before the reaper.
    // Store-wide, one copy per proxy: a history row saved or a file deleted through any session, the
    // proxy caller or ingest reaches it once. It deletes through the proxy caller; the engine's
    // `SyncObserver` is on the proxy registry, so those deletes reach it like any session's. The first
    // installer's tombstone emitter holder is the one it reads (hosts pass one singleton).
    store.observerRegistry.addIfAbsent(
        phase = ObserverPhase.POLICY,
        present = { it is FileHistoryPolicyObserver },
        create = { FileHistoryPolicyObserver(store.caller, tombstoneEmitterHolder) },
    )
    // Store-wide, one copy per proxy: a folder deleted through any session, the proxy caller or ingest
    // is reaped once, and every context's `drainDeleteCascade` finds this one cascade. It deletes the
    // subtree's content-referencing rows through the proxy caller at USER origin, and the engine's
    // `SyncObserver` (on the proxy registry) records the content each delete releases. The first
    // installer's file database, object store and emitter holder are the ones it uses (hosts pass
    // one of each per graph).
    store.observerRegistry.addIfAbsent(
        phase = ObserverPhase.POLICY,
        present = { it is DeletedFolderSubtreeReaper },
        create = { DeletedFolderSubtreeReaper(store.caller, fileDatabase, objectStore, tombstoneEmitterHolder) },
    )
    // Store-wide, one copy per proxy: it reads through the proxy caller and writes the store
    // directly, so it belongs to no session, and every session's saves and ingest's reach it.
    store.observerRegistry.addIfAbsent(
        phase = ObserverPhase.RELATION_MAINTENANCE,
        present = { it is FileSyncSettingsRelationMaintainer },
        create = { FileSyncSettingsRelationMaintainer(store.caller) },
    )
    // Records the paths an INGESTED delete leaves plaintext behind at — `docs/tech-debt.md` "A
    // delete frees the deleting device's disk and no one else's". ⚠ Null recorder (the default)
    // records nothing: the bytes stay for ever.
    // Store-wide, one copy per proxy: it writes nothing through a context, and an ingested delete
    // and a session's local delete of a dot-segment row reach it once, whoever made them.
    orphanedBytesRecorder?.let { recorder ->
        store.observerRegistry.addIfAbsent(
            phase = ObserverPhase.POLICY,
            present = { it is IngestedDeleteRecorder },
            create = { IngestedDeleteRecorder(recorder) },
        )
    }

    if (replacedCopies != null && fileDatabase != null) {
        store.observerRegistry.addIfAbsent(
            phase = ObserverPhase.POLICY,
            present = { it is ReplacedCopyObserver },
            create = {
                ReplacedCopyObserver(
                    sessionContext = store.caller,
                    copies = ReplacedCopies(store.caller, fileDatabase, replacedCopies.emitterHolder, replacedCopies.deviceId),
                    scope = sessionScope,
                    fetchKeptOffline = {
                        store.caller.executeAsync<Data>(operationId = OfflineKeeper.ID, caller = null, params = null)
                    },
                    allPaths = if (replacedCopies.hasKeeper) null else fun(): List<String> {
                        val root = DataId.StringDataId.create(context = store.caller.context, type = File.ID, keyValue = "/")
                        return mutableListOf<String>().also { collectFilePaths(store.caller, root, it) }
                    },
                ).also { it.check() }
            },
        )
        // Store-wide, one copy per proxy, like the observer above: ingest reaches it once, whoever's session it is.
        store.observerRegistry.addIfAbsent(
            phase = ObserverPhase.POLICY,
            present = { it is ConflictCopyObserver },
            create = {
                ConflictCopyObserver(ConflictCopies(store.caller, fileDatabase, replacedCopies.emitterHolder), sessionScope)
                    .also { it.check() }
            },
        )
    }

    // ⚠⚠ One-shot re-arm for rows a reaper stranded without re-arming the sweep. Such a store already
    // reads `SWEEP_COMPLETE`, which is terminal, so without this it keeps its orphans forever — and orphans occupy destination paths, so the affected Synced Folders bucket can never be
    // rebuilt. Spent once per [ObjectStore.FILE_SWEEP_REPAIR_VERSION], never on every launch.
    // ⚠ Under the DatabaseLock: no ObjectStore is thread-safe on its own.
    objectStore?.let { store ->
        val spent = database.transaction {
            if (store.loadOrphanedFileSweepRepair() == ObjectStore.FILE_SWEEP_REPAIR_VERSION) return@transaction false
            store.clearOrphanedFileSweepCursor()
            store.storeOrphanedFileSweepRepair(ObjectStore.FILE_SWEEP_REPAIR_VERSION)
            true
        }
        if (spent) {
            println(
                "OrphanedFileSweeper: one-shot repair v${ObjectStore.FILE_SWEEP_REPAIR_VERSION} " +
                    "spent — sweep re-armed to collect rows stranded after it completed"
            )
        }
    }

    // The orphaned-file sweep. Returned rather than self-scheduled: the sweep needs a tick, and the scheduler does not
    // exist yet at this point in the graph. The caller registers it via
    // `SyncScheduler.addSyncCycleHook`, the same seam `InviteResponsePickup` rides.
    // ⚠ Says which of the three states this wiring is in — created, or not created because no
    // store was supplied. Without it, "no sweeper" and "sweeper that never ran" look identical
    // from the logs.
    return objectStore
        ?.let {
            println(
                "OrphanedFileSweeper: created (caller must register it on the sync cycle), " +
                    "examineLimit=${sweepExamineLimit ?: OrphanedFileSweeper.EXAMINE_PAGE}"
            )
            OrphanedFileSweeper(
                sessionContext = this,
                objectStore = it,
                examineLimit = sweepExamineLimit ?: OrphanedFileSweeper.EXAMINE_PAGE,
                tombstoneEmitterHolder = tombstoneEmitterHolder,
            )
        }
        ?: run {
            println("OrphanedFileSweeper: NOT created — initFileService got no ObjectStore")
            null
        }
}

/**
 * Deletes a folder's **descendants** when the folder entity itself is deleted — the half
 * of a recursive delete that does not travel between devices.
 *
 * `DeleteFileImplementation` emits exactly **one** tombstone, for the delete's root
 * ("one tombstone per delete *operation*, not per cascaded entity"), and cascades to the
 * children only in its own local store. A peer applying that tombstone therefore deletes
 * the folder row and nothing beneath it: every descendant entity — and, far more
 * expensively, every descendant's **plaintext bytes** — stays on disk forever, reachable
 * from nothing. For a deleted Synced-Folders backup destination that is the whole photo
 * bucket. This observer closes the gap by reproducing the originator's cascade wherever
 * the folder row dies.
 *
 * ⚠ It recurses **through `deleteData`**, not through itself: deleting a child fires this
 * same observer for the child, which reaps that child's array in turn. Depth is bounded
 * by the tree.
 *
 * ⚠ It reads the `FILES` **array object** rather than the folder entity's field, because
 * by the time an observer runs the entity row is already gone — the array is a separate
 * object under the folder's `EntityFieldDataId` and outlives it. That is also what makes
 * the observer inert on the local path: `DeleteFileImplementation` deletes the array
 * *before* the entity, so the read finds nothing and the cascade it already performed is
 * not repeated.
 *
 * ⚠ Children are deleted at the **caller's default origin, never `SYNC_INGEST`**, even
 * when the folder's own delete came from ingest. `TombstoneRegistry.onDataDeleted` skips
 * its local short-circuit marker for ingest-origin deletes (those already have a real
 * `DeleteBlock` recorded), and these cascaded children have no `DeleteBlock` of their
 * own — so marking them as ingest would leave every descendant unprotected against a
 * re-pulled create resurrecting it.
 *
 * ## ⭐ One ordering point per deleted folder (`content-plane-cr2-quorumless.md` §10.12 Q4)
 *
 * When sync supplies a [SubtreeReapOrdering] (through the emitter's holder), the cascade reaps by
 * the deleted folder's tombstone HLC **T**, the same point on every device and at the relay:
 *  - a descendant whose version here is **≤ T** (or that has none — a placeholder) is reaped, and its
 *    reap point is recorded first, so this device refuses any block for it at or below T for good;
 *  - a descendant **newer than T** — written after the delete, by a device that had not seen it — is
 *    **kept**: a live row on every device, with its edge at the relay. The sweep is re-armed so it is
 *    eventually removed by [OrphanedFileSweeper] with a real tombstone, consistently everywhere.
 *
 * ⚠⚠ Reaping every descendant whatever its version, each device at its own "now", makes devices
 * disagree about late blocks (one keeps a child another refuses), and lets the relay free content a
 * device still shows. With no ordering (no sync on this runtime) the cascade reaps every descendant.
 *
 * ## ⭐ Bounded slices ahead of a pulled delete ([StagedDeleteCascade])
 *
 * Run from [onDataDeleted] alone, the whole subtree goes in the folder delete's one transaction,
 * and each reaped subfolder recurses inside it. A pulled tombstone for a big `/Backup` folder then
 * ran past `HOLD_MAX` on the iOS replica and fenced the store on every pull. [drainAhead] reaps the
 * same rows by the same rules, deepest first, a bounded slice per transaction, while the folder row
 * is still there. [onDataDeleted] then finds only what the slices kept.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class DeletedFolderSubtreeReaper(
    internal val sessionContext: SessionContext,
    private val fileDatabase: FileDatabase?,
    /**
     * Store handle used **only** to re-arm the orphaned-file sweep when this cascade degrades — see
     * [ObjectStore.clearOrphanedFileSweepCursor]. `null` strands the subtree and says so in the log.
     */
    private val objectStore: ObjectStore?,
    /** Source of the [SubtreeReapOrdering]; null, or an emitter without one, reaps every descendant. */
    private val tombstoneEmitterHolder: TombstoneEmitterHolder? = null,
) : DataObserver, StagedDeleteCascade {

    /**
     * ⚠ A save to a drained folder, or to anything directly in it, voids what the drain knows about its
     * list: the delete then reads the list again, the old way. Only a lookup while a drain is pending.
     */
    override fun onDataSaved(data: Data, origin: WriteOrigin) {
        if (drains.load().isEmpty()) return
        val id = sessionContext.getDataId(data) as? DataId.StringDataId ?: return
        if (id.type.get() != File.ID) return
        val path = id.keyValue.get()
        removeDrain(path)
        removeDrain(path.substringBeforeLast('/', missingDelimiterValue = "").ifEmpty { "/" })
    }

    override fun onDataDeleted(dataId: DataId, origin: WriteOrigin) {
        val fileId = dataId as? DataId.StringDataId ?: return
        if (fileId.type.get() != File.ID) return
        // ⚠⚠ The root is never a deleted container: whatever removed its row, the library under it
        // stays. With no deletion point to keep newer members by, this would reap every row.
        if (isStructuralFolderId(fileId)) return

        val arrayId = filesArrayOf(fileId)
        val drained = removeDrain(fileId.keyValue.get())
        if (drained != null && drained.complete) {
            // ⭐ The drain already judged every member, and the list is exactly the members it left: no
            // need to read and judge them all again inside this transaction.
            val hashes = runCatching { sessionContext.database.getArrayMemberHashes(childrenOf(arrayId)) }.getOrNull()
            if (hashes != null && hashes.size == drained.survivors) {
                sessionContext.deleteData(arrayId)
                if (drained.kept > 0) {
                    println("DeletedFolderSubtreeReaper: kept ${drained.kept} descendant(s) newer than the delete; sweep re-armed")
                    objectStore?.clearOrphanedFileSweepCursor()
                }
                return
            }
        }
        val children = readChildren(arrayId)
        if (children.isEmpty()) {
            // ⚠ A folder [drainAhead] emptied still has its array, which the branch below would have
            // deleted with the members. A missing one is a no-op delete.
            if (drained != null) sessionContext.deleteData(arrayId)
            return
        }

        val ordering = tombstoneEmitterHolder?.emitter?.reapOrdering
        // T: the deleted folder's tombstone HLC, or — for a subfolder reaped in this same cascade — the
        // T it was reaped at. Null (no ordering, or nothing recorded) ⇒ every descendant is reaped.
        val point = ordering?.deletionPointOf(fileId)
        var kept = 0
        children.forEach { child ->
            val childId = sessionContext.getDataId(child) as? DataId.StringDataId ?: return@forEach
            if (ordering != null && point != null) {
                val version = ordering.versionOf(childId)
                if (version != null && version.compare(point) > 0) {
                    // Newer than the delete: a live row everywhere. Never removed silently here.
                    kept++
                    return@forEach
                }
                // ⚠ Before the delete: the registry must know this is a reap at T, not a local delete
                // at "now", by the time the delete's observers run.
                ordering.recordReap(childId, point)
            }
            // Bytes first: a leaf's plaintext is what actually fills the device, and after
            // the entity is gone nothing else knows the path. A no-op for folders.
            fileDatabase?.deleteBytesOfRow(childId.keyValue.get())
            sessionContext.deleteData(childId)
        }
        // The array object is not reachable from anything now that the folder row is gone.
        sessionContext.deleteData(arrayId)
        if (kept > 0) {
            // ⚠ The kept children are orphans now (their parent is gone). Hand them to the sweep, whose
            // delete is a real tombstone — the consistent final clear (§10.12 Q4).
            println("DeletedFolderSubtreeReaper: kept $kept descendant(s) newer than the delete; sweep re-armed")
            objectStore?.clearOrphanedFileSweepCursor()
        }
    }

    /**
     * At most [maxRows] units of what [onDataDeleted] would do for [dataId], deepest first, with the
     * folder row left in place: a unit is a member examined or a row deleted. A subfolder is reaped only
     * once everything reapable below it is gone, so its own delete never cascades further.
     *
     * ⚠⚠ Same rows, same rules as [onDataDeleted]: each folder's members judged against that folder's
     * own deletion point (its tombstone, else the reap point its parent gave it), a member newer than
     * it kept with its subtree, the reap point recorded before the delete, bytes before the row, the
     * caller's default origin. Only the timing differs.
     *
     * ⚠⚠ Kept members are charged too. A folder whose members are mostly newer than its tombstone
     * (a device that kept uploading into it) was otherwise walked whole in one slice, and then judged
     * whole again by the delete. Each folder resumes at its [ListAnchor], and a folder judged to the end
     * lets its delete skip the second reading ([DrainState]).
     *
     * ⚠ Safe across slices because the folder's tombstone is already recorded: a block for anything
     * below it at or below T is refused by the ancestor walk in sync's gate, and one above T arrives as
     * a member this drain keeps.
     */
    override fun drainAhead(dataId: DataId, origin: WriteOrigin, maxRows: Int, deadline: TimeMark?): Int {
        val folderId = dataId as? DataId.StringDataId ?: return 0
        if (folderId.type.get() != File.ID) return 0
        // As in [onDataDeleted]: nothing is ever reaped from under the root.
        if (isStructuralFolderId(folderId)) return 0
        val ordering = tombstoneEmitterHolder?.emitter?.reapOrdering
        val slice = Slice(left = maxRows, ordering = ordering, deadline = deadline)
        drainBelow(folderId, ordering?.deletionPointOf(folderId), slice)
        return maxRows - slice.left
    }

    /**
     * What a drain knows about one folder's list, by path, until the folder's own delete. Its fields
     * are touched only under the database lock (inside a slice's transaction or the delete's).
     *
     * [survivors] counts the members it left in place (kept, dangling, unresolvable) and [kept] the
     * kept ones among them; [complete] is set once it has judged the list to the end, against [point].
     * ⚠ In memory only: a restart, a save that voids it ([onDataSaved]), a read that failed, or a later
     * drain at another point leaves the delete, or that drain, to read the list itself.
     */
    private class DrainState(val point: HybridLogicalClock?) {
        val anchor = ListAnchor()
        var survivors = 0
        var kept = 0
        var complete = false
    }

    /**
     * The drains pending, by path. ⚠ Copy-on-write, because [onDataSaved] voids an entry on the saving
     * thread with the database lock released, while a slice or a delete on another thread reads and
     * adds entries under it: one app's requests arrive on several threads, and ingest on another.
     */
    private val drains = AtomicReference<Map<String, DrainState>>(emptyMap())

    private fun putDrain(path: String, state: DrainState) {
        while (true) {
            val current = drains.load()
            if (drains.compareAndSet(current, current + (path to state))) return
        }
    }

    private fun removeDrain(path: String): DrainState? {
        while (true) {
            val current = drains.load()
            val state = current[path] ?: return null
            if (drains.compareAndSet(current, current - path)) return state
        }
    }

    /**
     * One slice's budget. ⚠⚠ [deadline] is the real bound: a reaped file's delete also deletes its
     * whole history, and each history row rewrites the realm-wide `MODIFICATIONS` list, none of which
     * [left] counts. Checked after each reap, so a slice always reaps at least one row.
     */
    private class Slice(var left: Int, val ordering: SubtreeReapOrdering?, val deadline: TimeMark?) {
        /** After a reap: past the deadline, the slice ends as if its rows had run out. */
        fun reaped() {
            if (deadline?.hasPassedNow() == true) left = 0
        }
    }

    /**
     * Reaps what [folderId]'s subtree holds that is not kept, judged against [point], while [slice]
     * lasts.
     *
     * ⚠⚠ Walks **raw positions**, not returned members. A window read skips a member whose row is gone
     * (a dangling hash); each returned member is placed at its raw position by hash, so a dangling one is
     * stepped past rather than read as the end of the list.
     *
     * @return [Below.KEPT] when members were kept below [folderId], [Below.MORE] when the slice ran
     *   out first, [Below.DONE] otherwise. A list with no hash list (a leaf, or a store without one) is
     *   [Below.DONE] at once: its delete's own cascade does the rest, as before.
     */
    private fun drainBelow(folderId: DataId.StringDataId, point: HybridLogicalClock?, slice: Slice): Below {
        val arrayId = filesArrayOf(folderId)
        val reference = childrenOf(arrayId)
        val path = folderId.keyValue.get()
        while (true) {
            if (slice.left == 0) return Below.MORE
            val hashes = runCatching { sessionContext.database.getArrayMemberHashes(reference) }.getOrNull()
                ?: return Below.DONE
            val state = drains.load()[path]?.takeIf { it.point == point } ?: DrainState(point).also { putDrain(path, it) }
            val start = state.anchor.resumeIndex(hashes)
            if (state.anchor.restarted) {
                state.survivors = 0
                state.kept = 0
                state.complete = false
            }
            if (start >= hashes.size) {
                state.complete = true
                return if (state.kept > 0) Below.KEPT else Below.DONE
            }
            val covered = minOf(slice.left, hashes.size - start)
            val window = readChildrenWindow(arrayId, offset = start, limit = covered) ?: run {
                // ⚠⚠ A failed read is not "all dangling": counting it as survivors would let the delete
                // skip re-reading members nobody judged. Forget the list, and leave it to the delete.
                removeDrain(path)
                return Below.DONE
            }
            if (window.isEmpty()) {
                // Every member in range is dangling (its row gone), or unreadable: step past them.
                state.anchor.at(start + covered - 1, hashes[start + covered - 1])
                state.survivors += covered
                // ⚠ Charged per position: each is a read that missed, and `covered` never exceeds the budget.
                slice.left -= covered
                continue
            }
            var raw = start
            var reaped = 0
            for (child in window) {
                if (slice.left == 0) return Below.MORE
                val anyId = sessionContext.getDataId(child)
                val hash = anyId?.getDataIdHash()
                val from = raw
                while (hash != null && raw < start + covered && hashes[raw] != hash) raw++
                if (hash == null || raw >= start + covered) {
                    // ⚠ Cannot place it, so cannot step past it: leave the rest to the delete's own
                    // cascade (unbounded, as before) rather than loop.
                    println("WARN DeletedFolderSubtreeReaper: cannot place a member of $path; left to the delete")
                    removeDrain(path)
                    return Below.DONE
                }
                if (raw > from) {
                    // Dangling members stepped past on the way: survivors, charged, and the anchor moves
                    // past them. The window never covers more positions than the budget left.
                    state.survivors += raw - from
                    slice.left -= raw - from
                    state.anchor.at(raw - 1 - reaped, hashes[raw - 1])
                }
                val position = raw - reaped
                raw++
                slice.left--
                val childId = anyId as? DataId.StringDataId
                if (childId == null || isKept(childId, point, slice.ordering)) {
                    state.anchor.at(position, hash)
                    state.survivors++
                    if (childId != null) state.kept++
                    continue
                }
                if (child.isFolder()) {
                    // ⚠ Recorded before its members are judged: its own point is what they are kept
                    // against, as when [onDataDeleted] reaps it and then cascades into it.
                    var childPoint = point
                    slice.ordering?.let { ordering ->
                        point?.let { ordering.recordReap(childId, it) }
                        childPoint = ordering.deletionPointOf(childId)
                    }
                    if (drainBelow(childId, childPoint, slice) == Below.MORE || slice.left == 0) {
                        // Charged as examined; the next slice examines it again and carries on below it.
                        return Below.MORE
                    }
                    // Its own delete finds [drains] says what is left, and deletes its array.
                    reap(childId, recordPoint = null)
                } else {
                    reap(childId, recordPoint = point?.takeIf { slice.ordering != null })
                }
                reaped++
                slice.reaped()
            }
        }
    }

    /** [onDataDeleted]'s per-member steps: the reap point first, then the bytes, then the row. */
    private fun reap(childId: DataId.StringDataId, recordPoint: HybridLogicalClock?) {
        val ordering = tombstoneEmitterHolder?.emitter?.reapOrdering
        if (ordering != null && recordPoint != null) ordering.recordReap(childId, recordPoint)
        fileDatabase?.deleteBytesOfRow(childId.keyValue.get())
        sessionContext.deleteData(childId)
    }

    private enum class Below { DONE, KEPT, MORE }

    private fun Data.isFolder(): Boolean = this is Folder || (this is Entity<*> && type.get() == Folder.ID)

    /** [onDataDeleted]'s keep rule: a member written after the delete, by a device that had not seen it. */
    private fun isKept(childId: DataId.StringDataId, point: HybridLogicalClock?, ordering: SubtreeReapOrdering?): Boolean {
        if (ordering == null || point == null) return false
        val version = ordering.versionOf(childId) ?: return false
        return version.compare(point) > 0
    }

    private fun childrenOf(arrayId: DataId.ReferencedDataId) =
        ArrayDatabaseReference(arrayId = arrayId, isEntity = false, elementSchemaId = File.ID)

    private fun filesArrayOf(fileId: DataId.StringDataId): DataId.EntityFieldDataId =
        DataId.EntityFieldDataId.create(
            context = sessionContext.context,
            type = TList.ID,
            parentEntity = fileId as DataId.EntityDataId,
            fieldRef = Folder.Fields.FILES,
        )

    /** One window of [arrayId]'s members, or null when the read failed (never confused with empty). */
    private fun readChildrenWindow(arrayId: DataId.ReferencedDataId, offset: Int, limit: Int): List<Data>? = runCatching {
        sessionContext.database.getArrayDataWindow(
            childrenOf(arrayId),
            offset = offset,
            limit = limit,
        )?.toList().orEmpty()
    }.getOrElse {
        // ⚠ Unlike [readChildren], nothing is stranded here: the folder row is still live, and its
        // delete's own cascade reads the array again (the caller drops its state) by its own rule.
        println("WARN DeletedFolderSubtreeReaper: unreadable children window (${it.message}); left to the delete")
        null
    }

    /**
     * Snapshot the members (`.toList()`) so deleting below does not mutate what we iterate.
     *
     * ⚠ Degrades to "no cascade" rather than throwing, because this runs inside sync ingest's
     * observer fanout — where an escaping throw takes down the whole tick, not just this delete.
     *
     * ⚠⚠ The folder row still dies, so **degrading strands the subtree**, and on a store whose
     * orphaned-file sweep already read `SWEEP_COMPLETE` nothing would ever collect it. That is why
     * this path re-arms the sweep. Top-level array reads skip a dangling member rather than raise
     * `Entry not found`; the branch stays armed because "no dangling members" is not the same claim
     * as "this read cannot fail".
     */
    private fun readChildren(arrayId: DataId.ReferencedDataId): List<Data> = runCatching {
        sessionContext.database.getArrayData(
            ArrayDatabaseReference(
                arrayId = arrayId,
                isEntity = false,
                elementSchemaId = File.ID,
            )
        )?.toList()
    }.getOrElse {
        println("WARN DeletedFolderSubtreeReaper: unreadable children array (${it.message}); descendants not reaped")
        // ⚠⚠ This branch is where orphans are BORN, and it is the only place that knows it. The
        // folder row is already gone; its descendants are now unreachable and nothing else will
        // notice. Hand them to the orphaned-file sweep by re-arming it — without this the store may
        // already read SWEEP_COMPLETE, which is terminal, and the subtree is stranded forever (a
        // whole photo bucket under a deleted `…/Camera`). Re-arming is cheap and idempotent;
        // the sweep is bounded, resumable and self-terminating, so the cost is one more traversal.
        objectStore?.clearOrphanedFileSweepCursor()
        null
    }.orEmpty()
}

/**
 * The two history **policies** that sit beside the declared membership
 * (`core-relation-system.md` §9.2, R2): neither half is expressible as a
 * `RelationSpec`.
 *
 * **Tombstone cascade** (§4.4): when a `File`/`Folder` entity is deleted —
 * locally (`DeleteFileImplementation`'s recursive `sessionContext.deleteData`)
 * or on a joiner (`SyncProcessor.processDeleteBlock` applying the file's
 * tombstone) — its append-only history is deleted too. The file's single
 * tombstone covers both planes; no per-modification tombstone is emitted
 * (`SyncObserver.onDataDeleted` is a no-op), so the history dies with the file on
 * each device independently.
 *
 * **Retention cap** (§4.6): when a *locally-originated* write pushes a file's
 * history over [FileModification.RETENTION_CAP], the oldest
 * non-[CreatedFileModification] rows are trimmed (Created is the pinned floor
 * record). The trim is local-delete + a per-row tombstone via
 * [tombstoneEmitterHolder], so every device converges to the same bounded log and
 * the relay GCs the dropped blocks. Only `USER`-origin saves trim — peers drop
 * their copies via the propagated tombstone, never by re-trimming on ingest
 * (which would double the tombstone traffic).
 *
 * Both work by `sessionContext.deleteData(<FileModification>)` (the cascade by
 * `deleteAllData`, one batch per file), which fans out to every observer —
 * including the generic `RelationMaintainer`, which drops the row from `MODIFICATIONS` *and* from that file's `File.FileHistory` array. So
 * this observer never touches an array itself; it only decides *which rows die*.
 */
internal class FileHistoryPolicyObserver(
    internal val sessionContext: SessionContext,
    private val tombstoneEmitterHolder: TombstoneEmitterHolder? = null,
) : DataObserver {

    /**
     * One file's own history: its per-file `File.FileHistory` array, O(that file's rows).
     *
     * ⚠⚠ Never the realm-wide `MODIFICATIONS` log. Both policies run inside the writer's
     * transaction — a peer's delete block, a folder reap — so on the iOS SQLite replica every
     * read here counts against `HOLD_MAX` (1 s). A whole-log read per deleted file made one
     * folder delete O(files × all modifications): it fenced the replica on an iPhone joining a
     * realm, on every pull, for good (`photos-pets.md` §10.18).
     *
     * Read-only: the generic maintainer owns writing this array. Derived from the spec it writes
     * through, so the two cannot disagree about `isEntity` / `elementSchemaId`
     * (`core-relation-system.md` D4).
     */
    private fun historyOf(filePath: String): List<Data> {
        val file = DataId.StringDataId.create(
            context = sessionContext.context,
            type = File.ID,
            keyValue = filePath,
        ) as DataId.EntityDataId
        val reference = sessionContext.relationRegistry
            .referenceFor(FileHistoryMembership, sessionContext.context, file)
            ?: return emptyList()
        return sessionContext.database.getArrayData(reference)?.toList().orEmpty()
            .filter { fileIdOf(it) == filePath }
    }

    override fun onDataSaved(data: Data, origin: WriteOrigin) {
        if (!data.isFileModification()) return
        // Retention cap (§4.6): only the originating device trims; peers converge
        // via the propagated tombstone, so a sync-ingested row is never re-trimmed
        // here (that would double tombstone traffic).
        if (origin != WriteOrigin.USER) return
        enforceRetention(fileIdOf(data) ?: return)
    }

    /**
     * Trim a file's history down to [FileModification.RETENTION_CAP], dropping the
     * oldest non-`Created` rows. Each drop is a local `deleteData` (which clears
     * both the realm-wide and the per-file membership through the generic
     * maintainer) plus a per-row tombstone so other devices drop the same rows and
     * the relay GCs the blocks. Runs inside [onDataSaved]'s observer dispatch —
     * re-entrant-safe via the snapshot-iterate `ObserverRegistry`.
     */
    private fun enforceRetention(filePath: String) {
        val forFile = historyOf(filePath)
        var overBy = forFile.size - FileModification.RETENTION_CAP
        if (overBy <= 0) return

        // Oldest first; never drop the pinned Created floor record.
        for (row in forFile.sortedBy { timestampOf(it) }) {
            if (overBy <= 0) break
            if (typeIdOf(row) == CreatedFileModification.ID) continue
            val key = compositeKeyOf(row) ?: continue
            val rowId = DataId.StringDataId.create(
                context = sessionContext.context,
                type = FileModification.ID,
                keyValue = key
            )
            sessionContext.deleteData(rowId, origin = WriteOrigin.USER)
            // ⚠⚠ The id form: only the emitter can derive the relay-visible name
            // (`HMAC(K_entity, identity)`), and a locally-hashed one addresses an entity no peer
            // matches — silently, since both sides still sync.
            tombstoneEmitterHolder?.emitter?.emit(
                targetEntityId = rowId,
                targetEntityType = FileModification.ID,
            )
            overBy--
        }
    }

    override fun onDataDeleted(dataId: DataId, origin: WriteOrigin) {
        val stringDataId = dataId as? DataId.StringDataId ?: return
        // A file/folder was deleted -> cascade-delete its history (§4.4). The
        // FileModification.ID case needs nothing here: dropping the deleted row's
        // membership is the generic maintainer's job on both arrays.
        if (stringDataId.type.get() == File.ID) {
            cascadeDeleteHistory(stringDataId.keyValue.get(), origin)
        }
    }

    private fun cascadeDeleteHistory(filePath: String, origin: WriteOrigin) {
        // A snapshot (`historyOf` lists it), so deleting rows below doesn't mutate the collection
        // read. The array outlives the file row: nothing deletes it.
        val rows = historyOf(filePath).mapNotNull { row ->
            val key = compositeKeyOf(row) ?: return@mapNotNull null
            DataId.StringDataId.create(
                context = sessionContext.context,
                type = FileModification.ID,
                keyValue = key
            )
        }
        // ⚠⚠ One batch, not a `deleteData` per row: each of those rewrites the whole realm-wide
        // `MODIFICATIONS` list, and a file at `RETENTION_CAP` then nears the iOS replica's
        // `HOLD_MAX` by itself, inside a slice whose deadline is only checked between files. The
        // batch rewrites each array once; every other observer still hears each row. No tombstone is emitted (SyncObserver.onDataDeleted is a no-op):
        // the parent file's tombstone already drives this cascade on every device.
        sessionContext.deleteAllData(rows, origin)
    }

    private fun Data.isFileModification(): Boolean {
        val typeId = (this as? Entity<*>)?.type?.get() ?: this.id
        val schema = sessionContext.schemaProvider.getSchema(typeId) as? CompositeSchema
            ?: return false
        return schema.isSubtypeOf(FileModification.ID)
    }

    private fun compositeKeyOf(data: Data): String? = stringFieldOf(
        data,
        FileModification.Field.COMPOSITE_KEY,
    )

    private fun fileIdOf(data: Data): String? = stringFieldOf(data, FileModification.Field.FILE_ID)

    private fun stringFieldOf(data: Data, fieldId: String): String? = when (data) {
        is Entity<*> -> runCatching { data.optionalFieldValue<TString>(fieldId)?.get() }.getOrNull()
        is Composite -> runCatching { data.getField<TString>(fieldId).get() }.getOrNull()
        else -> null
    }

    private fun typeIdOf(data: Data): String =
        (data as? Entity<*>)?.type?.get() ?: data.id

    private fun timestampOf(data: Data): Long {
        return when (data) {
            is Entity<*> -> runCatching {
                data.getFieldValue<Instant>(FileModification.Field.TIMESTAMP).toEpochMilliseconds()
            }.getOrNull()
            is Composite -> runCatching {
                data.getField<Instant>(FileModification.Field.TIMESTAMP).toEpochMilliseconds()
            }.getOrNull()
            else -> null
        } ?: 0L
    }
}

/**
 * Maintains the first-class `fileSyncSettings` relation
 * (`FileSyncSetting.RELATION`, hung off `PreferenceService` — see
 * `drive-offline-online.md` §"Follow-up — a first-class serviceDataRelation") as a
 * derived, typed **projection** of each device's file-synchronisation settings.
 *
 * ⚠ **Deliberately not folded into the generic `RelationMaintainer`** (R2). Every
 * relation that mechanism serves mirrors *the saved entity* into an array; this
 * is a **2→1 fold** onto a *different* type — a device's settings live in two
 * synced `DeviceSetting` rows (`file.sync.defaultPolicy` and
 * `file.sync.overrides`) and this observer folds them into a single
 * [FileSyncSetting] per device, re-reading *both* siblings from the DB on every
 * save/delete of *either*. `RelationSpec` has no way to say that, and shouldn't:
 * it is a projection, the same class of thing as `LatestSampleMaintainer`'s
 * rollup.
 *
 * The relation is also **cross-service** — declared from `:file-service-common`
 * but hung off `PreferenceService.ID` — so it keeps its hand-written
 * `serviceDataRelation(fromId, targetId, …)` registration too: a schema walk of
 * `PreferenceService.Schema` cannot see a relation another module contributes.
 * That is the second permanent carve-out from §9.2.1, beside `FileSystem.ROOT`'s
 * single-entity form.
 *
 * The `DeviceSetting` rows are the `Syncable(Eager)` source of truth; the
 * projection never goes on the wire (it carries no `Syncable` trait). Each device
 * re-derives it locally. Without this observer,
 * `preferenceService.fileSyncSettings` would always read empty.
 *
 * Keyed by `deviceId` (one projection row per device); idempotent via
 * remove-then-add. When a device has *no* file-sync rows left (both deleted), the
 * projection row is removed rather than left as a synthetic all-defaults entry.
 *
 * This observer is installed once per proxy, store-wide, by [initFileService]: a
 * `DeviceSetting` saved through any session, or by ingest, reaches it, so no extra
 * wiring against the preference service is needed. It reads through the proxy
 * caller and writes the store directly.
 */
private class FileSyncSettingsRelationMaintainer(
    private val sessionContext: SessionContext,
) : DataObserver {

    private val settingsRef: ArrayDatabaseReference = ArrayDatabaseReference(
        arrayId = DataId.RelationDataId.create(
            context = sessionContext.context,
            type = org.tenshu.core.collection.list.TList.ID,
            relationId = FileSyncSetting.RELATION,
        ),
        isEntity = false,
        elementSchemaId = FileSyncSetting.ID,
    )

    private val fileSyncPreferenceIds: Set<String> = setOf(
        FileSyncPreferences.DefaultPolicy.id,
        FileSyncPreferences.Overrides.id,
    )

    override fun onDataSaved(data: Data, origin: WriteOrigin) {
        if (!data.isDeviceSetting()) return
        val preferenceId = preferenceIdOf(data) ?: return
        if (preferenceId !in fileSyncPreferenceIds) return
        val deviceId = deviceIdOf(data) ?: return
        rebuild(deviceId)
    }

    override fun onDataDeleted(dataId: DataId, origin: WriteOrigin) {
        val stringDataId = dataId as? DataId.StringDataId ?: return
        if (stringDataId.type.get() != DeviceSetting.ID) return
        // The DeviceSetting key is `"$deviceId/$preferenceId"` and the file-sync
        // preferenceIds are dotted constants (no `/`), so a suffix match recovers
        // the deviceId iff this was one of our rows.
        val deviceId = deviceIdFromDeletedKey(stringDataId.keyValue.get()) ?: return
        rebuild(deviceId)
    }

    /**
     * Re-derive the [FileSyncSetting] projection for [deviceId] from the current
     * DB state of both source rows. Runs after the triggering save/delete has been
     * applied to the DB, so a just-deleted row reads back as absent.
     */
    private fun rebuild(deviceId: String) {
        // defaultPolicy is stored as the SyncPolicy constant itself (no codec); the
        // overrides value is a PathSyncOverrideSet composite the adapter unwraps.
        val defaultPolicy = readSettingValue(deviceId, FileSyncPreferences.DefaultPolicy.id)
            ?.let { it as? SyncPolicy }
        val overrides = readSettingValue(deviceId, FileSyncPreferences.Overrides.id)
            ?.let { PathSyncOverrideSetAdapter.fromData(it) }

        val projectionDataId = DataId.StringDataId.create(
            context = sessionContext.context,
            type = FileSyncSetting.ID,
            keyValue = deviceId,
        )

        sessionContext.database.transaction {
            sessionContext.database.removeFromArray(settingsRef, projectionDataId)
            // Only keep a projection row while the device actually has a file-sync
            // setting; if both source rows are gone, leave the relation empty for it.
            // The element is a bare composite (no `Entity.create`/`saveData` needed —
            // the relation array stores it inline and the chain `search` evaluates the
            // predicate against the composite directly; readers extract `.value`
            // tolerantly rather than as `Entity<T>` — see `fileSyncSettingFor`).
            if (defaultPolicy != null || overrides != null) {
                sessionContext.database.addToArray(
                    settingsRef,
                    FileSyncSetting.create(
                        context = sessionContext.context,
                        deviceId = deviceId,
                        defaultPolicy = defaultPolicy ?: FileSyncPreferences.DefaultPolicy.default,
                        overrides = overrides ?: FileSyncPreferences.Overrides.default,
                    ),
                )
            }
        }
    }

    /** The stored polymorphic `value` of the `(deviceId, preferenceId)` row, or null. */
    private fun readSettingValue(deviceId: String, preferenceId: String): Data? {
        val dataId = DataId.StringDataId.create(
            context = sessionContext.context,
            type = DeviceSetting.ID,
            keyValue = DeviceSetting.compositeKey(deviceId, preferenceId),
        )
        val stored = sessionContext.database.getData(dataId) ?: return null
        return when (stored) {
            is Entity<*> -> runCatching { stored.getFieldValue<Data>(Setting.Field.VALUE) }.getOrNull()
            is Composite -> runCatching { stored.getField<Data>(Setting.Field.VALUE) }.getOrNull()
            else -> null
        }
    }

    private fun deviceIdFromDeletedKey(compositeKey: String): String? {
        for (preferenceId in fileSyncPreferenceIds) {
            val suffix = "/$preferenceId"
            if (compositeKey.endsWith(suffix)) return compositeKey.removeSuffix(suffix)
        }
        return null
    }

    private fun Data.isDeviceSetting(): Boolean {
        val typeId = (this as? Entity<*>)?.type?.get() ?: this.id
        val schema = sessionContext.schemaProvider.getSchema(typeId) as? CompositeSchema
            ?: return false
        return schema.isSubtypeOf(DeviceSetting.ID)
    }

    private fun preferenceIdOf(data: Data): String? = stringFieldOf(data, Setting.Field.PREFERENCE_ID)
    private fun deviceIdOf(data: Data): String? = stringFieldOf(data, DeviceSetting.Field.DEVICE_ID)

    private fun stringFieldOf(data: Data, fieldId: String): String? = when (data) {
        is Entity<*> -> runCatching { data.optionalFieldValue<TString>(fieldId)?.get() }.getOrNull()
        is Composite -> runCatching { data.getField<TString>(fieldId).get() }.getOrNull()
        else -> null
    }
}

/**
 * Saves the root folder `/` if this store has none, and answers whether it did.
 *
 * ⚠⚠ The root is seeded here and never arrives by sync, so every listing of the library walks from a
 * row this device made. A store wiped while the process runs (joining another realm, forgetting this
 * device) loses it, and nothing else puts it back: every listing then fails with "Entity not found"
 * for `/` until the next start. [RootFolderSeed] re-runs this after the wipe.
 *
 * @param origin the start's seed keeps [WriteOrigin.USER], the origin it always had. ⚠⚠ A re-seed
 *   passes [WriteOrigin.DERIVED]: the wipe runs inside *Forget this device*, between the outbound
 *   purge and the new identity, and a broadcast root there would reach the realm being left.
 */
fun SessionContext.ensureRootFolder(origin: WriteOrigin = WriteOrigin.USER): Boolean {
    val rootId = DataId.StringDataId.create(context = this.context, type = File.ID, keyValue = "/")
    if (database.getData(rootId) != null) return false
    saveData(
        Entity.create<Folder>(
            context = this.context,
            composite = Folder.create(this.context, path = "/", files = emptyList()),
        ) {
            set(File.Size, 0L)
            set(File.LastModifiedAt, 0L)
            set(File.CreatedAt, 0L)
        },
        origin = origin,
    )
    return true
}

/**
 * The [ensureRootFolder] a store wipe owes, for a caller that holds no [SessionContext]: the sync
 * manager's `onLocalStoreWiped` is built before the context exists, so the context is bound here
 * once it does, and the wipe hook calls [reseed].
 *
 * ⚠ Before [bind], [reseed] does nothing and says so: a wipe that ran before the file service started
 * leaves the root to that start, which seeds it anyway.
 *
 * ⚠ Android and desktop only. On iOS the wipe fences its replica handle (reads answer absent,
 * writes throw), and the graph rebuilt over the next handle runs [initFileService], which seeds it.
 */
class RootFolderSeed {
    @kotlin.concurrent.Volatile
    private var context: SessionContext? = null

    fun bind(context: SessionContext) {
        this.context = context
    }

    /** Puts `/` back after a wipe. Answers whether it saved one; `false` also when nothing is bound. */
    fun reseed(): Boolean = context?.ensureRootFolder(WriteOrigin.DERIVED) ?: false
}
