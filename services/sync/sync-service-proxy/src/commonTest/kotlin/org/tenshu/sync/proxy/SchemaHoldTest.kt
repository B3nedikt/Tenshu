package org.tenshu.sync.proxy

import org.tenshu.core.common.proxy.InMemoryFileDatabase
import org.tenshu.core.TResult
import org.tenshu.sync.aheadServices
import org.tenshu.sync.ReadNeedsUpdateError
import org.tenshu.sync.proxy.impl.OnDemandResolutionImpl
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.proxy.executor.SyncOperationImplementation
import org.tenshu.sync.ChangesResponse
import org.tenshu.sync.GetChanges
import org.tenshu.sync.GetTombstones
import org.tenshu.sync.PushBlock
import org.tenshu.sync.TombstonesResponse
import org.tenshu.sync.common.SyncGate
import org.tenshu.core.Data
import org.tenshu.core.TString
import org.tenshu.core.TenshuException
import org.tenshu.core.common.TENSHU_STORAGE_FORMAT_VERSION
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.impl.CompositeDto
import org.tenshu.core.common.module.composite
import org.tenshu.core.common.module.tModule
import org.tenshu.core.common.module.trait
import org.tenshu.core.common.parser.BinarySerializer
import org.tenshu.core.common.proxy.StringDataIdProviderImpl
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.common.schema.ServiceVersion
import org.tenshu.core.common.schema.VersionVector
import org.tenshu.core.core.create
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.StringDataIdProviderSchema
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.FenceScope
import org.tenshu.core.schema.composite
import org.tenshu.core.schema.reference
import org.tenshu.core.schema.service
import org.tenshu.core.schema.string
import org.tenshu.core.schema.stringDataId
import org.tenshu.core.security.syncCryptoManager
import org.tenshu.core.time.HybridLogicalClock
import org.tenshu.core.toTString
import org.tenshu.core.trait.ConflictStrategy
import org.tenshu.core.trait.SyncStrategy
import org.tenshu.core.trait.Syncable
import org.tenshu.sync.DataBlockPayload
import org.tenshu.core.collection.list.TList
import org.tenshu.sync.SchemaFenceStatus
import org.tenshu.sync.SchemaHoldStatus
import org.tenshu.sync.heldServices
import org.tenshu.sync.ServiceHeldError
import org.tenshu.sync.SyncBlock
import org.tenshu.sync.SyncService
import org.tenshu.sync.common.BlockPayloadEnvelope
import org.tenshu.sync.common.EnvelopeAuth
import org.tenshu.sync.common.HeldBlock
import org.tenshu.sync.common.RealmSchemaEpoch
import org.tenshu.sync.common.RetiredRealmKeys
import org.tenshu.sync.common.SyncMetadata
import org.tenshu.sync.common.serviceIds
import org.tenshu.sync.common.syncServiceCommonModule
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import org.tenshu.core.common.module.reference as registerReference
import org.tenshu.core.common.module.service as registerService

/*
 * Two single-service modules (`SchemaRegistry.owningServiceOf` attributes by "the service
 * registered in the same ModuleConfiguration"):
 *
 *   LEAF_SERVICE at version 3, FenceScope.SERVICE, type `Leaf`: may be held alone.
 *   ROOT_SERVICE at version 2, the default scope, type `Root`: fences its realm.
 *
 * `Leaf` is a `ConflictStrategy.Manual` type on purpose: it is the one strategy for which
 * applying the same block twice used to mark the row conflicted.
 */
private const val LEAF_SERVICE = "test/hold/leafService"
private const val ROOT_SERVICE = "test/hold/rootService"
private const val UNKNOWN_SERVICE = "test/hold/unknownService"
private const val LEAF_VERSION = 3
private const val ROOT_VERSION = 2

private const val LEAF_ID = "test/hold/leaf"
private const val LEAF_NAME = "$LEAF_ID/name"
private const val LEAF_TEXT = "$LEAF_ID/text"
private val LEAF_DATA_ID = stringDataId("$LEAF_ID/dataIdProvider", LEAF_NAME)
private val LEAF_SCHEMA: CompositeSchema = composite(
    id = LEAF_ID,
    traits = listOf(Syncable(SyncStrategy.Eager, ConflictStrategy.Manual), LEAF_DATA_ID),
    fields = {
        string(LEAF_NAME)
        string(LEAF_TEXT)
    },
)

private const val ROOT_ID = "test/hold/root"
private const val ROOT_NAME = "$ROOT_ID/name"
private val ROOT_DATA_ID = stringDataId("$ROOT_ID/dataIdProvider", ROOT_NAME)
private val ROOT_SCHEMA: CompositeSchema = composite(
    id = ROOT_ID,
    traits = listOf(Syncable(), ROOT_DATA_ID),
    fields = { string(ROOT_NAME) },
)

private class LeafDto(fields: List<Data?>) : CompositeDto(fields) {
    override val schema: CompositeSchema get() = LEAF_SCHEMA
}

private class RootDto(fields: List<Data?>) : CompositeDto(fields) {
    override val schema: CompositeSchema get() = ROOT_SCHEMA
}

internal val holdLeafModule = tModule {
    composite(interfaceClass = LeafDto::class, dataSchema = LEAF_SCHEMA, dtoFactory = ::LeafDto)
    registerReference(reference(LEAF_NAME))
    registerReference(reference(LEAF_TEXT))
    trait(LEAF_SCHEMA, LEAF_DATA_ID) { context, schema ->
        StringDataIdProviderImpl(context, schema as StringDataIdProviderSchema)
    }
    registerService(service(id = LEAF_SERVICE, version = LEAF_VERSION, fenceScope = FenceScope.SERVICE))
}

internal val holdRootModule = tModule {
    composite(interfaceClass = RootDto::class, dataSchema = ROOT_SCHEMA, dtoFactory = ::RootDto)
    registerReference(reference(ROOT_NAME))
    trait(ROOT_SCHEMA, ROOT_DATA_ID) { context, schema ->
        StringDataIdProviderImpl(context, schema as StringDataIdProviderSchema)
    }
    registerService(service(id = ROOT_SERVICE, version = ROOT_VERSION))
}

/**
 * Holding one service and not the realm (`core-schema-fence-relaxation.md` §4.3, §4.4, §4.11),
 * on [SchemaHold] and the [SyncProcessor] that consults it. The scheduler's half (the cursor,
 * the verdict, the replay tick) is [SchemaHoldSchedulerTest].
 */
class SchemaHoldTest {

    private lateinit var proxy: TestProxy
    private lateinit var syncManager: SyncManagerImpl
    private lateinit var hold: SchemaHold
    private lateinit var processor: SyncProcessor

    @BeforeTest
    fun setup() {
        proxy = TestProxy(schemaRegistry = createSyntheticTestRegistry())
        proxy.schemaRegistry.registerConfig(syncServiceCommonModule)
        proxy.schemaRegistry.registerConfig(holdLeafModule)
        proxy.schemaRegistry.registerConfig(holdRootModule)
        syncManager = SyncManagerImpl(
            context = proxy.tContext,
            cryptoManager = proxy.tContext.syncCryptoManager(),
            storageDelegate = InMemorySecureStorageDelegate(),
        )
        syncManager.initialize("mock phrase")
        restart()
    }

