package org.tenshu.sync.proxy

import org.tenshu.core.common.TestDatabaseLock
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.parser.BinarySerializer
import org.tenshu.core.common.proxy.DELETE_CASCADE_SLICE_ROWS
import org.tenshu.core.common.proxy.DELETE_CASCADE_SLICE_TIME
import org.tenshu.core.common.proxy.DataObserver
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.common.proxy.db.DatabaseLock
import org.tenshu.core.common.proxy.db.InMemoryObjectStore
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.toList
import org.tenshu.core.entity.getDataIdHash
import org.tenshu.core.entity.DataId
import org.tenshu.core.file.ContentChangedFileModification
import org.tenshu.core.file.CreatedFileModification
import org.tenshu.core.file.File
import org.tenshu.core.file.FileHistory
import org.tenshu.core.file.FileModification
import org.tenshu.core.file.Folder
import org.tenshu.core.security.syncCryptoManager
import org.tenshu.core.time.HybridLogicalClock
import org.tenshu.file.common.fileServiceCommonModule
import org.tenshu.file.proxy.FolderMerger
import org.tenshu.file.proxy.initFileService
import org.tenshu.sync.DataBlockPayload
import org.tenshu.sync.DeleteBlock
import org.tenshu.sync.SyncBlock
import org.tenshu.sync.common.BlockPayloadEnvelope
import org.tenshu.sync.common.EnvelopeAuth
import org.tenshu.sync.common.SemanticMergerRegistry
import org.tenshu.sync.common.SubtreeReapOrdering
import org.tenshu.sync.common.TombstoneEmitter
import org.tenshu.sync.common.TombstoneEmitterHolder
import org.tenshu.sync.common.syncServiceCommonModule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeMark

/**
 * ⚠⚠ A pulled tombstone for a big folder must not reap the folder's whole subtree in one
 * transaction.
 *
 * On the iOS SQLite replica every transaction must commit within `HOLD_MAX` (1 s). Reaped inside the
 * folder delete's own transaction, a `/Backup` folder of a few thousand photos ran past it on an
 * iPhone: the store fenced, the next pull re-served the same tombstone, and it fenced again on every
 * pull. The delete now drains the subtree ahead of itself in bounded slices
 * (`StagedDeleteCascade`), and this test pins the bound by counting the file rows deleted under each
 * outermost hold of the database lock, which on the replica is one SQLite transaction.
 *
 * Real ingest, real `DeletedFolderSubtreeReaper`, real `TombstoneRegistry`, as in [ReapOrderingTest].
 */
class BigFolderTombstoneSlicesTest {

    private companion object {
        const val FOLDER = "/f"
        const val SUB = "/f/sub"
        const val NEW = "/f/new.txt"
        const val TOP_FILES = 200
        const val SUB_FILES = 100
        const val T = 500L
    }

    /** Ends of outermost holds, and the [File] rows deleted inside each; touched only under the lock. */
    private class HoldCounter(private val delegate: DatabaseLock = TestDatabaseLock()) : DatabaseLock {
        private var depth = 0

        /** The clock [maxHold] is read on; the tests that model a phone's cost advance it. */
        val clock = TestTimeSource()
        private var holdStart: TimeMark? = null
        var maxHold: Duration = Duration.ZERO
            private set
        private var deletesThisHold = 0
        var maxDeletesInOneHold = 0
            private set
        var holdsThatDeleted = 0
            private set
        var holds = 0
            private set

        private var versionReadsThisHold = 0
        var maxVersionReadsInOneHold = 0
            private set

        fun fileDeleted() {
            deletesThisHold++
        }

        fun versionRead() {
            versionReadsThisHold++
        }

        override fun <R> withLock(block: () -> R): R = delegate.withLock {
            if (depth == 0) holdStart = clock.markNow()
            depth++
            try {
                block()
            } finally {
                depth--
                if (depth == 0) {
                    maxHold = maxOf(maxHold, holdStart!!.elapsedNow())
                    holds++
                    maxVersionReadsInOneHold = maxOf(maxVersionReadsInOneHold, versionReadsThisHold)
                    versionReadsThisHold = 0
                }
                if (depth == 0 && deletesThisHold > 0) {
                    maxDeletesInOneHold = maxOf(maxDeletesInOneHold, deletesThisHold)
                    holdsThatDeleted++
                    deletesThisHold = 0
                }
            }
        }
    }

