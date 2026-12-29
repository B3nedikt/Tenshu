package org.tenshu.sync.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.Data
import org.tenshu.core.TString
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.parser.BinaryParser
import org.tenshu.core.common.parser.BinarySerializer
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.core.dataFactory
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.common.content.ContentEdge
import org.tenshu.core.common.content.ContentSegmentCut
import org.tenshu.core.common.content.contentSegmentsOf
import org.tenshu.core.common.content.segmentOfPropertyId
import org.tenshu.core.common.util.FileContentChunkSizeBytes
import org.tenshu.core.common.content.deriveContentId
import org.tenshu.core.file.GetStoredThumbnail
import org.tenshu.core.file.THUMBNAIL_CONTENT_NAMESPACE
import org.tenshu.core.file.shared.SharedFile
import org.tenshu.core.file.shared.Size
import org.tenshu.core.file.shared.SharedFileThumbnails
import org.tenshu.core.security.syncCryptoManager
import org.tenshu.file.common.fileServiceCommonModule
import org.tenshu.identity.RealmReclaim
import org.tenshu.identity.common.identityServiceCommonModule
import org.tenshu.sync.SyncBlock
import org.tenshu.sync.SyncDelta
import org.tenshu.sync.SyncService
import org.tenshu.sync.common.syncServiceCommonModule
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A shared file's content edge (`shared-realm-lifecycle.md` §4.2, §4.3): none while its realm is `OFF`, its
 * `contentId` once the realm reclaims, `none` once a deleted row clears it, and always on a standalone block.
 */
class SharedFileContentEdgesTest {

    private lateinit var proxy: TestProxy
    private lateinit var observer: SyncObserver

    private val realm = "realm-1"

    @BeforeTest
    fun setup() {
        proxy = TestProxy(
            schemaRegistry = createSyntheticTestRegistry().apply {
                registerConfig(syncServiceCommonModule)
                registerConfig(fileServiceCommonModule)
                registerConfig(identityServiceCommonModule)
            },
            additionalComponents = mapOf(ContentSegmentCut.ID to ContentSegmentCut(2L * FileContentChunkSizeBytes)),
        )
        val crypto = proxy.tContext.syncCryptoManager()
        val syncManager = SyncManagerImpl(
            context = proxy.tContext,
            cryptoManager = crypto,
            storageDelegate = InMemorySecureStorageDelegate(),
        ).apply { initialize("mock phrase") }
        observer = SyncObserver(
            sessionContext = proxy.sessionContext,
            syncManager = syncManager,
            cryptoManager = crypto,
            tombstoneRegistry = TombstoneRegistry(proxy.sessionContext, wireIdFor = WireIdResolver(syncManager)::ofOrNull),
        )
        proxy.sessionContext.proxy.observerRegistry.add(observer)
    }

    private fun row(
        fileId: String,
        contentId: String,
        parent: String = "root",
        isFolder: Boolean = false,
        thumbnails: Set<String> = emptySet(),
        size: Long? = null,
    ) =
        Entity.create<SharedFile>(
            context = proxy.tContext,
            composite = SharedFile.create(proxy.tContext, realm, fileId, parent, "$fileId.bin", isFolder, contentId),
        ) {
            SharedFileThumbnails.applyTo(this, thumbnails)
            size?.let { set(SharedFile.Size, it) }
        }

    private val cut = 2L * FileContentChunkSizeBytes

    private fun List<ContentEdge>.segments() = filter { segmentOfPropertyId(it.propertyId) != null }
        .associate { segmentOfPropertyId(it.propertyId)!!.second to it.contentId }

    private fun List<ContentEdge>.data() = single { it.propertyId == SharedFile.DATA_PROPERTY_ID }

    private fun List<ContentEdge>.thumbnail(thumbnailClass: String) =
        single { it.propertyId == SharedFileThumbnails.propertyId(thumbnailClass) }

    private fun reclaim(state: String) = proxy.sessionContext.saveData(RealmReclaim.create(proxy.tContext, realm, state))

    private fun <T> array(relationId: String, type: String): List<T> =
        @Suppress("UNCHECKED_CAST")
        (proxy.sessionContext.database.getArrayData(
            ArrayDatabaseReference(
                arrayId = DataId.RelationDataId.create(context = proxy.tContext, type = type, relationId = relationId),
                isEntity = false,
                elementSchemaId = type,
            ),
        )?.toList().orEmpty() as List<T>)

    private fun journal(): List<SyncDelta> = array(SyncService.Collections.PENDING_LANE_DELTAS, SyncDelta.ID)

    /** The edges of every queued block that carries a shared file, in queue order. */
    private fun sharedFileEdges() = array<SyncBlock>(SyncService.Collections.PENDING_BLOCKS, SyncBlock.ID)
        .map { PendingBlockEdgeStore(proxy.sessionContext).edgesOf(it.blockId.get()) }
        .filter { edges -> edges.any { it.propertyId == SharedFile.DATA_PROPERTY_ID } }