    /** A new process over the same store: what is held is rebuilt from the ledger alone. */
    private fun restart(budgetBytes: Long = SchemaHold.DEFAULT_BUDGET_BYTES, manager: SyncManagerImpl = syncManager) {
        hold = SchemaHold(proxy.sessionContext, budgetBytes)
        proxy.sessionContext.proxy.localWriteGate = hold::refuseWriteOf
        processor = SyncProcessor(
            wireIdResolver = WireIdResolver(manager),
            sessionContext = proxy.sessionContext,
            syncManager = manager,
            cryptoManager = proxy.tContext.syncCryptoManager(),
            schemaHold = hold,
        )
    }

    private fun leaf(name: String, text: String): Data =
        proxy.tContext.create(type = LEAF_ID, fields = listOf(name.toTString(proxy.tContext), text.toTString(proxy.tContext)))

    private fun root(name: String): Data =
        proxy.tContext.create(type = ROOT_ID, fields = listOf(name.toTString(proxy.tContext)))

    private fun stamp(vararg versions: Pair<String, Int>): ByteArray = BinarySerializer(proxy.schemaRegistry).serialize(
        VersionVector.create(
            context = proxy.tContext,
            coreVersion = TENSHU_STORAGE_FORMAT_VERSION,
            services = versions.map { (id, version) -> ServiceVersion.create(proxy.tContext, id, version) },
        )
    )

    private var blocks = 0

    /** A peer's block carrying [value], stamped as given. Each has its own id and a later clock. */
    private fun block(
        value: Data,
        vararg versions: Pair<String, Int>,
        formatVersion: Int = TENSHU_STORAGE_FORMAT_VERSION,
        at: Long = 2000L + blocks,
        target: String? = null,
    ): SyncBlock = EnvelopeAuth.sealSyncBlock(
        crypto = proxy.tContext.syncCryptoManager(),
        context = proxy.tContext,
        blockId = "block-${blocks++}",
        ownerId = "user-1",
        hlc = HybridLogicalClock.create(proxy.tContext, physicalTime = at, logicalCounter = 0L, deviceId = "device-remote"),
        targetEntityIdHash = target,
        plaintext = BlockPayloadEnvelope.seal(
            BinarySerializer(proxy.schemaRegistry)
                .serialize(DataBlockPayload.create(proxy.tContext, propertyId = null, value = value)),
            stamp(*versions),
            formatVersion,
        ),
        identityKey = syncManager.getDerivedKeys()!!.sharedIdentityKey,
    )

    private fun leafAhead(name: String, text: String = "new") = block(leaf(name, text), LEAF_SERVICE to LEAF_VERSION + 1)
    private fun leafCurrent(name: String, text: String = "old") = block(leaf(name, text), LEAF_SERVICE to LEAF_VERSION)
    private fun rootCurrent(name: String) = block(root(name), ROOT_SERVICE to ROOT_VERSION)

    private fun leafId(name: String) = DataId.StringDataId.create(proxy.tContext, LEAF_ID, name)
    private fun storedLeafText(name: String): String? =
        (proxy.database.getData(leafId(name)) as? CompositeDto)?.getField<TString>(LEAF_TEXT)?.get()

    private fun storedRoot(name: String): Data? =
        proxy.database.getData(DataId.StringDataId.create(proxy.tContext, ROOT_ID, name))

    private fun ledger(): List<HeldBlock> = proxy.database.getArrayData(
        ArrayDatabaseReference(
            arrayId = DataId.RelationDataId.create(
                context = proxy.tContext,
                type = HeldBlock.ID,
                relationId = SyncService.Collections.HELD_BLOCKS,
            ),
            isEntity = false,
            elementSchemaId = HeldBlock.ID,
        )
    )?.toList().orEmpty().filterIsInstance<HeldBlock>()

    private fun replayAll(limit: Int = 64): Boolean = hold.replay(null, limit, processor::replayHeldBlock)

    // --- reads made at the user's request (§4.15) ---

    private fun resolverServing(vararg served: SyncBlock) = OnDemandResolutionImpl(
        relay = MockSyncRelay(proxy.tContext).apply { seedEntityBlocks(*served) },
        syncProcessorHolder = SyncProcessorHolder().apply { processor = this@SchemaHoldTest.processor },
    )

    @Test
    fun anOnDemandReadOfABlockAheadSaysSoAndSetsNothingAside() = runTest {
        val outcome = processor.processSyncBlockAsync(leafAhead("a"))

        assertEquals(setOf(LEAF_SERVICE), assertIs<SyncProcessor.OnDemandOutcome.Ahead>(outcome).services)
        assertNull(storedLeafText("a"), "not parsed, so nothing of it is stored")
        assertEquals(0, ledger().size, "the pull owns the ledger")
        assertEquals(emptySet(), hold.held(null))
    }

    @Test
    fun anOnDemandReadOfABlockAheadOfTheWholeBuildSaysSo() = runTest {
        val outcome = processor.processSyncBlockAsync(block(root("r"), formatVersion = TENSHU_STORAGE_FORMAT_VERSION + 1))

        assertEquals(setOf(SchemaFenceStatus.CORE_SERVICE_ID), assertIs<SyncProcessor.OnDemandOutcome.Ahead>(outcome).services)
        assertNull(storedRoot("r"))
    }

    @Test
    fun anOnDemandReadDoesNotOvertakeAHeldService() = runTest {
        processor.processSyncBlock(leafAhead("a"))

        val outcome = processor.processSyncBlockAsync(leafCurrent("b"))

        assertEquals(setOf(LEAF_SERVICE), assertIs<SyncProcessor.OnDemandOutcome.Ahead>(outcome).services)
        assertNull(storedLeafText("b"), "a readable row of a held service waits behind the one that is not")
        assertEquals(1, ledger().size)
    }

    @Test
    fun anOnDemandReadOfAReadableBlockAppliesIt() = runTest {
        val outcome = processor.processSyncBlockAsync(leafCurrent("a"))

        assertEquals(SyncProcessor.OnDemandOutcome.Other, outcome)
        assertEquals("old", storedLeafText("a"))
    }

    @Test
    fun resolvingWhenOnlyBlocksAheadArriveFailsWithNeedsUpdate() = runTest {
        val wireId = processor.wireIdOf(leafId("a"))!!
        val ahead = block(leaf("a", "new"), LEAF_SERVICE to LEAF_VERSION + 1, target = wireId)

        val result = resolverServing(ahead).resolve(proxy.sessionContext, leafId("a"), LEAF_TEXT, null)

        val error = assertIs<ReadNeedsUpdateError>(assertIs<TResult.Failure<*>>(result).error)
        assertEquals(listOf(LEAF_SERVICE), error.aheadServices())
    }

    /** Its envelope binds a block to its entity, so one of another entity is no reason for this read. */
    @Test
    fun aBlockAheadOfAnotherEntityIsNoReasonForThisRead() = runTest {
        val elsewhere = block(leaf("z", "new"), LEAF_SERVICE to LEAF_VERSION + 1, target = "another-entity")

        val result = resolverServing(elsewhere).resolve(proxy.sessionContext, leafId("a"), LEAF_TEXT, null)

        assertIs<TResult.Success<*>>(result)
    }

