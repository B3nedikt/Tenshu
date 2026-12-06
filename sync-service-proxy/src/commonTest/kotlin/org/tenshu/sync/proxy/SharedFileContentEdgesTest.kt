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
import org.tenshu.core.file.shared.SharedFile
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
        )
        val crypto = proxy.tContext.syncCryptoManager()
        val syncManager = SyncManagerImpl(
            context = proxy.tContext,
            cryptoManager = crypto,
            storageDelegate = InMemorySecureStorageDelegate(),
        ).apply { initialize("mock phrase") }
        observer = SyncObserver(
            executionContext = proxy.executionContext,
            syncManager = syncManager,
            cryptoManager = crypto,
            tombstoneRegistry = TombstoneRegistry(proxy.executionContext, wireIdFor = WireIdResolver(syncManager)::ofOrNull),
        )
        proxy.executionContext.proxy.observerRegistry.add(observer)
    }

    private fun row(fileId: String, contentId: String, parent: String = "root", isFolder: Boolean = false) =
        Entity.create<SharedFile>(
            context = proxy.tContext,
            composite = SharedFile.create(proxy.tContext, realm, fileId, parent, "$fileId.bin", isFolder, contentId),
        )

    private fun reclaim(state: String) = proxy.executionContext.saveData(RealmReclaim.create(proxy.tContext, realm, state))

    private fun <T> array(relationId: String, type: String): List<T> =
        @Suppress("UNCHECKED_CAST")
        (proxy.executionContext.database.getArrayData(
            ArrayDatabaseReference(
                arrayId = DataId.RelationDataId.create(context = proxy.tContext, type = type, relationId = relationId),
                isEntity = false,
                elementSchemaId = type,
            ),
        )?.toList().orEmpty() as List<T>)

    private fun journal(): List<SyncDelta> = array(SyncService.Collections.PENDING_LANE_DELTAS, SyncDelta.ID)

    /** The edges of every queued block that carries a shared file, in queue order. */
    private fun sharedFileEdges() = array<SyncBlock>(SyncService.Collections.PENDING_BLOCKS, SyncBlock.ID)
        .map { PendingBlockEdgeStore(proxy.executionContext).edgesOf(it.blockId.get()) }
        .filter { edges -> edges.any { it.propertyId == SharedFile.DATA_PROPERTY_ID } }

    @Test
    fun anOffRealm_pushesNoEdge_andMayBatch() = runTest {
        observer.openSyncLane("lane")
        proxy.executionContext.saveData(row("a", "cid-1"), WriteOrigin.USER, syncLaneId = "lane")
        observer.awaitEmitIdle()

        assertTrue(sharedFileEdges().isEmpty(), "no edge before the realm reclaims")
        assertEquals(1, journal().size, "nothing to hide, so it stays in the lane as before")
        observer.closeSyncLane("lane")
    }

    @Test
    fun aReclaimingRealm_pushesTheRowsContent_standalone() = runTest {
        reclaim(RealmReclaim.State.WRITING)
        observer.openSyncLane("lane")
        proxy.executionContext.saveData(row("a", "cid-1"), WriteOrigin.USER, syncLaneId = "lane")
        observer.awaitEmitIdle()

        assertTrue(journal().isEmpty(), "⚠⚠ a row with an edge needs a holder, so it may not batch")
        val edge = sharedFileEdges().single().single()
        assertEquals("cid-1", edge.contentId)
        assertFalse(edge.regenerable)
        observer.closeSyncLane("lane")
    }

    @Test
    fun aDeletedRowWithItsContentCleared_pushesNone() = runTest {
        reclaim(RealmReclaim.State.COMPLETE)
        proxy.executionContext.saveData(row("a", "", parent = SharedFile.REMOVED_PARENT))
        observer.awaitEmitIdle()

        val edge = sharedFileEdges().single().single()
        assertNull(edge.contentId, "a cleared row names none, which is what lets the relay free it")
    }

    @Test
    fun aFolder_pushesNothing() = runTest {
        reclaim(RealmReclaim.State.COMPLETE)
        proxy.executionContext.saveData(row("f", "", isFolder = true))
        observer.awaitEmitIdle()

        assertTrue(sharedFileEdges().isEmpty())
    }

    @Test
    fun theMarker_neverMovesBack() {
        val reclaims = RealmReclaims(proxy.executionContext)
        assertEquals(RealmReclaim.State.OFF, reclaims.stateOf(realm), "absent reads as OFF")
        assertTrue(reclaims.advance(realm, RealmReclaim.State.COMPLETE))
        assertFalse(reclaims.advance(realm, RealmReclaim.State.WRITING), "a device behind cannot write an earlier state")
        assertEquals(RealmReclaim.State.COMPLETE, reclaims.stateOf(realm))

        val merger = RealmReclaimMerger()
        val complete = RealmReclaim.create(proxy.tContext, realm, RealmReclaim.State.COMPLETE)
        val off = RealmReclaim.create(proxy.tContext, realm, RealmReclaim.State.OFF)
        assertEquals(complete, merger.merge(proxy.executionContext, existing = complete, incoming = off))
        assertEquals(complete, merger.merge(proxy.executionContext, existing = off, incoming = complete))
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
        val parser = BinaryParser(old.executionContext.schemaProvider, old.tContext.dataFactory())
        val parsed = parser.parse<Data>(bytes) as SharedFile
        assertEquals(SharedFile.REMOVED_PARENT, parsed.parentFileId.get())
        assertEquals("", parsed.contentId.get())
        assertEquals("a.bin", (parsed.name as TString).get(), "an old app still has a name to show")
        assertTrue(runCatching { parser.parse<Data>(marker) }.isFailure, "the marker is a type an old app does not know")
    }
}
