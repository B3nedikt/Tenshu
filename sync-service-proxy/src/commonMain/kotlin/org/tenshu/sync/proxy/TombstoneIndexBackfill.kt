package org.tenshu.sync.proxy

import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.proxy.SchemaRegistry
import org.tenshu.core.common.proxy.db.DbEntryMapper
import org.tenshu.core.common.proxy.db.ObjectStore
import org.tenshu.core.common.util.compare
import org.tenshu.core.entity.DataId
import org.tenshu.core.schema.hasTrait
import org.tenshu.core.trait.Syncable
import org.tenshu.identity.DeviceRecord
import org.tenshu.identity.MembershipRecord
import org.tenshu.sync.common.SyncManager

/**
 * Walks every syncable row once and gives it its entry in the tombstone index, so that a delete
 * arriving from now on finds it (`docs/sync/design.md` §2.6).
 *
 * An incoming tombstone names its target by wire name, and [TombstoneRegistry] resolves that name
 * through an index filled from saves. A row the index does not hold is not deleted. Each row
 * walked is indexed ([TombstoneRegistry.rememberDataId]), and that is all the walk writes.
 *
 * ## ⚠⚠ It deletes nothing
 *
 * A row may already have a tombstone recorded for it that resolved to nothing when it arrived.
 * The walk **counts** such rows, where the recorded tombstone is newer than the row's last
 * recorded write, and leaves them in place: it applies no tombstone, deletes no row and reaps no
 * member. Local state cannot show that deleting them now is safe (`docs/tech-debt.md`, *"A
 * tombstone for a row saved through an app's session deleted nothing"*).
 *
 * ⚠ So the walk reaching its end means **"every syncable row is indexed"** and nothing more. It
 * does not mean the rows it counted were dealt with. A pass that deletes them needs its own design
 * and its own marker row; it must not read this one's.
 *
 * ## Shape
 *
 * The walk pages the rows of each syncable type ([ObjectStore.scanRowsOfType]), in the order of
 * the type ids. A pass is bounded ([PAGE] rows, [TYPES_PER_PASS] types), the position is durable
 * ([ObjectStore.loadTombstoneIndexBackfillCursor]), and the walk ends for good when the last type
 * is exhausted. Each row takes the database lock for its own few reads and no longer.
 *
 * ## When a pass refuses
 *
 * A pass that cannot name rows leaves the position where it was, so nothing is skipped:
 *
 *  - no realm keys (a locked realm): a wire name cannot be derived;
 *  - a shared realm this device belongs to is not open yet: its rows would be named under the
 *    personal key. The walk waits [REALM_WAIT_PASSES] passes for it, then goes on without that
 *    realm's rows, which it counts and leaves unindexed;
 *  - a store that cannot enumerate ([ObjectStore.scanRowsOfType] answers null, today JS): refused
 *    for the life of the process, with nothing persisted.
 */