    /** Content of another property arriving beside the block ahead does not answer for this one. */
    @Test
    fun contentOfAnotherPropertyDoesNotHideTheBlockAhead() = runTest {
        val wireId = processor.wireIdOf(leafId("a"))!!
        val sibling = EnvelopeAuth.sealSyncBlock(
            crypto = proxy.tContext.syncCryptoManager(),
            context = proxy.tContext,
            blockId = "sibling",
            ownerId = "user-1",
            hlc = HybridLogicalClock.create(proxy.tContext, physicalTime = 1900L, logicalCounter = 0L, deviceId = "device-remote"),
            targetEntityIdHash = wireId,
            plaintext = BlockPayloadEnvelope.seal(
                BinarySerializer(proxy.schemaRegistry).serialize(
                    DataBlockPayload.create(proxy.tContext, propertyId = "test/hold/another", value = "x".toTString(proxy.tContext)),
                ),
                stamp(LEAF_SERVICE to LEAF_VERSION),
            ),
            identityKey = syncManager.getDerivedKeys()!!.sharedIdentityKey,
        )
        val ahead = block(leaf("a", "new"), LEAF_SERVICE to LEAF_VERSION + 1, target = wireId)

        val result = resolverServing(sibling, ahead).resolve(proxy.sessionContext, leafId("a"), LEAF_TEXT, null)

        assertIs<ReadNeedsUpdateError>(assertIs<TResult.Failure<*>>(result).error)
    }

    @Test
    fun resolvingWhenNothingIsAheadSucceedsAsBefore() = runTest {
        val result = resolverServing(leafCurrent("a")).resolve(proxy.sessionContext, leafId("a"), LEAF_TEXT, null)

        assertIs<TResult.Success<*>>(result)
        assertEquals("old", storedLeafText("a"))
    }

    @Test
    fun aStreamWhoseOnlyBlockIsAheadFailsWithNeedsUpdate() = runTest {
        // A stream needs somewhere to read chunks from, or it opens nothing whatever it is served.
        processor = SyncProcessor(
            wireIdResolver = WireIdResolver(syncManager),
            sessionContext = proxy.sessionContext,
            syncManager = syncManager,
            cryptoManager = proxy.tContext.syncCryptoManager(),
            schemaHold = hold,
            manifestApplier = FileContentManifestApplier(
                syncManager = syncManager,
                cryptoManager = proxy.tContext.syncCryptoManager(),
                fileDatabase = InMemoryFileDatabase(),
                contentBlobStore = InMemoryContentBlobStore(proxy.tContext),
            ),
        )
        val wireId = processor.wireIdOf(leafId("a"))!!
        val resolver = resolverServing(block(leaf("a", "new"), LEAF_SERVICE to LEAF_VERSION + 1, target = wireId))

        val refused = assertFailsWith<TenshuException> {
            resolver.openContentStream(proxy.sessionContext, leafId("a"), LEAF_TEXT)
        }

        assertEquals(listOf(LEAF_SERVICE), assertIs<ReadNeedsUpdateError>(refused.error).aheadServices())
    }

    // --- the reader's rule (§4.3) ---

    @Test
    fun aBlockAheadOnAServiceThatMayBeHeldAloneIsSetAsideAndTheRealmGoesOn() {
        processor.processSyncBlock(leafAhead("a"))
        processor.processSyncBlock(rootCurrent("r"))

        assertNull(storedLeafText("a"), "a block this build cannot read is not parsed, so nothing of it is stored")
        assertEquals(1, ledger().size)
        assertEquals(setOf(LEAF_SERVICE), hold.held(null))
        assertEquals(emptyList(), hold.fencedBy(null), "a held service does not fence its realm")
        assertTrue(storedRoot("r") != null, "another service's block is applied as always")
    }

    @Test
    fun aReadableBlockOfAHeldServiceWaitsBehindTheOneThatIsNot() {
        processor.processSyncBlock(leafAhead("a"))
        processor.processSyncBlock(leafCurrent("b"))

        assertNull(storedLeafText("b"), "its rows would overtake the block set aside before it")
        assertEquals(2, ledger().size)
    }

    @Test
    fun withNothingHeldAServicesBlocksAreApplied() {
        processor.processSyncBlock(leafCurrent("a"))

        assertEquals("old", storedLeafText("a"))
        assertEquals(emptyList(), ledger())
        assertEquals(emptySet(), hold.held(null))
    }

    @Test
    fun aBlockAheadOnAServiceThatFencesItsRealmStopsTheRealm() {
        processor.processSyncBlock(block(root("r"), ROOT_SERVICE to ROOT_VERSION + 1))
        processor.processSyncBlock(leafCurrent("a"))

        assertEquals(listOf(ROOT_SERVICE), hold.fencedBy(null))
        assertEquals(emptySet(), hold.held(null), "a service that cannot be held alone is never in the held set")
        assertNull(storedRoot("r"))
        assertNull(storedLeafText("a"), "nothing more of a fenced realm is read, in the order it was served")
        assertEquals(2, ledger().size, "and nothing of it is lost: the cursor moves past the page")
    }

    @Test
    fun aBlockAheadOnTheCoreFormatStopsTheRealm() {
        processor.processSyncBlock(block(leaf("a", "x"), formatVersion = TENSHU_STORAGE_FORMAT_VERSION + 1))

        assertEquals(listOf(SchemaFenceStatus.CORE_SERVICE_ID), hold.fencedBy(null))
        assertNull(storedLeafText("a"))
    }

    @Test
    fun aServiceThisBuildDoesNotKnowIsNotAhead() {
        processor.processSyncBlock(block(leaf("a", "x"), LEAF_SERVICE to LEAF_VERSION, UNKNOWN_SERVICE to 99))

        assertEquals("x", storedLeafText("a"))
        assertEquals(emptyList(), ledger())
    }

    @Test
    fun aBlockServedTwiceIsOneRow() {
        val block = leafAhead("a")
        processor.processSyncBlock(block)
        processor.processSyncBlock(block) // a crash before the cursor moved serves the page again

        assertEquals(1, ledger().size)
    }

    // --- the epoch's half ---

    private fun seedEpoch(vararg versions: Pair<String, Int>) {
        proxy.sessionContext.database.saveData(
            RealmSchemaEpoch.create(
                context = proxy.tContext,
                epochId = RealmRegistry.epochKeyFor(null),
                versions = VersionVector.create(
                    context = proxy.tContext,
                    coreVersion = TENSHU_STORAGE_FORMAT_VERSION,
                    services = versions.map { (id, version) -> ServiceVersion.create(proxy.tContext, id, version) },
                ),
            ),
        )
    }

    @Test
    fun anEpochAheadOnAServiceThatMayBeHeldAloneHoldsItAndDoesNotFence() {
        seedEpoch(LEAF_SERVICE to LEAF_VERSION + 1)
        val fence = SchemaPullFence(proxy.sessionContext, hold = hold)

        assertFalse(fence.evaluate(), "the realm keeps pulling")
        assertEquals(setOf(LEAF_SERVICE), hold.held(null), "and the service is held before its first block arrives")

        processor.processSyncBlock(leafCurrent("a"))
        assertNull(storedLeafText("a"))
    }

