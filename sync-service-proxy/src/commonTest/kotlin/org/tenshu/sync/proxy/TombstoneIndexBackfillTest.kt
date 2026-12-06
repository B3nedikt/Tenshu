package org.tenshu.sync.proxy

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.proxy.db.InMemoryObjectStore
import org.tenshu.core.common.proxy.db.ObjectStore
import org.tenshu.core.entity.DataId
import org.tenshu.core.file.File
import org.tenshu.core.file.Folder
import org.tenshu.core.schema.hasTrait
import org.tenshu.core.security.syncCryptoManager
import org.tenshu.core.trait.Syncable
import org.tenshu.file.common.fileServiceCommonModule
import org.tenshu.identity.common.identityServiceCommonModule
import org.tenshu.sync.DeleteBlock
import org.tenshu.sync.SyncBlock
import org.tenshu.sync.SyncService
import org.tenshu.sync.common.EnvelopeAuth
import org.tenshu.sync.common.syncServiceCommonModule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [TombstoneIndexBackfill] over rows the tombstone index never held.
 *
 * The rows are made the way production made them: two client sessions over one sync engine, the
 * later one saving with the shared [TombstoneRegistry] absent from its observers. Such a row is
 * emitted and stamped ([TombstoneRegistry.recordEmittedWrite]) but not indexed, so a peer's
 * tombstone for it is recorded and deletes nothing.
 *
 * ⚠⚠ The walk indexes and counts. It must never delete: [Fixture.walk] fails any test in which a
 * row leaves the store while a pass runs.
 */
class TombstoneIndexBackfillTest {

    /** An in-memory store that pages by type, as the SQLite stores do. */
    private class PagingStore(private val rows: InMemoryObjectStore = InMemoryObjectStore()) : ObjectStore by rows {
        var scans = 0
        var enumerates = true
        var removals = 0

        /** Runs once, after the next scan has taken its page and before the caller sees it. */
        var afterNextScan: (() -> Unit)? = null

        fun typed(typeId: String): List<ObjectStore.DbEntry> = rows.rowsOfTypes(setOf(typeId))

        override fun removeObject(dataIdHash: Long) {
            removals++
            rows.removeObject(dataIdHash)
        }

        override fun scanRowsOfType(
            typeId: String,
            afterHash: Long,
            matchLimit: Int,
            examineLimit: Int,
        ): ObjectStore.TypeScanPage? {
            if (!enumerates) return null
            scans++
            val later = typed(typeId).filter { it.dataIdHash > afterHash }.sortedBy { it.dataIdHash }
            val page = later.take(matchLimit)
            if (page.isNotEmpty()) afterNextScan?.also { afterNextScan = null }?.invoke()
            return ObjectStore.TypeScanPage(page, page.lastOrNull()?.dataIdHash ?: afterHash, exhausted = later.size <= matchLimit)
        }
    }

    private class Fixture(scope: TestScope) {
        val store = PagingStore()
        val proxy = TestProxy(
            schemaRegistry = createSyntheticTestRegistry(),
            coroutineScope = scope.backgroundScope,
            objectStore = store,
        ).also {
            it.schemaRegistry.registerConfig(syncServiceCommonModule)
            it.schemaRegistry.registerConfig(fileServiceCommonModule)
            it.schemaRegistry.registerConfig(identityServiceCommonModule)
        }
        private val crypto = proxy.tContext.syncCryptoManager()
        val syncManager = SyncManagerImpl(
            cryptoManager = crypto,
            storageDelegate = InMemorySecureStorageDelegate(),
            context = proxy.tContext,
        ).apply { initialize(PHRASE) }
        private val runtime = SyncEngineHolder()
        private val processorHolder = SyncProcessorHolder()
        private val observers = mutableMapOf<String, SyncObserver>()

        /** What [sessionTheRegistryDoesNotObserve] put in the registry's place, once it has. */
        private var hiding: TombstoneRegistryHiddenFrom? = null

        /** The session that builds the runtime; its context is the one ingest and the walk use. */
        val control: ExecutionContext = session("control")
        val components: SyncProxyComponents get() = requireNotNull(runtime.engine).components
        val registry: TombstoneRegistry get() = components.tombstoneRegistry
        val processor: SyncProcessor get() = requireNotNull(processorHolder.processor)

