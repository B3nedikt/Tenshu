package org.tenshu.sync.proxy

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.tenshu.core.Data
import org.tenshu.core.TString
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.impl.UnixInstantDto
import org.tenshu.core.common.parser.BinarySerializer
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.proxy.DataObserver
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.common.schema.ServiceVersion
import org.tenshu.core.common.schema.VersionVector
import org.tenshu.core.common.schema.toMap
import org.tenshu.core.common.util.compare
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.place.LabelSource
import org.tenshu.core.place.Place
import org.tenshu.core.security.syncCryptoManager
import org.tenshu.core.time.HybridLogicalClock
import org.tenshu.place.common.placeServiceCommonModule
import org.tenshu.place.proxy.PlaceMerger
import org.tenshu.sync.DataBlockPayload
import org.tenshu.sync.DeleteBlock
import org.tenshu.sync.SyncBlock
import org.tenshu.sync.SyncService
import org.tenshu.sync.common.BlockPayloadEnvelope
import org.tenshu.sync.common.EnvelopeAuth
import org.tenshu.sync.common.RealmSchemaEpoch
import org.tenshu.sync.common.SemanticMerger
import org.tenshu.sync.common.SemanticMergerRegistry
import org.tenshu.sync.common.SyncMetadata
import org.tenshu.sync.common.decodeVersions
import org.tenshu.sync.common.syncServiceCommonModule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A `ConflictStrategy.Merge` block that is **older** than the last one this device ingested for its
 * row, on a real [SyncProcessor].
 *
 * A merger that declares [SemanticMerger.mergesOlderStates] has it merged into the stored row;
 * every other merger has it dropped whole, because it reads `incoming` as the newer side. The
 * opted-in type here is [RealmSchemaEpoch] (per-entry MAX), the other is [Place], whose merger
 * takes its coordinates and accuracy from `incoming`.
 */
class SyncProcessorMergeOlderBlockTest {

    @Test
    fun anOlderBlock_isMergedIntoTheStoredRow_forAMergerThatMergesOlderStates() = runTest {
        val h = harness()
        h.deliver(epoch("tenshu/fit/service" to 4), at = 3_000)

        h.deliver(epoch("tenshu/file/service" to 3), at = 2_000)

        assertEquals(
            mapOf("tenshu/file/service" to 3, "tenshu/fit/service" to 4),
            h.storedEpoch(),
            "the older bump of another service was dropped",
        )
    }

    @Test
    fun anOlderBlock_isDroppedWhole_forAMergerThatDoesNot() = runTest {
        val h = harness()
        h.deliver(place(label = "Office", city = "", accuracyM = 90), at = 3_000)

        h.deliver(place(label = "", city = "Vienna", accuracyM = 40), at = 2_000)

        val stored = h.stored(place(label = "", city = "", accuracyM = 0)) as Place
        assertEquals("", stored.getField<TString>(Place.Fields.CITY).get(), "PlaceMerger was handed an older block")
        assertEquals(
            90L,
            stored.getField<org.tenshu.core.number.TInteger>(Place.Fields.ACCURACY_M).get(),
            "the older reading replaced the newer one",
        )
    }

    /** The echo of the block the mark came from: the merger is not asked, and nothing is written. */
    @Test
    fun theSameBlockAgain_isSkippedWithoutAMergeOrAWrite() = runTest {
        val h = harness()
        h.deliver(epoch("tenshu/fit/service" to 4), at = 3_000)
        val merges = h.epochMerges
        val writes = h.epochIngestWrites

        h.deliver(epoch("tenshu/fit/service" to 4), at = 3_000)

        assertEquals(merges, h.epochMerges, "the merger was called for the block already ingested")
        assertEquals(writes, h.epochIngestWrites, "the echo of the stored state was written again")
    }