    @Test
    fun anEpochAheadOnAnyOtherServiceStillFencesTheRealm() {
        seedEpoch(ROOT_SERVICE to ROOT_VERSION + 1, LEAF_SERVICE to LEAF_VERSION + 1)
        val fence = SchemaPullFence(proxy.sessionContext, hold = hold)

        assertTrue(fence.evaluate())
    }

    @Test
    fun aRealmWhoseLedgerFencesItIsFencedInTheVerdict() {
        val fence = SchemaPullFence(proxy.sessionContext, hold = hold)
        assertFalse(fence.evaluate())

        processor.processSyncBlock(block(root("r"), ROOT_SERVICE to ROOT_VERSION + 1))

        assertTrue(fence.evaluate(), "the block arrived before the epoch row that would have fenced it")
    }

    // --- the status row (§4.6) ---

    private fun holdStatus(): SchemaHoldStatus? = proxy.database.getArrayData(
        ArrayDatabaseReference(
            arrayId = DataId.RelationDataId.create(
                context = proxy.tContext,
                type = TList.ID,
                relationId = SyncService.Relations.SCHEMA_HOLD,
            ),
            isEntity = false,
            elementSchemaId = SchemaHoldStatus.ID,
        )
    )?.toList().orEmpty().filterIsInstance<SchemaHoldStatus>().singleOrNull()

    @Test
    fun theStatusRowListsWhatIsHeldAndIsUnknownBeforeTheFirstVerdict() {
        val holder = SyncHealthHolder()
        val fence = SchemaPullFence(proxy.sessionContext, hold = hold, onHoldChanged = holder::onSchemaHold)
        assertNull(holder.observeSchemaHold().value, "unknown, never 'nothing held', before the first verdict")
        assertNull(holdStatus())

        fence.evaluate()
        assertEquals(emptyList(), holdStatus()?.heldServices(), "evaluated, and nothing is held")
        assertEquals(emptyList(), holder.observeSchemaHold().value)

        processor.processSyncBlock(leafAhead("a"))
        assertEquals(emptyList(), holdStatus()?.heldServices(), "the row moves when it is published, not on ingest")
        fence.publishHold()
        assertEquals(listOf(LEAF_SERVICE), holdStatus()?.heldServices())
        assertEquals(listOf(LEAF_SERVICE), holder.observeSchemaHold().value)
    }

    @Test
    fun theStatusRowIsWrittenOncePerChangeAndClearsWhenTheHoldEnds() {
        val seen = mutableListOf<List<String>>()
        val fence = SchemaPullFence(proxy.sessionContext, hold = hold, onHoldChanged = { seen += it })
        processor.processSyncBlock(leafAhead("a"))

        repeat(3) { fence.evaluate() }
        assertEquals(listOf(listOf(LEAF_SERVICE)), seen, "told once, not once per tick")

        hold.clear(null)
        fence.evaluate()
        assertEquals(listOf(listOf(LEAF_SERVICE), emptyList()), seen)
        assertEquals(emptyList(), holdStatus()?.heldServices(), "one row, replaced")
    }

    /** A service held in a shared realm is held for the app that shows it, whichever realm it is. */
    @Test
    fun theStatusRowCoversEveryRealm() {
        val fence = SchemaPullFence(proxy.sessionContext, hold = hold)
        hold.setEpochAhead("shared-1", listOf(LEAF_SERVICE))

        fence.evaluate()
        assertEquals(listOf(LEAF_SERVICE), holdStatus()?.heldServices())
    }

    /** A new process starts from the ledger: the row must not blink to "nothing held". */
    @Test
    fun aRestartPublishesTheLedgersHoldOnItsFirstVerdict() {
        processor.processSyncBlock(leafAhead("a"))
        SchemaPullFence(proxy.sessionContext, hold = hold).evaluate()
        restart()

        val seen = mutableListOf<List<String>>()
        SchemaPullFence(proxy.sessionContext, hold = hold, onHoldChanged = { seen += it }).evaluate()
        assertEquals(listOf(listOf(LEAF_SERVICE)), seen)
        assertEquals(listOf(LEAF_SERVICE), holdStatus()?.heldServices())
    }

    // --- the write gate (§4.11) ---

    @Test
    fun aHeldServiceIsReadOnlyOnThisDevice() {
        proxy.sessionContext.saveData(leaf("mine", "v1"))
        processor.processSyncBlock(leafAhead("a"))

        val refused = assertFailsWith<TenshuException> { proxy.sessionContext.saveData(leaf("mine", "v2")) }
        assertEquals(LEAF_SERVICE, assertIs<ServiceHeldError>(refused.error).serviceId.get())
        assertFailsWith<TenshuException> { proxy.sessionContext.deleteData(leafId("mine")) }
        assertFailsWith<TenshuException> { proxy.sessionContext.deleteAllData(listOf(leafId("mine"))) }
        assertEquals("v1", storedLeafText("mine"), "reads are untouched")

        proxy.sessionContext.saveData(root("other")) // every other service is writable
        // A peer's row is applied whatever is held: the gate is about this device's writes.
        proxy.sessionContext.saveData(leaf("peer", "x"), origin = WriteOrigin.SYNC_INGEST)
    }

    @Test
    fun withNothingHeldEveryWriteIsAccepted() {
        proxy.sessionContext.saveData(leaf("mine", "v1"))
        proxy.sessionContext.deleteData(leafId("mine"))
    }

    // --- the ledger and its replay (§4.4) ---

    /** As an older build would have left it: rows recorded as ahead, which this build can read. */
    private fun setAsideByAnOlderBuild(vararg blocks: SyncBlock) {
        blocks.forEach { hold.setAside(null, it, setOf(LEAF_SERVICE)) }
        restart()
    }

    @Test
    fun afterTheUpdateTheLedgerIsAppliedInOrderAndTheServiceIsReleased() {
        setAsideByAnOlderBuild(leafCurrent("a", "first"), leafCurrent("a", "second"))
        assertEquals(setOf(LEAF_SERVICE), hold.held(null), "held from the ledger alone, before anything is replayed")
        assertFailsWith<TenshuException> { proxy.sessionContext.saveData(leaf("mine", "x")) }

        assertFalse(replayAll(), "the pass is finished")

        assertEquals("second", storedLeafText("a"))
        assertEquals(emptyList(), ledger())
        assertEquals(emptySet(), hold.held(null))
        proxy.sessionContext.saveData(leaf("mine", "x"))
    }

    @Test
    fun aBlockThatArrivesDuringTheReplayJoinsTheLedgerBehindIt() {
        setAsideByAnOlderBuild(leafCurrent("a", "first"))

        processor.processSyncBlock(leafCurrent("a", "second"))
        assertNull(storedLeafText("a"), "the service is held until its ledger is empty")
        replayAll()

        assertEquals("second", storedLeafText("a"))
        assertEquals(emptyList(), ledger())
    }