    private val holds = HoldCounter()

    /** What deleting one history row costs on the modelled phone; zero for the tests that do not model it. */
    private var historyRowCost: Duration = Duration.ZERO

    private val store = InMemoryObjectStore()
    private val testProxy = TestProxy(schemaRegistry = createSyntheticTestRegistry(), objectStore = store, lock = holds).apply {
        schemaRegistry.registerConfig(syncServiceCommonModule)
        schemaRegistry.registerConfig(fileServiceCommonModule)
    }
    private val tContext = testProxy.tContext
    private val crypto = tContext.syncCryptoManager()
    private val syncManager = SyncManagerImpl(
        context = tContext,
        cryptoManager = crypto,
        storageDelegate = InMemorySecureStorageDelegate(),
    ).apply { initialize("mock phrase") }
    private val keys = requireNotNull(syncManager.getDerivedKeys())
    private val serializer = BinarySerializer()

    private val registry = TombstoneRegistry(
        sessionContext = testProxy.sessionContext,
        wireIdFor = WireIdResolver(syncManager)::ofOrNull,
        localEventHlc = { syncManager.hlcManager.tick() },
    )

    private val processor = SyncProcessor(
        wireIdResolver = WireIdResolver(syncManager),
        sessionContext = testProxy.sessionContext,
        syncManager = syncManager,
        cryptoManager = crypto,
        tombstoneRegistry = registry,
        mergerRegistry = SemanticMergerRegistry().apply { register(FolderMerger()) },
    )

    init {
        val holder = TombstoneEmitterHolder().apply {
            emitter = object : TombstoneEmitter {
                // The registry, counting the reaper's version reads: one per member it examines.
                override val reapOrdering: SubtreeReapOrdering = object : SubtreeReapOrdering by registry {
                    override fun versionOf(dataId: DataId): HybridLogicalClock? {
                        holds.versionRead()
                        return registry.versionOf(dataId)
                    }
                }
                override fun emit(targetEntityIdHash: String, targetEntityType: String, revokedDeviceId: String?): String? = null
                override fun emit(targetEntityId: DataId, targetEntityType: String, revokedDeviceId: String?): String? = null
            }
        }
        testProxy.sessionContext.initFileService(tombstoneEmitterHolder = holder)
        // On the proxy's registry: the reaper deletes through the proxy caller, whose deletes reach
        // only that one.
        testProxy.sessionContext.proxy.observerRegistry.add(object : DataObserver {
            override fun onDataSaved(data: org.tenshu.core.Data, origin: WriteOrigin) = Unit
            override fun onDataDeleted(dataId: DataId, origin: WriteOrigin) {
                when ((dataId as? DataId.StringDataId)?.type?.get()) {
                    File.ID -> holds.fileDeleted()
                    // A modelled cost per deleted history row, so that a slice's time grows with its rows.
                    FileModification.ID -> holds.clock += historyRowCost
                }
            }
        })
    }

    private fun id(path: String): DataId = DataId.StringDataId.create(context = tContext, type = File.ID, keyValue = path)

    private fun row(path: String) = testProxy.database.getData(id(path))

    private fun hlc(atMillis: Long) = HybridLogicalClock.create(tContext, atMillis, 0, "device-remote")

    private fun block(value: org.tenshu.core.Data, atMillis: Long, blockId: String): SyncBlock =
        EnvelopeAuth.sealSyncBlock(
            crypto = crypto,
            context = tContext,
            blockId = blockId,
            ownerId = "user-1",
            hlc = hlc(atMillis),
            targetEntityIdHash = null,
            plaintext = BlockPayloadEnvelope.seal(
                serializer.serialize(DataBlockPayload.create(context = tContext, propertyId = null, value = value)),
                testProxy.versionStampBytes(),
            ),
            identityKey = keys.sharedIdentityKey,
        )

    private fun ingestFolder(path: String, children: List<String>, atMillis: Long) = processor.processSyncBlock(
        block(Folder.create(tContext, path, files = children.map { File.create(tContext, it) }), atMillis, "folder-$path-$atMillis"),
    )

