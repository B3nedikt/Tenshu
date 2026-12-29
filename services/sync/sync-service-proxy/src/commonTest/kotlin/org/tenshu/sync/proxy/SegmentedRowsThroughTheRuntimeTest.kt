package org.tenshu.sync.proxy

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.tenshu.core.Data
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.impl.UnixInstantDto
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.proxy.DataObserver
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.ExternalPropertyWriter
import org.tenshu.core.common.proxy.InMemoryFileDatabase
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.common.content.ContentSegmentCut
import org.tenshu.core.common.content.contentSegmentsOf
import org.tenshu.core.common.content.segmentPropertyId
import org.tenshu.core.common.util.FileContentChunkSizeBytes
import org.tenshu.core.common.util.wholeFileHashOf
import org.tenshu.core.file.ContentHash
import org.tenshu.core.file.ContentId
import org.tenshu.core.file.Size
import org.tenshu.core.health.ContentId
import org.tenshu.core.file.File
import org.tenshu.core.file.notifications.ChangeLostNotification
import org.tenshu.core.health.Workout
import org.tenshu.core.security.syncCryptoManager
import org.tenshu.file.common.fileServiceCommonModule
import org.tenshu.file.proxy.FileBytesPropertyWriter
import org.tenshu.health.common.healthServiceCommonModule
import org.tenshu.health.proxy.WorkoutStreamsPropertyWriter
import org.tenshu.health.proxy.workoutStreamsPath
import org.tenshu.sync.DeleteBlock
import org.tenshu.sync.PushBlock
import org.tenshu.sync.SyncBlock
import org.tenshu.sync.SyncService
import org.tenshu.sync.common.syncServiceCommonModule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Segmented content (`file-large-file-segments.md`) through `initSyncService`: the real observer, its
 * pre-save hook, the drain, `PushBlock` and the freed-content resolver, at a cut a test can hold
 * ([ContentSegmentCut]).
 */
class SegmentedRowsThroughTheRuntimeTest {

    private val cut = 2L * FileContentChunkSizeBytes
    private val threeSegments = 2 * cut + 1_000
    private val bytes = ByteArray(threeSegments.toInt()) { (it * 7 and 0xFF).toByte() }
    private val data: String = REPAIRABLE_PROPERTY_IDS.first()

    /** The two writers production composes, so the repair finds bytes the way production does. */
    private class Writers(private vararg val all: ExternalPropertyWriter) : ExternalPropertyWriter {
        private fun of(propertyId: String) = all.firstOrNull { it.supports(propertyId) }
        override fun supports(propertyId: String) = of(propertyId) != null
        override fun write(sessionContext: SessionContext, targetEntityId: DataId, propertyId: String, value: Data) {
            of(propertyId)?.write(sessionContext, targetEntityId, propertyId, value)
        }
        override fun resolveExternalPath(sessionContext: SessionContext, targetEntityId: DataId, propertyId: String) =
            of(propertyId)?.resolveExternalPath(sessionContext, targetEntityId, propertyId)
        override fun resolveContentId(sessionContext: SessionContext, targetEntityId: DataId, propertyId: String) =
            of(propertyId)?.resolveContentId(sessionContext, targetEntityId, propertyId)
        override fun resolveContentHash(sessionContext: SessionContext, targetEntityId: DataId, propertyId: String) =
            of(propertyId)?.resolveContentHash(sessionContext, targetEntityId, propertyId)
    }

    private class Rig(
        val proxy: TestProxy,
        val relay: FreeingSyncRelay,
        val store: InMemoryContentBlobStore,
        val files: InMemoryFileDatabase,
        val components: SyncProxyComponents,
        val notices: List<ChangeLostNotification>,
    ) {
        val ec get() = proxy.sessionContext

        fun queue(relation: String = SyncService.Collections.PENDING_BLOCKS, type: String = SyncBlock.ID) =
            ArrayDatabaseReference(
                arrayId = DataId.RelationDataId.create(context = proxy.tContext, type = type, relationId = relation),
                isEntity = false,
                elementSchemaId = type,
            )

        fun pendingBlocks(): List<SyncBlock> =
            ec.database.getArrayData(queue())?.toList()?.filterIsInstance<SyncBlock>().orEmpty()

        fun pendingTombstones(): List<DeleteBlock> =
            ec.database.getArrayData(queue(SyncService.Collections.PENDING_TOMBSTONES, DeleteBlock.ID))
                ?.toList()?.filterIsInstance<DeleteBlock>().orEmpty()

        /** The queued block whose edges name [contentId]. */
        fun blockNaming(contentId: String): SyncBlock = pendingBlocks().single { block ->
            PendingBlockEdgeStore(ec).edgesOf(block.blockId.get()).any { it.contentId == contentId }
        }
    }