    @Test
    fun aReadableBlockIsNotReplayedAheadOfAnUnreadableOne() {
        hold.setAside(null, leafAhead("a", "newer shape"), setOf(LEAF_SERVICE))
        hold.setAside(null, leafCurrent("a", "old shape"), setOf(LEAF_SERVICE))
        restart()

        assertFalse(replayAll())

        assertNull(storedLeafText("a"))
        assertEquals(2, ledger().size)
        assertEquals(setOf(LEAF_SERVICE), hold.held(null))
    }

    @Test
    fun anotherServicesBlocksBehindAFenceAreReplayedOnceTheFenceIsGone() {
        processor.processSyncBlock(block(root("r"), ROOT_SERVICE to ROOT_VERSION + 1))
        processor.processSyncBlock(leafCurrent("a"))
        restart()

        replayAll()

        assertNull(storedLeafText("a"), "nothing behind a block that still fences the realm is read before it")
        assertEquals(2, ledger().size)
    }

    @Test
    fun theReplayIsSliced() {
        setAsideByAnOlderBuild(leafCurrent("a"), leafCurrent("b"), leafCurrent("c"))

        assertTrue(replayAll(limit = 2), "more is left for the next tick")
        assertEquals(1, ledger().size)
        assertFalse(replayAll(limit = 2))
        assertEquals(emptyList(), ledger())
    }

    /** A block served again keeps its place: the replay goes by order, not by when the row was last written. */
    @Test
    fun aBlockServedAgainIsStillReplayedInItsPlace() {
        val first = leafCurrent("a")
        hold.setAside(null, first, setOf(LEAF_SERVICE))
        hold.setAside(null, leafCurrent("b"), setOf(LEAF_SERVICE))
        hold.setAside(null, first, setOf(LEAF_SERVICE))

        assertTrue(replayAll(limit = 1))
        assertTrue(storedLeafText("a") != null && storedLeafText("b") == null, "the earlier block first")
        assertFalse(replayAll(limit = 1))
        assertEquals(emptyList(), ledger())
    }

    @Test
    fun aBlockAppliedTwiceIsNotAConflict() {
        val block = leafCurrent("a", "once")
        setAsideByAnOlderBuild(block)
        // The crash this stands for: applied, and the process died before the row was deleted.
        processor.replayHeldBlock(block, emptySet())

        replayAll()

        assertEquals("once", storedLeafText("a"))
        val metadata = proxy.database.getData(
            DataId.StringDataId.create(proxy.tContext, SyncMetadata.ID, WireIdResolver(syncManager).of(leafId("a")).toString())
        ) as? SyncMetadata
        assertEquals(false, metadata?.isConflicted?.get(), "the same write seen twice has nothing to lose to")
    }

    @Test
    fun aRealmWithNoKeyKeepsItsLedger() {
        setAsideByAnOlderBuild(leafCurrent("a"))
        val locked = SyncManagerImpl(
            context = proxy.tContext,
            cryptoManager = proxy.tContext.syncCryptoManager(),
            storageDelegate = InMemorySecureStorageDelegate(),
        )
        restart(manager = locked)

        replayAll()

        assertEquals(1, ledger().size, "a block that no key opens now is not a block to drop")
        assertEquals(setOf(LEAF_SERVICE), hold.held(null))
    }

    @Test
    fun aLedgerOverItsBudgetFencesTheRealm() {
        restart(budgetBytes = 1)

        processor.processSyncBlock(leafAhead("a"))

        assertEquals(listOf(LEAF_SERVICE), hold.fencedBy(null))
        processor.processSyncBlock(rootCurrent("r"))
        assertNull(storedRoot("r"))
        assertEquals(2, ledger().size, "the rest of the page is kept: the cursor moves past it")
    }

    /**
     * A block served behind a fence that the update shows to be a held service's: its row says
     * so from then on, or the realm would read as still draining what waited behind the fence
     * and no pull would count as complete until the next update.
     */
    @Test
    fun aRowServedBehindAFenceIsRelabelledWhenItTurnsOutToBeHeld() {
        hold.setAside(null, rootCurrent("r"), setOf(ROOT_SERVICE))
        hold.setAside(null, leafAhead("a"), setOf(HeldBlock.BEHIND_A_FENCE))
        restart()
        assertTrue(hold.keepsUnappliedRows(null))

        assertFalse(replayAll())

        assertEquals(listOf(setOf(LEAF_SERVICE)), ledger().map { it.serviceIds() })
        assertEquals(setOf(LEAF_SERVICE), hold.held(null))
        assertFalse(hold.keepsUnappliedRows(null), "only a leaf's rows are kept")
        restart()
        assertFalse(hold.keepsUnappliedRows(null), "and the label is the stored one")
    }

    @Test
    fun aRealmsWholeLedgerIsAppliedAfterTheUpdateAndTheFenceIsGone() {
        // As the build before the update left it: one block that fenced the realm, and the rest
        // of its page behind it. This build reads both.
        hold.setAside(null, rootCurrent("r"), setOf(ROOT_SERVICE))
        hold.setAside(null, leafCurrent("a"), setOf(HeldBlock.BEHIND_A_FENCE))
        restart()
        assertEquals(listOf(ROOT_SERVICE), hold.fencedBy(null))

        assertFalse(replayAll())

        assertTrue(storedRoot("r") != null)
        assertEquals("old", storedLeafText("a"))
        assertEquals(emptyList(), ledger())
        assertEquals(emptyList(), hold.fencedBy(null))
    }

    @Test
    fun aPullDoesNotOvertakeWhatStillWaitsBehindAFence() {
        hold.setAside(null, rootCurrent("r"), setOf(ROOT_SERVICE))
        hold.setAside(null, leafCurrent("a", "first"), setOf(HeldBlock.BEHIND_A_FENCE))
        hold.setAside(null, leafCurrent("b"), setOf(HeldBlock.BEHIND_A_FENCE))
        restart()
        assertTrue(replayAll(limit = 1), "the fencing block is applied, two wait")

        processor.processSyncBlock(leafCurrent("a", "second")) // the pull of the same tick

        assertNull(storedLeafText("a"), "a newer write applied first would make the older one a loser")
        assertEquals(3, ledger().size)
        replayAll()
        assertEquals("second", storedLeafText("a"))
        assertEquals(emptyList(), ledger())
    }

    @Test
    fun aKeptBlockThatCannotBeReadBackIsKeptAndFencesItsRealm() {
        proxy.database.addToArray(
            ArrayDatabaseReference(
                arrayId = DataId.RelationDataId.create(proxy.tContext, HeldBlock.ID, SyncService.Collections.HELD_BLOCKS),
                isEntity = false,
                elementSchemaId = HeldBlock.ID,
            ),
            HeldBlock.create(proxy.tContext, null, "garbled", 0L, setOf(LEAF_SERVICE), byteArrayOf(1, 2, 3)),
        )
        restart()

        assertFalse(replayAll())

        assertEquals(1, ledger().size, "the cursor is past it: the row is the only copy")
        assertEquals(listOf(SchemaFenceStatus.CORE_SERVICE_ID), hold.fencedBy(null))
    }