    private fun ingestFolderTombstone(atMillis: Long, path: String = FOLDER) = processor.processDeleteBlock(
        EnvelopeAuth.tagTombstone(
            tContext,
            DeleteBlock.create(
                context = tContext,
                blockId = "delete-$path-$atMillis",
                ownerId = "user-1",
                hlc = hlc(atMillis),
                targetEntityIdHash = id(path).wireIdIn(syncManager),
                targetEntityType = TombstoneWireType.NON_DEVICE, // as a peer sends it
            ),
            keys.sharedIdentityKey,
        ),
    )

    private val topFiles = (0 until TOP_FILES).map { "$FOLDER/a$it.jpg" }
    private val subFiles = (0 until SUB_FILES).map { "$SUB/b$it.jpg" }

    /** [withKept]: also a member written after the delete, so the folder is never emptied. */
    private fun bigFolderThenItsTombstone(withKept: Boolean = true) {
        ingestFolder(FOLDER, topFiles + SUB + listOfNotNull(NEW.takeIf { withKept }), atMillis = 50L)
        ingestFolder(SUB, subFiles, atMillis = 60L)
        // Written after the delete, by a device that had not seen it: kept, as in [ReapOrderingTest].
        if (withKept) processor.processSyncBlock(block(File.create(tContext, NEW), 900L, "file-new"))
        assertNotNull(row(topFiles.last()), "precondition: the folder's files are present")
        assertNotNull(row(subFiles.last()), "precondition: the subfolder's files are present")

        ingestFolderTombstone(atMillis = T)
    }

    @Test
    fun noTransactionReapsMoreThanOneSlice() {
        val before = holds.holdsThatDeleted
        bigFolderThenItsTombstone()

        assertTrue(
            holds.maxDeletesInOneHold <= DELETE_CASCADE_SLICE_ROWS,
            "one transaction deleted ${holds.maxDeletesInOneHold} file rows; a slice is $DELETE_CASCADE_SLICE_ROWS",
        )
        val total = TOP_FILES + SUB_FILES + 2 // the subfolder and the folder itself
        assertTrue(
            holds.holdsThatDeleted - before >= total / DELETE_CASCADE_SLICE_ROWS,
            "the subtree went in ${holds.holdsThatDeleted - before} transaction(s), not in slices",
        )
    }

    @Test
    fun theSlicesReapExactlyWhatTheOneTransactionCascadeDid() {
        bigFolderThenItsTombstone()

        assertNull(row(FOLDER), "the folder's own tombstone deletes it")
        assertNull(row(SUB), "the subfolder is reaped")
        (topFiles + subFiles).forEach { assertNull(row(it), "$it (no version, so ≤ T) is reaped") }
        assertNotNull(row(NEW), "$NEW (version 900 > T=$T) is kept")
        assertEquals(T, registry.deletionPointOf(id(subFiles.first()))?.physicalTime?.get(), "a grandchild is reaped at the folder's T")
        assertEquals(T, registry.deletionPointOf(id(SUB))?.physicalTime?.get(), "and so is the subfolder")
    }

    /** Whether [folder]'s `FILES` array row is still in the store; a read of a missing one is just empty. */
    private fun hasFilesArray(folder: String): Boolean {
        val arrayId = DataId.EntityFieldDataId.create(
            context = tContext,
            type = TList.ID,
            parentEntity = id(folder) as DataId.EntityDataId,
            fieldRef = Folder.Fields.FILES,
        )
        return store.getObject(arrayId.getDataIdHash()) != null
    }

    @Test
    fun theDrainedFoldersLeaveNoArrayBehind_asTheOneTransactionCascadeDid() {
        // ⚠ No kept member: with one, the folder's array is never empty and its delete removes it
        // the old way, which would hide a drained-empty array left behind.
        bigFolderThenItsTombstone(withKept = false)
        // Guards the probe itself: a live folder's array row must read as present.
        ingestFolder("/other", listOf("/other/x.jpg"), atMillis = 70L)
        assertTrue(hasFilesArray("/other"), "precondition: the probe sees an array row that exists")

        assertTrue(!hasFilesArray(SUB), "the subfolder's array goes with it")
        assertTrue(!hasFilesArray(FOLDER), "and so does the folder's, though the slices emptied it first")
    }

