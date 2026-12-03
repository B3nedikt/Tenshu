package org.tenshu.sync.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.Data
import org.tenshu.core.common.SyntheticTestData
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.proxy.ExternalPropertyWriter
import org.tenshu.core.common.proxy.InMemoryFileDatabase
import org.tenshu.core.common.util.wholeFileHashOf
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.getDataIdHash
import org.tenshu.core.security.syncCryptoManager
import org.tenshu.sync.common.ContentResolvability
import org.tenshu.sync.common.syncServiceCommonModule
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Every read that fetches a manifest by content id refuses one naming other content, and the
 * refusal is treated as an unavailable file: nothing is written, and neither the repair nor any
 * other write is driven by what the relay supplied (threat model T-R-09).
 *
 * The repair is asserted against a live seam: the same fixture calls it for a manifest that is
 * really absent, so "not called" cannot be an unwired hook.
 */
class ContentManifestBindingTest {

    private val idA = "cid-binding-a"
    private val idB = "cid-binding-b"
    private val pathA = "/a.bin"
    private val pathB = "/b.bin"
    private val bytesA = ByteArray(5_000) { 0x41 }
    private val bytesB = ByteArray(7_000) { 0x42 }
    private val propertyId: String = REPAIRABLE_PROPERTY_IDS.first()

    /** Addresses each entity's content the way a real writer does, by the row's path. */
    private inner class Address : ExternalPropertyWriter {
        val idByHash = mutableMapOf<Long, String>()
        val pathByHash = mutableMapOf<Long, String>()

        override fun supports(propertyId: String): Boolean = true
        override fun write(executionContext: ExecutionContext, targetEntityId: DataId, propertyId: String, value: Data) = Unit
        override fun resolveExternalPath(executionContext: ExecutionContext, targetEntityId: DataId, propertyId: String) =
            pathByHash[targetEntityId.getDataIdHash()]
        override fun resolveContentId(executionContext: ExecutionContext, targetEntityId: DataId, propertyId: String) =
            idByHash[targetEntityId.getDataIdHash()]
        override fun resolveContentHash(executionContext: ExecutionContext, targetEntityId: DataId, propertyId: String) =
            wholeFileHashOf(if (idByHash[targetEntityId.getDataIdHash()] == idA) bytesA else bytesB)
    }

    private inner class Fixture {
        val address = Address()
        val proxy = TestProxy(
            schemaRegistry = createSyntheticTestRegistry().apply { registerConfig(syncServiceCommonModule) },
            additionalComponents = mapOf(ExternalPropertyWriter.ID to address),
        )
        val crypto = proxy.tContext.syncCryptoManager()
        val syncManager = SyncManagerImpl(
            context = proxy.tContext,
            cryptoManager = crypto,
            storageDelegate = InMemorySecureStorageDelegate(),
        ).apply { initialize("mock phrase") }
        val store = InMemoryContentBlobStore(proxy.tContext)
        val uploaderFiles = InMemoryFileDatabase().apply {
            writeRawByteArray(pathA, bytesA)
            writeRawByteArray(pathB, bytesB)
        }
        val readerFiles = InMemoryFileDatabase()
        val entityA: DataId = DataId.StringDataId.create(proxy.tContext, SyntheticTestData.ID, pathA)
        val entityB: DataId = DataId.StringDataId.create(proxy.tContext, SyntheticTestData.ID, pathB)
        val repairs = mutableListOf<String>()
        val processor = SyncProcessor(
            wireIdResolver = WireIdResolver(syncManager),
            executionContext = proxy.executionContext,
            syncManager = syncManager,
            cryptoManager = crypto,
            tombstoneRegistry = TombstoneRegistry(proxy.executionContext, wireIdFor = WireIdResolver(syncManager)::ofOrNull),
            manifestApplier = FileContentManifestApplier(
                syncManager = syncManager,
                cryptoManager = crypto,
                fileDatabase = readerFiles,
                contentBlobStore = store,
            ),
            contentRepair = ContentRepair { _, _, contentId ->
                repairs += contentId
                true
            },
        )

        val observer = SyncObserver(
            executionContext = proxy.executionContext,
            syncManager = syncManager,
            cryptoManager = crypto,
            tombstoneRegistry = TombstoneRegistry(proxy.executionContext, wireIdFor = localTestNaming),
            contentBlobStore = store,
            fileDatabase = uploaderFiles,
        )

        suspend fun emitBoth() {
            address.idByHash[entityA.getDataIdHash()] = idA
            address.idByHash[entityB.getDataIdHash()] = idB
            address.pathByHash[entityA.getDataIdHash()] = pathA
            address.pathByHash[entityB.getDataIdHash()] = pathB
            observer.emitFileContent(entityA, propertyId, pathA)
            observer.emitFileContent(entityB, propertyId, pathB)
            processor.rememberEntity(entityA)
        }

        fun swapManifests() {
            val refA = manifestContentRef(idA)
            val refB = manifestContentRef(idB)
            val a = store.chunks.getValue(refA)
            store.chunks[refA] = store.chunks.getValue(refB)
            store.chunks[refB] = a
        }
    }