    @Test
    fun aBlockFetchedByIdIsAppliedOnAFencedRealm() {
        processor.processSyncBlock(block(root("r"), ROOT_SERVICE to ROOT_VERSION + 1))

        processor.processFetchedBlock(leafCurrent("e"))
        processor.processFetchedBlock(leafAhead("f"))

        assertEquals("old", storedLeafText("e"), "what a fenced device fetches to keep pushing is not set aside")
        assertNull(storedLeafText("f"))
        assertEquals(1, ledger().size, "and a fetched block is never kept: the pull serves it again")
    }

    // --- shared realms ---

    private fun sharedProcessor(realmId: String, retired: List<RetiredRealmKeys> = emptyList(), keys: SyncManagerImpl = syncManager) =
        SyncProcessor(
            wireIdResolver = WireIdResolver(syncManager),
            sessionContext = proxy.sessionContext,
            syncManager = syncManager,
            cryptoManager = proxy.tContext.syncCryptoManager(),
            realmKeys = keys.getDerivedKeys()!!,
            realmId = realmId,
            realmRetiredKeys = retired,
            schemaHold = hold,
        )

    @Test
    fun whatIsHeldIsPerRealmAndTheGateIsPerDevice() {
        sharedProcessor("realm-x").processSyncBlock(leafAhead("a"))
        processor.processSyncBlock(block(root("r"), ROOT_SERVICE to ROOT_VERSION + 1))

        assertEquals(setOf(LEAF_SERVICE), hold.held("realm-x"))
        assertEquals(emptySet(), hold.held(null))
        assertEquals(emptyList(), hold.fencedBy("realm-x"))
        assertEquals(listOf(ROOT_SERVICE), hold.fencedBy(null))
        assertFailsWith<TenshuException> { proxy.sessionContext.saveData(leaf("mine", "x")) }

        restart()
        assertEquals(setOf(LEAF_SERVICE), hold.held("realm-x"), "a row remembers its realm")

        hold.clear("realm-x")
        assertEquals(1, ledger().size, "leaving one realm leaves the others' rows")
        proxy.sessionContext.saveData(leaf("mine", "x"))

        hold.clearAll()
        assertEquals(emptyList(), ledger())
        assertEquals(emptyList(), hold.fencedBy(null))
    }

    @Test
    fun aRetiredKeysBlockPastItsCutoffIsRejectedAndNeverKept() {
        val current = SyncManagerImpl(
            context = proxy.tContext,
            cryptoManager = proxy.tContext.syncCryptoManager(),
            storageDelegate = InMemorySecureStorageDelegate(),
        ).also { it.initialize("another phrase") }
        val shared = sharedProcessor(
            realmId = "realm-x",
            retired = listOf(RetiredRealmKeys(syncManager.getDerivedKeys()!!, retiredAtMs = 0L)),
            keys = current,
        )

        // Sealed under the key that was retired, long after, and claiming to be ahead on everything.
        shared.processSyncBlock(
            block(root("r"), ROOT_SERVICE to Int.MAX_VALUE, formatVersion = Int.MAX_VALUE, at = 100_000_000_000L)
        )

        assertEquals(emptyList(), ledger(), "a removed member's block must not be able to fence the realm")
        assertEquals(emptyList(), hold.fencedBy("realm-x"))
        assertNull(storedRoot("r"))
    }

    @Test
    fun forgettingARealmEmptiesItsLedger() {
        processor.processSyncBlock(leafAhead("a"))

        hold.clear(null)

        assertEquals(emptyList(), ledger())
        assertEquals(emptySet(), hold.held(null))
        proxy.sessionContext.saveData(leaf("mine", "x"))
    }

    // --- several processes over one store (an iOS shared replica, §8.8) ---

    /** Another process's hold and processor over the same store, with its own index. */
    private fun sibling(): Pair<SchemaHold, SyncProcessor> {
        val siblingHold = SchemaHold(proxy.sessionContext)
        return siblingHold to SyncProcessor(
            wireIdResolver = WireIdResolver(syncManager),
            sessionContext = proxy.sessionContext,
            syncManager = syncManager,
            cryptoManager = proxy.tContext.syncCryptoManager(),
            schemaHold = siblingHold,
        )
    }

    @Test
    fun aBlockASiblingSetAsideIsHeldHereFromTheNextRefresh() {
        assertEquals(emptySet(), hold.held(null)) // this process has read an empty ledger
        val (_, theirs) = sibling()

        theirs.processSyncBlock(leafAhead("a"))
        proxy.sessionContext.saveData(leaf("mine", "x")) // not known here yet
        hold.refresh()

        assertEquals(setOf(LEAF_SERVICE), hold.held(null))
        assertFailsWith<TenshuException> { proxy.sessionContext.saveData(leaf("mine", "y")) }
        processor.processSyncBlock(leafCurrent("b"))
        assertNull(storedLeafText("b"), "a readable block does not overtake the one the sibling set aside")
    }

    @Test
    fun twoProcessesNeverGiveOutTheSameOrder() {
        assertEquals(emptySet(), hold.held(null))
        val (theirHold, theirs) = sibling()
        assertEquals(emptySet(), theirHold.held(null))

        theirs.processSyncBlock(leafAhead("a"))
        processor.processSyncBlock(leafAhead("b")) // no refresh in between
        theirs.processSyncBlock(leafAhead("c"))

        assertEquals(listOf(0L, 1L, 2L), ledger().map { it.order.get() }.sorted())
    }

    @Test
    fun whatASiblingReplayedIsReleasedHereFromTheNextRefresh() {
        setAsideByAnOlderBuild(leafCurrent("a", "kept"))
        assertEquals(setOf(LEAF_SERVICE), hold.held(null))
        val (theirHold, theirs) = sibling()

        assertFalse(theirHold.replay(null, 64, theirs::replayHeldBlock))
        assertFailsWith<TenshuException>("not known here yet") { proxy.sessionContext.saveData(leaf("mine", "x")) }
        hold.refresh()

        assertEquals(emptySet(), hold.held(null))
        proxy.sessionContext.saveData(leaf("mine", "x"))
        assertEquals("kept", storedLeafText("a"))
    }

    /** This process deleting its own rows must not hide a row the sibling added meanwhile. */
    @Test
    fun aRowASiblingAddedDuringThisReplayIsStillFound() {
        setAsideByAnOlderBuild(leafCurrent("a", "kept"))
        assertEquals(setOf(LEAF_SERVICE), hold.held(null))
        val (_, theirs) = sibling()
        theirs.processSyncBlock(leafAhead("z"))

        replayAll() // applies and deletes "a"; knows nothing of the sibling's row
        hold.refresh()

        assertEquals(setOf(LEAF_SERVICE), hold.held(null))
        assertEquals(1, ledger().size)
    }

    /** A pass that ended starts again for a row that lands behind it. */
    @Test
    fun aBlockSetAsideAfterThePassEndedIsStillHandedBack() {
        assertFalse(replayAll())
        hold.setAside(null, leafCurrent("late", "kept"), setOf(LEAF_SERVICE))

        replayAll()

        assertEquals("kept", storedLeafText("late"))
        assertEquals(emptyList(), ledger())
    }