    @Test
    fun aDanglingMemberDoesNotEndTheDrainEarly() {
        ingestFolder(FOLDER, topFiles + SUB, atMillis = 50L)
        ingestFolder(SUB, subFiles, atMillis = 60L)
        // A member hash whose row is gone, at the front of the array: deleted under the observers, so
        // nothing takes it out of the folder's list. A window read skips it.
        testProxy.database.deleteData(id(topFiles.first()))
        val before = holds.holdsThatDeleted

        ingestFolderTombstone(atMillis = T)

        assertTrue(
            holds.maxDeletesInOneHold <= DELETE_CASCADE_SLICE_ROWS,
            "one transaction deleted ${holds.maxDeletesInOneHold} file rows: the drain stopped at the dangling member",
        )
        assertTrue(holds.holdsThatDeleted - before > 1, "and it went in slices")
        (topFiles.drop(1) + subFiles).forEach { assertNull(row(it), "$it is reaped") }
    }

    @Test
    fun aGrandchildNewerThanTheDeleteIsKept_whileItsSubfolderIsReaped() {
        val late = "$SUB/late.jpg"
        ingestFolder(FOLDER, topFiles + SUB, atMillis = 50L)
        ingestFolder(SUB, subFiles + late, atMillis = 60L)
        processor.processSyncBlock(block(File.create(tContext, late), 900L, "file-late"))

        ingestFolderTombstone(atMillis = T)

        assertNull(row(SUB), "the subfolder itself (no version above T) is reaped")
        assertNotNull(row(late), "its member written after the delete is kept, as the one-transaction cascade kept it")
        subFiles.forEach { assertNull(row(it), "$it is reaped") }
    }

    @Test
    fun aSubfoldersMembersAreJudgedAgainstItsOwnTombstone_asTheOneTransactionCascadeJudgedThem() {
        // The subfolder was deleted at 200 and re-created; its member at 400 is newer than that delete
        // though older than the folder's at T. The cascade kept it (the subfolder's own point wins).
        val between = "$SUB/between.jpg"
        ingestFolder(FOLDER, topFiles + SUB, atMillis = 50L)
        ingestFolderTombstone(atMillis = 200L, path = SUB)
        ingestFolder(SUB, listOf(between), atMillis = 300L)
        processor.processSyncBlock(block(File.create(tContext, between), 400L, "file-between"))
        assertNotNull(row(between), "precondition: the re-created subfolder's member is live")

        ingestFolderTombstone(atMillis = T)

        assertNull(row(SUB), "the subfolder is reaped")
        assertNotNull(row(between), "a member newer than its own folder's delete is kept")
    }

    // ---- The other outcome: the tombstone lost to a newer re-create (`rm -rf`, then a re-copy) ----

    private val newFiles = (0 until 50).map { "$FOLDER/n$it.jpg" }

    /** Old members with versions before T, the folder re-created after it, then the older tombstone. */
    private fun recreatedFolderThenItsOlderTombstone() {
        ingestFolder(FOLDER, topFiles + SUB, atMillis = 50L)
        ingestFolder(SUB, subFiles, atMillis = 60L)
        (topFiles + subFiles).forEach { processor.processSyncBlock(block(File.create(tContext, it), 100L, "old-$it")) }
        ingestFolder(FOLDER, newFiles, atMillis = 600L)
        newFiles.forEach { processor.processSyncBlock(block(File.create(tContext, it), 700L, "new-$it")) }
        assertNotNull(row(topFiles.last()), "precondition: the merged folder still lists the old members")

        ingestFolderTombstone(atMillis = T)
    }

    @Test
    fun aSupersededTombstoneReapsTheOldMembersInSlices() {
        val before = holds.holdsThatDeleted
        recreatedFolderThenItsOlderTombstone()

        assertTrue(
            holds.maxDeletesInOneHold <= DELETE_CASCADE_SLICE_ROWS,
            "one transaction deleted ${holds.maxDeletesInOneHold} file rows; a slice is $DELETE_CASCADE_SLICE_ROWS",
        )
        assertTrue(holds.holdsThatDeleted - before > 1, "the old members went in slices")
    }