    @Test
    fun anOffRealm_pushesNoEdge_andMayBatch() = runTest {
        observer.openSyncLane("lane")
        proxy.sessionContext.saveData(row("a", "cid-1"), WriteOrigin.USER, syncLaneId = "lane")
        observer.awaitEmitIdle()

        assertTrue(sharedFileEdges().isEmpty(), "no edge before the realm reclaims")
        assertEquals(1, journal().size, "nothing to hide, so it stays in the lane as before")
        observer.closeSyncLane("lane")
    }

    @Test
    fun aReclaimingRealm_pushesTheRowsContent_standalone() = runTest {
        reclaim(RealmReclaim.State.WRITING)
        observer.openSyncLane("lane")
        proxy.sessionContext.saveData(row("a", "cid-1"), WriteOrigin.USER, syncLaneId = "lane")
        observer.awaitEmitIdle()

        assertTrue(journal().isEmpty(), "⚠⚠ a row with an edge needs a holder, so it may not batch")
        val edges = sharedFileEdges().single()
        val edge = edges.data()
        assertEquals("cid-1", edge.contentId)
        assertFalse(edge.regenerable)
        // A row listing no thumbnails names none for each class, which clears whatever an earlier write named.
        SharedFileThumbnails.CLASSES.forEach { assertNull(edges.thumbnail(it).contentId, it) }
        observer.closeSyncLane("lane")
    }

    @Test
    fun aDeletedRowWithItsContentCleared_pushesNone() = runTest {
        reclaim(RealmReclaim.State.COMPLETE)
        proxy.sessionContext.saveData(row("a", "", parent = SharedFile.REMOVED_PARENT))
        observer.awaitEmitIdle()

        val edges = sharedFileEdges().single()
        assertNull(edges.data().contentId, "a cleared row names none, which is what lets the relay free it")
        SharedFileThumbnails.CLASSES.forEach { assertNull(edges.thumbnail(it).contentId, "and none for its $it thumbnail") }
    }

    /**
     * ⚠⚠ `drive-shared-placements.md` §11.3: a thumbnail's edge follows the row's slot. A listed class names the owner's
     * personal derived id (the copy kept it), a class not listed names none, and each is regenerable, so a freed one
     * can never hold the row's push back.
     */
    @Test
    fun theThumbnailEdges_followTheSlot() = runTest {
        reclaim(RealmReclaim.State.COMPLETE)
        val list = GetStoredThumbnail.CLASS_LIST
        val large = GetStoredThumbnail.CLASS_LARGE
        proxy.sessionContext.saveData(row("a", "cid-1", thumbnails = setOf(list, large)))
        observer.awaitEmitIdle()

        val edges = sharedFileEdges().single()
        assertEquals(1 + SharedFileThumbnails.CLASSES.size, edges.size)
        assertEquals(deriveContentId(THUMBNAIL_CONTENT_NAMESPACE, "cid-1", list), edges.thumbnail(list).contentId)
        assertEquals(deriveContentId(THUMBNAIL_CONTENT_NAMESPACE, "cid-1", large), edges.thumbnail(large).contentId)
        assertNull(edges.thumbnail(GetStoredThumbnail.CLASS_XLARGE).contentId, "a class not listed names none")
        assertTrue(edges.filter { it.propertyId != SharedFile.DATA_PROPERTY_ID }.all { it.regenerable })
    }

    /** A bare composite carries no slot: it lists no thumbnails, whatever the stored row did. */
    @Test
    fun aBareComposite_namesNoThumbnail() = runTest {
        reclaim(RealmReclaim.State.COMPLETE)
        proxy.sessionContext.saveData(SharedFile.create(proxy.tContext, realm, "a", "root", "a.jpg", false, "cid-1"))
        observer.awaitEmitIdle()

        val edges = sharedFileEdges().single()
        assertEquals("cid-1", edges.data().contentId)
        SharedFileThumbnails.CLASSES.forEach { assertNull(edges.thumbnail(it).contentId) }
    }

    @Test
    fun aFolder_pushesNothing() = runTest {
        reclaim(RealmReclaim.State.COMPLETE)
        proxy.sessionContext.saveData(row("f", "", isFolder = true))
        observer.awaitEmitIdle()

        assertTrue(sharedFileEdges().isEmpty())
    }

    @Test
    fun theMarker_neverMovesBack() {
        val reclaims = RealmReclaims(proxy.sessionContext)
        assertEquals(RealmReclaim.State.OFF, reclaims.stateOf(realm), "absent reads as OFF")
        assertTrue(reclaims.advance(realm, RealmReclaim.State.COMPLETE))
        assertFalse(reclaims.advance(realm, RealmReclaim.State.WRITING), "a device behind cannot write an earlier state")
        assertEquals(RealmReclaim.State.COMPLETE, reclaims.stateOf(realm))

        val merger = RealmReclaimMerger()
        val complete = RealmReclaim.create(proxy.tContext, realm, RealmReclaim.State.COMPLETE)
        val off = RealmReclaim.create(proxy.tContext, realm, RealmReclaim.State.OFF)
        assertEquals(complete, merger.merge(proxy.sessionContext, existing = complete, incoming = off))
        assertEquals(complete, merger.merge(proxy.sessionContext, existing = off, incoming = complete))
    }