    @Test
    fun forgettingARealmTakesTheRowsASiblingSetAside() {
        assertEquals(emptySet(), hold.held(null))
        val (theirHold, theirs) = sibling()
        theirs.processSyncBlock(leafAhead("a"))

        hold.clear(null)

        assertEquals(emptyList(), ledger())
        theirHold.refresh()
        assertEquals(emptySet(), theirHold.held(null))
    }

    @Test
    fun aRefreshKeepsWhatTheEpochHolds() {
        hold.setEpochAhead(null, listOf(LEAF_SERVICE))
        val (_, theirs) = sibling()
        theirs.processSyncBlock(block(root("r"), ROOT_SERVICE to ROOT_VERSION + 1))

        hold.refresh()

        assertTrue(LEAF_SERVICE in hold.held(null))
        assertEquals(listOf(ROOT_SERVICE), hold.fencedBy(null))
    }
}

/**
 * The scheduler's half of the hold: the cursor moves past a block that was set aside, the realm
 * keeps pulling unless the block fences it, and a tick replays the ledger.
 */
class SchemaHoldSchedulerTest {

    private val relayCursor = 42L

    private class Fixture(
        val proxy: TestProxy,
        val scheduler: SyncScheduler,
        val syncManager: SyncManagerImpl,
        val pullCount: () -> Int,
        val health: SyncHealthHolder,
        val realms: RealmRegistry,
    )

    private fun TestProxy.leaf(name: String, text: String): Data =
        tContext.create(type = LEAF_ID, fields = listOf(name.toTString(tContext), text.toTString(tContext)))

    private fun TestProxy.block(manager: SyncManagerImpl, id: String, value: Data, vararg versions: Pair<String, Int>): SyncBlock =
        EnvelopeAuth.sealSyncBlock(
            crypto = tContext.syncCryptoManager(),
            context = tContext,
            blockId = id,
            ownerId = "user-1",
            hlc = HybridLogicalClock.create(tContext, physicalTime = 2000L, logicalCounter = 0L, deviceId = "device-remote"),
            targetEntityIdHash = null,
            plaintext = BlockPayloadEnvelope.seal(
                BinarySerializer(schemaRegistry).serialize(DataBlockPayload.create(tContext, propertyId = null, value = value)),
                BinarySerializer(schemaRegistry).serialize(
                    VersionVector.create(
                        context = tContext,
                        coreVersion = TENSHU_STORAGE_FORMAT_VERSION,
                        services = versions.map { (service, version) -> ServiceVersion.create(tContext, service, version) },
                    )
                ),
            ),
            identityKey = manager.getDerivedKeys()!!.sharedIdentityKey,
        )

    /** [served] builds the one page the relay answers the first pull with; [before] runs ahead of the wiring. */
    private suspend fun TestScope.fixture(
        before: (TestProxy, SyncManagerImpl) -> Unit = { _, _ -> },
        served: (TestProxy, SyncManagerImpl) -> List<SyncBlock>,
    ): Fixture {
        val proxy = TestProxy(schemaRegistry = createSyntheticTestRegistry(), coroutineScope = this)
        proxy.schemaRegistry.registerConfig(syncServiceCommonModule)
        proxy.schemaRegistry.registerConfig(holdLeafModule)
        proxy.schemaRegistry.registerConfig(holdRootModule)
        val crypto = proxy.tContext.syncCryptoManager()
        val syncManager = SyncManagerImpl(
            cryptoManager = crypto,
            storageDelegate = InMemorySecureStorageDelegate(),
            context = proxy.tContext,
        )
        syncManager.initialize("mock phrase")
        before(proxy, syncManager)
        val page = served(proxy, syncManager)

        val pulls = intArrayOf(0)
        fun implementation(answer: (SessionContext) -> Data?) = object : SyncOperationImplementation {
            override fun <T : Data?> execute(
                sessionContext: SessionContext,
                operationContext: OperationContext?,
                implementationFactory: OperationImplementationFactory,
                caller: Any?,
                params: Map<String, Data>?,
            ): T {
                @Suppress("UNCHECKED_CAST")
                return answer(sessionContext) as T
            }
        }
        proxy.additionalImplementations[PushBlock.ID] = implementation { null }
        proxy.additionalImplementations[GetChanges.ID] = implementation { session ->
            ChangesResponse.create(
                context = session.context,
                blocks = if (pulls[0]++ == 0) page else emptyList(),
                peerTips = emptyList(),
                nextCursor = relayCursor,
            )
        }
        proxy.additionalImplementations[GetTombstones.ID] = implementation { session ->
            TombstonesResponse.create(context = session.context, tombstones = emptyList(), nextCursor = relayCursor)
        }
        val health = SyncHealthHolder()
        val components = proxy.sessionContext.initSyncService(
            syncManager,
            crypto,
            syncGate = SyncGate { true },
            storageGate = SyncGate { true },
            startBackgroundLoops = false,
            platformScheduler = NoOpPlatformScheduler,
            syncHealthHolder = health,
        )
        return Fixture(proxy, components.scheduler, syncManager, pullCount = { pulls[0] }, health = health, realms = components.realmRegistry)
    }

    private fun Fixture.storedLeafText(name: String): String? = (
        proxy.database.getData(DataId.StringDataId.create(proxy.tContext, LEAF_ID, name)) as? CompositeDto
        )?.getField<TString>(LEAF_TEXT)?.get()

    private fun Fixture.fenced(): Boolean = (
        proxy.sessionContext.database.getData(
            DataId.StringDataId.create(proxy.tContext, SchemaFenceStatus.ID, SchemaFenceStatus.SINGLETON_KEY)
        ) as? SchemaFenceStatus
        )?.fenced?.get() == true

    @Test
    fun aHeldBlockLetsTheCursorMoveAndTheRealmKeepPulling() = runTest {
        val f = fixture { proxy, manager ->
            listOf(
                proxy.block(manager, "ahead", proxy.leaf("a", "new"), LEAF_SERVICE to LEAF_VERSION + 1),
                proxy.block(
                    manager, "other",
                    proxy.tContext.create(type = ROOT_ID, fields = listOf("r".toTString(proxy.tContext))),
                    ROOT_SERVICE to ROOT_VERSION,
                ),
            )
        }
        try {
            f.scheduler.tickOnce()

            assertNull(f.storedLeafText("a"))
            assertTrue(
                f.proxy.database.getData(DataId.StringDataId.create(f.proxy.tContext, ROOT_ID, "r")) != null,
                "the rest of the page is applied",
            )
            assertEquals(relayCursor, f.syncManager.lastSyncTimestamp, "the cursor passes a block that is kept in the ledger")
            assertFalse(f.fenced(), "a held service is not a fenced device")
            // The gate the production wiring installs, not one a test put there.
            assertFailsWith<TenshuException> { f.proxy.sessionContext.saveData(f.proxy.leaf("mine", "x")) }

            f.scheduler.tickOnce()
            assertEquals(2, f.pullCount(), "and the realm pulls again on the next tick")
        } finally {
            f.scheduler.stop()
        }
    }

    private fun Fixture.heldInTheStatusRow(): List<String>? = proxy.database.getArrayData(
        ArrayDatabaseReference(
            arrayId = DataId.RelationDataId.create(proxy.tContext, TList.ID, SyncService.Relations.SCHEMA_HOLD),
            isEntity = false,
            elementSchemaId = SchemaHoldStatus.ID,
        )
    )?.toList().orEmpty().filterIsInstance<SchemaHoldStatus>().singleOrNull()?.heldServices()