    @Test
    fun aSupersededTombstoneReapsExactlyTheOldMembers() {
        recreatedFolderThenItsOlderTombstone()

        assertNotNull(row(FOLDER), "the re-created folder outlives the older tombstone")
        newFiles.forEach { assertNotNull(row(it), "$it (written after the delete) is kept") }
        topFiles.forEach { assertNull(row(it), "$it (version 100 ≤ T) is reaped") }
        assertNull(row(SUB), "the old subfolder is reaped")
        subFiles.forEach { assertNull(row(it), "$it, under the old subfolder, is reaped with it") }
        assertTrue(!hasFilesArray(SUB), "and the old subfolder's array goes too")
        assertEquals(T, registry.deletionPointOf(id(subFiles.first()))?.physicalTime?.get(), "a grandchild is reaped at T")
    }

    /** The raw member hashes of [folder]'s `FILES` row, duplicates and dangling ones included. */
    private fun memberHashes(folder: String): List<Long> {
        val arrayId = DataId.EntityFieldDataId.create(
            context = tContext,
            type = TList.ID,
            parentEntity = id(folder) as DataId.EntityDataId,
            fieldRef = Folder.Fields.FILES,
        )
        return store.getObject(arrayId.getDataIdHash())?.fields.orEmpty()
            .map { (it as org.tenshu.core.common.proxy.db.ObjectStore.DbValue.LongValue).value }
    }

    private fun listedTwice(folder: String, member: String) {
        val arrayId = DataId.EntityFieldDataId.create(
            context = tContext,
            type = TList.ID,
            parentEntity = id(folder) as DataId.EntityDataId,
            fieldRef = Folder.Fields.FILES,
        )
        val entry = requireNotNull(store.getObject(arrayId.getDataIdHash()))
        store.storeObject(
            entry.copy(fields = entry.fields + org.tenshu.core.common.proxy.db.ObjectStore.DbValue.LongValue(id(member).getDataIdHash())),
        )
    }

    @Test
    fun aSupersededReapResumesAcrossSlices_pastSurvivorsADuplicateADanglingMemberAndAKeptSubfolder() {
        val keep = "$FOLDER/keep"
        val oldTop = (0 until 150).map { "$FOLDER/o$it.jpg" }
        val newTop = (0 until 150).map { "$FOLDER/n$it.jpg" }
        val oldKeep = (0 until 100).map { "$keep/o$it.jpg" }
        val newKeep = (0 until 30).map { "$keep/n$it.jpg" }
        // Old and new interleaved, so survivors sit on both sides of every slice boundary, and the kept
        // subfolder in the middle.
        val top = oldTop.zip(newTop).flatMap { (o, n) -> listOf(o, n) }.toMutableList().apply { add(150, keep) }
        val keepMembers = oldKeep.zip(newKeep + List(70) { null }).flatMap { (o, n) -> listOfNotNull(o, n) }

        ingestFolder(keep, keepMembers, atMillis = 50L)
        (oldTop + oldKeep).forEach { processor.processSyncBlock(block(File.create(tContext, it), 100L, "old-$it")) }
        ingestFolder(FOLDER, top, atMillis = 600L)
        ingestFolder(keep, keepMembers, atMillis = 800L) // the kept subfolder: newer than the delete
        (newTop + newKeep).forEach { processor.processSyncBlock(block(File.create(tContext, it), 700L, "new-$it")) }
        // A member whose row is gone while its hash stays listed.
        testProxy.database.deleteData(id(oldTop[70]))
        // A survivor listed twice, near the end: the merge never writes one, but a stored list can hold
        // it until `RelationMaintainer` repairs it on that member's next save.
        listedTwice(FOLDER, newTop[140])
        val hashes = memberHashes(FOLDER)
        assertTrue(hashes.size > hashes.toSet().size, "precondition: the folder lists a member twice")
        val before = holds.holdsThatDeleted
        val holdsBefore = holds.holds

        ingestFolderTombstone(atMillis = T)

        // ⚠⚠ The cursor reached the end rather than the backstop: a cursor that re-entered behind itself
        // deletes nothing more, so only the number of transactions shows it spinning.
        val spent = holds.holds - holdsBefore
        assertTrue(spent < 2_000, "the reap took $spent transactions: its cursor stopped moving")

        assertNotNull(row(FOLDER), "the re-created folder outlives the older tombstone")
        assertNotNull(row(keep), "the kept subfolder stays")
        (newTop + newKeep).forEach { assertNotNull(row(it), "$it (written after the delete) is kept") }
        (oldTop + oldKeep).forEach { assertNull(row(it), "$it (version 100 ≤ T) is reaped") }
        assertTrue(holds.maxDeletesInOneHold <= DELETE_CASCADE_SLICE_ROWS, "${holds.maxDeletesInOneHold} in one hold")
        assertTrue(holds.holdsThatDeleted - before > 3, "it took several slices")
    }

