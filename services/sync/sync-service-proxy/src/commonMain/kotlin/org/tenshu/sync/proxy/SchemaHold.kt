package org.tenshu.sync.proxy

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import org.tenshu.core.Data
import org.tenshu.core.TenshuException
import org.tenshu.core.common.TENSHU_STORAGE_FORMAT_VERSION
import org.tenshu.core.common.parser.BinaryParser
import org.tenshu.core.common.parser.BinarySerializer
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.proxy.SchemaRegistry
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.schema.currentVersionVector
import org.tenshu.core.common.schema.migration.PayloadUpcaster
import org.tenshu.core.common.schema.toMap
import org.tenshu.core.core.dataFactory
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.getDataIdHash
import org.tenshu.core.schema.FenceScope
import org.tenshu.sync.SchemaFenceStatus
import org.tenshu.sync.ServiceHeldError
import org.tenshu.sync.SyncBlock
import org.tenshu.sync.SyncService
import org.tenshu.sync.common.BlockPayloadEnvelope
import org.tenshu.sync.common.BlockStampScope
import org.tenshu.sync.common.HeldBlock
import org.tenshu.sync.common.serviceIds
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Holds **one service, not the realm** (`core-schema-fence-relaxation.md` §4): the per-block
 * rule of §4.3, the ledger of §4.4 and the write gate of §4.11.
 *
 * A pulled block this build cannot read, or one that belongs to a service already held, is set
 * aside in the ledger ([HeldBlock] rows) and the cursor moves on. After an update [replay] hands
 * each one back to the ordinary ingest, in arrival order.
 *
 * ## What is held and what is fenced
 *
 * A realm's held set is the union of two sources: the services its epoch row puts ahead of this
 * build ([setEpochAhead]), and the services its ledger rows name. Only a service that declares
 * [FenceScope.SERVICE] is ever held. A block ahead on the core format, or on a service that does
 * not declare it, **fences the realm whole**: it goes to the ledger, [fencedBy] reports it, and
 * [SchemaPullFence] stops that realm's pull. Calendar is the one
 * production service that declares it (`ServiceFenceEligibilityEnforcementTest` pins the set).
 *
 * ## The budget
 *
 * A realm's ledger is bounded at [budgetBytes] of block ciphertext. Past it the realm is fenced
 * whole. ⚠ The bound is soft by one page: the block that crosses it, and the rest of the page it
 * arrived in, are still kept, because the cursor moves past a served page as one.
 *
 * ## Several processes, one store
 *
 * On an iOS shared replica every app's runtime has its own instance of this class over the same
 * ledger, and each pulls with the one cursor they share. The store is the truth and the index
 * here is a copy of it: [refresh] reads the ledger again whenever its member list differs from
 * the rows indexed, and a row's `order` is given out inside the transaction
 * that writes it. The scheduler refreshes once per tick, so a block a sibling set aside is held
 * here, and closes this process's write gate, from this process's next tick. ⚠ The replay state
 * is per process and is not shared: two processes may hand the same block to the ingest, which
 * every apply path tolerates.
 *
 * ## Threads
 *
 * Pulls, the fence verdict and [replay] all run on the scheduler's tick. The write gate reads
 * [heldAnywhere] from any thread, so that one value is published atomically and everything else
 * sits behind [lock]. ⚠ [lock] is never held across a database call or an ingest: a save's
 * observers can reach [clear] from inside the store's own lock.
 */