        fun session(clientId: String): ExecutionContext =
            proxy.clientRegistry.getExecutionContext(clientId).also {
                observers[clientId] = it.initSyncService(
                    syncManager,
                    crypto,
                    syncProcessorHolder = processorHolder,
                    engineHolder = runtime,
                    // As every host passes it: what makes `initSyncService` install the walk.
                    objectStore = store,
                    startBackgroundLoops = false,
                    platformScheduler = NoOpPlatformScheduler,
                ).syncObserver
            }

        /**
         * A later session whose saves the registry does not observe, as on a store an older build
         * wrote, when the registry observed only some sessions: every other observer stays, so the
         * row is emitted and stamped exactly as it was, and only the index entry is missing.
         *
         * The registry is store-wide now, so no session can miss it by itself: the fixture puts a
         * [TombstoneRegistryHiddenFrom] in its place, and a delete through this session goes inside
         * [unobserved].
         */
        fun sessionTheRegistryDoesNotObserve(clientId: String): ExecutionContext = session(clientId).also { hidden ->
            hiding = TombstoneRegistryHiddenFrom.install(proxy.clientRegistry.proxy, registry) { hidden.session }
        }

        /** Runs [block] with its deletes hidden from the registry, as a delete through the hidden session was. */
        fun <T> unobserved(block: () -> T): T = requireNotNull(hiding) { "no session is hidden" }.unobserved(block)

        suspend fun save(context: ExecutionContext, clientId: String, path: String) {
            context.saveData(File.create(proxy.tContext, path))
            requireNotNull(observers[clientId]).awaitEmitIdle()
        }

        suspend fun saveFolder(context: ExecutionContext, clientId: String, path: String): DataId {
            val folder = Folder.create(proxy.tContext, path, emptyList())
            context.saveData(folder)
            requireNotNull(observers[clientId]).awaitEmitIdle()
            return requireNotNull(context.getDataId(folder))
        }

        fun fileId(path: String): DataId = DataId.StringDataId.create(proxy.tContext, File.ID, path)

        fun wireName(dataId: DataId): String = dataId.wireIdIn(syncManager)

        fun wireName(path: String): String = wireName(fileId(path))

        fun row(path: String) = proxy.database.getData(fileId(path))

        fun tombstoneFor(dataId: DataId): DeleteBlock = EnvelopeAuth.tagTombstone(
            proxy.tContext,
            DeleteBlock.create(
                context = proxy.tContext,
                blockId = "delete-${wireName(dataId)}-${syncManager.hlcManager.current()}",
                ownerId = requireNotNull(syncManager.currentOwnerId),
                hlc = syncManager.hlcManager.tick(),
                targetEntityIdHash = wireName(dataId),
                targetEntityType = TombstoneWireType.NON_DEVICE,
            ),
            requireNotNull(syncManager.getDerivedKeys()).sharedIdentityKey,
        )

        fun ingestTombstoneFor(dataId: DataId): DeleteBlock = tombstoneFor(dataId).also(processor::processDeleteBlock)

        fun backfill(pageRows: Int = TombstoneIndexBackfill.PAGE, typesPerPass: Int = TombstoneIndexBackfill.TYPES_PER_PASS) =
            TombstoneIndexBackfill(
                executionContext = control,
                syncManager = syncManager,
                tombstoneRegistry = registry,
                wireIds = WireIdResolver(syncManager) { components.realmRegistry },
                realmRegistry = components.realmRegistry,
                objectStore = store,
                pageRows = pageRows,
                typesPerPass = typesPerPass,
            )

        fun syncableTypes(): List<String> =
            proxy.schemaRegistry.allSchemas().filter { it.hasTrait(Syncable.ID) }.map { it.id.get() }.distinct()

        /** Every stored row of a syncable type: what one whole walk examines. */
        fun syncableRows(): Int = syncableTypes().sumOf { store.typed(it).size }

        /** One pass. ⚠⚠ Fails if the pass took any row out of the store: the walk never deletes. */
        fun pass(backfill: TombstoneIndexBackfill): TombstoneIndexBackfill.Pass? {
            val removalsBefore = store.removals
            return backfill.runOnce().also {
                assertEquals(removalsBefore, store.removals, "a pass of the walk removed a row from the store")
            }
        }