    /** An older block the stored row already covers is merged, found to change nothing, and not written. */
    @Test
    fun anOlderBlockThatAddsNothing_isNotWritten() = runTest {
        val h = harness()
        h.deliver(epoch("tenshu/file/service" to 3, "tenshu/fit/service" to 4), at = 3_000)
        val merges = h.epochMerges
        val writes = h.epochIngestWrites

        h.deliver(epoch("tenshu/file/service" to 2), at = 2_000)

        assertEquals(merges + 1, h.epochMerges, "sanity: the older block reached the merger")
        assertEquals(writes, h.epochIngestWrites, "a merge that changed nothing was saved")
        assertEquals(mapOf("tenshu/file/service" to 3, "tenshu/fit/service" to 4), h.storedEpoch())
    }

    /**
     * The same, for a merger that hands back an [Entity] (as the mail and place mergers do) while the
     * stored row is read as a bare composite: the two are one row in two representations, and the
     * comparison has to see through that.
     */
    @Test
    fun anOlderBlockThatAddsNothing_isNotWritten_whenTheMergerReturnsAnEntity() = runTest {
        val h = harness(epochMergerReturnsAnEntity = true)
        h.deliver(epoch("tenshu/fit/service" to 4), at = 3_000)
        val beforeChange = h.epochIngestWrites
        h.deliver(epoch("tenshu/file/service" to 3), at = 2_000)
        assertEquals(beforeChange + 1, h.epochIngestWrites, "sanity: a merged entity that changes the row is written, and counted")
        val merges = h.epochMerges
        val writes = h.epochIngestWrites

        h.deliver(epoch("tenshu/file/service" to 2), at = 1_000)

        assertEquals(merges + 1, h.epochMerges, "sanity: the older block reached the merger")
        assertEquals(writes, h.epochIngestWrites, "a merge that changed nothing was saved")
        assertEquals(mapOf("tenshu/file/service" to 3, "tenshu/fit/service" to 4), h.storedEpoch())
    }

    @Test
    fun mergingAnOlderBlock_leavesTheLastIngestedMarkWhereItWas() = runTest {
        val h = harness()
        h.deliver(epoch("tenshu/fit/service" to 4), at = 3_000)
        val before = assertNotNull(h.lastIngested(epoch()), "the newer block set the mark")

        h.deliver(epoch("tenshu/file/service" to 3), at = 2_000)

        assertEquals(2, h.storedEpoch().size, "sanity: the older block was merged")
        val after = assertNotNull(h.lastIngested(epoch()))
        assertEquals(0, after.compare(before), "the mark moved to the older block's HLC")
        assertEquals(3_000L, after.physicalTime.get())
    }

    /** A merged row is an ingest write: it is not sent on, so two devices cannot merge at each other. */
    @Test
    fun mergingAnOlderBlock_queuesNoOutboundBlock() = runTest {
        val h = harness()
        h.deliver(epoch("tenshu/fit/service" to 4), at = 3_000)
        h.observer.awaitEmitIdle()
        assertEquals(0, h.pendingBlocks(), "sanity: ingest queues nothing")

        h.deliver(epoch("tenshu/file/service" to 3), at = 2_000)
        h.observer.awaitEmitIdle()

        assertEquals(2, h.storedEpoch().size, "sanity: the older block was merged")
        assertEquals(0, h.pendingBlocks(), "the merged row was queued for the relay")
    }

    /**
     * The row was deleted at 2500 and re-created at 3000, so it is stored and its mark is 3000. A
     * block from before the delete is older than the mark and would be merged in, were it not
     * refused by the tombstone first.
     */
    @Test
    fun anOlderBlockFromBeforeTheRowWasDeleted_staysRefused_whenTheRowWasReCreated() = runTest {
        val h = harness()
        h.deliver(epoch("tenshu/fit/service" to 4), at = 3_000)
        h.tombstone(epoch(), at = 2_500)
        assertNotNull(h.storedOrNull(epoch()), "sanity: the older tombstone left the newer row alone")

        h.deliver(epoch("tenshu/file/service" to 3), at = 2_000)

        assertEquals(mapOf("tenshu/fit/service" to 4), h.storedEpoch(), "a block from before the delete was merged in")
    }