    @Test
    fun aFolderOfMostlyNewerMembers_isExaminedInSlicesToo() {
        // A device kept uploading into the folder after another deleted it: most members are kept.
        val newer = (0 until 400).map { "$FOLDER/k$it.jpg" }
        ingestFolder(FOLDER, newer + topFiles.take(20), atMillis = 50L)
        newer.forEach { processor.processSyncBlock(block(File.create(tContext, it), 900L, "k-$it")) }

        ingestFolderTombstone(atMillis = T)

        assertTrue(
            holds.maxVersionReadsInOneHold <= DELETE_CASCADE_SLICE_ROWS,
            "one transaction examined ${holds.maxVersionReadsInOneHold} members; a slice is $DELETE_CASCADE_SLICE_ROWS",
        )
        assertNull(row(FOLDER), "the folder is deleted")
        newer.forEach { assertNotNull(row(it), "$it (newer than the delete) is kept") }
        topFiles.take(20).forEach { assertNull(row(it), "$it is reaped") }
    }

    @Test
    fun danglingMembersAreChargedToo() {
        // A list of members whose rows are gone: each is a read that misses, and a slice must not take
        // more of them than its budget.
        val gone = (0 until 600).map { "$FOLDER/g$it.jpg" }
        ingestFolder(FOLDER, gone + topFiles.take(10), atMillis = 50L)
        gone.forEach { testProxy.database.deleteData(id(it)) }
        val holdsBefore = holds.holds

        ingestFolderTombstone(atMillis = T)

        val spent = holds.holds - holdsBefore
        assertTrue(
            spent >= gone.size / DELETE_CASCADE_SLICE_ROWS,
            "600 dangling members went in $spent transactions: a slice took more than its budget",
        )
        assertNull(row(FOLDER), "the folder is deleted")
        topFiles.take(10).forEach { assertNull(row(it), "$it is reaped") }
    }

    @Test
    fun aStaleBlockForAReapedGrandchildIsRefused() {
        bigFolderThenItsTombstone()

        processor.processSyncBlock(block(File.create(tContext, subFiles.first()), 400L, "file-stale"))

        assertNull(row(subFiles.first()), "a block at or below T stays refused after the sliced reap")
    }

    // ---- What a slice costs, not how many rows it reaps: files with long histories ----
    //
    // ⚠⚠ Measured 2026-12-20 on an iPhone right after pairing: 64 reaped photos, each deleting its
    // history (every history row rewriting the realm-wide `MODIFICATIONS` list), held the lock past
    // `HOLD_MAX`, and the store fenced at every launch. The row count was within its bound; the time
    // was not. These tests model that cost on a fake clock.

    private val historied = (0 until 120).map { "$FOLDER/h$it.jpg" }

    /** [historied] in [FOLDER], each with [rows] history rows (`Created`, then content changes). */
    private fun folderOfFilesWithHistories(rows: Int = 10) {
        ingestFolder(FOLDER, historied, atMillis = 50L)
        historied.forEach { path ->
            testProxy.sessionContext.saveData(CreatedFileModification.create(tContext, path, timestamp = 1, deviceId = "d"), WriteOrigin.SYNC_INGEST)
            (2..rows).forEach { at ->
                testProxy.sessionContext.saveData(
                    ContentChangedFileModification.create(tContext, path, timestamp = at.toLong(), deviceId = "d", manifestId = "m$at"),
                    WriteOrigin.SYNC_INGEST,
                )
            }
        }
        assertEquals(rows, historyOf(historied.last()).size, "precondition: each file has its history")
    }

