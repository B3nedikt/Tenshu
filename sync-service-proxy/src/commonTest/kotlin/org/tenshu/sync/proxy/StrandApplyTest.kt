package org.tenshu.sync.proxy

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.parser.BinarySerializer
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.common.proxy.db.InMemoryObjectStore
import org.tenshu.core.common.proxy.db.ObjectStore
import org.tenshu.core.entity.DataId
import org.tenshu.core.file.File
import org.tenshu.core.file.Folder
import org.tenshu.core.security.syncCryptoManager
import org.tenshu.file.common.fileServiceCommonModule
import org.tenshu.identity.DeviceRecord
import org.tenshu.identity.common.identityServiceCommonModule
import org.tenshu.sync.DataBlockPayload
import org.tenshu.sync.DeleteBlock
import org.tenshu.sync.SyncBlock
import org.tenshu.sync.SyncService
import org.tenshu.sync.common.BlockPayloadEnvelope
import org.tenshu.sync.common.EnvelopeAuth
import org.tenshu.sync.common.FirstPullMarker
import org.tenshu.sync.common.SyncBlockEmitter
import org.tenshu.sync.common.SyncMetadata
import org.tenshu.sync.common.syncServiceCommonModule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [StrandApply] over rows with a recorded tombstone that was never applied.
 *
 * The rows are made the way production made them: two client sessions over one sync engine, the
 * later one saving with the shared [TombstoneRegistry] absent from its observers. Such a row is
 * emitted and stamped ([TombstoneRegistry.recordEmittedWrite]) but not indexed, so a peer's
 * tombstone for it is recorded and deletes nothing.
 */
class StrandApplyTest {

    /** An in-memory store that pages by type, as the SQLite stores do. */
    private class PagingStore(private val rows: InMemoryObjectStore = InMemoryObjectStore()) : ObjectStore by rows {
        var scans = 0
        var enumerates = true
        val removed = mutableListOf<Long>()

        /** Runs once, after the next scan has taken a page with rows in it and before the caller sees it. */
        var afterNextScan: (() -> Unit)? = null

        fun typed(typeId: String): List<ObjectStore.DbEntry> = rows.rowsOfTypes(setOf(typeId))