    @Test
    fun anOlderBlockForADeletedRow_doesNotBringItBack() = runTest {
        val h = harness()
        h.deliver(epoch("tenshu/fit/service" to 4), at = 3_000)
        h.tombstone(epoch(), at = 3_500)
        assertNull(h.storedOrNull(epoch()), "sanity: the tombstone deleted the row")

        h.deliver(epoch("tenshu/file/service" to 3), at = 2_000)

        assertNull(h.storedOrNull(epoch()), "an older block re-created a deleted row")
    }

    /** A shared realm's row is keyed by its realm; the merge must hand back the row it was given. */
    @Test
    fun theMergedEpochKeepsItsRowsKey() = runTest {
        val h = harness()
        val key = "realm-7::${RealmSchemaEpoch.SINGLETON_KEY}"

        val merged = RealmSchemaEpochMerger().merge(
            h.testProxy.executionContext,
            epoch("tenshu/fit/service" to 4, epochId = key),
            epoch("tenshu/file/service" to 3, epochId = key),
        ) as RealmSchemaEpoch

        assertEquals(key, merged.epochId.get())
    }

    @Test
    fun onlyTheEpochMergerOfTheTwoMergesOlderStates() {
        assertTrue(RealmSchemaEpochMerger().mergesOlderStates)
        assertFalse(PlaceMerger().mergesOlderStates, "PlaceMerger takes fields from `incoming` as the newer side")
    }

    // ── harness ────────────────────────────────────────────────────────────────

    private lateinit var tContext: org.tenshu.core.core.TContext

    private fun epoch(vararg services: Pair<String, Int>, epochId: String = RealmSchemaEpoch.SINGLETON_KEY) =
        RealmSchemaEpoch.create(
            context = tContext,
            versions = VersionVector.create(
                context = tContext,
                coreVersion = 1,
                services = services.map { (id, version) -> ServiceVersion.create(tContext, id, version) },
            ),
            epochId = epochId,
        )

    private fun place(label: String, city: String, accuracyM: Int) = Place.create(
        context = tContext,
        placeId = "cap:1,2",
        latE7 = 1,
        lngE7 = 2,
        capturedAt = UnixInstantDto(1_000L),
        label = label,
        labelSource = if (label.isBlank()) LabelSource.GEOCODED else LabelSource.USER,
        city = city,
        accuracyM = accuracyM,
    )

    private class CountingMerger(private val delegate: SemanticMerger) : SemanticMerger by delegate {
        var merges = 0
        override fun merge(executionContext: ExecutionContext, existing: Data, incoming: Data): Data {
            merges++
            return delegate.merge(executionContext, existing, incoming)
        }
    }

    /** Hands back the delegate's row wrapped in an [Entity], the shape `MailMessageMerger` returns. */
    private class EntityReturningMerger(private val delegate: SemanticMerger) : SemanticMerger by delegate {
        override fun merge(executionContext: ExecutionContext, existing: Data, incoming: Data): Data =
            Entity.create<RealmSchemaEpoch>(
                executionContext.context,
                delegate.merge(executionContext, existing, incoming) as RealmSchemaEpoch,
            )
    }