        /** Runs [backfill] to the end of its walk and returns the passes it took. */
        fun walk(backfill: TombstoneIndexBackfill = backfill()): List<TombstoneIndexBackfill.Pass> = buildList {
            while (true) {
                val pass = pass(backfill) ?: break
                add(pass)
                if (pass.done) break
                check(size < 10_000) { "the walk does not end" }
            }
        }

        private fun queue(relation: String, type: String) = ArrayDatabaseReference(
            arrayId = DataId.RelationDataId.create(context = proxy.tContext, type = type, relationId = relation),
            isEntity = false,
            elementSchemaId = type,
        )

        /** Everything queued for the relay: what a second device would be sent. */
        fun outbound(): List<String> =
            proxy.database.getArrayData(queue(SyncService.Collections.PENDING_BLOCKS, SyncBlock.ID))
                ?.toList().orEmpty().filterIsInstance<SyncBlock>().map { "block:" + it.blockId.get() } +
                proxy.database.getArrayData(queue(SyncService.Collections.PENDING_TOMBSTONES, DeleteBlock.ID))
                    ?.toList().orEmpty().filterIsInstance<DeleteBlock>().map { "tombstone:" + it.blockId.get() }

        /** A row saved before the registry observed its session, then deleted by a peer: stranded. */
        suspend fun strand(mail: ExecutionContext, path: String): DeleteBlock {
            save(mail, "mail", path)
            val tombstone = ingestTombstoneFor(fileId(path))
            assertNotNull(row(path), "the fixture must reproduce the stranded row")
            assertNotNull(registry.recordedTombstoneHlc(wireName(path)), "its tombstone is recorded")
            assertNull(registry.resolveDataId(wireName(path)), "and the row is not in the index")
            return tombstone
        }

        companion object {
            const val PHRASE = "mock phrase"
        }
    }

    @Test
    fun aStrandedRow_isKeptCountedAndLeftOutOfTheIndex_untilItIsSavedAgain() = runTest {
        val fixture = Fixture(this)
        val mail = fixture.sessionTheRegistryDoesNotObserve("mail")
        fixture.strand(mail, "/stranded")

        val passes = fixture.walk()

        assertNotNull(fixture.row("/stranded"), "the walk deleted a row on a recorded tombstone")
        assertNull(fixture.registry.resolveDataId(fixture.wireName("/stranded")), "the walk armed a row whose delete was never applied")
        assertEquals(1, passes.sumOf { it.unapplied }, "the row with an unapplied delete was not counted")
        assertTrue(passes.last().done)

        // A save through an observed session is what makes it an ordinary row again: indexed, and
        // newer than the old tombstone, so only a delete made after the save removes it.
        val observed = fixture.session("drive")
        fixture.save(observed, "drive", "/stranded")
        assertEquals(fixture.fileId("/stranded"), fixture.registry.resolveDataId(fixture.wireName("/stranded")))
        fixture.ingestTombstoneFor(fixture.fileId("/stranded"))
        assertNull(fixture.row("/stranded"), "a delete made after the row was saved again resolved to nothing")
    }

    @Test
    fun aRowWithNoTombstone_isIndexedAndNotCounted_andALaterTombstoneDeletesIt() = runTest {
        val fixture = Fixture(this)
        val mail = fixture.sessionTheRegistryDoesNotObserve("mail")
        fixture.save(mail, "mail", "/live")
        assertNull(fixture.registry.resolveDataId(fixture.wireName("/live")), "the fixture must leave the row unindexed")

        val passes = fixture.walk()

        assertNotNull(fixture.row("/live"))
        assertEquals(fixture.fileId("/live"), fixture.registry.resolveDataId(fixture.wireName("/live")), "the walk did not index the row")
        assertEquals(0, passes.sumOf { it.unapplied })

        fixture.ingestTombstoneFor(fixture.fileId("/live"))
        assertNull(fixture.row("/live"), "a tombstone arriving after the walk still resolved to nothing")
    }