        override fun removeObject(dataIdHash: Long) {
            removed += dataIdHash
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

    private class Fixture(scope: TestScope, strandApplyEnabled: Boolean = true) {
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
        val crypto = proxy.tContext.syncCryptoManager()
        val syncManager = SyncManagerImpl(
            cryptoManager = crypto,
            storageDelegate = InMemorySecureStorageDelegate(),
            context = proxy.tContext,
        ).apply { initialize(PHRASE) }
        private val runtime = SyncEngineHolder().also { it.strandApplyEnabled = strandApplyEnabled }
        private val processorHolder = SyncProcessorHolder()
        /** Each session's own emitter: its part of the engine's [SyncObserver], or the engine's part for the builder. */
        val observers = mutableMapOf<String, SyncBlockEmitter>()

        /** What [sessionTheRegistryDoesNotObserve] put in the registry's place, once it has. */
        private var hiding: TombstoneRegistryHiddenFrom? = null

        /** The session that builds the runtime; its context is the one ingest and the pass use. */
        val control: ExecutionContext = session("control")
        val components: SyncProxyComponents get() = requireNotNull(runtime.engine).components
        val registry: TombstoneRegistry get() = components.tombstoneRegistry
        val processor: SyncProcessor get() = requireNotNull(processorHolder.processor)

        /** What the pass is told about the store's history; the scheduler's own answer in [theSyncCycleRunsThePass]. */
        var historyPulled = true

        fun session(clientId: String): ExecutionContext =
            proxy.clientRegistry.getExecutionContext(clientId).also {
                observers[clientId] = it.initSyncService(
                    syncManager,
                    crypto,
                    syncProcessorHolder = processorHolder,
                    engineHolder = runtime,
                    // As every host passes it: what makes `initSyncService` install the pass.
                    objectStore = store,
                    startBackgroundLoops = false,
                    platformScheduler = NoOpPlatformScheduler,
                ).sessionEmitter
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

        fun fileId(path: String): DataId = DataId.StringDataId.create(proxy.tContext, File.ID, path)

        fun wireName(dataId: DataId): String = dataId.wireIdIn(syncManager)

        fun wireName(path: String): String = wireName(fileId(path))

        fun row(path: String) = proxy.database.getData(fileId(path))

        fun ingestTombstoneFor(dataId: DataId): DeleteBlock = EnvelopeAuth.tagTombstone(
            proxy.tContext,
            DeleteBlock.create(
                context = proxy.tContext,
                blockId = "delete-${wireName(dataId)}-${store.scans}-${removedOrSeen++}",
                ownerId = requireNotNull(syncManager.currentOwnerId),
                hlc = syncManager.hlcManager.tick(),
                targetEntityIdHash = wireName(dataId),
                targetEntityType = TombstoneWireType.NON_DEVICE,
            ),
            requireNotNull(syncManager.getDerivedKeys()).sharedIdentityKey,
        ).also(processor::processDeleteBlock)

        private var removedOrSeen = 0

        /**
         * ⚠ `File` stands in for a listed leaf type: this module cannot build the feature modules'
         * rows. The real list is checked in `:system-test-utils` (`StrandApplyTypesTest`).
         */
        fun strandApply(
            eligibleTypes: Set<String> = setOf(File.ID),
            pageRows: Int = StrandApply.PAGE,
            typesPerPass: Int = StrandApply.TYPES_PER_PASS,
            enabled: Boolean = true,
        ) = StrandApply(
            executionContext = control,
            syncManager = syncManager,
            tombstoneRegistry = registry,
            wireIds = WireIdResolver(syncManager) { components.realmRegistry },
            syncObserver = components.syncObserver,
            objectStore = store,
            historyPulled = { historyPulled },
            eligibleTypes = eligibleTypes,
            enabled = enabled,
            pageRows = pageRows,
            typesPerPass = typesPerPass,
        )

        /** Runs [pass] to the end of its walk and returns the passes it took. */
        suspend fun walk(pass: StrandApply = strandApply()): List<StrandApply.Pass> = buildList {
            while (true) {
                val one = pass.runOnce() ?: break
                add(one)
                if (one.done) break
                check(size < 10_000) { "the walk does not end" }
            }
        }

        private fun queue(relation: String, type: String) = ArrayDatabaseReference(
            arrayId = DataId.RelationDataId.create(context = proxy.tContext, type = type, relationId = relation),
            isEntity = false,
            elementSchemaId = type,
        )

        fun pendingBlocks(): List<SyncBlock> =
            proxy.database.getArrayData(queue(SyncService.Collections.PENDING_BLOCKS, SyncBlock.ID))
                ?.toList().orEmpty().filterIsInstance<SyncBlock>()

        /** Everything queued for the relay: what a second device would be sent. */
        fun outbound(): List<String> =
            pendingBlocks().map { "block:" + it.blockId.get() } +
                proxy.database.getArrayData(queue(SyncService.Collections.PENDING_TOMBSTONES, DeleteBlock.ID))
                    ?.toList().orEmpty().filterIsInstance<DeleteBlock>().map { "tombstone:" + it.blockId.get() }

        /** A row saved before the registry observed its session, then deleted by a peer: stranded. */
        suspend fun strand(mail: ExecutionContext, path: String): DeleteBlock {
            save(mail, "mail", path)
            return strandExisting(fileId(path))
        }

        fun strandExisting(dataId: DataId): DeleteBlock {
            val tombstone = ingestTombstoneFor(dataId)
            assertNotNull(proxy.database.getData(dataId), "the fixture must reproduce the stranded row")
            assertNotNull(registry.recordedTombstoneHlc(wireName(dataId)), "its tombstone is recorded")
            assertNull(registry.resolveDataId(wireName(dataId)), "and the row is not in the index")
            return tombstone
        }

        fun kept(passes: List<StrandApply.Pass>, reason: StrandDecision.Reason): Int = passes.sumOf { it.kept[reason] ?: 0 }

        companion object {
            const val PHRASE = "mock phrase"
        }
    }

    @Test
    fun aStrandedRowThatPassesTheTest_isDeleted_queuesNothingAndMovesNoClock() = runTest {
        val fixture = Fixture(this)
        val mail = fixture.sessionTheRegistryDoesNotObserve("mail")
        fixture.strand(mail, "/stranded")
        fixture.save(mail, "mail", "/live")
        val outbound = fixture.outbound()
        assertTrue(outbound.any { it.startsWith("block:") }, "the fixture must queue the rows' own blocks")
        val clock = fixture.syncManager.hlcManager.current().toString()

        val passes = fixture.walk()
        // Whatever an emit would have queued has been queued by now.
        fixture.observers.values.forEach { it.awaitEmitIdle() }

        assertNull(fixture.row("/stranded"), "a row older than its recorded tombstone survived the pass")
        assertNotNull(fixture.row("/live"), "a row with no tombstone was deleted")
        assertEquals(1, passes.sumOf { it.applied })
        assertTrue(passes.last().done)
        assertEquals(outbound, fixture.outbound(), "the pass queued a block or a tombstone for peers")
        assertEquals(clock, fixture.syncManager.hlcManager.current().toString(), "the pass moved the clock")
        // What an on-time ingest leaves: the tombstone still recorded and nothing above it (a local
        // delete would have left a marker at "now"), no stamp, no index entry.
        assertEquals(
            fixture.registry.recordedTombstoneHlc(fixture.wireName("/stranded")).toString(),
            fixture.registry.tombstoneHlcFor(fixture.wireName("/stranded")).toString(),
            "the delete left a local-delete marker above the tombstone",
        )
        assertNotNull(fixture.registry.recordedTombstoneHlc(fixture.wireName("/stranded")))
        assertNull(fixture.registry.localWriteHlc(fixture.wireName("/stranded")))
        assertNull(fixture.registry.resolveDataId(fixture.wireName("/stranded")))
    }

    /** The block path's tombstone-first rule: the row's own old block, served again, is refused. */
    @Test
    fun aDeletedRowDoesNotComeBack_whenItsOwnOldBlockIsServedAgain() = runTest {
        val fixture = Fixture(this)
        val mail = fixture.sessionTheRegistryDoesNotObserve("mail")
        fixture.strand(mail, "/stranded")
        val ownBlock = fixture.pendingBlocks().single { it.targetEntityIdHash?.get() == fixture.wireName("/stranded") }
        fixture.walk()
        assertNull(fixture.row("/stranded"))

        fixture.processor.processSyncBlock(ownBlock)

        assertNull(fixture.row("/stranded"), "the deleted row was re-created by its own older block")
    }

    /** A stamp left from an earlier life, and an ingest on record: its recorded age is not its own. */
    @Test
    fun aRowThatWasOnceIngested_isKept() = runTest {
        val fixture = Fixture(this)
        val mail = fixture.sessionTheRegistryDoesNotObserve("mail")
        fixture.strand(mail, "/once-ingested")
        fixture.proxy.database.saveData(
            SyncMetadata.create(fixture.proxy.tContext, fixture.syncManager.hlcManager.current(), fixture.wireName("/once-ingested"))
        )

        val passes = fixture.walk()

        assertNotNull(fixture.row("/once-ingested"), "a once-ingested row was deleted on its first life's age")
        assertEquals(1, fixture.kept(passes, StrandDecision.Reason.ONCE_INGESTED))
        assertNull(fixture.registry.resolveDataId(fixture.wireName("/once-ingested")), "a kept row was indexed")
    }

    /** The same row made by a real ingest, a delete and a re-creation through an unobserved session. */
    @Test
    fun aRowIngestedDeletedAndCreatedAgainThroughAnUnobservedSession_isKept() = runTest {
        val fixture = Fixture(this)
        val mail = fixture.sessionTheRegistryDoesNotObserve("mail")
        val file = File.create(fixture.proxy.tContext, "/second-life")
        fixture.processor.processSyncBlock(
            EnvelopeAuth.sealSyncBlock(
                crypto = fixture.crypto,
                context = fixture.proxy.tContext,
                blockId = "first-life",
                ownerId = requireNotNull(fixture.syncManager.currentOwnerId),
                hlc = fixture.syncManager.hlcManager.tick(),
                targetEntityIdHash = fixture.wireName("/second-life"),
                plaintext = BlockPayloadEnvelope.seal(
                    BinarySerializer().serialize(DataBlockPayload.create(fixture.proxy.tContext, propertyId = null, value = file)),
                    fixture.proxy.versionStampBytes(),
                ),
                identityKey = requireNotNull(fixture.syncManager.getDerivedKeys()).sharedIdentityKey,
            )
        )
        assertNotNull(fixture.row("/second-life"), "the fixture's block must be ingested")
        assertNotNull(fixture.registry.ingestedHlc(fixture.wireName("/second-life")))
        fixture.control.deleteData(fixture.fileId("/second-life"))
        fixture.strand(mail, "/second-life")

        val passes = fixture.walk()

        assertNotNull(fixture.row("/second-life"), "a row in its second life was deleted on its first life's record")
        assertEquals(0, passes.sumOf { it.applied })
    }

    /** A row written past every observer has no recorded write: unknown is never read as older. */
    @Test
    fun aRowWithNoRecordedWrite_isKept() = runTest {
        val fixture = Fixture(this)
        fixture.proxy.database.saveData(File.create(fixture.proxy.tContext, "/unstamped"))
        fixture.strandExisting(fixture.fileId("/unstamped"))

        val passes = fixture.walk()

        assertNotNull(fixture.row("/unstamped"), "a row with no recorded write was deleted on a guess")
        assertEquals(1, fixture.kept(passes, StrandDecision.Reason.UNSTAMPED))
        assertNull(fixture.registry.resolveDataId(fixture.wireName("/unstamped")), "a kept row was indexed")
    }

    @Test
    fun aRowWrittenAfterItsTombstone_isKeptAndIndexed_andStaysWhenTheTombstoneIsServedAgain() = runTest {
        val fixture = Fixture(this)
        val mail = fixture.sessionTheRegistryDoesNotObserve("mail")
        val tombstone = fixture.strand(mail, "/saved-again")
        fixture.save(mail, "mail", "/saved-again")

        val passes = fixture.walk()

        assertNotNull(fixture.row("/saved-again"), "a row written after its tombstone was deleted")
        assertEquals(1, passes.sumOf { it.indexed })
        assertEquals(fixture.fileId("/saved-again"), fixture.registry.resolveDataId(fixture.wireName("/saved-again")), "the winner was not indexed")

        fixture.processor.processDeleteBlock(tombstone)
        assertNotNull(fixture.row("/saved-again"), "the same tombstone, served again, deleted a row newer than it")

        // And a delete made from now on finds it.
        fixture.ingestTombstoneFor(fixture.fileId("/saved-again"))
        assertNull(fixture.row("/saved-again"))
    }

    /** ⚠⚠ Condition 4: a save whose emit has not run has not raised the stamp yet. The page waits for it. */
    @Test
    fun aRowWithASaveStillInASessionsEmitQueue_isNotDeleted() = runTest {
        val fixture = Fixture(this)
        val mail = fixture.sessionTheRegistryDoesNotObserve("mail")
        fixture.strand(mail, "/edit-in-flight")
        // Saved, and nothing has run the emit: the stamp still reads the write before the tombstone.
        mail.saveData(File.create(fixture.proxy.tContext, "/edit-in-flight"))

        fixture.walk()

        assertNotNull(fixture.row("/edit-in-flight"), "a row was deleted with a save still in its session's emit queue")
    }

    /**
     * ⚠⚠ Condition 4: `saveData` writes the row, lets go of the lock, and only then tells its
     * observers. A pass that runs in between sees the new row with the old stamp.
     */
    /** Marking costs every save a lock acquisition, so it lasts only as long as the walk that reads it. */
    @Test
    fun savesAreMarkedOnlyWhileTheWalkHasWorkLeft() = runTest {
        val fixture = Fixture(this)
        val drive = fixture.session("drive")
        val pass = fixture.strandApply()
        assertTrue(fixture.registry.trackSavesInFlight, "a pass that is about to judge rows does not have saves marked")

        fixture.walk(pass)

        assertTrue(!fixture.registry.trackSavesInFlight, "saves are still marked after the walk ended")
        val later = File.create(fixture.proxy.tContext, "/saved-after-the-walk")
        drive.proxy.observerRegistry.prepareSave(later, WriteOrigin.USER, null)
        assertTrue(!fixture.registry.saveInFlight(fixture.fileId("/saved-after-the-walk")), "a save was marked with nothing left to read the mark")
    }

    @Test
    fun aRowWhoseSaveIsBetweenItsWriteAndItsRecord_isKept() = runTest {
        val fixture = Fixture(this)
        val mail = fixture.sessionTheRegistryDoesNotObserve("mail")
        val drive = fixture.session("drive")
        fixture.strand(mail, "/being-saved")
        val edit = File.create(fixture.proxy.tContext, "/being-saved")

        // `ExecutionContext.saveData`, step by step, with a pass where another thread could run one.
        val prepared = drive.proxy.observerRegistry.prepareSave(edit, WriteOrigin.USER, null)
        fixture.proxy.database.saveData(edit)
        val passes = fixture.walk()
        drive.proxy.observerRegistry.onDataSaved(edit, WriteOrigin.USER, prepared)

        assertNotNull(fixture.row("/being-saved"), "a row was deleted between its write and the record of it")
        assertEquals(1, fixture.kept(passes, StrandDecision.Reason.QUEUED))
        assertTrue(!fixture.registry.saveInFlight(fixture.fileId("/being-saved")), "the mark outlived its save")
        assertEquals(fixture.fileId("/being-saved"), fixture.registry.resolveDataId(fixture.wireName("/being-saved")))
    }

    /** Saves that never finished leave their marks; past what the registry holds it cannot answer, and no pass runs. */
    @Test
    fun whenTheRegistryCannotSayWhichSavesAreUnderWay_thePassRefuses() = runTest {
        val fixture = Fixture(this)
        val mail = fixture.sessionTheRegistryDoesNotObserve("mail")
        val drive = fixture.session("drive")
        fixture.strand(mail, "/stranded")

        repeat(4_200) { drive.proxy.observerRegistry.prepareSave(File.create(fixture.proxy.tContext, "/never-written-$it"), WriteOrigin.USER, null) }
        assertTrue(fixture.registry.savesInFlightUnknown, "the fixture must overflow the registry's marks")

        assertNull(fixture.strandApply().runOnce(), "a pass ran without knowing which saves are under way")
        assertNull(fixture.store.loadStrandApplyCursor())
        assertNotNull(fixture.row("/stranded"))
    }

    /** ⚠⚠ Condition 4: a save made while the realm had no keys is held where nothing can read it. */
    @Test
    fun aRowSavedWhileTheRealmWasLocked_isKept() = runTest {
        val fixture = Fixture(this)
        val mail = fixture.sessionTheRegistryDoesNotObserve("mail")
        val drive = fixture.session("drive")
        fixture.strand(mail, "/edited-while-locked")

        fixture.syncManager.lock()
        drive.saveData(File.create(fixture.proxy.tContext, "/edited-while-locked"))
        fixture.syncManager.initialize(Fixture.PHRASE)
        val passes = fixture.walk()

        assertNotNull(fixture.row("/edited-while-locked"), "a row was deleted with a write held from a lock window")
        assertEquals(1, fixture.kept(passes, StrandDecision.Reason.QUEUED))
    }

    /** A session that ended while still listed has no consumer: its queue cannot be shown empty, and cannot hang the tick. */
    @Test
    fun aSessionThatCannotAnswer_refusesThePass() = runTest {
        val fixture = Fixture(this)
        val mail = fixture.sessionTheRegistryDoesNotObserve("mail")
        fixture.strand(mail, "/stranded")
        val ended = fixture.session("ended")
        // The session is cancelled and its Job held open: its part still listed, nobody consuming.
        val release = CompletableDeferred<Unit>()
        ended.sessionScope.launch(start = CoroutineStart.UNDISPATCHED) { withContext(NonCancellable) { release.await() } }
        ended.sessionScope.cancel()
        testScheduler.runCurrent()
        assertTrue(
            fixture.components.syncObserver.sessionParts().any { it === fixture.observers.getValue("ended") },
            "the fixture no longer keeps the ended session's part listed",
        )

        assertNull(fixture.strandApply().runOnce(), "a pass ran without every session's answer")
        assertNull(fixture.store.loadStrandApplyCursor())
        assertNotNull(fixture.row("/stranded"))
        release.complete(Unit)
    }

    /** ⚠⚠ Default-deny: a type that is not listed is neither deleted nor indexed, whatever the test says. */
    @Test
    fun aRowOfATypeThatIsNotListed_isKeptAndNotIndexed() = runTest {
        val fixture = Fixture(this)
        val mail = fixture.sessionTheRegistryDoesNotObserve("mail")
        suspend fun folder(path: String): DataId {
            val folder = Folder.create(fixture.proxy.tContext, path, emptyList())
            mail.saveData(folder)
            fixture.observers.getValue("mail").awaitEmitIdle()
            return requireNotNull(mail.getDataId(folder))
        }
        val older = folder("/older-folder").also(fixture::strandExisting)
        val newer = folder("/newer-folder").also(fixture::strandExisting)
        mail.saveData(Folder.create(fixture.proxy.tContext, "/newer-folder", emptyList()))
        fixture.observers.getValue("mail").awaitEmitIdle()
        fixture.save(mail, "mail", "/older-folder/child")
        val removedBefore = fixture.store.removed.size

        val passes = fixture.walk()

        assertEquals(2, fixture.kept(passes, StrandDecision.Reason.NOT_LISTED))
        assertEquals(0, passes.sumOf { it.applied + it.indexed })
        assertEquals(removedBefore, fixture.store.removed.size, "the pass removed a row from the store")
        listOf(older, newer).forEach {
            assertNotNull(fixture.proxy.database.getData(it), "a row of an unlisted type was deleted")
            assertNull(fixture.registry.resolveDataId(fixture.wireName(it)), "a row of an unlisted type was indexed")
        }
        assertNotNull(fixture.row("/older-folder/child"))
    }

    /** The production list holds no file-family type: with it, a stranded file is counted and left. */
    @Test
    fun withTheProductionList_aStrandedFileIsLeftAlone() = runTest {
        val fixture = Fixture(this)
        val mail = fixture.sessionTheRegistryDoesNotObserve("mail")
        fixture.strand(mail, "/stranded")

        val passes = fixture.walk(fixture.strandApply(eligibleTypes = StrandApplyTypes.ELIGIBLE))

        assertNotNull(fixture.row("/stranded"))
        assertEquals(1, fixture.kept(passes, StrandDecision.Reason.NOT_LISTED))
    }

    /** ⚠⚠ The device-record set is append-only for a tombstone arriving now; a recorded one is no different. */
    @Test
    fun anAppendOnlyRecord_isNeverDeleted() = runTest {
        val fixture = Fixture(this)
        val mail = fixture.sessionTheRegistryDoesNotObserve("mail")
        val record = DeviceRecord.create(
            context = fixture.proxy.tContext,
            kind = DeviceRecord.Kind.REMOVAL,
            deviceId = "removed-device",
            authority = "master",
            authoredAt = "5000:0:owner-device",
            signerPublicKey = ByteArray(32) { 1 },
            signature = ByteArray(64) { 7 },
        )
        mail.saveData(record)
        fixture.observers.getValue("mail").awaitEmitIdle()
        val recordId = requireNotNull(mail.getDataId(record))
        fixture.strandExisting(recordId)
        assertNotNull(fixture.registry.localWriteHlc(fixture.wireName(recordId)), "the fixture needs a stamped record")

        // Even listed, which it never is.
        val passes = fixture.walk(fixture.strandApply(eligibleTypes = setOf(File.ID, DeviceRecord.ID)))

        assertNotNull(fixture.proxy.database.getData(recordId), "the pass deleted an append-only record")
        assertEquals(0, passes.sumOf { it.applied })
    }

    /** Condition 1: the pass is for rows the index never held. An indexed row is ingest's to decide. */
    @Test
    fun anIndexedRow_isNotThePasssToJudge() = runTest {
        val fixture = Fixture(this)
        val mail = fixture.sessionTheRegistryDoesNotObserve("mail")
        fixture.strand(mail, "/indexed")
        fixture.registry.rememberDataId(fixture.fileId("/indexed"))

        val passes = fixture.walk()

        assertNotNull(fixture.row("/indexed"), "the pass deleted a row that is in the index")
        assertEquals(0, passes.sumOf { it.applied })
    }

    /** A row whose key carries a realm namespace is never eligible: tombstones travel on the personal stream. */
    @Test
    fun aRowInASharedRealmsNamespace_isNeverDeleted() = runTest {
        val fixture = Fixture(this)
        val mail = fixture.sessionTheRegistryDoesNotObserve("mail")
        fixture.strand(mail, "some-realm::/shared")

        val passes = fixture.walk()

        assertNotNull(fixture.row("some-realm::/shared"), "the pass deleted a shared realm's row")
        assertEquals(0, passes.sumOf { it.applied })
    }

    /** More unnamed saves than the registry remembers: it can no longer say which rows hold a write, so no pass runs. */
    @Test
    fun whenTheRegistryCannotSayWhichRowsWereSavedUnnamed_thePassRefuses() = runTest {
        val fixture = Fixture(this)
        val mail = fixture.sessionTheRegistryDoesNotObserve("mail")
        val drive = fixture.session("drive")
        fixture.strand(mail, "/stranded")

        fixture.syncManager.lock()
        repeat(4_200) { drive.saveData(File.create(fixture.proxy.tContext, "/locked-$it")) }
        fixture.syncManager.initialize(Fixture.PHRASE)
        assertTrue(fixture.registry.unnamedSavesUnknown, "the fixture must overflow the registry's record")

        assertNull(fixture.strandApply().runOnce(), "a pass ran without knowing which rows hold a write")
        assertNull(fixture.store.loadStrandApplyCursor())
        assertNotNull(fixture.row("/stranded"))
    }

    @Test
    fun thePassDoesNothingBeforeTheStoreHasPulledItsHistory() = runTest {
        val fixture = Fixture(this)
        val mail = fixture.sessionTheRegistryDoesNotObserve("mail")
        fixture.strand(mail, "/stranded")
        val pass = fixture.strandApply()

        fixture.historyPulled = false
        assertNull(pass.runOnce(), "a pass ran on a store still catching up")
        assertNull(fixture.store.loadStrandApplyCursor(), "a refused pass stored a position")
        assertNotNull(fixture.row("/stranded"))

        fixture.historyPulled = true
        fixture.walk(pass)
        assertNull(fixture.row("/stranded"), "the pass did not run once the history was pulled")
    }

    @Test
    fun aLockedRealm_refusesThePass_andStoresNothing() = runTest {
        val fixture = Fixture(this)
        val mail = fixture.sessionTheRegistryDoesNotObserve("mail")
        fixture.strand(mail, "/stranded")
        val pass = fixture.strandApply()

        fixture.syncManager.lock()
        assertNull(pass.runOnce(), "a pass ran with no realm keys to name rows with")
        assertNull(fixture.store.loadStrandApplyCursor(), "a refused pass stored a position")

        fixture.syncManager.initialize(Fixture.PHRASE)
        fixture.walk(pass)
        assertNull(fixture.row("/stranded"), "the pass did not run once the realm was open again")
    }

    /**
     * ⚠⚠ A realm that locks and opens again inside one pass has keys before it and after it, and the
     * rows walked in between could not be named. The position must not move past them.
     */
    @Test
    fun aRealmThatLocksAndOpensAgainInsideOnePass_cannotCarryThePositionPastRowsItCouldNotName() = runTest {
        val fixture = Fixture(this)
        val mail = fixture.sessionTheRegistryDoesNotObserve("mail")
        fixture.strand(mail, "/stranded")
        // A second type with a row, so a pass scans twice: files first, then folders.
        mail.saveData(Folder.create(fixture.proxy.tContext, "/folder", emptyList()))
        fixture.observers.getValue("mail").awaitEmitIdle()
        val pass = fixture.strandApply()

        fixture.store.afterNextScan = {
            fixture.syncManager.lock()
            fixture.store.afterNextScan = { fixture.syncManager.initialize(Fixture.PHRASE) }
        }
        assertNull(pass.runOnce(), "a pass that could not name a row reported a result")
        assertNull(fixture.store.afterNextScan, "the fixture never opened the realm again")
        assertNull(fixture.store.loadStrandApplyCursor(), "the position moved past a row that could not be named")

        fixture.walk(pass)
        assertNull(fixture.row("/stranded"), "the row walked without keys was never judged")
    }

    /**
     * ⚠⚠ Why the keys are asked for BEFORE the page as well: a pass that starts locked names nothing
     * and must not get as far as reading the store.
     */
    @Test
    fun aPassThatStartsLocked_doesNotScan() = runTest {
        val fixture = Fixture(this)
        val mail = fixture.sessionTheRegistryDoesNotObserve("mail")
        fixture.strand(mail, "/stranded")
        val scansBefore = fixture.store.scans

        fixture.syncManager.lock()
        assertNull(fixture.strandApply().runOnce())

        assertEquals(scansBefore, fixture.store.scans, "a locked pass read the store")
    }

    /** The realm locks after the pass has started: no row can be named, and the position must not move past them. */
    @Test
    fun aRealmThatLocksDuringAPass_storesNothing() = runTest {
        val fixture = Fixture(this)
        val mail = fixture.sessionTheRegistryDoesNotObserve("mail")
        fixture.strand(mail, "/stranded")
        val pass = fixture.strandApply()
        fixture.store.afterNextScan = { fixture.syncManager.lock() }

        assertNull(pass.runOnce(), "a pass that lost its keys part-way reported a result")
        assertNull(fixture.store.afterNextScan, "the fixture never locked the realm")
        assertNull(fixture.store.loadStrandApplyCursor(), "a pass that lost its keys stored a position")
        assertNotNull(fixture.row("/stranded"))

        fixture.syncManager.initialize(Fixture.PHRASE)
        fixture.walk(pass)
        assertNull(fixture.row("/stranded"), "the rows walked without keys were never judged")
    }

    /** ⚠ The scan runs before the lock; the decision must rest on reads made under it. */
    @Test
    fun aRowSavedAgainAfterTheScan_isJudgedAsItIsNow() = runTest {
        val fixture = Fixture(this)
        val mail = fixture.sessionTheRegistryDoesNotObserve("mail")
        fixture.strand(mail, "/saved-after-the-scan")
        fixture.strand(mail, "/deleted-after-the-scan")
        fixture.store.afterNextScan = {
            fixture.control.saveData(File.create(fixture.proxy.tContext, "/saved-after-the-scan"))
            fixture.unobserved { mail.deleteData(fixture.fileId("/deleted-after-the-scan")) }
        }

        val passes = fixture.walk()

        assertNull(fixture.store.afterNextScan, "the fixture never changed the rows")
        assertNotNull(fixture.row("/saved-after-the-scan"), "a row saved after the scan was deleted as it had been")
        assertEquals(0, passes.sumOf { it.applied }, "the pass acted on a scanned entry, not on the row")
    }

    /** Several types, both budgets smaller than the work, a new instance each pass: every row is reached once. */
    @Test
    fun thePassIsBounded_resumesFromItsStoredPosition_andRunsOnce() = runTest {
        val fixture = Fixture(this)
        val mail = fixture.sessionTheRegistryDoesNotObserve("mail")
        val paths = listOf("/a", "/b", "/c", "/d", "/e")
        paths.forEach { fixture.strand(mail, it) }

        var passes = 0
        var applied = 0
        var done = false
        while (!done) {
            check(++passes < 10_000) { "the walk does not end" }
            val pass = requireNotNull(fixture.strandApply(pageRows = 2, typesPerPass = 1).runOnce())
            assertTrue(pass.examined <= 2, "a pass examined more than its bound")
            if (!pass.done) assertNotNull(fixture.store.loadStrandApplyCursor(), "the position was not stored")
            applied += pass.applied
            done = pass.done
        }

        assertTrue(passes > 3, "the budgets were never crossed: $passes passes")
        assertEquals(paths.size, applied)
        paths.forEach { assertNull(fixture.row(it), "$it survived a walk resumed from its stored position") }

        // Finished for good: a later process asks the store for nothing.
        val scansBefore = fixture.store.scans
        val again = fixture.strandApply()
        assertNull(again.runOnce())
        assertNull(again.runOnce())
        assertEquals(scansBefore, fixture.store.scans, "a finished walk scanned again")
        assertEquals(ObjectStore.SWEEP_COMPLETE, fixture.store.loadStrandApplyCursor()?.afterHash)
    }

    /** "Cannot enumerate" is not "nothing to walk": nothing is stored, so a store that can is walked later. */
    @Test
    fun aStoreThatCannotEnumerate_isRefused_withNothingStored() = runTest {
        val fixture = Fixture(this)
        val mail = fixture.sessionTheRegistryDoesNotObserve("mail")
        fixture.strand(mail, "/stranded")

        fixture.store.enumerates = false
        assertNull(fixture.strandApply().runOnce())
        assertNull(fixture.store.loadStrandApplyCursor(), "a store that cannot enumerate was marked walked")
        assertNotNull(fixture.row("/stranded"))

        fixture.store.enumerates = true
        fixture.walk()
        assertNull(fixture.row("/stranded"))
    }

    /** Neither pass reads or writes the other's marker, and neither needs the other to have run. */
    @Test
    fun thePassAndTheIndexBackfill_areIndependent_inBothOrders() = runTest {
        val fixture = Fixture(this)
        val mail = fixture.sessionTheRegistryDoesNotObserve("mail")
        fun backfill() = TombstoneIndexBackfill(
            fixture.control, fixture.syncManager, fixture.registry,
            WireIdResolver(fixture.syncManager) { fixture.components.realmRegistry },
            fixture.components.realmRegistry, fixture.store,
        )
        fun finishBackfill() {
            val backfill = backfill()
            while (backfill.runOnce()?.done == false) Unit
        }

        // The pass first: the backfill's marker is untouched, and the backfill still runs.
        fixture.strand(mail, "/before-the-backfill")
        fixture.save(mail, "mail", "/live")
        fixture.walk()
        assertNull(fixture.row("/before-the-backfill"))
        assertNull(fixture.store.loadTombstoneIndexBackfillCursor(), "the pass wrote the index backfill's marker")
        finishBackfill()
        assertEquals(fixture.fileId("/live"), fixture.registry.resolveDataId(fixture.wireName("/live")), "the backfill did not run after the pass")

        // The backfill first, on a fresh store position for the pass: it leaves the stranded row
        // unindexed, and its finished marker says nothing to the pass.
        val later = Fixture(this)
        val laterMail = later.sessionTheRegistryDoesNotObserve("mail")
        later.strand(laterMail, "/after-the-backfill")
        val laterBackfill = TombstoneIndexBackfill(
            later.control, later.syncManager, later.registry,
            WireIdResolver(later.syncManager) { later.components.realmRegistry },
            later.components.realmRegistry, later.store,
        )
        while (laterBackfill.runOnce()?.done == false) Unit
        assertEquals(ObjectStore.SWEEP_COMPLETE, later.store.loadTombstoneIndexBackfillCursor()?.afterHash)
        assertNull(later.store.loadStrandApplyCursor(), "the index backfill wrote the pass's marker")
        assertNotNull(later.row("/after-the-backfill"))

        later.walk()
        assertNull(later.row("/after-the-backfill"), "a finished index backfill kept the pass from the row")
    }

    /** The wiring: no host builds the pass itself, so `initSyncService` has to, and the sync cycle has to run it. */
    @Test
    fun theSyncCycleRunsThePass() = runTest {
        val fixture = Fixture(this)
        val mail = fixture.sessionTheRegistryDoesNotObserve("mail")
        fixture.strand(mail, "/stranded")
        fixture.syncManager.firstPullMarker = FirstPullMarker.COMPLETED
        assertTrue(fixture.components.scheduler.storeHistoryPulled(), "the fixture's store must read as caught up")

        var cycles = 0
        while (fixture.store.loadStrandApplyCursor()?.afterHash != ObjectStore.SWEEP_COMPLETE) {
            check(++cycles <= 50) { "the sync cycle never finished the pass" }
            fixture.components.scheduler.tickOnce()
        }

        // The production list holds no file type, so the cycle's pass counts the row and leaves it.
        assertNotNull(fixture.row("/stranded"))
    }

    /** The sync cycle asks the scheduler's own history signal, not a constant. */
    @Test
    fun theSyncCycleDoesNotRunThePass_beforeTheSchedulerSaysTheHistoryIsPulled() = runTest {
        val fixture = Fixture(this)
        val mail = fixture.sessionTheRegistryDoesNotObserve("mail")
        fixture.strand(mail, "/stranded")
        assertTrue(!fixture.components.scheduler.storeHistoryPulled(), "the fixture's store must read as not caught up")

        repeat(3) { fixture.components.scheduler.tickOnce() }

        assertNull(fixture.store.loadStrandApplyCursor(), "the pass ran in a sync cycle before the history was pulled")
    }

    @Test
    fun theKillSwitch_keepsThePassFromEverRunning() = runTest {
        val fixture = Fixture(this, strandApplyEnabled = false)
        val mail = fixture.sessionTheRegistryDoesNotObserve("mail")
        fixture.strand(mail, "/stranded")
        fixture.syncManager.firstPullMarker = FirstPullMarker.COMPLETED

        repeat(3) { fixture.components.scheduler.tickOnce() }
        assertNull(fixture.strandApply(enabled = false).runOnce())

        assertNull(fixture.store.loadStrandApplyCursor(), "the pass ran switched off")
    }

}

/** The registries `ExecutionContext.saveData` spans, in its order: the proxy's, then the session's own. */