    @Test
    fun chunkRefsOfASwappedManifestCannotBeNamed() = runTest {
        val f = Fixture()
        f.emitBoth()
        val refsOfA = assertNotNull(f.processor.contentChunkRefs(idA), "control: A's refs resolve")

        f.swapManifests()

        assertNull(f.processor.contentChunkRefs(idA), "B's chunk refs must not be reported as A's")
        f.swapManifests()
        assertEquals(refsOfA, f.processor.contentChunkRefs(idA))
    }

    @Test
    fun aSwappedManifestWritesNothingAndDrivesNoRepair() = runTest {
        val f = Fixture()
        f.emitBoth()
        f.swapManifests()
        val attemptsBefore = f.store.attemptedRefs.size

        f.processor.resolveContentManifest(f.entityA, idA, propertyId)

        assertNull(f.readerFiles.readBytes(pathA), "nothing may be delivered for A")
        assertNull(f.readerFiles.readBytes("$pathA.tenshu-partial"), "no partial file may be left")
        assertEquals(emptyList(), f.repairs, "a manifest the relay supplied wrongly must not start a repair")
        assertEquals(attemptsBefore, f.store.attemptedRefs.size, "a refusal must write nothing to the relay")

        f.swapManifests()
        f.processor.resolveContentManifest(f.entityA, idA, propertyId)
        assertContentEquals(bytesA, f.readerFiles.readBytes(pathA)?.get(), "restored: A reads as A")
    }

    @Test
    fun aManifestThatIsReallyAbsentStillReachesTheRepair() = runTest {
        val f = Fixture()
        f.emitBoth()
        f.store.chunks.remove(manifestContentRef(idA))

        f.processor.resolveContentManifest(f.entityA, idA, propertyId)

        assertEquals(listOf(idA), f.repairs)
    }

    /** The check an unchanged save makes: the device holds the bytes, so a wrong answer could re-upload them. */
    @Test
    fun aSwappedManifestDrivesNoReUploadFromADeviceHoldingTheBytes() = runTest {
        val f = Fixture()
        f.emitBoth()
        f.swapManifests()
        val attemptsBefore = f.store.attemptedRefs.size

        assertEquals(false, f.observer.ensureContentOnRelay(f.entityA, propertyId, pathA, idA))

        assertEquals(attemptsBefore, f.store.attemptedRefs.size, "a swapped manifest must not start an upload")
        assertEquals(
            ContentResolvability.UNKNOWN,
            f.observer.contentResolvability(f.entityA, idA),
            "callers outside the ensure must still read a refusal as unknown, never as absent",
        )
    }

    @Test
    fun aManifestThatIsReallyAbsentIsStillReUploaded() = runTest {
        val f = Fixture()
        f.emitBoth()
        f.store.chunks.remove(manifestContentRef(idA))
        val attemptsBefore = f.store.attemptedRefs.size

        f.observer.ensureContentOnRelay(f.entityA, propertyId, pathA, idA)

        assertNotNull(f.store.chunks[manifestContentRef(idA)], "control: an absent manifest is put back")
        assertEquals(true, f.store.attemptedRefs.size > attemptsBefore)
    }

    @Test
    fun aSwappedManifestOpensNoStream() = runTest {
        val f = Fixture()
        f.emitBoth()
        assertNotNull(f.processor.openContentStreamByContentId(idA, propertyId), "control: A streams")

        f.swapManifests()

        assertNull(f.processor.openContentStreamByContentId(idA, propertyId))
    }
}