@OptIn(ExperimentalAtomicApi::class)
class SchemaHold(
    private val sessionContext: SessionContext,
    private val budgetBytes: Long = DEFAULT_BUDGET_BYTES,
) {

    /** What the stamp of an opened block says to do with it. */
    sealed interface StampVerdict {
        /** Nothing in the block is ahead of this build: parse it. */
        data object Parse : StampVerdict

        /** Do not parse. [services] is what the row records; [wholeRealm] when it fences the realm. */
        data class SetAside(val services: Set<String>, val wholeRealm: Boolean) : StampVerdict
    }

    /** What became of one ledger block handed back to the ingest. */
    enum class Replayed {
        /** Went through the ordinary ingest, applied or dropped by its rules. The row can go. */
        DONE,

        /** Still ahead of this build, or behind a block that is. The row stays. */
        STILL_HELD,

        /** No key opened it: the realm is locked or its key is not here yet. Try again later. */
        NOT_OPENED,
    }

    private val registry = sessionContext.schemaProvider as? SchemaRegistry

    /** This build's data version per service it knows. */
    private val declared: Map<String, Int> by lazy {
        sessionContext.schemaProvider.currentVersionVector(sessionContext.context).toMap()
    }

    private val serviceScoped: Set<String> by lazy {
        registry?.serviceSchemas().orEmpty()
            .filter { it.fenceScope == FenceScope.SERVICE }
            .map { it.id.get() }
            .toSet()
    }

    /** Parses stamps, with its cache. Never asked to migrate anything. */
    private val stamps: PayloadUpcaster? by lazy {
        registry?.let { PayloadUpcaster(live = it, context = sessionContext.context, deviceIdProvider = { "" }) }
    }

    // Seals nothing: it asks only which services a payload holds, which no cap changes.
    private val stampScope = BlockStampScope(sessionContext.schemaProvider, sessionContext.context, versionCaps = emptyList())

    private val parser: BinaryParser by lazy {
        BinaryParser(sessionContext.schemaProvider, sessionContext.context.dataFactory())
    }

    private val ledgerRef = ArrayDatabaseReference(
        arrayId = DataId.RelationDataId.create(
            context = sessionContext.context,
            type = HeldBlock.ID,
            relationId = SyncService.Collections.HELD_BLOCKS,
        ),
        isEntity = false,
        elementSchemaId = HeldBlock.ID,
    )

    private class Row(val key: String, val order: Long, val services: Set<String>, val bytes: Int) {
        /** What the ledger's member list calls this row. */
        var member = 0L
    }

    private class Realm {
        /** By key. [replay] sorts by [Row.order]: a block served again moves to the end here. */
        val rows = LinkedHashMap<String, Row>()
        var epochAhead: Set<String> = emptySet()
        var bytes = 0L

        /** The replay pass of this process: the order it has scanned up to, and what stays held behind it. */
        var replayedThrough = -1L
        var replayHeld: Set<String> = emptySet()
        var replayStopped = false

        /** A row whose stored block this build cannot read back. It is kept, and fences the realm. */
        var unreadable = false
    }

    private val lock = reentrantLock()
    private val realms = HashMap<String?, Realm>()
    private var loaded = false
    private var nextOrder = 0L

    private val heldAnywhere = AtomicReference<Set<String>>(emptySet())

    /** Callers hold [lock] and have called [ensureLoaded]. */
    private fun realm(realmId: String?): Realm = realms.getOrPut(realmId) { Realm() }

    /**
     * The first read of the ledger, to rebuild what is held. The blocks are not kept in memory.
     * A read that throws leaves the hold unloaded, so the next call reads again: an empty hold
     * over a ledger that has rows would open the gate and let the pull overtake them.
     */
    private fun ensureLoaded() {
        if (lock.withLock { loaded }) return
        refresh()
    }

    /**
     * Whether the index holds exactly the rows the store's ledger lists. The comparison is with
     * the rows indexed, so no order of a sibling's writes can make a stale index pass. `false`
     * when the store has no list: a ledger never written to.
     */
    private fun inStep(): Boolean {
        val members = sessionContext.database.getArrayMemberHashes(ledgerRef)?.toSet() ?: return false
        return lock.withLock { loaded && members == realms.values.flatMapTo(HashSet()) { realm -> realm.rows.values.map { it.member } } }
    }

    /**
     * Rebuild the index from the store when another process has added or removed a ledger row
     * since it was built. One small read when nothing changed; the whole ledger when something
     * did, or when the ledger was never written to (no list at all, and then a read of nothing).
     * Each realm's replay pass and epoch verdict are this process's own and are kept.
     *
     * ⚠ A row a sibling rewrote in place (served behind a fence, then found to be a held
     * service's) is not noticed: it stays indexed as waiting behind a fence, which holds more
     * and not less, until this process's own replay reads the row.
     */
    fun refresh() {
        if (inStep()) return
        val rows = sessionContext.database.getArrayData(ledgerRef)?.toList().orEmpty().filterIsInstance<HeldBlock>()
        lock.withLock {
            realms.values.forEach {
                it.rows.clear()
                it.bytes = 0L
            }
            for (row in rows.sortedBy { it.order.get() }) {
                val realmId = row.realm.get().ifEmpty { null }
                index(realm(realmId), Row(row.key.get(), row.order.get(), row.serviceIds(), row.blockBytes.get().size))
                nextOrder = maxOf(nextOrder, row.order.get() + 1)
            }
            loaded = true
            publish()
        }
    }

    private inline fun <T> locked(block: () -> T): T {
        ensureLoaded()
        return lock.withLock(block)
    }

    private fun index(realm: Realm, row: Row) {
        row.member = rowId(row.key).getDataIdHash()
        // A row behind a finished pass starts it again: a sibling may have replayed what stood
        // before it, and nothing else would hand this one back before a restart.
        if (row.order > realm.replayedThrough && !realm.unreadable) realm.replayStopped = false
        realm.rows.remove(row.key)?.let { realm.bytes -= it.bytes }
        realm.rows[row.key] = row
        realm.bytes += row.bytes
    }

    private fun wholeRealmCause(serviceId: String): Boolean =
        serviceId == SchemaFenceStatus.CORE_SERVICE_ID ||
            (serviceId != HeldBlock.BEHIND_A_FENCE && serviceId !in serviceScoped)

    private fun ledgerHeld(realm: Realm): Set<String> =
        realm.rows.values.flatMapTo(HashSet()) { row -> row.services.filter { it in serviceScoped } }

    private fun publish() {
        val now = realms.values.flatMapTo(HashSet()) { it.epochAhead + ledgerHeld(it) }
        val before = heldAnywhere.exchange(now)
        if (now == before) return
        // One line per transition, never per tick: a hold lasts until the user updates.
        if (now.isEmpty()) {
            println("SchemaHold -> nothing is held any more.")
        } else {
            println(
                "SchemaHold -> holding ${now.sorted().joinToString(", ")}: another device wrote at a " +
                    "version this build cannot read. Its new rows wait for an update, and this device " +
                    "does not write that service until then. Everything else keeps syncing."
            )
        }
    }

    /** Every service held in any realm of this device: what the write gate refuses and the status row lists. */
    fun heldAnywhere(): Set<String> {
        ensureLoaded()
        return heldAnywhere.load()
    }

    /** The services held in [realmId]: a block that contains one of their types is set aside. */
    fun held(realmId: String?): Set<String> = locked {
        val realm = realm(realmId)
        realm.epochAhead + ledgerHeld(realm)
    }

    /**
     * The ids that fence [realmId] whole because of what its ledger holds, sorted, empty when none:
     * a block ahead on the core format or on a service that cannot be held alone, or a ledger over
     * its budget (reported as the services it holds), or a row this build cannot read back
     * (reported as the core format).
     */
    fun fencedBy(realmId: String?): List<String> = locked { fencing(realm(realmId)).sorted() }

    private fun fencing(realm: Realm): Set<String> {
        val causes = realm.rows.values.flatMapTo(HashSet()) { row -> row.services.filter(::wholeRealmCause) }
        if (realm.unreadable) causes += SchemaFenceStatus.CORE_SERVICE_ID
        if (causes.isEmpty() && realm.bytes > budgetBytes) causes += ledgerHeld(realm)
        return causes
    }

    /**
     * Whether [realmId]'s ledger keeps blocks of any kind of row: one that fences the realm, or
     * ones served behind it. A pull that ended like this moved the cursor past rows it did not
     * apply, so it is not a complete pull to anything that waits for one (a re-invitation's key,
     * a membership row). ⚠ Blocks of a service held alone do not count: such a service is a leaf,
     * and nothing waits on its rows.
     */
    fun keepsUnappliedRows(realmId: String?): Boolean = locked {
        val realm = realm(realmId)
        fencing(realm).isNotEmpty() || waitingBehindAFence(realm)
    }

    /** Blocks that were served behind a fence and are not replayed yet: a pull must not overtake them. */
    private fun waitingBehindAFence(realm: Realm): Boolean =
        realm.rows.values.any { HeldBlock.BEHIND_A_FENCE in it.services }

    /**
     * [SchemaPullFence]'s half: the services [realmId]'s epoch row puts ahead of this build. Those
     * that can be held alone are held from now on; the rest are returned, and fence the realm.
     */
    fun setEpochAhead(realmId: String?, ahead: Collection<String>): List<String> = locked {
        val (alone, whole) = ahead.partition { it in serviceScoped }
        val realm = realm(realmId)
        if (realm.epochAhead != alone.toSet()) {
            realm.epochAhead = alone.toSet()
            publish()
        }
        whole
    }

    /**
     * §4.3 steps 1 to 4, on the stamp of a block that opened under a realm key and before its
     * payload is parsed. [replaying] for a ledger block handed back by [replay].
     */
    fun judgeStamp(realmId: String?, opened: BlockPayloadEnvelope.Opened, replaying: Boolean): StampVerdict =
        locked {
            val ahead = aheadOf(opened)
            if (ahead.isNotEmpty()) return StampVerdict.SetAside(ahead, ahead.any(::wholeRealmCause))
            // A realm that has stopped being read reads nothing more, in the order it was served,
            // and goes on doing so until the replay has drained what waited behind the fence.
            val realm = realm(realmId)
            if (!replaying && (fencing(realm).isNotEmpty() || waitingBehindAFence(realm))) {
                return StampVerdict.SetAside(setOf(HeldBlock.BEHIND_A_FENCE), wholeRealm = false)
            }
            StampVerdict.Parse
        }

    /**
     * The services [opened]'s stamp puts ahead of this build, empty when it can be parsed. For a
     * read made at the user's request, which judges one block and sets nothing aside.
     */
    fun aheadOf(opened: BlockPayloadEnvelope.Opened): Set<String> {
        val ahead = HashSet<String>()
        if (opened.formatVersion > TENSHU_STORAGE_FORMAT_VERSION) ahead += SchemaFenceStatus.CORE_SERVICE_ID
        if (opened.stampBytes.isEmpty()) return ahead
        val stamped = runCatching { stamps?.versionsOf(opened.stampBytes) }.getOrNull() ?: return ahead
        // A service this build does not know is not ahead: nothing here can read its types at all.
        stamped.forEach { (serviceId, version) -> if (version > (declared[serviceId] ?: return@forEach)) ahead += serviceId }
        return ahead
    }

    /** §4.3 step 5: the services of [held] whose types the parsed [payload] contains. */
    fun containedHeld(payload: Data, held: Set<String>): Set<String> =
        if (held.isEmpty()) emptySet() else stampScope.servicesOf(payload).intersect(held)

    /**
     * Keep [block] as received. Written before the caller returns, so before the cursor moves past
     * the page: a crash in between serves the block again, and the same key replaces the row.
     */
    fun setAside(realmId: String?, block: SyncBlock, services: Set<String>) = setAside(realmId, block, services, onlyOver = false)

    /** [onlyOver]: write only where the row is still in the store, checked in the writing transaction. */
    private fun setAside(realmId: String?, block: SyncBlock, services: Set<String>, onlyOver: Boolean) {
        val key = HeldBlock.keyOf(realmId, block.blockId.get())
        val blockBytes = BinarySerializer().serialize(block)
        // One transaction from the order to the row: on a shared store no other process writes
        // the ledger in between, so no two rows are given the same order. ⚠ The index is brought
        // in step outside it and only checked inside: a shared store bounds how long a
        // transaction may be held, and reading a long ledger does not fit.
        fun write() {
            if (onlyOver && !sessionContext.database.contains(rowId(key))) return
            val order = lock.withLock { realm(realmId).rows[key]?.order ?: nextOrder++ }
            val row = HeldBlock.create(
                context = sessionContext.context,
                realmId = realmId,
                blockId = block.blockId.get(),
                order = order,
                services = services,
                blockBytes = blockBytes,
            )
            sessionContext.database.removeFromArray(ledgerRef, rowId(key))
            sessionContext.database.addToArray(ledgerRef, row)
            lock.withLock {
                index(realm(realmId), Row(key, order, services, blockBytes.size))
                publish()
            }
        }
        repeat(IN_STEP_TRIES) {
            refresh()
            val written = sessionContext.database.transaction {
                if (!inStep()) {
                    // A sibling wrote since the refresh above: out, and read again.
                    if (sessionContext.database.getArrayMemberHashes(ledgerRef) != null) return@transaction false
                    // No list: the ledger was never written to. The read is the answer.
                    refresh()
                }
                write()
                true
            }
            if (written) return
        }
        // A sibling changed the ledger every time: read it inside the transaction after all.
        sessionContext.database.transaction {
            refresh()
            write()
        }
    }

    private fun rowId(key: String): DataId.StringDataId =
        DataId.StringDataId.create(context = sessionContext.context, type = HeldBlock.ID, keyValue = key)

    /** Delete [rows] from the store, then from the index of [realmId]. */
    private fun drop(realmId: String?, rows: List<Row>) {
        if (rows.isEmpty()) return
        sessionContext.database.transaction {
            rows.forEach {
                sessionContext.database.removeFromArray(ledgerRef, rowId(it.key))
                sessionContext.database.deleteData(rowId(it.key))
            }
        }
        lock.withLock {
            val realm = realms[realmId] ?: return
            rows.forEach { row -> if (realm.rows.remove(row.key) != null) realm.bytes -= row.bytes }
        }
    }

    /**
     * Hand up to [limit] of [realmId]'s ledger blocks back to [ingest], in arrival order, and
     * delete each one it finished with. Returns whether the pass has more to do in a later call.
     *
     * One pass per process: what this build cannot read now it cannot read until it is replaced.
     * [ingest] is given the services that stay held behind the blocks already passed over, so a
     * readable block of a service is never applied ahead of an unreadable one before it.
     *
     * ⚠ A block is deleted only after [ingest] returned for it. The two are not one transaction:
     * a crash in between applies it again on the next start, which every apply path tolerates
     * (§4.4).
     */
    fun replay(realmId: String?, limit: Int, ingest: (SyncBlock, held: Set<String>) -> Pair<Replayed, Set<String>>): Boolean {
        val pending = locked {
            val realm = realm(realmId)
            if (realm.replayStopped) return false
            realm.rows.values.filter { it.order > realm.replayedThrough }.sortedBy { it.order }.take(limit)
        }
        for (row in pending) {
            val stored = sessionContext.database.getData(rowId(row.key)) as? HeldBlock
            if (stored == null) {
                // The index named a row the store no longer has: there is nothing to replay.
                drop(realmId, listOf(row))
                continue
            }
            val block = runCatching { parser.parse<SyncBlock>(stored.blockBytes.get()) }.getOrNull()
            if (block == null) {
                // ⚠ Never dropped: the cursor is past this block, so the row is its only copy.
                println("SchemaHold -> a kept block of ${realmId ?: "the personal realm"} cannot be read back; its realm stays fenced.")
                return stop(realmId) { it.unreadable = true }
            }
            val held = lock.withLock { realms[realmId]?.replayHeld.orEmpty() }
            val (outcome, stillHeld) = ingest(block, held)
            when (outcome) {
                Replayed.DONE -> drop(realmId, listOf(row))
                Replayed.NOT_OPENED -> {
                    lock.withLock { publish() }
                    return false // same block next tick
                }
                Replayed.STILL_HELD -> {
                    // Nothing behind a block that fences the realm may be read before it.
                    if (stillHeld.any(::wholeRealmCause)) return stop(realmId) {}
                    // Served behind a fence and now known to be a held service's: say so on the
                    // row, or the realm reads as still draining what waited behind the fence.
                    // ⚠ Only over a row that is still there: a sibling may have forgotten the realm since.
                    if (HeldBlock.BEHIND_A_FENCE in row.services && stillHeld.isNotEmpty()) {
                        setAside(realmId, block, stillHeld, onlyOver = true)
                    }
                }
            }
            lock.withLock {
                val realm = realms[realmId] ?: return false // forgotten meanwhile
                if (outcome == Replayed.STILL_HELD) realm.replayHeld = realm.replayHeld + stillHeld
                realm.replayedThrough = row.order
            }
        }
        return lock.withLock {
            publish()
            val realm = realms[realmId] ?: return false
            val more = realm.rows.values.any { it.order > realm.replayedThrough }
            if (!more) realm.replayStopped = true
            more
        }
    }

    /** End this process's pass over [realmId]. Always `false`: nothing more to replay. */
    private inline fun stop(realmId: String?, mark: (Realm) -> Unit): Boolean = lock.withLock {
        realms[realmId]?.let {
            it.replayStopped = true
            mark(it)
        }
        publish()
        false
    }

    /** Forget [realmId]'s ledger: the realm was left. */
    fun clear(realmId: String?) {
        // Rows a sibling process set aside for this realm go with it: a row left behind would
        // hold its service on this device with no pull ever coming to release it. Brought in
        // step before the transaction where there is none yet; a caller inside a save reads here.
        refresh()
        sessionContext.database.transaction {
            refresh()
            val rows = lock.withLock { realms.remove(realmId)?.rows?.values?.toList().orEmpty().also { publish() } }
            rows.forEach {
                sessionContext.database.removeFromArray(ledgerRef, rowId(it.key))
                sessionContext.database.deleteData(rowId(it.key))
            }
        }
    }

    /** Forget every realm's ledger: this device was forgotten, and every cursor with it. */
    fun clearAll() {
        locked { realms.keys.toList() }.forEach(::clear)
    }

    /**
     * The write gate (§4.11): refuse a local save or delete of a type whose service is held in any
     * realm of this device. Installed on the proxy; called on every local write, from any thread.
     */
    fun refuseWriteOf(typeId: String) {
        val held = heldAnywhere.load()
        if (held.isEmpty()) return
        val owner = stampScope.ownersOf(typeId).firstOrNull { it in held } ?: return
        throw TenshuException(ServiceHeldError.create(sessionContext.context, owner))
    }

    /** Rebuild the held set from the ledger now, so the write gate stands before the first tick. */
    fun start() = ensureLoaded()

    companion object {
        /** Per realm, on block ciphertext (§4.4, Q4). */
        const val DEFAULT_BUDGET_BYTES = 32L * 1024 * 1024

        /** How often [setAside] brings the index in step outside its transaction before it reads inside one. */
        private const val IN_STEP_TRIES = 3
    }
}