    private fun TestScope.rig(): Rig {
        val files = InMemoryFileDatabase()
        val proxy = TestProxy(
            coroutineScope = backgroundScope,
            schemaRegistry = createSyntheticTestRegistry().apply {
                registerConfig(syncServiceCommonModule)
                registerConfig(fileServiceCommonModule)
                registerConfig(healthServiceCommonModule)
            },
            additionalComponents = mapOf(
                ExternalPropertyWriter.ID to Writers(FileBytesPropertyWriter(files), WorkoutStreamsPropertyWriter(files)),
                ContentSegmentCut.ID to ContentSegmentCut(cut),
            ),
        )
        val crypto = proxy.tContext.syncCryptoManager()
        val syncManager = SyncManagerImpl(
            cryptoManager = crypto,
            storageDelegate = InMemorySecureStorageDelegate(),
            context = proxy.tContext,
        ).apply { initialize("mock phrase") }
        val store = InMemoryContentBlobStore(proxy.tContext)
        val relay = FreeingSyncRelay(proxy.tContext, store = store)
        proxy.additionalImplementations[PushBlock.ID] =
            requireNotNull(syncProxyImplementationFactory(PushBlock.ID, relay, syncManager, crypto))
        val notices = mutableListOf<ChangeLostNotification>()
        proxy.sessionContext.proxy.observerRegistry.add(object : DataObserver {
            override fun onDataSaved(data: Data, origin: WriteOrigin) {
                if (data is ChangeLostNotification) notices += data
            }
            override fun onDataDeleted(dataId: DataId, origin: WriteOrigin) = Unit
        })
        val components = proxy.sessionContext.initSyncService(
            syncManager,
            crypto,
            startBackgroundLoops = false,
            contentBlobStore = store,
            fileDatabase = files,
            platformScheduler = NoOpPlatformScheduler,
        )
        return Rig(proxy, relay, store, files, components, notices)
    }

    private suspend fun Rig.saveFile(path: String, contentId: String, size: Long, hash: String? = null): DataId {
        val composite = File.create(proxy.tContext, path)
        ec.saveData(
            Entity.create<File>(context = proxy.tContext, composite = composite) {
                set(File.ContentId, contentId)
                set(File.Size, size)
                hash?.let { set(File.ContentHash, it) }
            }
        )
        components.syncObserver.awaitEmitIdle()
        return assertNotNull(ec.getDataId(composite))
    }

    private fun Rig.edgesOf(blockId: String) =
        PendingBlockEdgeStore(ec).edgesOf(blockId).associate { it.propertyId to it.contentId }

    private fun ids(contentId: String, size: Long) = contentSegmentsOf(contentId, size, cut).map { it.contentId }

    @Test
    fun aRowOverTheCut_namesEverySegment_andASmallerOverwriteNamesTheOnesItDropsAsNone() = runTest {
        val r = rig()
        r.saveFile("/big.bin", "cid-a", threeSegments)
        val first = r.blockNaming(ids("cid-a", threeSegments)[2])
        assertEquals(ids("cid-a", threeSegments), (0..2).map { r.edgesOf(first.blockId.get())[segmentPropertyId(data, it)] })
        r.components.scheduler.drainNow()
        // Property ids are tagged on the wire: the tag the third segment was registered under.
        val thirdTag = assertNotNull(r.relay.inner.pushedEdgesOf(first.blockId.get()))
            .single { it.contentId == ids("cid-a", threeSegments)[2] }.propertyId

        // Two segments now: the third is the old row's alone.
        r.saveFile("/big.bin", "cid-b", cut + 1)
        val second = r.blockNaming(ids("cid-b", cut + 1)[1]).blockId.get()
        val edges = r.edgesOf(second)
        assertEquals(ids("cid-b", cut + 1), (0..1).map { edges[segmentPropertyId(data, it)] })
        assertTrue(segmentPropertyId(data, 2) in edges, "the dropped segment is named: $edges")
        assertNull(edges[segmentPropertyId(data, 2)], "and as none")
        assertTrue(PendingBlockEdgeStore(r.ec).clearedOf(second).containsAll(ids("cid-a", threeSegments)))
        r.components.scheduler.drainNow()
        val pushed = assertNotNull(r.relay.inner.pushedEdgesOf(second))
        assertNull(pushed.single { it.propertyId == thirdTag }.contentId, "the none reaches the relay under that segment's tag")

        // One object now: both remaining segments go, and the third is not named again.
        r.saveFile("/big.bin", "cid-c", 10)
        val third = r.edgesOf(r.blockNaming("cid-c").blockId.get())
        assertEquals("cid-c", third[data])
        assertEquals(listOf(true, true, false), (0..2).map { segmentPropertyId(data, it) in third })
        assertTrue((0..1).all { third[segmentPropertyId(data, it)] == null })
    }