    /**
     * ⚠ An app from before SL-4 reads the rows SL-4 writes: a deleted row is an ordinary `SharedFile` with a sentinel
     * parent and an empty `contentId`, so it parses with nothing new registered. The marker does not parse there,
     * which is what "an older device drops a new type as unparseable" means.
     */
    @Test
    fun anOldClient_parsesEverySharedFileRow() {
        val bytes = BinarySerializer().serialize(
            SharedFile.create(proxy.tContext, realm, "a", SharedFile.REMOVED_PARENT, "a.bin", false, ""),
        )
        val marker = BinarySerializer().serialize(RealmReclaim.create(proxy.tContext, realm, RealmReclaim.State.COMPLETE))

        val old = TestProxy(
            schemaRegistry = createSyntheticTestRegistry().apply {
                registerConfig(syncServiceCommonModule)
                registerConfig(fileServiceCommonModule)
            },
        )
        val parser = BinaryParser(old.sessionContext.schemaProvider, old.tContext.dataFactory())
        val parsed = parser.parse<Data>(bytes) as SharedFile
        assertEquals(SharedFile.REMOVED_PARENT, parsed.parentFileId.get())
        assertEquals("", parsed.contentId.get())
        assertEquals("a.bin", (parsed.name as TString).get(), "an old app still has a name to show")
        assertTrue(runCatching { parser.parse<Data>(marker) }.isFailure, "the marker is a type an old app does not know")
    }

    /** `file-large-file-segments.md` §3.3: a shared file over the cut names every segment, as a personal one does. */
    @Test
    fun aRowOverTheCut_namesEverySegment_andOnlyWithItsSize() = runTest {
        reclaim(RealmReclaim.State.COMPLETE)
        proxy.sessionContext.saveData(row("a", "cid-1", size = 2 * cut + 1))
        proxy.sessionContext.saveData(row("b", "cid-2", size = cut))
        proxy.sessionContext.saveData(row("c", "cid-3"))
        observer.awaitEmitIdle()

        val (a, b, c) = sharedFileEdges()
        assertEquals(contentSegmentsOf("cid-1", 2 * cut + 1, cut).associate { it.index to it.contentId }, a.segments())
        assertTrue(a.segments().size == 3 && a.filter { segmentOfPropertyId(it.propertyId) != null }.none { it.regenerable })
        assertEquals("cid-1", a.data().contentId, "the file's own id is the index's")
        assertTrue(b.segments().isEmpty(), "at the cut it is one object")
        assertTrue(c.segments().isEmpty(), "no size, no segment named")
    }

    /** Every queued block's edges, whatever they name. */
    private fun allEdges() = array<SyncBlock>(SyncService.Collections.PENDING_BLOCKS, SyncBlock.ID)
        .flatMap { PendingBlockEdgeStore(proxy.sessionContext).edgesOf(it.blockId.get()) }

    @Test
    fun aRowThatPushesNoEdge_pushesNoDroppedSegmentEither() = runTest {
        reclaim(RealmReclaim.State.COMPLETE)
        proxy.sessionContext.saveData(row("a", "cid-1", size = 2 * cut + 1))
        observer.awaitEmitIdle()
        val before = allEdges().size

        // A folder at the same id answers no edge at all: a lone `none` would clear segments under a standing data edge.
        proxy.sessionContext.saveData(row("a", "", isFolder = true))
        observer.awaitEmitIdle()

        assertEquals(before, allEdges().size, "${allEdges().drop(before)}")
    }

    @Test
    fun aSmallerOverwrite_andAClearedRow_nameTheDroppedSegmentsAsNone_butNeverForContentTheRowKeeps() = runTest {
        reclaim(RealmReclaim.State.COMPLETE)
        proxy.sessionContext.saveData(row("a", "cid-1", size = 2 * cut + 1))
        // The same content saved without its size: every register stands.
        proxy.sessionContext.saveData(row("a", "cid-1"))
        proxy.sessionContext.saveData(row("a", "cid-1", size = 2 * cut + 1))
        proxy.sessionContext.saveData(row("a", "cid-2", size = cut + 1))
        proxy.sessionContext.saveData(row("a", "", parent = SharedFile.REMOVED_PARENT))
        observer.awaitEmitIdle()

        val (_, sizeless, _, smaller, cleared) = sharedFileEdges()
        assertTrue(sizeless.segments().isEmpty(), "left out, not none: $sizeless")
        assertEquals(contentSegmentsOf("cid-2", cut + 1, cut).map { it.contentId } + null, (0..2).map { smaller.segments()[it] })
        assertTrue(2 in smaller.segments(), "the dropped segment is named")
        assertEquals(mapOf(0 to null, 1 to null), cleared.segments(), "a cleared row drops what it still named")
    }
}