    /** Every unindexed row with a recorded tombstone is counted and left out, whatever its recorded age: the age cannot be trusted. */
    @Test
    fun everyUnindexedRowWithARecordedTombstone_isCountedAndLeftOut_andNoneIsDeleted() = runTest {
        val fixture = Fixture(this)
        val mail = fixture.sessionTheRegistryDoesNotObserve("mail")
        fixture.strand(mail, "/older")
        fixture.strand(mail, "/saved-again")
        fixture.save(mail, "mail", "/saved-again")
        // Written past every observer: no recorded write at all.
        fixture.proxy.database.saveData(File.create(fixture.proxy.tContext, "/unstamped"))
        fixture.ingestTombstoneFor(fixture.fileId("/unstamped"))

        val passes = fixture.walk()

        assertEquals(3, passes.sumOf { it.unapplied })
        listOf("/older", "/saved-again", "/unstamped").forEach {
            assertNotNull(fixture.row(it), "$it was deleted by the walk")
            assertNull(fixture.registry.resolveDataId(fixture.wireName(it)), "$it was indexed")
        }
    }

    /** ⚠ The scan runs before the lock; the index write must rest on a read made under it. */
    @Test
    fun aRowDeletedAfterTheScan_isNotIndexed() = runTest {
        val fixture = Fixture(this)
        val mail = fixture.sessionTheRegistryDoesNotObserve("mail")
        fixture.save(mail, "mail", "/gone-before-the-pass-looks")
        // Deleted through the unobserved session, as the row was saved: the registry hears of neither.
        fixture.store.afterNextScan = { fixture.unobserved { mail.deleteData(fixture.fileId("/gone-before-the-pass-looks")) } }

        val backfill = fixture.backfill()
        val passes = buildList {
            while (true) {
                val pass = backfill.runOnce() ?: break
                add(pass)
                if (pass.done) break
            }
        }

        assertNull(fixture.store.afterNextScan, "the fixture never deleted the row")
        assertNull(fixture.row("/gone-before-the-pass-looks"))
        assertNull(fixture.registry.resolveDataId(fixture.wireName("/gone-before-the-pass-looks")), "a row that was gone got an index entry")
        assertEquals(1, passes.sumOf { it.gone })
    }

    /**
     * A subtype's rows are stored under the subtype's own id, and it is listed although it inherits
     * part of what makes it syncable: `Folder` is walked beside `File`, not through it.
     */
    @Test
    fun aSubtypeRow_isWalkedUnderItsOwnTypeId() = runTest {
        val fixture = Fixture(this)
        val mail = fixture.sessionTheRegistryDoesNotObserve("mail")
        val folderId = fixture.saveFolder(mail, "mail", "/folder")
        assertTrue(fixture.store.typed(Folder.ID).isNotEmpty(), "a folder row is not stored under the folder type id")
        assertTrue(fixture.store.typed(File.ID).isEmpty(), "a folder row is stored under the file type id")
        assertNull(fixture.registry.resolveDataId(fixture.wireName(folderId)))

        fixture.walk()

        assertEquals(folderId, fixture.registry.resolveDataId(fixture.wireName(folderId)), "the walk skipped a subtype's rows")
        fixture.ingestTombstoneFor(folderId)
        assertNull(fixture.proxy.database.getData(folderId), "a tombstone for a walked folder resolved to nothing")
    }