    @Test
    fun aSaveThatKeepsTheContent_butCarriesNoSize_dropsNoSegment() = runTest {
        val r = rig()
        r.saveFile("/big.bin", "cid-a", threeSegments)
        val composite = File.create(r.proxy.tContext, "/big.bin")
        r.ec.saveData(Entity.create<File>(context = r.proxy.tContext, composite = composite) { set(File.ContentId, "cid-a") })
        r.components.syncObserver.awaitEmitIdle()

        val sizeless = r.pendingBlocks().last().blockId.get()
        assertTrue(r.edgesOf(sizeless).keys.none { it.contains("/segment/") }, "left out, so their registers stand: ${r.edgesOf(sizeless)}")
    }

    @Test
    fun aFreedSegment_isRevivedFromTheFile_andTheRowStays() = runTest {
        val r = rig()
        r.files.writeRawByteArray("/big.bin", bytes)
        val holder = r.saveFile("/big.bin", "cid-a", threeSegments, wholeFileHashOf(bytes))
        val freed = ids("cid-a", threeSegments)[1]
        val blockId = r.blockNaming(freed).blockId.get()
        r.relay.freed += freed

        r.components.scheduler.drainNow()

        val revive = assertNotNull(r.relay.revivesAccepted[blockId]).single()
        assertEquals(freed, revive.contentId)
        assertEquals(3, revive.refs.size, "the segment's two chunks and its manifest: ${revive.refs}")
        assertTrue(manifestContentRef(freed) in revive.refs)
        assertNotNull(r.ec.database.getData(holder), "the row is kept")
        assertTrue(r.notices.isEmpty(), "a repair is not a loss")
        assertTrue(r.pendingBlocks().none { it.blockId.get() == blockId }, "accepted, so retired")
    }

    @Test
    fun moreFreedSegmentsThanAPushRevives_areHeld_withNothingUploaded_andTheRowStays() = runTest {
        val r = rig()
        r.files.writeRawByteArray("/big.bin", bytes)
        val holder = r.saveFile("/big.bin", "cid-a", threeSegments, wholeFileHashOf(bytes))
        val blockId = r.blockNaming(ids("cid-a", threeSegments)[0]).blockId.get()
        r.relay.freed += ids("cid-a", threeSegments)
        val sent = r.store.attemptedRefs.size

        repeat(2) { r.components.scheduler.drainNow() }

        assertEquals(sent, r.store.attemptedRefs.size, "nothing is uploaded for a push that cannot be made")
        assertNotNull(r.ec.database.getData(holder), "the row is kept")
        assertTrue(r.pendingBlocks().any { it.blockId.get() == blockId }, "and its block stays queued")
        assertTrue(r.relay.revivesAccepted.isEmpty())
        assertTrue(r.notices.isEmpty())
    }

    @Test
    fun moreFreedSegmentsThanAPushRevives_withNoFileHere_retireTheRow() = runTest {
        val r = rig()
        val holder = r.saveFile("/big.bin", "cid-a", threeSegments, "no-such-bytes")
        r.relay.freed += ids("cid-a", threeSegments)

        r.components.scheduler.drainNow()

        assertNull(r.ec.database.getData(holder), "nothing to wait for")
        assertEquals("/big.bin", r.notices.single().path.get())
    }

    @Test
    fun theBackfillsGuard_answersForASegment_fromTheRow() = runTest {
        val r = rig()
        val holder = r.saveFile("/big.bin", "cid-a", threeSegments)
        val guard = r.components.syncObserver.backfillEmitGuard

        assertEquals(ids("cid-a", threeSegments)[1], guard.currentContentOf(holder, segmentPropertyId(data, 1)))
        assertNull(guard.currentContentOf(holder, segmentPropertyId(data, 3)), "past the row's size")
        assertEquals("cid-a", guard.currentContentOf(holder, data))

        r.saveFile("/big.bin", "cid-b", 10)
        assertNull(guard.currentContentOf(holder, segmentPropertyId(data, 1)), "the row moved on to one object")
    }
}