    /**
     * The surface's source (§4.6): the tick that pulls the block is the tick that says so, in
     * the row apps read and to the holder the tray and the iOS runtimes read.
     */
    @Test
    fun theTickThatHoldsAServiceSaysSoInTheStatusRowAndToTheHealthHolder() = runTest {
        val f = fixture { proxy, manager ->
            listOf(proxy.block(manager, "ahead", proxy.leaf("a", "new"), LEAF_SERVICE to LEAF_VERSION + 1))
        }
        try {
            assertNull(f.health.observeSchemaHold().value, "unknown before the first tick")

            f.scheduler.tickOnce()

            assertEquals(listOf(LEAF_SERVICE), f.heldInTheStatusRow())
            assertEquals(listOf(LEAF_SERVICE), f.health.observeSchemaHold().value)
            assertEquals(emptyList(), f.health.observeSchemaFence().value, "held is not fenced")
        } finally {
            f.scheduler.stop()
        }
    }

    /**
     * A tick that returns before the pull still publishes: forgetting the device empties the
     * hold and leaves sync disabled, and the row must not keep naming the service.
     */
    @Test
    fun aTickThatDoesNotPullStillPublishesTheHold() = runTest {
        val f = fixture { proxy, manager ->
            listOf(proxy.block(manager, "ahead", proxy.leaf("a", "new"), LEAF_SERVICE to LEAF_VERSION + 1))
        }
        try {
            f.scheduler.tickOnce()
            assertEquals(listOf(LEAF_SERVICE), f.heldInTheStatusRow())

            f.syncManager.lock()
            f.realms.unregisterAll()
            f.scheduler.tickOnce()

            assertEquals(1, f.pullCount(), "locked: this tick did not pull")
            assertEquals(emptyList(), f.heldInTheStatusRow())
            assertEquals(emptyList(), f.health.observeSchemaHold().value)
        } finally {
            f.scheduler.stop()
        }
    }

    /**
     * The page that fences the realm is short, and its later rows were set aside unapplied: a
     * re-invitation's key among them is not here yet, so whatever waits for a complete pull
     * before it acts on a revocation must go on waiting.
     */
    @Test
    fun aPullThatSetRowsAsideBehindAFenceIsNotACompletePull() = runTest {
        val f = fixture { proxy, manager ->
            listOf(
                proxy.block(
                    manager, "ahead",
                    proxy.tContext.create(type = ROOT_ID, fields = listOf("r".toTString(proxy.tContext))),
                    ROOT_SERVICE to ROOT_VERSION + 1,
                ),
                proxy.block(manager, "behind", proxy.leaf("a", "current"), LEAF_SERVICE to LEAF_VERSION),
            )
        }
        try {
            val before = f.realms.personalPulls.observe()

            f.scheduler.tickOnce()

            assertNull(f.storedLeafText("a"), "served behind the fence, so not applied")
            assertFalse(f.realms.personalPulls.completeSince(before))
        } finally {
            f.scheduler.stop()
        }
    }

    /** A service held alone is a leaf: nothing waits on its rows, so the pull that held it is complete. */
    @Test
    fun aPullThatOnlyHeldAServiceIsACompletePull() = runTest {
        val f = fixture { proxy, manager ->
            listOf(proxy.block(manager, "ahead", proxy.leaf("a", "new"), LEAF_SERVICE to LEAF_VERSION + 1))
        }
        try {
            val before = f.realms.personalPulls.observe()

            f.scheduler.tickOnce()

            assertTrue(f.realms.personalPulls.completeSince(before))
        } finally {
            f.scheduler.stop()
        }
    }

    @Test
    fun aBlockThatFencesTheRealmStopsItsNextPull() = runTest {
        val f = fixture { proxy, manager ->
            listOf(
                proxy.block(
                    manager, "ahead",
                    proxy.tContext.create(type = ROOT_ID, fields = listOf("r".toTString(proxy.tContext))),
                    ROOT_SERVICE to ROOT_VERSION + 1,
                ),
            )
        }
        try {
            f.scheduler.tickOnce()
            f.scheduler.tickOnce()

            assertEquals(1, f.pullCount(), "fenced by the block itself, with no epoch row yet")
            assertTrue(f.fenced())
        } finally {
            f.scheduler.stop()
        }
    }

    @Test
    fun aTickReplaysWhatAnEarlierBuildSetAside() = runTest {
        val f = fixture(
            before = { proxy, manager ->
                SchemaHold(proxy.sessionContext).setAside(
                    realmId = null,
                    block = proxy.block(manager, "kept", proxy.leaf("a", "kept"), LEAF_SERVICE to LEAF_VERSION),
                    services = setOf(LEAF_SERVICE),
                )
            },
            served = { _, _ -> emptyList() },
        )
        try {
            assertFailsWith<TenshuException>("held from the ledger, before the first tick") {
                f.proxy.sessionContext.saveData(f.proxy.leaf("mine", "x"))
            }

            f.scheduler.tickOnce()

            assertEquals("kept", f.storedLeafText("a"))
            f.proxy.sessionContext.saveData(f.proxy.leaf("mine", "x"))
        } finally {
            f.scheduler.stop()
        }
    }
    /** More than one slice is handed back in a tick: the release does not take a tick per slice. */
    @Test
    fun aTickDrainsMoreThanOneSlice() = runTest {
        val kept = 150
        val f = fixture(
            before = { proxy, manager ->
                val earlier = SchemaHold(proxy.sessionContext)
                repeat(kept) { i ->
                    earlier.setAside(
                        realmId = null,
                        block = proxy.block(manager, "kept-$i", proxy.leaf("row-$i", "kept"), LEAF_SERVICE to LEAF_VERSION),
                        services = setOf(LEAF_SERVICE),
                    )
                }
            },
            served = { _, _ -> emptyList() },
        )
        try {
            f.scheduler.heldReplayBudget = Duration.INFINITE
            f.scheduler.tickOnce()

            assertEquals("kept", f.storedLeafText("row-${kept - 1}"))
            f.proxy.sessionContext.saveData(f.proxy.leaf("mine", "x"))
        } finally {
            f.scheduler.stop()
        }
    }

    /** What a sibling process set aside closes this process's gate at its next tick. */
    @Test
    fun aTickReadsWhatASiblingSetAside() = runTest {
        val f = fixture(served = { _, _ -> emptyList() })
        try {
            f.scheduler.tickOnce()
            f.proxy.sessionContext.saveData(f.proxy.leaf("mine", "x"))
            SchemaHold(f.proxy.sessionContext).setAside(
                realmId = null,
                block = f.proxy.block(f.syncManager, "theirs", f.proxy.leaf("a", "new"), LEAF_SERVICE to LEAF_VERSION + 1),
                services = setOf(LEAF_SERVICE),
            )

            f.scheduler.tickOnce()

            assertFailsWith<TenshuException> { f.proxy.sessionContext.saveData(f.proxy.leaf("mine", "y")) }
        } finally {
            f.scheduler.stop()
        }
    }
}