    /** Several types, and both per-pass budgets smaller than the work: every row is still reached, once. */
    @Test
    fun theWalkCrossesItsBudgetsAndItsTypes_resumesFromItsStoredPosition_andRunsOnce() = runTest {
        val fixture = Fixture(this)
        val mail = fixture.sessionTheRegistryDoesNotObserve("mail")
        val files = listOf("/a", "/b", "/c", "/d", "/e").onEach { fixture.save(mail, "mail", it) }.map(fixture::fileId)
        val folders = listOf("/f1", "/f2", "/f3").map { fixture.saveFolder(mail, "mail", it) }

        // Two rows a pass, one type a pass. ⚠ A new instance each pass: a new process has only the
        // stored position to go on.
        var passes = 0
        var examined = 0
        var done = false
        while (!done) {
            check(++passes < 10_000) { "the walk does not end" }
            val pass = requireNotNull(fixture.pass(fixture.backfill(pageRows = 2, typesPerPass = 1)))
            assertTrue(pass.examined <= 2, "a pass examined more than its bound")
            if (!pass.done) assertNotNull(fixture.store.loadTombstoneIndexBackfillCursor(), "the position was not stored")
            examined += pass.examined
            done = pass.done
        }

        assertTrue(passes > 4, "the budgets were never crossed: $passes passes")
        (files + folders).forEach {
            assertEquals(it, fixture.registry.resolveDataId(fixture.wireName(it)), "$it was skipped across a budget or a type boundary")
        }
        // Each row once: a position that went backwards would examine a row twice.
        assertEquals(fixture.syncableRows(), examined, "the walk did not examine each syncable row exactly once")

        // Finished for good: a later process asks the store for nothing.
        val scansBefore = fixture.store.scans
        val again = fixture.backfill()
        assertNull(again.runOnce())
        assertNull(again.runOnce())
        assertEquals(scansBefore, fixture.store.scans, "a finished walk scanned again")
        assertEquals(ObjectStore.SWEEP_COMPLETE, fixture.store.loadTombstoneIndexBackfillCursor()?.afterHash)
    }

    /** The type budget on its own: with rows to spare, a pass still stops after its types. */
    @Test
    fun aPassStopsAtItsTypeBudget() = runTest {
        val fixture = Fixture(this)
        val mail = fixture.sessionTheRegistryDoesNotObserve("mail")
        fixture.save(mail, "mail", "/a")
        val types = fixture.syncableTypes().size
        assertTrue(types > 2, "the fixture needs several syncable types")

        val passes = fixture.walk(fixture.backfill(typesPerPass = 1))

        assertEquals(types, passes.size, "one type a pass should take one pass a type")
    }

    @Test
    fun theWalkQueuesNothingForTheRelay() = runTest {
        val fixture = Fixture(this)
        val mail = fixture.sessionTheRegistryDoesNotObserve("mail")
        fixture.strand(mail, "/stranded")
        fixture.save(mail, "mail", "/live")
        val before = fixture.outbound()
        assertTrue(before.any { it.startsWith("block:") }, "the fixture must queue the rows' own blocks")

        fixture.walk()
        // Whatever an emit would have queued has been queued by now.
        fixture.components.syncObserver.awaitEmitIdle()

        assertEquals(before, fixture.outbound(), "the walk queued a block or a tombstone for peers")
    }

    /** The wiring: no host builds the walk itself, so `initSyncService` has to, and the sync cycle has to run it. */
    @Test
    fun theSyncCycleRunsTheWalk() = runTest {
        val fixture = Fixture(this)
        val mail = fixture.sessionTheRegistryDoesNotObserve("mail")
        fixture.strand(mail, "/stranded")
        fixture.save(mail, "mail", "/live")
        val removalsBefore = fixture.store.removals

        // A cycle is one bounded pass, so the walk's end takes as many cycles as it has pages.
        var cycles = 0
        while (fixture.store.loadTombstoneIndexBackfillCursor()?.afterHash != ObjectStore.SWEEP_COMPLETE) {
            check(++cycles <= 50) { "the sync cycle never finished the walk" }
            fixture.components.scheduler.tickOnce()
        }

        assertEquals(fixture.fileId("/live"), fixture.registry.resolveDataId(fixture.wireName("/live")), "the sync cycles finished the walk and left the row unindexed")
        assertNull(fixture.registry.resolveDataId(fixture.wireName("/stranded")))
        assertNotNull(fixture.row("/stranded"), "the sync cycle's walk deleted a row")
        assertEquals(removalsBefore, fixture.store.removals, "the sync cycle's walk removed a row from the store")
    }

    @Test
    fun aLockedRealm_refusesThePass_andLeavesThePositionWhereItWas() = runTest {
        val fixture = Fixture(this)
        val mail = fixture.sessionTheRegistryDoesNotObserve("mail")
        fixture.save(mail, "mail", "/live")
        val backfill = fixture.backfill()

        fixture.syncManager.lock()
        assertNull(fixture.pass(backfill), "a pass ran with no realm keys to name rows with")
        assertNull(fixture.store.loadTombstoneIndexBackfillCursor(), "a refused pass moved the position")

        fixture.syncManager.initialize(Fixture.PHRASE)
        fixture.walk(backfill)
        assertEquals(fixture.fileId("/live"), fixture.registry.resolveDataId(fixture.wireName("/live")), "the walk did not run once the realm was open again")
    }

