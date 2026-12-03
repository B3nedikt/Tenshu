package org.tenshu.sync.proxy

import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.parser.BinarySerializer
import org.tenshu.core.common.proxy.InMemoryFileDatabase
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.entity.DataId
import org.tenshu.core.file.File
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
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * A tombstone that names the root folder `/` is refused at ingest: not recorded, and it deletes nothing.
 *
 * ⚠⚠ The container gate refuses a file block whose ancestor folder was deleted at or after the block's
 * HLC, and `/` is an ancestor of every file. One recorded tombstone for it would empty the library on
 * this device and refuse everything older for good, including on a device that joins later. No op emits
 * one; this is what a peer running other code, or anyone holding the realm key, cannot do either.
 *
 * And a tombstone for `/` that is in the registry already, having never passed this ingest, is not a
 * deletion point either: the gate and the subtree reaper both read the root as never deleted.
 */
class RootFolderTombstoneRefusedTest {

    private companion object {
        const val ROOT = "/"
        const val FOLDER = "/Cats"
        const val CHILD = "/Cats/20.jpg"
        const val TOP = "/top.jpg"
        const val LATE = "/late.jpg"
        const val T = 500L
    }

    private val testProxy = TestProxy(schemaRegistry = createSyntheticTestRegistry()).apply {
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

    // One resolver, built over a realm registry as production builds it.
    private val realmRegistry = RealmRegistry(syncManager)
    private val wireIds = WireIdResolver(syncManager) { realmRegistry }

    private val registry = TombstoneRegistry(
        executionContext = testProxy.executionContext,
        wireIdFor = wireIds::ofOrNull,
        localEventHlc = { syncManager.hlcManager.tick() },
    )
    private val holder = TombstoneEmitterHolder().also { holder ->
        testProxy.executionContext.addDataObserver(registry)
        holder.emitter = object : TombstoneEmitter {
            override val reapOrdering: SubtreeReapOrdering = registry
            override fun emit(targetEntityIdHash: String, targetEntityType: String, revokedDeviceId: String?): String? = null
            override fun emit(targetEntityId: DataId, targetEntityType: String, revokedDeviceId: String?): String? = null
        }
        testProxy.executionContext.initFileService(tombstoneEmitterHolder = holder)
    }
    private val processor = SyncProcessor(
        wireIdResolver = wireIds,
        executionContext = testProxy.executionContext,
        syncManager = syncManager,
        cryptoManager = crypto,
        tombstoneRegistry = registry,
        mergerRegistry = SemanticMergerRegistry().apply { register(FolderMerger(fileDatabase = InMemoryFileDatabase())) },
    )

    private fun id(path: String): DataId =
        DataId.StringDataId.create(context = tContext, type = File.ID, keyValue = path)

    private fun row(path: String) = testProxy.database.getData(id(path))

    private fun hlc(atMillis: Long) = HybridLogicalClock.create(tContext, atMillis, 0, "device-mac")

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

    private fun ingestFile(path: String, atMillis: Long) =
        processor.processSyncBlock(block(File.create(tContext, path), atMillis, "file-$path-$atMillis"))

    private fun ingestFolder(path: String, children: List<String>, atMillis: Long) = processor.processSyncBlock(
        block(
            Folder.create(tContext, path, files = children.map { File.create(tContext, it) }),
            atMillis,
            "folder-$path-$atMillis",
        ),
    )

    private fun tombstone(path: String, atMillis: Long, type: String): DeleteBlock = DeleteBlock.create(
        context = tContext,
        blockId = "delete-$path-$atMillis-$type",
        ownerId = "user-1",
        hlc = hlc(atMillis),
        targetEntityIdHash = id(path).wireIdIn(syncManager),
        targetEntityType = type,
    )

    private fun ingestTombstone(path: String, atMillis: Long, type: String) = processor.processDeleteBlock(
        EnvelopeAuth.tagTombstone(tContext, tombstone(path, atMillis, type), keys.sharedIdentityKey),
    )

    /**
     * A tombstone for [path] put in the registry without passing ingest: what a device holds that
     * recorded one on a build without the ingest drop, or recorded its own at emit.
     */
    private fun alreadyRecordedTombstone(path: String, atMillis: Long) {
        registry.record(tombstone(path, atMillis, TombstoneWireType.NON_DEVICE))
        assertNotNull(
            registry.recordedTombstoneHlc(id(path).wireIdIn(syncManager)),
            "fixture: the tombstone for $path is in the registry",
        )
    }

    private fun library() {
        ingestFolder(FOLDER, listOf(CHILD), atMillis = 50L)
        ingestFile(CHILD, atMillis = 100L)
        ingestFile(TOP, atMillis = 110L)
    }

    private fun assertTheLibraryStandsAndStillTakesOlderBlocks() {
        assertNotNull(row(ROOT), "the root folder is still there")
        assertNotNull(row(FOLDER), "$FOLDER is still there")
        assertNotNull(row(CHILD), "$CHILD is still there")
        assertNotNull(row(TOP), "$TOP is still there")
        assertNull(registry.deletionPointOf(id(ROOT)), "no deletion point is recorded for the root")

        // What a joining device does: blocks older than the refused tombstone keep arriving.
        ingestFile(LATE, atMillis = 200L)
        assertNotNull(row(LATE), "a file block older than the refused tombstone is still accepted")
    }

    /** What a peer's tombstone carries on the wire: the narrowed type (`TombstoneWireType`). */
    @Test
    fun aPeersTombstoneForTheRoot_isNotRecorded_andDeletesNothing() {
        library()

        ingestTombstone(ROOT, atMillis = T, type = TombstoneWireType.NON_DEVICE)

        assertTheLibraryStandsAndStillTakesOlderBlocks()
    }

    /** The form the deleting device itself records, under the row's own type. */
    @Test
    fun aTombstoneForTheRootUnderTheRowsOwnType_isNotRecorded_andDeletesNothing() {
        library()

        ingestTombstone(ROOT, atMillis = T, type = File.ID)

        assertTheLibraryStandsAndStillTakesOlderBlocks()
    }

    @Test
    fun aTombstoneForTheRootArrivingFirst_doesNotKeepTheLibraryOut() {
        ingestTombstone(ROOT, atMillis = T, type = TombstoneWireType.NON_DEVICE)
        library()

        assertTheLibraryStandsAndStillTakesOlderBlocks()
    }

    // ---- a tombstone for the root that is already in the registry ----

    @Test
    fun aRootTombstoneAlreadyRecorded_doesNotMakeTheGateRefuseOlderBlocks() {
        alreadyRecordedTombstone(ROOT, atMillis = T)

        // Every block of the library is older than the recorded tombstone.
        library()

        assertTheLibraryStandsAndStillTakesOlderBlocks()
    }

    @Test
    fun aRootTombstoneAlreadyRecorded_doesNotMakeTheReaperReapTheLibrary() {
        library()
        alreadyRecordedTombstone(ROOT, atMillis = T)

        // Both halves of a delete's cascade, as ingest runs them for a folder: the slices ahead of
        // the delete, then the delete's own observers.
        testProxy.executionContext.drainDeleteCascade(id(ROOT), origin = WriteOrigin.SYNC_INGEST)
        assertNotNull(row(CHILD), "the slices ahead of a delete reap nothing under the root")
        assertNotNull(row(TOP))

        testProxy.executionContext.deleteData(id(ROOT), origin = WriteOrigin.SYNC_INGEST)
        assertNotNull(row(FOLDER), "$FOLDER outlives the root's row")
        assertNotNull(row(CHILD), "$CHILD outlives the root's row")
        assertNotNull(row(TOP), "$TOP outlives the root's row")
    }

    /** The exemption is for the root alone: any other folder's recorded tombstone still gates what is under it. */
    @Test
    fun anOrdinaryFoldersTombstoneAlreadyRecorded_stillRefusesItsOlderChildren() {
        alreadyRecordedTombstone(FOLDER, atMillis = T)

        ingestFile(CHILD, atMillis = 100L)
        ingestFile(TOP, atMillis = 110L)

        assertNull(row(CHILD), "a child older than its folder's tombstone is refused")
        assertNotNull(row(TOP), "a sibling of the deleted folder is accepted")
    }

    /** The refusal is for the root alone: an ordinary folder's tombstone still deletes it and gates its children. */
    @Test
    fun anOrdinaryFoldersTombstone_stillApplies() {
        library()

        ingestTombstone(FOLDER, atMillis = T, type = TombstoneWireType.NON_DEVICE)

        assertNull(row(FOLDER), "$FOLDER is deleted")
        assertNull(row(CHILD), "and its child with it")
        assertNotNull(row(TOP), "a sibling of the deleted folder stays")
        assertNotNull(row(ROOT))
    }
}
