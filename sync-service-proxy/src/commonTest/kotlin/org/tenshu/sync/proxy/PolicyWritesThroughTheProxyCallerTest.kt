package org.tenshu.sync.proxy

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.entity.DataId
import org.tenshu.core.file.ContentChangedFileModification
import org.tenshu.core.file.CreatedFileModification
import org.tenshu.core.file.ContentId
import org.tenshu.core.file.File
import org.tenshu.core.file.FileModification
import org.tenshu.core.file.Folder
import org.tenshu.core.entity.Entity
import org.tenshu.core.security.syncCryptoManager
import org.tenshu.file.common.fileServiceCommonModule
import org.tenshu.file.proxy.initFileService
import org.tenshu.sync.DeleteBlock
import org.tenshu.sync.SyncBlock
import org.tenshu.sync.SyncService
import org.tenshu.sync.common.SemanticMergerRegistry
import org.tenshu.sync.common.TombstoneEmitterHolder
import org.tenshu.place.common.placeServiceCommonModule
import org.tenshu.place.proxy.initPlaceService
import org.tenshu.timeline.common.timelineServiceCommonModule
import org.tenshu.timeline.proxy.initTimelineService
import org.tenshu.core.TString
import org.tenshu.core.place.PlaceRole
import org.tenshu.core.place.PlaceRoles
import org.tenshu.core.place.RoleSource
import org.tenshu.core.timeline.Moment
import org.tenshu.core.timeline.SubjectKind
import org.tenshu.core.timeline.SubjectRef
import kotlin.time.Clock
import org.tenshu.core.place.LabelSource
import org.tenshu.core.place.Place
import org.tenshu.core.place.PlaceMerge
import org.tenshu.core.place.PlaceService
import org.tenshu.core.common.impl.UnixInstantDto
import org.tenshu.core.common.relation.relationReference
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.tenshu.sync.common.syncServiceCommonModule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `core-session-proxy-context.md` SC2b: the group C observers SC1b left per session are one copy on
 * the proxy, built on the proxy caller, and what they write through it is the engine's to seal.
 *
 * They waited for SC2 because their writes are `USER` rows and content-referencing deletes that only
 * a `SyncObserver` turns into blocks, tombstones and released content. The engine's one observer is
 * on the proxy registry now, so a write through the proxy caller reaches it like any session's. Each
 * case drives the observer through the proxy caller, as ingest's and the proxy's own writes arrive:
 * red while the observer is per session (no session's copy hears the proxy caller), and asserted on
 * what the engine queued, not on where the observer is registered.
 */
class PolicyWritesThroughTheProxyCallerTest {

    private class Fixture(scope: TestScope) {
        val proxy = TestProxy(
            schemaRegistry = createSyntheticTestRegistry(),
            coroutineScope = scope.backgroundScope,
        ).also {
            it.schemaRegistry.registerConfig(syncServiceCommonModule)
            it.schemaRegistry.registerConfig(fileServiceCommonModule)
            it.schemaRegistry.registerConfig(placeServiceCommonModule)
            it.schemaRegistry.registerConfig(timelineServiceCommonModule)
        }
        val crypto = proxy.tContext.syncCryptoManager()
        val syncManager = SyncManagerImpl(
            cryptoManager = crypto,
            storageDelegate = InMemorySecureStorageDelegate(),
            context = proxy.tContext,
        ).apply { initialize("mock phrase") }
        private val engineHolder = SyncEngineHolder()
        private val processorHolder = SyncProcessorHolder()

        /** One holder for the process, as production binds it: the engine's emitter. */
        val tombstones = TombstoneEmitterHolder()

        lateinit var engine: SyncProxyComponents

        /** The session that builds the engine. */
        val control: ExecutionContext = wire("control")

        /** A later session, which reuses it. */
        val drive: ExecutionContext = wire("drive")

        val store get() = proxy.clientRegistry.proxy

        private fun wire(clientId: String): ExecutionContext =
            proxy.clientRegistry.getExecutionContext(clientId).also { context ->
                val components = context.initSyncService(
                    syncManager,
                    crypto,
                    syncProcessorHolder = processorHolder,
                    engineHolder = engineHolder,
                    startBackgroundLoops = false,
                    platformScheduler = NoOpPlatformScheduler,
                )
                if (!::engine.isInitialized) {
                    engine = components
                    tombstones.emitter = components.syncObserver
                }
                context.initFileService(tombstoneEmitterHolder = tombstones)
                context.initPlaceService(SemanticMergerRegistry())
                context.initTimelineService(SemanticMergerRegistry())
            }

        private fun queue(relation: String, type: String) = ArrayDatabaseReference(
            arrayId = DataId.RelationDataId.create(context = proxy.tContext, type = type, relationId = relation),
            isEntity = false,
            elementSchemaId = type,
        )

        fun pendingTombstones(): Int =
            proxy.database.getArrayData(queue(SyncService.Collections.PENDING_TOMBSTONES, DeleteBlock.ID))
                ?.toList().orEmpty().size

        fun wireName(dataId: DataId): String = WireIdResolver(syncManager) { null }.of(dataId)

        fun fileId(path: String): DataId = DataId.StringDataId.create(context = proxy.tContext, type = File.ID, keyValue = path)

        fun pendingBlocks(): Int =
            proxy.database.getArrayData(queue(SyncService.Collections.PENDING_BLOCKS, SyncBlock.ID))
                ?.toList().orEmpty().size
    }

    private fun Fixture.modificationId(path: String, at: Long): DataId = DataId.StringDataId.create(
        context = proxy.tContext,
        type = FileModification.ID,
        keyValue = FileModification.compositeKey(path, "this-device", at),
    )

    /** A file's history, saved through [through]: its `Created` row at 1, then [changes] content changes. */
    private fun Fixture.history(through: ExecutionContext, path: String, changes: Int) {
        through.saveData(CreatedFileModification.create(proxy.tContext, path, timestamp = 1, deviceId = "this-device"))
        for (at in 2L..(changes + 1L)) {
            through.saveData(
                ContentChangedFileModification.create(proxy.tContext, path, timestamp = at, deviceId = "this-device", manifestId = "m$at"),
            )
        }
    }

    /**
     * `FileHistoryPolicyObserver`'s retention cap: a history row over the cap saved through the proxy
     * caller trims the oldest content change, and the trim's tombstone is queued by the engine. Per
     * session, the proxy caller's save reached no copy: nothing was trimmed.
     */
    @Test
    fun aHistoryOverTheCapSavedThroughTheProxyCallerIsTrimmedAndTheEngineQueuesTheTombstone() = runTest {
        val fixture = Fixture(this)
        val before = fixture.pendingTombstones()

        fixture.history(fixture.store.caller, "/a.txt", changes = FileModification.RETENTION_CAP)

        assertNull(fixture.proxy.database.getData(fixture.modificationId("/a.txt", 2)), "the oldest change was not trimmed")
        assertNotNull(fixture.proxy.database.getData(fixture.modificationId("/a.txt", 1)), "Created is never trimmed")
        assertEquals(before + 1, fixture.pendingTombstones(), "the engine queued no tombstone for the trim")
    }

    /** Once whoever saves: a history over the cap through each app session is trimmed once, one tombstone each. */
    @Test
    fun aHistoryOverTheCapThroughEitherSessionIsTrimmedOnce() = runTest {
        val fixture = Fixture(this)
        val before = fixture.pendingTombstones()

        fixture.history(fixture.control, "/c.txt", changes = FileModification.RETENTION_CAP)
        fixture.history(fixture.drive, "/d.txt", changes = FileModification.RETENTION_CAP)

        for (path in listOf("/c.txt", "/d.txt")) {
            assertNull(fixture.proxy.database.getData(fixture.modificationId(path, 2)), "$path was not trimmed")
            assertNotNull(fixture.proxy.database.getData(fixture.modificationId(path, 3)), "$path was trimmed twice")
        }
        assertEquals(before + 2, fixture.pendingTombstones())
    }

    /** A folder with [files] files under it, each naming content `cid-<name>`; saved through the proxy caller. */
    private fun Fixture.folder(path: String, files: Int) {
        store.caller.saveData(Folder.create(proxy.tContext, path, files = emptyList()))
        repeat(files) { i ->
            val composite = File.create(proxy.tContext, "$path/f$i.txt")
            store.caller.saveData(Entity.create<File>(context = proxy.tContext, composite = composite) { set(File.ContentId, "cid-f$i") })
        }
    }

    /**
     * `DeletedFolderSubtreeReaper`: a folder delete through the proxy caller, as ingest makes it,
     * reaps the subtree, and the content each reaped file named is recorded as released by the
     * engine's `SyncObserver` (its pre-delete hook), so the relay can be told. Per session, the proxy
     * caller's delete reached no reaper: the files outlived their folder and nothing was released.
     */
    @Test
    fun aFolderDeletedThroughTheProxyCallerIsReapedAndItsContentReleasedByTheEngine() = runTest {
        val fixture = Fixture(this)
        fixture.folder("/f", files = 2)

        fixture.store.caller.deleteData(fixture.fileId("/f"), WriteOrigin.SYNC_INGEST)

        for (i in 0 until 2) {
            val child = fixture.fileId("/f/f$i.txt")
            assertNull(fixture.proxy.database.getData(child), "/f/f$i.txt outlived its folder")
            assertEquals(setOf("cid-f$i"), RemovedContentsStore(fixture.store.caller).contentsOf(fixture.wireName(child)))
        }
    }

    /** Once whoever deletes: a folder deleted through either app session is reaped, its content released once. */
    @Test
    fun aFolderDeletedThroughEitherSessionIsReapedOnce() = runTest {
        val fixture = Fixture(this)
        fixture.folder("/c", files = 1)
        fixture.folder("/d", files = 1)

        fixture.control.deleteData(fixture.fileId("/c"), WriteOrigin.USER)
        fixture.drive.deleteData(fixture.fileId("/d"), WriteOrigin.USER)

        for (path in listOf("/c/f0.txt", "/d/f0.txt")) {
            assertNull(fixture.proxy.database.getData(fixture.fileId(path)), "$path outlived its folder")
            assertEquals(setOf("cid-f0"), RemovedContentsStore(fixture.store.caller).contentsOf(fixture.wireName(fixture.fileId(path))))
        }
    }

    /**
     * A big folder still drains ahead of its delete in slices, whichever context drains it: the one
     * cascade is on the proxy, so the proxy caller's drain finds it and a slice stops at its budget.
     * Per session, the proxy caller found no cascade and the whole subtree went in the delete's one
     * transaction (`BigFolderTombstoneSlicesTest` pins the hold bound itself).
     */
    @Test
    fun aBigFolderDrainsInSlicesThroughTheProxyCallerAndEitherSession() = runTest {
        val fixture = Fixture(this)
        fixture.folder("/big", files = 5)
        val folder = fixture.fileId("/big")

        for (context in listOf(fixture.store.caller, fixture.drive, fixture.control)) {
            val database = fixture.proxy.database
            assertEquals(1, database.transaction { context.drainDeleteCascadeSlice(folder, WriteOrigin.USER, maxRows = 1) })
        }
        assertEquals(2, fixture.proxy.database.transaction { fixture.store.caller.drainDeleteCascadeSlice(folder, WriteOrigin.USER, maxRows = 10) })
        assertNotNull(fixture.proxy.database.getData(folder), "a drain leaves the folder itself")
        fixture.store.caller.deleteData(folder, WriteOrigin.USER)
        assertTrue((0 until 5).all { fixture.proxy.database.getData(fixture.fileId("/big/f$it.txt")) == null })
    }

    private fun Fixture.place(placeId: String, lngE7: Long) = Place.create(
        context = proxy.tContext,
        placeId = placeId,
        latE7 = 490_320_000,
        lngE7 = lngE7,
        capturedAt = UnixInstantDto(1_000L),
        label = "",
        labelSource = LabelSource.GEOCODED,
        accuracyM = 90,
    )

    private fun Fixture.merges(): Map<String, String> =
        proxy.database.getArrayData(store.caller.relationReference(PlaceService.Relations.MERGES))
            ?.toList().orEmpty().filterIsInstance<PlaceMerge>()
            .associate { it.placeId.get() to it.mergedInto.get() }

    /**
     * `PlaceReconciler`: two cells of one venue saved through the proxy caller, as ingest saves a
     * peer's places, are merged by the coalesced pass on the proxy scope, and the merge, a `USER` save
     * through the proxy caller, is queued as a block by the engine. Per session, the proxy caller's
     * saves armed no reconciler: nothing was merged.
     */
    @Test
    fun twoCellsOfOneVenueSavedThroughTheProxyCallerAreMergedAndTheEngineEmitsTheMerge() = runTest {
        val fixture = Fixture(this)
        fixture.store.caller.saveData(fixture.place("cap:490320000,209030000", lngE7 = 209_030_000))
        fixture.store.caller.saveData(fixture.place("cap:490320000,209040000", lngE7 = 209_040_000))
        fixture.engine.syncObserver.awaitEmitIdle()
        val before = fixture.pendingBlocks()

        // Past the reconciler's coalescing delay (a second).
        advanceTimeBy(5_000)
        runCurrent()
        fixture.engine.syncObserver.awaitEmitIdle()

        assertEquals(mapOf("cap:490320000,209040000" to "cap:490320000,209030000"), fixture.merges())
        assertTrue(fixture.pendingBlocks() > before, "the merge was saved but the engine never emitted it")
    }

    private fun Fixture.roles(): Map<String, Pair<String, String>> =
        proxy.database.getArrayData(store.caller.relationReference(PlaceService.Relations.ROLES))
            ?.toList().orEmpty().filterIsInstance<PlaceRole>()
            .associate {
                it.getField<TString>(PlaceRole.Fields.PLACE_ID).get() to
                    (it.getField<TString>(PlaceRole.Fields.ROLE).get() to it.getField<TString>(PlaceRole.Fields.ROLE_SOURCE).get())
            }

    /**
     * `PlaceRoleInferencePass`: six nights at one place, saved through the proxy caller as ingest
     * saves a peer's visits, arm the coalesced pass on the proxy scope, which infers a home; the role
     * is a `USER` save through the proxy caller, queued as a block by the engine. Per session, the
     * proxy caller's visits counted on no copy: no role was inferred.
     */
    @Test
    fun visitsSavedThroughTheProxyCallerInferAHomeAndTheEngineEmitsTheRole() = runTest {
        val fixture = Fixture(this)
        val now = Clock.System.now().toEpochMilliseconds()
        // Ten days back and at 23:00 for six hours: a night, recent enough to count.
        val firstNight = (now / 86_400_000L) * 86_400_000L - 10L * 86_400_000L + 23L * 3_600_000L
        val caller = fixture.store.caller
        caller.saveData(Place.create(context = fixture.proxy.tContext, placeId = "flat", latE7 = 481_450_000, lngE7 = 115_760_000, capturedAt = UnixInstantDto(now)))
        for (night in 0L until 6L) {
            val at = firstNight + night * 86_400_000L
            caller.saveData(
                Moment.create(
                    context = fixture.proxy.tContext,
                    momentId = "cap-visit:flat:$at",
                    timestamp = UnixInstantDto(at),
                    kind = Moment.MomentKind.VISIT,
                    title = "Visit",
                    subject = SubjectRef.create(fixture.proxy.tContext, SubjectKind.PLACE, "flat"),
                    durationSec = 6 * 3_600,
                    sources = listOf("capture"),
                ),
            )
        }
        fixture.engine.syncObserver.awaitEmitIdle()
        val before = fixture.pendingBlocks()

        // Past the pass's coalescing delay.
        advanceTimeBy(60_000)
        runCurrent()
        fixture.engine.syncObserver.awaitEmitIdle()

        assertEquals(PlaceRoles.HOME to RoleSource.INFERRED, fixture.roles()["flat"])
        assertTrue(fixture.pendingBlocks() > before, "the role was saved but the engine never emitted it")
    }
}