    /** ⚠⚠ The realm can lock after the pass has started. No row can be named then, and none may be walked past. */
    @Test
    fun aRealmThatLocksDuringThePass_leavesThePositionWhereItWas() = runTest {
        val fixture = Fixture(this)
        val mail = fixture.sessionTheRegistryDoesNotObserve("mail")
        fixture.save(mail, "mail", "/live")
        val backfill = fixture.backfill()
        fixture.store.afterNextScan = { fixture.syncManager.lock() }

        var passes = 0
        while (fixture.store.afterNextScan != null) {
            check(++passes <= 50) { "the fixture never locked the realm" }
            fixture.pass(backfill)
        }
        val position = fixture.store.loadTombstoneIndexBackfillCursor()
        assertNull(fixture.pass(backfill), "a pass ran on a locked realm")
        assertEquals(position, fixture.store.loadTombstoneIndexBackfillCursor(), "the pass the realm locked under moved the position")
        assertTrue(position?.afterHash != ObjectStore.SWEEP_COMPLETE, "the walk latched finished on a page it could not name")

        fixture.syncManager.initialize(Fixture.PHRASE)
        fixture.walk(backfill)
        assertEquals(fixture.fileId("/live"), fixture.registry.resolveDataId(fixture.wireName("/live")), "the rows of the locked page were walked past")
    }

    /**
     * ⚠⚠ Ingest reads a row with no recorded write as older than any tombstone. Indexed, such a row
     * would be deleted by a delete made before the row was written, once that delete is pulled.
     */
    @Test
    fun aRowWithNoRecordedWrite_isLeftOutOfTheIndex_soAnOlderDeletePulledLaterCannotRemoveIt() = runTest {
        val fixture = Fixture(this)
        fixture.session("control")
        // A delete of the path, made before the row below exists and not pulled yet.
        val olderDelete = fixture.tombstoneFor(fixture.fileId("/created-again"))
        // Written past every observer: no index entry and no recorded write.
        fixture.proxy.database.saveData(File.create(fixture.proxy.tContext, "/created-again"))

        val passes = fixture.walk()

        assertEquals(1, passes.sumOf { it.unstamped })
        assertNull(fixture.registry.resolveDataId(fixture.wireName("/created-again")), "a row of unknown age was indexed")

        fixture.processor.processDeleteBlock(olderDelete)
        assertNotNull(fixture.row("/created-again"), "a delete older than the row removed it")
    }

    /** "Cannot enumerate" is not "nothing to walk": nothing is stored, so a store that can is walked later. */
    @Test
    fun aStoreThatCannotEnumerate_isRefused_withNothingStored() = runTest {
        val fixture = Fixture(this)
        val mail = fixture.sessionTheRegistryDoesNotObserve("mail")
        fixture.save(mail, "mail", "/live")

        fixture.store.enumerates = false
        assertNull(fixture.pass(fixture.backfill()))
        assertNull(fixture.store.loadTombstoneIndexBackfillCursor(), "a store that cannot enumerate was marked walked")

        fixture.store.enumerates = true
        fixture.walk()
        assertEquals(fixture.fileId("/live"), fixture.registry.resolveDataId(fixture.wireName("/live")))
    }

    /**
     * ⚠⚠ Why a row with a recorded tombstone is left out of the index. The SAME tombstone served
     * again (a cursor reset, a catch-up below the floor) runs the live decision whether or not the
     * registry already holds it, so an index entry would let it delete the row, and a folder with
     * everything under it, long after the delete was made.
     */
    @Test
    fun theSameTombstoneServedAgainAfterTheWalk_stillDeletesNothing() = runTest {
        val fixture = Fixture(this)
        val mail = fixture.sessionTheRegistryDoesNotObserve("mail")
        val tombstone = fixture.strand(mail, "/stranded")
        fixture.walk()
        assertNotNull(fixture.row("/stranded"))

        fixture.processor.processDeleteBlock(tombstone)

        assertNotNull(fixture.row("/stranded"), "the walk armed an old delete")
    }
}