    private fun historyOf(path: String): List<org.tenshu.core.Data> {
        val reference = org.tenshu.core.common.proxy.ArrayDatabaseReference(
            arrayId = DataId.EntityPropertyDataId.create(
                context = tContext,
                type = TList.ID,
                parentEntity = id(path) as DataId.EntityDataId,
                propertyId = File.FileHistory.id,
            ),
            isEntity = false,
            elementSchemaId = FileModification.ID,
        )
        return testProxy.sessionContext.getArrayData(reference)?.toList().orEmpty()
    }

    /** `HOLD_MAX` on the iOS replica. */
    private val holdMax = 1.seconds

    @Test
    fun aFolderOfFilesWithLongHistories_drainsInSlicesThatEachFitUnderHoldMax() {
        folderOfFilesWithHistories()
        // 10 history rows at 8 ms: 80 ms a file, so 64 files a slice would be over 5 s.
        historyRowCost = 8.milliseconds
        val before = holds.holdsThatDeleted

        testProxy.sessionContext.drainDeleteCascade(id(FOLDER), WriteOrigin.SYNC_INGEST, timeSource = holds.clock)
        testProxy.sessionContext.deleteData(id(FOLDER), WriteOrigin.SYNC_INGEST)

        assertTrue(holds.maxHold < holdMax, "one transaction held the lock ${holds.maxHold} of modelled time; HOLD_MAX is $holdMax")
        // The deadline is checked after each reap: a slice runs at most one file past it.
        assertTrue(holds.maxHold <= DELETE_CASCADE_SLICE_TIME + 80.milliseconds, "a slice ran ${holds.maxHold}, past its deadline by more than one file")
        assertTrue(holds.holdsThatDeleted - before >= historied.size / 4, "the files went in ${holds.holdsThatDeleted - before} slices")
        assertNull(row(FOLDER), "the folder is deleted")
        historied.forEach {
            assertNull(row(it), "$it is reaped")
            assertTrue(historyOf(it).isEmpty(), "and its history with it")
        }
    }

    @Test
    fun theRowBoundAloneDoesNotKeepASliceOfLongHistoriesUnderHoldMax() {
        // Guards the test above: without the deadline, the same folder holds the lock for seconds.
        folderOfFilesWithHistories()
        historyRowCost = 8.milliseconds

        testProxy.sessionContext.drainDeleteCascade(id(FOLDER), WriteOrigin.SYNC_INGEST, sliceTime = Duration.INFINITE, timeSource = holds.clock)

        assertTrue(holds.maxHold > holdMax, "a slice of $DELETE_CASCADE_SLICE_ROWS files held ${holds.maxHold}: the model lost its cost")
    }

    @Test
    fun aSliceThatRunsPastItsDeadlineStillReapsOneFile_soTheDrainAlwaysMovesOn() {
        // A stall, like a phone whose CPU indexing is sharing: every history row costs more than a
        // whole slice's time. Each slice must still reap a file, or the drain would never end.
        folderOfFilesWithHistories(rows = 2)
        historyRowCost = DELETE_CASCADE_SLICE_TIME * 2
        val before = holds.holdsThatDeleted

        testProxy.sessionContext.drainDeleteCascade(id(FOLDER), WriteOrigin.SYNC_INGEST, timeSource = holds.clock)

        assertEquals(1, holds.maxDeletesInOneHold, "a slice past its deadline reaps exactly one file")
        assertEquals(historied.size, holds.holdsThatDeleted - before, "one slice a file")
        historied.forEach { assertNull(row(it), "$it is reaped") }
    }

    @Test
    fun aPulledTombstoneOverFilesWithHistoriesReapsThemAndTheirHistories() {
        // The device path end to end, on the real clock: the tombstone, the slices, then the delete.
        folderOfFilesWithHistories(rows = 3)

        ingestFolderTombstone(atMillis = T)

        assertNull(row(FOLDER), "the folder is deleted")
        historied.forEach {
            assertNull(row(it), "$it is reaped")
            assertTrue(historyOf(it).isEmpty(), "and its history with it")
        }
    }
}