    private class Harness(
        val testProxy: TestProxy,
        val processor: SyncProcessor,
        val syncManager: SyncManagerImpl,
        val observer: SyncObserver,
        private val epochMerger: CountingMerger,
    ) {
        private val tContext get() = testProxy.tContext
        private val keys get() = syncManager.getDerivedKeys()!!
        val epochMerges get() = epochMerger.merges
        var epochIngestWrites = 0

        fun deliver(data: Data, at: Long) {
            val hlc = HybridLogicalClock.create(tContext, at, 0, "device-remote")
            val payload = DataBlockPayload.create(context = tContext, propertyId = null, value = data)
            processor.processSyncBlock(
                EnvelopeAuth.sealSyncBlock(
                    crypto = tContext.syncCryptoManager(),
                    context = tContext,
                    blockId = "block-$at",
                    ownerId = "user-1",
                    hlc = hlc,
                    targetEntityIdHash = null,
                    plaintext = BlockPayloadEnvelope.seal(BinarySerializer().serialize(payload), testProxy.versionStampBytes()),
                    identityKey = keys.sharedIdentityKey,
                )
            )
        }

        fun tombstone(row: Data, at: Long) {
            processor.processDeleteBlock(
                EnvelopeAuth.tagTombstone(
                    tContext,
                    DeleteBlock.create(
                        context = tContext,
                        blockId = "delete-$at",
                        ownerId = "user-1",
                        hlc = HybridLogicalClock.create(tContext, at, 0, "device-remote"),
                        targetEntityIdHash = idOf(row).wireIdIn(syncManager),
                        targetEntityType = TombstoneWireType.NON_DEVICE,
                    ),
                    keys.sharedIdentityKey,
                )
            )
        }

        fun idOf(row: Data): DataId = testProxy.executionContext.getDataId(row)!!

        fun storedOrNull(row: Data): Data? = testProxy.database.getData(idOf(row))

        fun stored(row: Data): Data = storedOrNull(row)!!

        fun storedEpoch(): Map<String, Int> =
            (stored(RealmSchemaEpoch.create(tContext, ByteArray(0))) as RealmSchemaEpoch).decodeVersions(tContext).toMap()

        fun lastIngested(row: Data): HybridLogicalClock? = (
            testProxy.database.getData(
                DataId.StringDataId.create(tContext, SyncMetadata.ID, WireIdResolver(syncManager).of(idOf(row)))
            ) as? SyncMetadata
            )?.hlc

        fun pendingBlocks(): Int = testProxy.database.getArrayData(
            ArrayDatabaseReference(
                arrayId = DataId.RelationDataId.create(tContext, SyncBlock.ID, SyncService.Collections.PENDING_BLOCKS),
                isEntity = false,
                elementSchemaId = SyncBlock.ID,
            )
        )?.toList()?.size ?: 0
    }

    private fun TestScope.harness(epochMergerReturnsAnEntity: Boolean = false): Harness {
        val testProxy = TestProxy(schemaRegistry = createSyntheticTestRegistry(), coroutineScope = this)
        testProxy.schemaRegistry.registerConfig(syncServiceCommonModule)
        testProxy.schemaRegistry.registerConfig(placeServiceCommonModule)
        tContext = testProxy.tContext
        val crypto = testProxy.tContext.syncCryptoManager()
        val syncManager = SyncManagerImpl(
            context = testProxy.tContext,
            cryptoManager = crypto,
            storageDelegate = InMemorySecureStorageDelegate(),
        )
        syncManager.initialize("mock phrase")
        val epochMerger = CountingMerger(
            RealmSchemaEpochMerger().let { if (epochMergerReturnsAnEntity) EntityReturningMerger(it) else it }
        )
        val wireIds = WireIdResolver(syncManager)
        val tombstones = TombstoneRegistry(
            executionContext = testProxy.executionContext,
            wireIdFor = wireIds::ofOrNull,
            localEventHlc = { syncManager.hlcManager.tick() },
        )
        val observer = SyncObserver(testProxy.executionContext, syncManager, crypto, tombstones)
        testProxy.executionContext.proxy.observerRegistry.add(observer)
        val harness = Harness(
            testProxy = testProxy,
            processor = SyncProcessor(
                wireIdResolver = wireIds,
                executionContext = testProxy.executionContext,
                syncManager = syncManager,
                cryptoManager = crypto,
                mergerRegistry = SemanticMergerRegistry().apply {
                    register(epochMerger)
                    register(PlaceMerger())
                },
                tombstoneRegistry = tombstones,
            ),
            syncManager = syncManager,
            observer = observer,
            epochMerger = epochMerger,
        )
        testProxy.executionContext.proxy.observerRegistry.add(object : DataObserver {
            override fun onDataSaved(data: Data, origin: WriteOrigin) {
                val isEpoch = data is RealmSchemaEpoch || (data is Entity<*> && data.type.get() == RealmSchemaEpoch.ID)
                if (isEpoch && origin == WriteOrigin.SYNC_INGEST) harness.epochIngestWrites++
            }
            override fun onDataDeleted(dataId: DataId, origin: WriteOrigin) = Unit
        })
        return harness
    }
}