class TombstoneIndexBackfill internal constructor(
    private val executionContext: ExecutionContext,
    private val syncManager: SyncManager,
    private val tombstoneRegistry: TombstoneRegistry,
    private val wireIds: WireIdResolver,
    private val realmRegistry: RealmRegistry?,
    private val objectStore: ObjectStore?,
    /** Rows per pass; overridable so a test can stop a walk part-way cheaply. */
    private val pageRows: Int = PAGE,
    /** Types per pass; overridable for the same reason. */
    private val typesPerPass: Int = TYPES_PER_PASS,
) {

    /** Set once the walk has reached its end, or the store has said it cannot be walked. */
    private var finished: Boolean = false

    /** Passes spent waiting for a shared realm to open, in this process. */
    private var realmWaits: Int = 0

    private val totals = Counts()

    /**
     * What one pass did. [done] is the whole walk reaching its end.
     *
     * @property unapplied unindexed rows with a recorded tombstone. Counted, left out of the index, never deleted.
     * @property unstamped unindexed rows with no recorded write. Left out of the index: their age cannot be shown.
     * @property gone rows the scan returned that were no longer there when the pass looked.
     */
    data class Pass(
        val examined: Int,
        val indexed: Int,
        val unapplied: Int,
        val unstamped: Int,
        val gone: Int,
        val unreadable: Int,
        val unopenedRealm: Int,
        val done: Boolean,
    )

    private class Counts {
        var examined = 0
        var indexed = 0
        var unapplied = 0
        var unstamped = 0
        var gone = 0
        var unreadable = 0
        var unopenedRealm = 0

        fun add(other: Counts) {
            examined += other.examined
            indexed += other.indexed
            unapplied += other.unapplied
            unstamped += other.unstamped
            gone += other.gone
            unreadable += other.unreadable
            unopenedRealm += other.unopenedRealm
        }

        fun asPass(done: Boolean) = Pass(examined, indexed, unapplied, unstamped, gone, unreadable, unopenedRealm, done)
    }

    /** One bounded pass, or null when the walk is finished or cannot run now (see the class KDoc). */
    fun runOnce(): Pass? {
        if (finished) return null
        val store = objectStore ?: return null
        val registry = executionContext.schemaProvider as? SchemaRegistry ?: return null
        // ⚠⚠ Before anything is read: with no realm there is no wire name, and a pass that moved on
        // regardless would walk past every row it could not name.
        if (syncManager.currentRealmContext() == null) return null
        val unopened = realmRegistry?.unopenedRealmIds().orEmpty()
        if (unopened.isNotEmpty() && realmWaits < REALM_WAIT_PASSES) {
            realmWaits++
            return null
        }

        // ⚠ The position is an ordinary row: its load and store take the DatabaseLock like any other
        // row access (see `RetiredBlockSweeper.sweepOnce`).
        var position = executionContext.database.transaction { store.loadTombstoneIndexBackfillCursor() } ?: START
        if (position.afterHash == ObjectStore.SWEEP_COMPLETE) {
            finished = true
            return null
        }

        val types = syncableTypes(registry)
        val mapper = DbEntryMapper(executionContext.context, registry, registry, executionContext.traitResolver)
        val counts = Counts()
        var scans = 0
        while (true) {
            val typeId = types.firstOrNull { it >= position.typeId }
            if (typeId == null) {
                position = COMPLETE
                break
            }
            val after = if (typeId == position.typeId) position.afterHash else Long.MIN_VALUE
            val page = store.scanRowsOfType(typeId, after, pageRows - counts.examined, EXAMINE_PAGE)
            if (page == null) {
                // ⚠ In memory only: "cannot enumerate" is this store's answer, not a finished walk.
                finished = true
                println("TombstoneIndexBackfill: this store cannot enumerate rows; the walk does not run here")
                return null
            }
            scans++
            page.rows.forEach { row -> index(row, store, mapper, unopened, counts) }
            // ⚠ `exhausted`, never a short page: a scan that stopped on a budget has rows left.
            position = if (page.exhausted) {
                // Named by the type that follows, so a walk resumed here cannot revisit this one.
                types.firstOrNull { it > typeId }?.let { ObjectStore.TypeScanCursor(it, Long.MIN_VALUE) } ?: COMPLETE
            } else {
                ObjectStore.TypeScanCursor(typeId, page.nextCursor)
            }
            if (position == COMPLETE) break
            if (!page.exhausted || counts.examined >= pageRows || scans >= typesPerPass) break
        }

        // ⚠⚠ The realm can lock while a pass runs, and from then on no row can be named: each one
        // reads as unreadable. Storing the position would walk past them for good, and on the last
        // page latch a finished walk that indexed nothing. Checked after the page for that reason.
        if (syncManager.currentRealmContext() == null) return null

        // Only once the page is indexed. A throw above leaves the position, so the page is walked
        // again, and a row indexed already is left as it is.
        executionContext.database.transaction { store.storeTombstoneIndexBackfillCursor(position) }
        totals.add(counts)
        val done = position == COMPLETE
        if (done) {
            finished = true
            println(
                "TombstoneIndexBackfill: walk complete — examined=${totals.examined} indexed=${totals.indexed} " +
                    "unstamped=${totals.unstamped} gone=${totals.gone} unreadable=${totals.unreadable} " +
                    "unopenedRealm=${totals.unopenedRealm}; " +
                    "${totals.unapplied} rows have a recorded delete that was not applied (this process's passes)"
            )
        }
        return counts.asPass(done)
    }

    /** Gives [row] its index entry, and counts it when a recorded tombstone is newer than it. */
    private fun index(
        row: ObjectStore.DbEntry,
        store: ObjectStore,
        mapper: DbEntryMapper,
        unopenedRealms: List<String>,
        counts: Counts,
    ) {
        counts.examined++
        // One short transaction per row: the decode follows nested rows back into the store, and
        // the index write belongs with the read that showed the row is there.
        executionContext.database.transaction {
            val scanned = runCatching {
                mapper.deSerialize(row) { hash -> store.getObject(hash) ?: error("missing nested row $hash") }
            }.getOrNull()
            // ⚠ A row with no key cannot be named, and one that does not decode cannot be keyed.
            // Both are counted and left alone.
            val dataId = scanned?.let { executionContext.getDataId(it) }
            if (dataId == null) {
                counts.unreadable++
                return@transaction
            }
            // ⚠⚠ Read again, under the lock. The scan ran before it, and a row deleted in between
            // must not get an entry: nothing would ever take it out again, and a later row at the
            // same key is indexed by its own save.
            if (executionContext.database.getData(dataId) == null) {
                counts.gone++
                return@transaction
            }
            // ⚠⚠ A row of a shared realm that is not open resolves to the PERSONAL realm, and so to
            // a name no tombstone was ever addressed to. Indexing it under that name would look
            // like protection and be none.
            val namespace = (dataId as? DataId.StringDataId)?.keyValue?.get()?.let(RealmRegistry::namespaceOf)
            if (!namespace.isNullOrEmpty() && namespace in unopenedRealms) {
                counts.unopenedRealm++
                return@transaction
            }
            val wireName = wireIds.ofOrNull(dataId)
            if (wireName == null) {
                counts.unreadable++
                return@transaction
            }
            if (tombstoneRegistry.resolveDataId(wireName) != null) return@transaction
            // ⚠⚠ A row with a recorded tombstone is left OUT of the index, whatever its age. Its
            // delete was never applied, and an entry would arm it: the same tombstone served again
            // (a cursor reset, a catch-up) resolves the row and takes the live path, which deletes
            // a folder with everything under it, long after the user went on using it. Unindexed,
            // the row stays exactly as inert as it was. A save indexes it, with a stamp newer than
            // the tombstone, and from then on it is an ordinary row.
            if (hasRecordedTombstone(dataId, wireName)) {
                counts.unapplied++
                return@transaction
            }
            // ⚠⚠ Nor a row with no recorded write. Ingest reads "no version" as older than any
            // tombstone, so an entry would let a delete made BEFORE the row was written remove it
            // once that delete is pulled: a path-keyed row created again after its delete, or a
            // save that was never emitted and exists nowhere else. The live path always writes the
            // entry and the stamp together; an entry alone is what must not exist.
            if (tombstoneRegistry.versionOf(dataId) == null) {
                counts.unstamped++
                return@transaction
            }
            tombstoneRegistry.rememberDataId(dataId)
            counts.indexed++
        }
    }

    /**
     * Whether any tombstone is recorded for [dataId]. ⚠ Not compared with the row's last write: a
     * write made through a session the registry did not observe can read as older than it is. A
     * type no tombstone ever deletes (`SyncProcessor.recordAndDecide`) is indexed like any other.
     */
    private fun hasRecordedTombstone(dataId: DataId, wireName: String): Boolean {
        val type = dataId.type.get()
        if (type == DeviceRecord.ID || type == MembershipRecord.ID) return false
        return tombstoneRegistry.recordedTombstoneHlc(wireName) != null
    }

    /**
     * Every registered type a tombstone can address, sorted so the walk has one order.
     *
     * ⚠ The entity-level [Syncable] gate, the one [TombstoneRegistry] stamps local writes by.
     * `hasTrait` follows a schema's parents, so a subtype that declares nothing itself is still
     * listed, and a row is stored under its own concrete type id, so each subtype is scanned by
     * its own name (`Folder` beside `File`).
     */
    private fun syncableTypes(registry: SchemaRegistry): List<String> =
        registry.allSchemas()
            .filter { it.hasTrait(Syncable.ID) }
            .map { it.id.get() }
            .distinct()
            .sorted()

    companion object {
        /**
         * Rows per pass. Sized as `RetiredBlockSweeper.PAGE` is, against the store's write mailbox:
         * a row costs at most one index write.
         */
        const val PAGE: Int = 250

        /** Rows examined per scan, for a store whose only index is the hash (see [ObjectStore.scanRowsOfType]). */
        const val EXAMINE_PAGE: Int = 2_000

        /**
         * Types scanned per pass. Most syncable types hold no rows on a given device, and one empty
         * type per sync cycle would stretch the walk over hours for nothing.
         */
        const val TYPES_PER_PASS: Int = 64

        /**
         * Passes the walk waits for a shared realm to open before going on without its rows. A realm
         * restored at startup opens within a cycle or two; one that never opens must not hold the
         * walk for ever.
         */
        const val REALM_WAIT_PASSES: Int = 20

        private val START = ObjectStore.TypeScanCursor(typeId = "", afterHash = Long.MIN_VALUE)
        private val COMPLETE = ObjectStore.TypeScanCursor(typeId = "", afterHash = ObjectStore.SWEEP_COMPLETE)
    }
}

/**
 * Runs [TombstoneIndexBackfill] at the end of each sync cycle: one bounded pass, after the pulls,
 * so it never delays one. A cycle only reaches its hooks with the realm enabled.
 */
internal fun ExecutionContext.installTombstoneIndexBackfill(
    scheduler: SyncScheduler,
    syncManager: SyncManager,
    tombstoneRegistry: TombstoneRegistry,
    wireIds: WireIdResolver,
    realmRegistry: RealmRegistry,
    objectStore: ObjectStore?,
) {
    if (objectStore == null) return
    val backfill = TombstoneIndexBackfill(this, syncManager, tombstoneRegistry, wireIds, realmRegistry, objectStore)
    scheduler.addSyncCycleHook { backfill.runOnce() }
}
