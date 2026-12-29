package org.tenshu.sync.proxy

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import org.tenshu.core.Data
import org.tenshu.core.TBoolean
import org.tenshu.core.TString
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.proxy.DataObserver
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.common.relation.installRelationMaintainer
import org.tenshu.core.common.util.sha256
import org.tenshu.core.common.util.toHexLower
import org.tenshu.core.common.util.toStamp
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.file.ContentId
import org.tenshu.core.file.CreatedAt
import org.tenshu.core.file.File
import org.tenshu.core.file.Folder
import org.tenshu.core.file.placement.Placement
import org.tenshu.core.file.shared.SharedFile
import org.tenshu.core.file.shared.SharedFileMetadata
import org.tenshu.core.file.shared.SharedFileThumbnails
import org.tenshu.core.file.GetStoredThumbnail
import org.tenshu.core.file.THUMBNAIL_CONTENT_NAMESPACE
import org.tenshu.core.common.content.deriveContentId
import org.tenshu.core.file.ContentModifiedAt
import org.tenshu.core.file.Size
import org.tenshu.core.security.SyncCryptoManager
import org.tenshu.core.security.syncCryptoManager
import org.tenshu.core.time.HybridLogicalClock
import org.tenshu.file.common.fileServiceCommonModule
import org.tenshu.identity.OwnedRealmMaster
import org.tenshu.identity.RealmReclaim
import org.tenshu.identity.RetainedRealmKey
import org.tenshu.identity.SharePublication
import org.tenshu.identity.SharedRealmMembership
import org.tenshu.identity.common.identityServiceCommonModule
import org.tenshu.sync.common.EmitWaitResult
import org.tenshu.sync.common.RealmContext
import org.tenshu.sync.common.syncServiceCommonModule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The live folder's guards (`shared-realm-lifecycle.md` §3, §10.2's SL-5 entry preconditions), at the states a running
 * system reaches only by luck: a device behind on one stream, an ingest landing mid-pass, a copy that fails.
 *
 * One owner device. Versions are set by hand: a personal row's version and deletion point, and a realm row's version,
 * which every `SharedFile` save here advances as its emit would.
 */
class ShareReconcilerTest {

    private val realm = "realm-1"

    private inner class Fixture(
        scope: CoroutineScope,
        val placeFails: Set<String> = emptySet(),
        /** Contents the backfill's own place step cannot put into the realm now. */
        val backfillPlaceFails: Set<String> = emptySet(),
        /** The realm has rotated, and members on its current key cannot open these contents yet (SL-3, §5.6). */
        val rotatedWithUnreadable: Set<String>? = null,
        /** The reconciler's write budget per pass. */
        val budget: Int = ShareReconciler.MAX_WRITES_PER_PASS,
    ) {
        /** The contents members on the current key cannot open right now (changes as a test goes). */
        val unreadableNow = rotatedWithUnreadable.orEmpty().toMutableSet()

        val proxy = TestProxy(schemaRegistry = createSyntheticTestRegistry(), coroutineScope = scope).apply {
            schemaRegistry.registerConfig(syncServiceCommonModule)
            schemaRegistry.registerConfig(fileServiceCommonModule)
            schemaRegistry.registerConfig(identityServiceCommonModule)
            sessionContext.installRelationMaintainer()
        }
        val ctx get() = proxy.sessionContext
        private val crypto = proxy.tContext.syncCryptoManager()
        private val manager = SyncManagerImpl(crypto, InMemorySecureStorageDelegate(), proxy.tContext).apply {
            initialize("personal phrase placeholder words go here now")
        }
        val registry = RealmRegistry(manager).also {
            it.register(
                RealmContext(
                    ownerId = realm,
                    deviceId = manager.currentDeviceId,
                    derivedKeys = SyncCryptoManager.DerivedKeys(ByteArray(32) { 1 }, ByteArray(32) { 2 }),
                    deviceSigningKeyPair = crypto.generateDeviceSigningKeyPair(),
                    masterKeyPair = null,
                    retiredKeys = if (rotatedWithUnreadable != null) {
                        listOf(org.tenshu.sync.common.RetiredRealmKeys(SyncCryptoManager.DerivedKeys(ByteArray(32) { 3 }, ByteArray(32) { 4 }), 1L))
                    } else {
                        emptyList()
                    },
                ),
                relay = MockSyncRelay(proxy.tContext, simulateLatency = false),
            )
        }

        private var now = 1_000L
        fun tick(): HybridLogicalClock = HybridLogicalClock.create(proxy.tContext, ++now, 0L, "device")

        /** Personal path → its version, and → its deletion point (a tombstone this device holds). */
        val personalVersions = mutableMapOf<String, HybridLogicalClock>()
        val deletionPoints = mutableMapOf<String, HybridLogicalClock>()

        /** Realm fileId → its row's version here, and whether this device wrote it last. */
        val rowVersions = mutableMapOf<String, HybridLogicalClock>()
        val writtenHere = mutableSetOf<String>()

        /** Contents placed into the realm, and every describe, in order. */
        val placed = mutableListOf<String>()
        val described = mutableListOf<String>()

        /** Contents the reconciler's place step fails for from now on. */
        val placeFailsNow = mutableSetOf<String>()

        /** What [SyncObserver.sealsUnderCurrentKey] answers: this device's runtime seals under the current key. */
        var sealsUnderCurrentKey = true

        /** Runs as the pass reads the personal tree, so a test can make one read fail. */
        var onSourceRead: (path: String) -> Unit = {}

        /** Runs while a pass waits for its emitter: where an ingest can land after a write and before its version is read. */
        var onEmitIdle: () -> Unit = {}

        /** The emit consumer the passes wait for has ended: its wait returns without anything sealed. */
        var consumerGone = false

        private fun emitWait() = if (consumerGone) EmitWaitResult.ConsumerGone else EmitWaitResult.Sealed

        /** Runs inside the backfill's manifest read (`readable`), which suspends in production. */
        var onReadable: (contentId: String) -> Unit = {}

        /** fileIds of every `SharedFile` this device saved, in order. */
        val rowWrites = mutableListOf<String>()

        /** Thumbnail content ids the owner's personal store holds; any other thumbnail answers `Unsourced`. */
        val thumbnailsHeld = mutableSetOf<String>()

        /** Every thumbnail content id the reconciler asked to place, in order. */
        val thumbnailAsks = mutableListOf<String>()
        /** Contents [thumbnailAsks] went through `thumbnailPlacer` (the one that re-PUTs, §11.7). */
        val thumbnailRePuts = mutableListOf<String>()

        /** The reconciler's clock, for the thumbnail back-off. */
        var clockMs = 1_000L

        val publications = SharePublications(ctx) { id ->
            val fileId = (id as DataId.StringDataId).keyValue.get().substringAfter("::")
            rowVersions[fileId]?.let { SharedRowVersion(it, fileId in writtenHere) }
        }
        val files = SharedRealmFiles(
            sessionContext = ctx,
            realmRegistry = registry,
            placer = { contentId, _, propertyId ->
                when {
                    propertyId != SharedFile.DATA_PROPERTY_ID ->
                        if (contentId in thumbnailsHeld) RealmContentDescribe.Described(listOf("blob-t")) else RealmContentDescribe.Unsourced
                    contentId in backfillPlaceFails -> RealmContentDescribe.Failed
                    else -> RealmContentDescribe.Described(listOf("blob-x"))
                }
            },
            describeAll = { _, contents -> described += contents.keys; true },
            rowVersion = { null },
            copier = { contentId, _ -> copies[contentId] },
            reviver = { contentId, _ -> revives += contentId; revivedRefs[contentId]?.let { RealmContentDescribe.Freed(it) } ?: RealmContentDescribe.Failed },
            sourced = { true },
            readable = { contentId, _ -> onReadable(contentId); contentId !in unreadableNow },
            awaitEmitIdle = { onEmitIdle(); emitWait() },
            nowMs = { 0L },
            scope = scope,
            passIntervalMs = 0L,
            publications = publications,
        )
        /** What a revive answers, by content, and the revives asked for. */
        val revivedRefs = mutableMapOf<String, List<String>>()
        val revives = mutableListOf<String>()

        /** What a restore's copy answers, by content. */
        val copies = mutableMapOf<String, org.tenshu.sync.common.RealmContentCopy>()

        /** Contents the personal relay holds as segments, with the size their index states. */
        val segmentedNow = mutableMapOf<String, Long>()
        val reconciler = ShareReconciler(
            sessionContext = ctx,
            realmRegistry = registry,
            files = files,
            publications = publications,
            placer = { contentId, _, propertyId ->
                if (propertyId != SharedFile.DATA_PROPERTY_ID) {
                    thumbnailAsks += contentId
                    if (contentId in thumbnailsHeld) RealmContentDescribe.Described(listOf("blob-$contentId")) else RealmContentDescribe.Unsourced
                } else {
                    placed += contentId
                    val segmented = segmentedNow[contentId]
                    when {
                        contentId in placeFails || contentId in placeFailsNow -> RealmContentDescribe.Failed
                        segmented != null -> RealmContentDescribe.Described(
                            refs = listOf("index-$contentId"),
                            segments = mapOf("$contentId-s0" to listOf("blob-s0"), "$contentId-s1" to listOf("blob-s1")),
                            segmentedSize = segmented,
                        )
                        else -> RealmContentDescribe.Described(listOf("blob-$contentId"))
                    }
                }
            },
            thumbnailPlacer = { contentId, _, _ ->
                thumbnailAsks += contentId
                thumbnailRePuts += contentId
                if (contentId in thumbnailsHeld) RealmContentDescribe.Described(listOf("blob-$contentId")) else RealmContentDescribe.Unsourced
            },
            describeAll = { _, contents -> described += contents.keys; true },
            readable = { contentId, _ -> contentId !in unreadableNow },
            personalVersion = { id -> personalVersions[(id as DataId.StringDataId).keyValue.get()] },
            personalDeletionPoint = { id -> deletionPoints[(id as DataId.StringDataId).keyValue.get()] },
            awaitEmitIdle = { onEmitIdle(); emitWait() },
            sealsUnderCurrentKey = { sealsUnderCurrentKey },
            scope = scope,
            maxWritesPerPass = budget,
            nowMs = { clockMs },
        ).also { it.onSourceRead = { path -> onSourceRead(path) } }

        init {
            // A save here stands for one this device made: its emit stamps the version. `ingest` stands for one it pulled.
            ctx.proxy.observerRegistry.add(object : DataObserver {
                override fun onDataSaved(data: Data, origin: WriteOrigin) {
                    val entity = data as? Entity<*> ?: return
                    when (entity.type.get()) {
                        SharedFile.ID -> {
                            val fileId = entity.getFieldValue<TString>(SharedFile.Field.FILE_ID).get()
                            rowWrites += fileId
                            rowVersions[fileId] = tick()
                            if (origin == WriteOrigin.SYNC_INGEST) writtenHere -= fileId else writtenHere += fileId
                        }
                        File.ID, Folder.ID -> personalVersions[entity.getFieldValue<TString>(File.Field.PATH).get()] = tick()
                    }
                }

                override fun onDataDeleted(dataId: DataId, origin: WriteOrigin) = Unit
            })
            ctx.saveData(OwnedRealmMaster.create(proxy.tContext, realm, ByteArray(32), ByteArray(64)))
            ctx.saveData(SharedRealmMembership.create(proxy.tContext, realm, WRAPPED, SharedRealmMembership.Role.OWNER))
            ctx.saveData(RealmReclaim.create(proxy.tContext, realm, RealmReclaim.State.COMPLETE))
            ctx.saveData(Entity.create<Placement>(proxy.tContext, Placement.create(proxy.tContext, realm, "/", "trip")))
        }

        // ---- the personal tree -------------------------------------------------------------------------------

        fun folder(path: String, createdAt: Long? = null) = ctx.saveData(
            Entity.create<Folder>(proxy.tContext, Folder.create(proxy.tContext, path, emptyList())) {
                if (createdAt != null) set(File.CreatedAt, createdAt)
            },
        )

        fun file(path: String, contentId: String) = ctx.saveData(
            Entity.create<File>(proxy.tContext, File.create(proxy.tContext, path)) { set(File.ContentId, contentId) },
        )

        /** A file as an upload leaves it: its content, its size and its own dates. */
        fun sized(path: String, contentId: String, size: Long, modified: Long? = null, createdAt: Long? = null) =
            ctx.saveData(
                Entity.create<File>(proxy.tContext, File.create(proxy.tContext, path)) {
                    set(File.ContentId, contentId)
                    set(File.Size, size)
                    modified?.let { set(File.ContentModifiedAt, it) }
                    createdAt?.let { set(File.CreatedAt, it) }
                },
            )

        /** A delete this device knows about: the row goes (observers told, as on a device) and its tombstone stays. */
        fun delete(path: String) {
            deletionPoints[path] = tick()
            ctx.deleteData(personalId(path))
        }

        /** A row this device never received: gone, with no tombstone either. */
        fun forget(path: String) {
            ctx.database.deleteData(personalId(path))
        }

        fun move(from: String, to: String, contentId: String) {
            file(to, contentId)
            delete(from)
        }

        private fun personalId(path: String) = DataId.StringDataId.create(proxy.tContext, File.ID, path)

        // ---- the realm -----------------------------------------------------------------------------------------

        fun row(fileId: String, parent: String, name: String, isFolder: Boolean = false, contentId: String = "") =
            ctx.saveData(
                Entity.create<SharedFile>(
                    proxy.tContext,
                    SharedFile.create(proxy.tContext, realm, fileId, parent, name, isFolder, contentId),
                ),
            )

        /** A row another owner device wrote, as this one pulled it. */
        fun ingest(fileId: String, parent: String, name: String, isFolder: Boolean = false, contentId: String = "") =
            ctx.saveData(
                Entity.create<SharedFile>(
                    proxy.tContext,
                    SharedFile.create(proxy.tContext, realm, fileId, parent, name, isFolder, contentId),
                ),
                origin = WriteOrigin.SYNC_INGEST,
            )

        fun stored(fileId: String): Entity<*>? = ctx.database.getData(
            DataId.StringDataId.create(proxy.tContext, SharedFile.ID, SharedFile.compositeKey(realm, fileId)),
            asEntity = true,
        ) as? Entity<*>

        fun parentOf(fileId: String) = stored(fileId)?.getFieldValue<TString>(SharedFile.Field.PARENT_FILE_ID)?.get()
        fun nameOf(fileId: String) = stored(fileId)?.getFieldValue<TString>(SharedFile.Field.NAME)?.get()
        fun contentOf(fileId: String) = stored(fileId)?.getFieldValue<TString>(SharedFile.Field.CONTENT_ID)?.get()
        fun metadataOf(fileId: String) = stored(fileId)?.let(SharedFileMetadata::ofRow)
        fun thumbnailsOf(fileId: String) = stored(fileId)?.let(SharedFileThumbnails::ofRow)

        /** Every live row, as `path → fileId`, walked from the share's root folder. */
        fun liveTree(): Map<String, String> {
            val out = mutableMapOf<String, String>()
            fun walk(parent: String, prefix: String) {
                files.allRowsOf(realm).filter {
                    (it as Entity<*>).getFieldValue<TString>(SharedFile.Field.PARENT_FILE_ID).get() == parent
                }.forEach {
                    val e = it as Entity<*>
                    val id = e.getFieldValue<TString>(SharedFile.Field.FILE_ID).get()
                    val path = "$prefix/${e.getFieldValue<TString>(SharedFile.Field.NAME).get()}"
                    out[path] = id
                    if (e.getFieldValue<TBoolean>(SharedFile.Field.IS_FOLDER).get()) walk(id, path)
                }
            }
            walk(SharedFile.ROOT_PARENT, "")
            return out
        }

        fun publication(fileId: String) = publications.of(realm, fileId)

        fun realmPull() {
            val pulls = registry.runtimeFor(realm)!!.pulls
            pulls.finish(pulls.begin(), complete = true)
        }

        fun completePulls() {
            val pulls = registry.runtimeFor(realm)!!.pulls
            pulls.finish(pulls.begin(), complete = true)
            registry.personalPulls.finish(registry.personalPulls.begin(), complete = true)
        }

        /** One gated pass, as the sync cycle runs it: complete pulls of both streams first. */
        suspend fun reconcile() {
            completePulls()
            reconciler.passAll()
        }

        /** The share as `ShareFolderIntoRealm` leaves it, then the first pass, which adopts it. */
        suspend fun shared() {
            folder("/trip")
            folder("/trip/inner")
            file("/trip/doc.bin", "c-doc")
            file("/trip/inner/deep.bin", "c-deep")
            row("root", SharedFile.ROOT_PARENT, "trip", isFolder = true)
            row("r-doc", "root", "doc.bin", contentId = "c-doc")
            row("r-inner", "root", "inner", isFolder = true)
            row("r-deep", "r-inner", "deep.bin", contentId = "c-deep")
            reconciler.passAll() // the first look only takes the pull marks
            reconcile()
        }
    }

    // ---- live ------------------------------------------------------------------------------------------------

    @Test
    fun aShareMadeBeforeTheReconciler_isAdopted_notDuplicated() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        assertEquals(
            mapOf("/trip" to "root", "/trip/doc.bin" to "r-doc", "/trip/inner" to "r-inner", "/trip/inner/deep.bin" to "r-deep"),
            f.liveTree(),
        )
        assertEquals("/trip/inner/deep.bin", f.publication("r-deep")?.sourcePath, "every matched row is published")
        // ⚠⚠ Each leaf is re-emitted once, with its edge: nothing says the share's own write pushed one. Folders are not.
        assertEquals(listOf("root", "r-doc", "r-inner", "r-deep", "r-doc", "r-deep"), f.rowWrites)
        assertEquals(true, f.publication("r-doc")?.edged)
        assertTrue("c-doc" in f.described && "c-deep" in f.described, "described before the re-emit")
    }

    @Test
    fun aShareMadeBeforeTheReconciler_withAFileEditedSince_isUpdatedInPlace() = runTest {
        val f = Fixture(backgroundScope)
        f.folder("/trip")
        f.file("/trip/doc.bin", "c-doc-edited")
        f.row("root", SharedFile.ROOT_PARENT, "trip", isFolder = true)
        f.row("r-doc", "root", "doc.bin", contentId = "c-doc")
        f.reconciler.passAll()
        f.reconcile()
        assertEquals(mapOf("/trip" to "root", "/trip/doc.bin" to "r-doc"), f.liveTree(), "⚠⚠ matched by name, not duplicated")
        assertEquals("c-doc-edited", f.contentOf("r-doc"))
    }

    @Test
    fun addsEditsRenamesMovesAndDeletes_atDepth_reachTheRealm() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()

        f.file("/trip/inner/new.bin", "c-new")
        f.reconcile()
        val added = assertNotNull(f.liveTree()["/trip/inner/new.bin"], "a file added at depth is published")
        assertEquals(ShareReconciler.derivedFileId(realm, "r-inner", "new.bin", "c-new"), added, "with the derived id (§3.4)")
        assertTrue(f.placed.indexOf("c-new") >= 0 && "c-new" in f.described, "⚠⚠ R3: copied and described before its row")

        f.file("/trip/inner/deep.bin", "c-deep-2")
        f.reconcile()
        assertEquals("c-deep-2", f.contentOf("r-deep"), "an edit keeps the row and names the new content")

        f.move("/trip/doc.bin", "/trip/renamed.bin", "c-doc")
        f.reconcile()
        assertEquals("r-doc", f.liveTree()["/trip/renamed.bin"], "a rename keeps the row")

        f.move("/trip/inner/new.bin", "/trip/new.bin", "c-new")
        f.reconcile()
        assertEquals(added, f.liveTree()["/trip/new.bin"], "a move keeps the row")

        f.delete("/trip/inner/deep.bin")
        f.reconcile()
        assertEquals(SharedFile.REMOVED_PARENT, f.parentOf("r-deep"), "a delete at depth is a soft delete")
        assertEquals(
            setOf("/trip", "/trip/renamed.bin", "/trip/inner", "/trip/new.bin"),
            f.liveTree().keys,
        )
    }

    @Test
    fun aFileComingBack_restoresItsOwnRow() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        f.delete("/trip/doc.bin")
        f.reconcile()
        assertEquals(SharedFile.REMOVED_PARENT, f.parentOf("r-doc"))

        f.file("/trip/doc.bin", "c-doc")
        f.reconcile()
        assertEquals("r-doc", f.liveTree()["/trip/doc.bin"], "restored as the same row, so members see the file they had")
    }

    // ---- guard 1: absence is not a delete --------------------------------------------------------------------

    @Test
    fun aDeviceMissingPartOfTheTree_deletesNothing() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        val before = f.rowWrites.size
        // ⚠⚠ Never received, so no tombstone: a device still catching up on the personal history.
        f.forget("/trip/doc.bin")
        f.forget("/trip/inner/deep.bin")
        repeat(3) { f.reconcile() }
        assertEquals("root", f.parentOf("r-doc"), "⚠⚠ a lagging device emptied the share")
        assertEquals("r-inner", f.parentOf("r-deep"))
        assertEquals(before, f.rowWrites.size, "nothing written")
    }

    @Test
    fun aPathReCreatedAfterAnOldDelete_isKept_byADeviceThatHasNotReceivedIt() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        f.delete("/trip/doc.bin")
        f.reconcile()
        f.file("/trip/doc.bin", "c-doc-2")
        f.reconcile()
        assertEquals("root", f.parentOf("r-doc"))
        // This device now loses the re-created row but keeps the old tombstone, as one that pulled the delete, the
        // publication of the re-creation, and not yet the re-creation itself.
        f.forget("/trip/doc.bin")
        repeat(2) { f.reconcile() }
        assertEquals("root", f.parentOf("r-doc"), "⚠⚠ an old tombstone deleted a file re-created since")
    }

    // ---- guard 2: never over a newer write it has not explained ----------------------------------------------

    @Test
    fun anotherDevicesRestore_isNotUndone_byADeviceStillMissingItsCause() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        val old = assertNotNull(f.publication("r-doc"))
        f.delete("/trip/doc.bin")
        // Another owner device saw the file come back and restored its row; this device pulled the realm row but not yet
        // the personal re-creation or the publication that explains the restore.
        f.ingest("r-doc", "root", "doc.bin", contentId = "c-doc")
        repeat(2) { f.reconcile() }
        assertEquals("root", f.parentOf("r-doc"), "⚠⚠ a lagging device undid another device's restore")
        assertEquals(old.rowVersion, f.publication("r-doc")?.rowVersion, "and left its publication alone")
    }

    @Test
    fun anIngestLandingMidPass_isNotOverwritten() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        f.move("/trip/doc.bin", "/trip/renamed.bin", "c-doc")
        // Between the plan and the write, another owner device's delete arrives.
        f.reconciler.beforeWrite = { _, fileId ->
            if (fileId == "r-doc") {
                f.reconciler.beforeWrite = null
                f.ingest("r-doc", SharedFile.REMOVED_PARENT, "doc.bin", contentId = "c-doc")
            }
        }
        f.reconcile()
        assertEquals(SharedFile.REMOVED_PARENT, f.parentOf("r-doc"), "⚠⚠ the pass wrote over a newer row it had not read")
        assertEquals("doc.bin", f.nameOf("r-doc"))
    }

    @Test
    fun anotherDevicesRename_isNotUndone_byADeviceStillMissingIt() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        // Another owner device renamed the file and its row; this device has the row's new name, not yet the personal
        // rename or its publication.
        f.ingest("r-doc", "root", "renamed.bin", contentId = "c-doc")
        repeat(2) { f.reconcile() }
        assertEquals("renamed.bin", f.nameOf("r-doc"), "⚠⚠ a lagging device put the old name back")
    }

    @Test
    fun aDeleteWhoseTombstoneHasNotArrived_isNotUndone() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        // Another owner device deleted the file: its row and its publication are here, the personal tombstone is not.
        f.ingest("r-doc", SharedFile.REMOVED_PARENT, "doc.bin", contentId = "c-doc")
        val old = assertNotNull(f.publication("r-doc"))
        f.publications.save(old.copy(rowVersion = f.rowVersions.getValue("r-doc").toStamp()))
        repeat(2) { f.reconcile() }
        assertEquals(SharedFile.REMOVED_PARENT, f.parentOf("r-doc"), "⚠⚠ restored with no personal news since the delete")
    }

    @Test
    fun anIngestLandingBeforeADelete_isNotOverwritten() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        f.delete("/trip/doc.bin")
        f.reconciler.beforeWrite = { _, fileId ->
            if (fileId == "r-doc") {
                f.reconciler.beforeWrite = null
                f.ingest("r-doc", "root", "kept.bin", contentId = "c-doc")
            }
        }
        f.reconcile()
        assertEquals("root", f.parentOf("r-doc"), "⚠⚠ the delete went out over a newer row it had not read")
        assertEquals("kept.bin", f.nameOf("r-doc"))
    }

    @Test
    fun aWriteIngestedWhileThePassWaitsForItsEmitter_isNotRecordedAsExplained() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        f.move("/trip/doc.bin", "/trip/renamed.bin", "c-doc")
        f.onEmitIdle = {
            f.onEmitIdle = {}
            f.ingest("r-doc", "root", "theirs.bin", contentId = "c-doc")
        }
        f.reconcile()
        val publication = assertNotNull(f.publication("r-doc"))
        assertTrue(
            !f.publications.explains(publication, DataId.StringDataId.create(f.proxy.tContext, SharedFile.ID, SharedFile.compositeKey(realm, "r-doc"))),
            "⚠⚠ the publication now explains another device's write this one never saw the cause of",
        )
    }

    @Test
    fun aBackfillReEmit_doesNotCarryItsPublicationOntoAnIngestedWrite() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        val rowId = DataId.StringDataId.create(f.proxy.tContext, SharedFile.ID, SharedFile.compositeKey(realm, "r-doc"))
        val recorded = assertNotNull(f.publication("r-doc")).rowVersion
        f.ctx.saveData(RealmReclaim.create(f.proxy.tContext, realm, RealmReclaim.State.WRITING))
        f.files.pass(realm)
        f.realmPull()
        f.onEmitIdle = {
            f.onEmitIdle = {}
            f.ingest("r-doc", "root", "theirs.bin", contentId = "c-doc")
        }
        f.files.pass(realm)
        assertEquals(recorded, f.publication("r-doc")?.rowVersion, "⚠⚠ carried forward onto a write this pass did not make")
        assertTrue(!f.publications.explains(f.publication("r-doc"), rowId))
    }

    @Test
    fun aBackfillReEmit_doesNotSendARowThatChangedDuringItsManifestRead() = runTest {
        val f = Fixture(backgroundScope)
        f.ctx.saveData(RealmReclaim.create(f.proxy.tContext, realm, RealmReclaim.State.WRITING))
        f.row("root", SharedFile.ROOT_PARENT, "trip", isFolder = true)
        f.row("doc", "root", "doc.bin", contentId = "c-doc")
        f.files.pass(realm)
        f.realmPull()
        f.onReadable = { contentId ->
            if (contentId == "c-doc") {
                f.onReadable = {}
                f.ingest("doc", "root", "theirs.bin", contentId = "c-doc")
            }
        }
        f.files.pass(realm)
        assertEquals("theirs.bin", f.nameOf("doc"), "⚠⚠ the re-emit sent the row it read before the manifest read")
    }

    @Test
    fun aFolderDelete_leavesADescendantThatChangedMeanwhile_andTheFolder() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        f.delete("/trip/inner/deep.bin")
        f.delete("/trip/inner")
        // After the pass checked the subtree, another owner device's write of the file inside arrives.
        f.reconciler.beforeWrite = { _, fileId ->
            if (fileId == "r-inner") {
                f.reconciler.beforeWrite = null
                f.ingest("r-deep", "r-inner", "theirs.bin", contentId = "c-deep")
            }
        }
        f.reconcile()
        assertEquals("r-inner", f.parentOf("r-deep"), "⚠⚠ the delete overwrote a newer write under the folder")
        assertEquals("theirs.bin", f.nameOf("r-deep"))
        assertEquals("root", f.parentOf("r-inner"), "⚠⚠ the folder went while a row under it is still live")
    }

    @Test
    fun anUnpublishedRowAnotherDeviceWrote_isNotAdoptedAtOnce_overThisDevicesTree() = runTest {
        val f = Fixture(backgroundScope)
        f.folder("/trip")
        f.file("/trip/doc.bin", "c-doc")
        f.row("root", SharedFile.ROOT_PARENT, "trip", isFolder = true)
        // Another owner device's write, its publication and personal cause still on their way.
        f.ingest("r-doc", "root", "doc.bin", contentId = "c-doc-theirs")
        f.reconciler.passAll()
        f.reconcile()
        assertEquals("c-doc-theirs", f.contentOf("r-doc"), "⚠⚠ adopted and overwrote a write whose publication had not arrived")
        assertEquals(null, f.publication("r-doc"))
        // Unchanged across a later complete pull, with still no publication: a row nobody will publish, adopted.
        f.reconcile()
        assertEquals("c-doc", f.contentOf("r-doc"))
    }

    @Test
    fun anotherDevicesRenameOfTheSharedFolder_isNotUndone_beforeItsPublicationArrives() = runTest {
        val f = Fixture(backgroundScope)
        f.folder("/trip")
        f.file("/trip/doc.bin", "c-doc")
        f.row("r-doc", "root", "doc.bin", contentId = "c-doc")
        // Another owner device renamed the shared folder; this device has its row, not yet its Placement or publication.
        f.ingest("root", SharedFile.ROOT_PARENT, "holiday", isFolder = true)
        f.reconciler.passAll()
        f.reconcile()
        assertEquals("holiday", f.nameOf("root"), "⚠⚠ the stale name went back over another device's rename")
    }

    @Test
    fun anotherDevicesRenameOfTheSharedFolder_isNotUndone_beforeItsPlacementArrives() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        // Another owner device renamed the shared folder: its root row and publication are here, its `Placement` and
        // personal row are not yet.
        f.ingest("root", SharedFile.ROOT_PARENT, "holiday", isFolder = true)
        f.publications.save(
            Publication(
                realm, "root", "/holiday", f.tick().toStamp(), f.rowVersions.getValue("root").toStamp(), edged = false,
            ),
        )
        repeat(2) { f.reconcile() }
        assertEquals("holiday", f.nameOf("root"), "⚠⚠ a stale personal name went back over the rename")
    }

    @Test
    fun anUnpublishedRowWithNoVersionHere_isNeverAdopted_overThisDevicesTree() = runTest {
        val f = Fixture(backgroundScope)
        f.folder("/trip")
        f.file("/trip/doc.bin", "c-doc")
        f.row("root", SharedFile.ROOT_PARENT, "trip", isFolder = true)
        f.ingest("r-doc", "root", "doc.bin", contentId = "c-doc-theirs")
        // Its version was read under a key this device has since rotated past: none under the current one.
        f.rowVersions.remove("r-doc")
        f.reconciler.passAll()
        repeat(3) { f.reconcile() }
        assertEquals("c-doc-theirs", f.contentOf("r-doc"), "⚠⚠ adopted a row with no version as settled")
        assertEquals(null, f.publication("r-doc"))
    }

    @Test
    fun aNameStartingWithADot_isAnOrdinaryFile() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        f.file("/trip/.env", "c-env")
        f.reconcile()
        assertTrue("/trip/.env" in f.liveTree())
    }

    @Test
    fun aShareAdoptedAfterAnotherDeviceCompletedTheMarker_getsItsEdges() = runTest {
        val f = Fixture(backgroundScope)
        // The share's rows were written while this device read the realm as OFF (no edge); the marker then arrived as
        // COMPLETE from another owner device's backfill, before this device's first pass.
        f.ctx.database.deleteData(DataId.StringDataId.create(f.proxy.tContext, RealmReclaim.ID, realm))
        f.folder("/trip")
        f.file("/trip/doc.bin", "c-doc")
        f.row("root", SharedFile.ROOT_PARENT, "trip", isFolder = true)
        f.row("r-doc", "root", "doc.bin", contentId = "c-doc")
        f.ctx.saveData(RealmReclaim.create(f.proxy.tContext, realm, RealmReclaim.State.COMPLETE))
        val writes = f.rowWrites.count { it == "r-doc" }
        f.reconciler.passAll()
        f.reconcile()
        assertTrue(f.rowWrites.count { it == "r-doc" } > writes, "⚠⚠ adopted as edged, so its edge never went out")
        assertTrue("c-doc" in f.described)
    }

    @Test
    fun aPassThatThrows_leavesItsRealmToBeTriedAgain() = runTest {
        var failOnce = true
        val f = Fixture(backgroundScope)
        f.shared()
        f.file("/trip/new.bin", "c-new")
        f.reconciler.beforeWrite = { _, _ -> if (failOnce) { failOnce = false; error("transient") } }
        f.reconcile()
        assertTrue("/trip/new.bin" !in f.liveTree())
        // Nothing changed since: the realm must still be dirty.
        f.reconcile()
        assertTrue("/trip/new.bin" in f.liveTree(), "⚠⚠ a pass that threw left its realm clean, so nothing retried it")
    }

    @Test
    fun aFolderHoldingALeafTheCurrentKeyCannotOpen_isNotDeleted() = runTest {
        val f = Fixture(backgroundScope, rotatedWithUnreadable = setOf("c-deep"))
        f.shared()
        f.delete("/trip/inner/deep.bin")
        f.delete("/trip/inner")
        repeat(2) { f.reconcile() }
        assertEquals("r-inner", f.parentOf("r-deep"), "SL-3 holds the leaf back")
        assertEquals("root", f.parentOf("r-inner"), "⚠⚠ its folder went, leaving it live where no walk reaches it")
    }

    // ---- the independent review of 5508f22 -------------------------------------------------------------------

    @Test
    fun aDeleteAroundARenameOfTheSharedFolder_stillReachesMembers() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        // Before the next pass: doc.bin is deleted, and the folder renamed to /holiday (its Placement follows).
        f.delete("/trip/doc.bin")
        f.folder("/holiday")
        f.folder("/holiday/inner")
        f.file("/holiday/inner/deep.bin", "c-deep")
        f.delete("/trip/inner/deep.bin")
        f.delete("/trip/inner")
        f.delete("/trip")
        f.ctx.saveData(Entity.create<Placement>(f.proxy.tContext, Placement.create(f.proxy.tContext, realm, "/", "holiday")))
        repeat(2) { f.reconcile() }
        assertEquals(SharedFile.REMOVED_PARENT, f.parentOf("r-doc"), "⚠⚠ a file deleted around the rename stayed with members")
        assertEquals("r-inner", f.parentOf("r-deep"), "the moved files keep their rows")
        assertEquals("holiday", f.nameOf("root"))
    }

    @Test
    fun anUnpublishedTwin_isNeverDeleted() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        // Another device's row at the same name, whose publication has not arrived.
        f.ingest("r-zzz", "root", "doc.bin", contentId = "c-doc")
        repeat(2) { f.reconcile() }
        assertEquals("root", f.parentOf("r-zzz"), "⚠⚠ a row nobody published was deleted as a twin")
    }

    @Test
    fun aTwin_isChosenByTheRowsAlone_soTheLowerIdIsNeverDeleted() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        // A lower-id row at the same name, published from a path this device no longer has (and holds no delete for).
        f.ingest("r-aaa", "root", "doc.bin", contentId = "c-doc")
        f.publications.save(
            Publication(realm, "r-aaa", "/trip/elsewhere.bin", f.tick().toStamp(), f.rowVersions.getValue("r-aaa").toStamp(), edged = true),
        )
        repeat(2) { f.reconcile() }
        assertEquals("root", f.parentOf("r-aaa"), "⚠⚠ the lower id lost to a publication only this device holds")
        assertEquals("root", f.parentOf("r-doc"))
    }

    @Test
    fun aPublishedTwin_withAHigherId_isDeleted() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        f.ingest("r-zzz", "root", "doc.bin", contentId = "c-doc")
        f.publications.save(
            Publication(realm, "r-zzz", "/trip/doc.bin", f.tick().toStamp(), f.rowVersions.getValue("r-zzz").toStamp(), edged = true),
        )
        repeat(2) { f.reconcile() }
        assertEquals(SharedFile.REMOVED_PARENT, f.parentOf("r-zzz"), "two rows at one name: the higher id goes (§3.4)")
        assertEquals("root", f.parentOf("r-doc"))
    }

    @Test
    fun aTwin_isNotDeleted_whileTheKeptRowsEdgeHasNotGoneOut() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        f.ingest("r-zzz", "root", "doc.bin", contentId = "c-doc")
        f.publications.save(
            Publication(realm, "r-zzz", "/trip/doc.bin", f.tick().toStamp(), f.rowVersions.getValue("r-zzz").toStamp(), edged = true),
        )
        // The kept row's re-emit with its edge cannot be made (its content cannot be placed now).
        val kept = assertNotNull(f.publication("r-doc"))
        f.ctx.database.saveData(
            SharePublication.create(
                f.proxy.tContext, realm, "r-doc", kept.sourcePath, kept.sourceVersion!!.encode(),
                f.rowVersions.getValue("r-doc").toStamp().encode(), edged = false,
            ),
        )
        f.placeFailsNow += "c-doc"
        repeat(2) { f.reconcile() }
        assertEquals("root", f.parentOf("r-zzz"), "⚠⚠ the twin went while the kept row had no edge: the content's last edge")
    }

    @Test
    fun aRuntimeNotYetOnTheCurrentKey_publishesNothing() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        f.sealsUnderCurrentKey = false
        f.file("/trip/new.bin", "c-new")
        f.delete("/trip/doc.bin")
        repeat(2) { f.reconcile() }
        assertTrue("/trip/new.bin" !in f.liveTree(), "⚠⚠ wrote a row under a key peers refuse")
        assertEquals("root", f.parentOf("r-doc"))
    }

    @Test
    fun aPublicationACrashLost_isWrittenAgain() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        val before = assertNotNull(f.publication("r-doc"))
        f.move("/trip/doc.bin", "/trip/renamed.bin", "c-doc")
        f.reconcile()
        // The crash: the row went out, its publication did not.
        f.ctx.database.saveData(
            SharePublication.create(
                f.proxy.tContext, realm, "r-doc", before.sourcePath, before.sourceVersion!!.encode(), before.rowVersion!!.encode(),
                before.edged,
            ),
        )
        f.reconcile()
        assertEquals(f.rowVersions.getValue("r-doc").toStamp(), f.publication("r-doc")?.rowVersion, "⚠⚠ the lost publication stayed lost")
        assertEquals("/trip/renamed.bin", f.publication("r-doc")?.sourcePath)
    }

    @Test
    fun aFailedReadOfTheSharedFolder_isTriedAgain_notTakenForGone() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        f.file("/trip/new.bin", "c-new")
        // Every read of the shared folder fails for one pass (a pass reads its Placement twice).
        var failures = 2
        f.onSourceRead = { if (failures > 0) { failures--; error("store busy") } }
        f.reconcile()
        f.reconcile()
        assertTrue(!f.reconciler.isPaused(realm), "⚠⚠ a failed read paused the share")
        // Nothing changed since: the realm must still be dirty.
        f.reconcile()
        assertTrue("/trip/new.bin" in f.liveTree())
    }

    @Test
    fun aDeletedRowIsNotMoveMatched_withoutPersonalNews() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        // Before COMPLETE a deleted row keeps its content, so a file of the same content could match it.
        f.ctx.saveData(RealmReclaim.create(f.proxy.tContext, realm, RealmReclaim.State.WRITING))
        f.delete("/trip/doc.bin")
        f.reconcile()
        // A copy of the same content, older than the delete: not the deleted file coming back.
        f.file("/trip/copy.bin", "c-doc")
        f.personalVersions["/trip/copy.bin"] = HybridLogicalClock.create(f.proxy.tContext, 1L, 0L, "device")
        f.reconcile()
        assertTrue("/trip/copy.bin" in f.liveTree(), "⚠⚠ matched to the deleted row and then never published: ${f.liveTree()} doc=${f.parentOf("r-doc")} pub=${f.publication("r-doc")}")
        assertEquals(SharedFile.REMOVED_PARENT, f.parentOf("r-doc"))
    }

    @Test
    fun aFolderOfTheSameNameElsewhere_isNotTakenForAMove_withoutProof() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        // This device has not received /trip/inner (no tombstone either), and has a new folder named inner elsewhere.
        f.forget("/trip/inner/deep.bin")
        f.forget("/trip/inner")
        f.folder("/trip/x")
        f.folder("/trip/x/inner")
        repeat(2) { f.reconcile() }
        assertEquals("root", f.parentOf("r-inner"), "⚠⚠ an unrelated folder of the same name carried the old one's files away")
    }

    @Test
    fun aDifferentFolderAtTheSharedFoldersPath_pausesTheShare() = runTest {
        val f = Fixture(backgroundScope)
        f.folder("/trip", createdAt = 111L)
        f.folder("/trip/inner")
        f.file("/trip/doc.bin", "c-doc")
        f.file("/trip/inner/deep.bin", "c-deep")
        f.row("root", SharedFile.ROOT_PARENT, "trip", isFolder = true)
        f.row("r-doc", "root", "doc.bin", contentId = "c-doc")
        f.row("r-inner", "root", "inner", isFolder = true)
        f.row("r-deep", "r-inner", "deep.bin", contentId = "c-deep")
        f.reconciler.passAll()
        f.reconcile()
        // The shared folder goes to Trash, and a new, unrelated folder is made at the same path.
        f.delete("/trip/inner/deep.bin")
        f.delete("/trip/doc.bin")
        f.delete("/trip/inner")
        f.delete("/trip")
        f.folder("/trip", createdAt = 222L)
        f.file("/trip/private.bin", "c-private")
        repeat(2) { f.reconcile() }
        assertTrue(f.reconciler.isPaused(realm))
        assertTrue("/trip/private.bin" !in f.liveTree(), "⚠⚠ a folder nobody shared went to members")
        assertEquals("root", f.parentOf("r-doc"), "⚠⚠ the members' copy was emptied")
    }

    @Test
    fun aDifferentFolderAtTheSharedFoldersPath_pausesTheShare_evenWithNoCreatedAt() = runTest {
        val f = Fixture(backgroundScope)
        f.shared() // its folders carry no CreatedAt
        assertNotNull(f.publication("root"), "the share's root row is published on its first pass")
        f.delete("/trip/inner/deep.bin")
        f.delete("/trip/doc.bin")
        f.delete("/trip/inner")
        f.delete("/trip")
        f.folder("/trip")
        f.file("/trip/private.bin", "c-private")
        repeat(2) { f.reconcile() }
        assertTrue(f.reconciler.isPaused(realm))
        assertTrue("/trip/private.bin" !in f.liveTree(), "⚠⚠ a folder nobody shared went to members")
        assertEquals("root", f.parentOf("r-doc"))
    }

    @Test
    fun aRowIsNotAdopted_forAPersonalRowWithNoVersion() = runTest {
        val f = Fixture(backgroundScope)
        f.folder("/trip")
        f.file("/trip/doc.bin", "c-doc")
        f.row("root", SharedFile.ROOT_PARENT, "trip", isFolder = true)
        f.row("r-doc", "root", "doc.bin", contentId = "c-doc")
        f.personalVersions.remove("/trip/doc.bin")
        f.reconciler.passAll()
        f.reconcile()
        assertEquals(null, f.publication("r-doc"), "⚠ adopted with no version, so any old tombstone would prove a delete")
    }

    @Test
    fun aFolderDeleteHeldBackByAnUnreadableLeaf_isTriedAgain_onceItReads() = runTest {
        val f = Fixture(backgroundScope, rotatedWithUnreadable = setOf("c-deep"))
        f.shared()
        f.delete("/trip/inner/deep.bin")
        f.delete("/trip/inner")
        f.reconcile()
        assertEquals("root", f.parentOf("r-inner"))
        // The manifest reads now, and nothing else changes.
        f.unreadableNow.clear()
        f.reconcile()
        assertEquals(SharedFile.REMOVED_PARENT, f.parentOf("r-inner"), "⚠⚠ the held-back delete was never tried again")
        assertEquals(SharedFile.REMOVED_PARENT, f.parentOf("r-deep"))
    }

    @Test
    fun anotherDevicesRowAtTheSameDerivedId_landingMidPass_isNotOverwritten() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        f.file("/trip/new.bin", "c-new")
        val fresh = ShareReconciler.derivedFileId(realm, "root", "new.bin", "c-new")
        // While this pass copies the content, another owner device's row for the same file lands, already renamed.
        f.reconciler.beforeWrite = { _, fileId ->
            if (fileId == fresh) {
                f.reconciler.beforeWrite = null
                f.ingest(fresh, "root", "renamed-there.bin", contentId = "c-new")
            }
        }
        f.reconcile()
        assertEquals("renamed-there.bin", f.nameOf(fresh), "⚠⚠ the new row went out over the other device's write")
    }

    @Test
    fun aFileWhoseVersionIsNotRecordedYet_isPublishedOnceItIs_withNothingElseChanging() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        f.file("/trip/new.bin", "c-new")
        val stamp = f.personalVersions.remove("/trip/new.bin")!!
        f.reconcile()
        assertTrue("/trip/new.bin" !in f.liveTree())
        // The stamp is recorded, which dirties nothing.
        f.personalVersions["/trip/new.bin"] = stamp
        f.reconcile()
        assertTrue("/trip/new.bin" in f.liveTree(), "⚠⚠ the pass called itself done, and nothing ran it again")
    }

    @Test
    fun aLargeFolderDelete_staysWithinTheWriteBudget_andFinishesOverPasses() = runTest {
        val f = Fixture(backgroundScope, budget = 2)
        f.shared()
        f.file("/trip/inner/a.bin", "c-a")
        f.file("/trip/inner/b.bin", "c-b")
        repeat(4) { f.reconcile() }
        val before = f.rowWrites.size
        listOf("/trip/inner/a.bin", "/trip/inner/b.bin", "/trip/inner/deep.bin", "/trip/inner").forEach(f::delete)
        f.reconcile()
        assertTrue(f.rowWrites.size - before <= 2, "⚠⚠ one pass wrote ${f.rowWrites.size - before} rows, over its budget of 2")
        repeat(4) { f.reconcile() }
        assertEquals(SharedFile.REMOVED_PARENT, f.parentOf("r-inner"), "the rest went over the following passes")
        assertEquals(SharedFile.REMOVED_PARENT, f.parentOf("r-deep"))
    }

    @Test
    fun theBackfill_doesNotReSendARowItsPublicationCannotExplain() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        f.ctx.saveData(RealmReclaim.create(f.proxy.tContext, realm, RealmReclaim.State.WRITING))
        // Another owner device's edit, whose publication has not arrived.
        f.ingest("r-doc", "root", "doc.bin", contentId = "c-doc-theirs")
        val writes = f.rowWrites.count { it == "r-doc" }
        f.files.pass(realm)
        f.realmPull()
        f.files.pass(realm)
        assertEquals(writes, f.rowWrites.count { it == "r-doc" }, "⚠⚠ re-sent a change it cannot explain, making it its own")
    }

    @Test
    fun aRowAPassOnlyReSent_isNotTakenForThisDevicesOwnChange() = runTest {
        val f = Fixture(backgroundScope)
        f.folder("/trip")
        f.file("/trip/doc.bin", "c-doc")
        f.row("root", SharedFile.ROOT_PARENT, "trip", isFolder = true)
        // Another owner device's row, its publication still on its way; this device's tree has an older version.
        f.ingest("r-doc", "root", "doc.bin", contentId = "c-doc-theirs")
        f.ctx.saveData(RealmReclaim.create(f.proxy.tContext, realm, RealmReclaim.State.WRITING))
        f.files.pass(realm)
        f.realmPull()
        f.files.pass(realm) // re-sends it with its edge: now this device's last write, but not its change
        f.reconciler.passAll()
        f.reconcile()
        assertEquals("c-doc-theirs", f.contentOf("r-doc"), "⚠⚠ a re-send counted as authored, so the stale tree went out over it")
    }

    @Test
    fun theSharedFolderMovingAwayMidPass_writesNothingMore() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        f.file("/trip/new.bin", "c-new")
        // While the pass copies the new file's content, the shared folder is deleted.
        f.reconciler.beforeWrite = { _, _ ->
            f.reconciler.beforeWrite = null
            f.delete("/trip")
        }
        f.reconcile()
        assertTrue("/trip/new.bin" !in f.liveTree(), "⚠⚠ published after the share should have paused")
    }

    @Test
    fun aFolderDelete_leavesTheFolder_whenAChildArrivedUnderItMidWalk() = runTest {
        val f = Fixture(backgroundScope, rotatedWithUnreadable = emptySet())
        f.shared()
        f.delete("/trip/inner/deep.bin")
        f.delete("/trip/inner")
        // While the walk reads deep.bin's manifest, another owner device adds a file under the folder.
        f.onReadable = { contentId ->
            if (contentId == "c-deep") {
                f.onReadable = {}
                f.ingest("r-late", "r-inner", "late.bin", contentId = "c-late")
            }
        }
        f.reconcile()
        assertEquals("r-inner", f.parentOf("r-late"))
        assertEquals("root", f.parentOf("r-inner"), "⚠⚠ the folder went with a child the walk never saw left live under it")
    }

    @Test
    fun theSharedFolderGoingAwayMidDelete_tombstonesNothingMore() = runTest {
        val f = Fixture(backgroundScope, rotatedWithUnreadable = emptySet())
        f.shared()
        f.delete("/trip/inner/deep.bin")
        f.delete("/trip/inner")
        // While the delete reads deep.bin's manifest, the shared folder itself is deleted: the share must pause.
        f.onReadable = { contentId ->
            if (contentId == "c-deep") {
                f.onReadable = {}
                f.delete("/trip/doc.bin")
                f.delete("/trip")
            }
        }
        f.reconcile()
        assertEquals("r-inner", f.parentOf("r-deep"), "⚠⚠ tombstoned after the share should have paused")
        assertEquals("root", f.parentOf("r-inner"))
    }

    @Test
    fun aSharedFolderWithNoCreatedAt_replacedMidPass_writesNothingMore() = runTest {
        val f = Fixture(backgroundScope)
        f.shared() // its folders carry no CreatedAt
        f.file("/trip/new.bin", "c-new")
        // While the pass copies the new file's content, the shared folder is replaced by another at the same path.
        f.reconciler.beforeWrite = { _, _ ->
            f.reconciler.beforeWrite = null
            f.delete("/trip")
            f.folder("/trip")
        }
        f.reconcile()
        assertTrue("/trip/new.bin" !in f.liveTree(), "⚠⚠ published into a share whose folder was replaced")
    }

    @Test
    fun aFolderDelete_leavesTheFolder_whenADeletedChildIsRestoredMidWalk() = runTest {
        val f = Fixture(backgroundScope, rotatedWithUnreadable = emptySet())
        f.shared()
        f.file("/trip/inner/zzz.bin", "c-zzz")
        repeat(2) { f.reconcile() }
        val zzz = assertNotNull(f.liveTree()["/trip/inner/zzz.bin"])
        listOf("/trip/inner/deep.bin", "/trip/inner/zzz.bin", "/trip/inner").forEach(f::delete)
        // The walk deletes deep.bin first; while it reads zzz.bin's manifest, another owner device restores deep.bin.
        f.onReadable = { contentId ->
            if (contentId == "c-zzz") {
                f.onReadable = {}
                f.ingest("r-deep", "r-inner", "deep.bin", contentId = "c-deep")
            }
        }
        f.reconcile()
        assertEquals("r-inner", f.parentOf("r-deep"))
        assertEquals("root", f.parentOf("r-inner"), "⚠⚠ the folder went while a restored child is live under it")
        assertTrue(zzz.isNotEmpty())
    }

    @Test
    fun aPublicationArrivingAfterAReSend_stillLetsThisDevicePublishLaterChanges() = runTest {
        val f = Fixture(backgroundScope)
        f.folder("/trip")
        f.file("/trip/doc.bin", "c-doc")
        f.row("root", SharedFile.ROOT_PARENT, "trip", isFolder = true)
        // Another owner device's row, its publication not here yet.
        f.ingest("r-doc", "root", "doc.bin", contentId = "c-doc")
        val theirs = f.rowVersions.getValue("r-doc").toStamp()
        f.ctx.saveData(RealmReclaim.create(f.proxy.tContext, realm, RealmReclaim.State.WRITING))
        f.files.pass(realm)
        f.realmPull()
        f.files.pass(realm) // re-sends it, with no publication to carry forward
        // The publication arrives now, describing the write the re-send replaced.
        f.ctx.database.saveData(
            SharePublication.create(
                f.proxy.tContext, realm, "r-doc", "/trip/doc.bin", f.personalVersions.getValue("/trip/doc.bin").toStamp().encode(),
                theirs.encode(), edged = true,
            ),
        )
        f.reconciler.passAll()
        f.reconcile()
        // A later personal edit must go out.
        f.file("/trip/doc.bin", "c-doc-2")
        f.reconcile()
        assertEquals("c-doc-2", f.contentOf("r-doc"), "⚠⚠ the late publication left the re-sent row unexplained for good")
    }

    // ---- guard 3: only after complete pulls of both streams --------------------------------------------------

    @Test
    fun noPass_beforeACompletePullOfBothStreams() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        f.file("/trip/late.bin", "c-late")
        val runtime = f.registry.runtimeFor(realm)!!
        // The realm stream only: the personal one still has a backlog.
        runtime.pulls.finish(runtime.pulls.begin(), complete = true)
        f.reconciler.passAll()
        assertTrue("/trip/late.bin" !in f.liveTree(), "⚠⚠ a pass ran on a personal stream still catching up")
        f.registry.personalPulls.finish(f.registry.personalPulls.begin(), complete = true)
        f.reconciler.passAll()
        assertTrue("/trip/late.bin" in f.liveTree())
    }

    /**
     * ⚠⚠ SL-8's D9 and D12: a realm that re-registers (a re-admission, a rotation, an undo's restore) gets a runtime whose
     * pull count starts again at 0. A mark kept from the old runtime held every pass back until the new one had pulled as
     * many times again; on a device, a move or a rename then reached members only after Control restarted.
     */
    @Test
    fun aReRegisteredRuntime_doesNotHoldPassesBack_untilItPulledAsOftenAsTheOldOne() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        repeat(50) { f.completePulls() }
        f.reconciler.passAll()
        val old = f.registry.runtimeFor(realm)!!
        f.registry.register(old.context, old.relay)
        assertTrue(f.registry.runtimeFor(realm) !== old, "the fixture replaced the runtime")

        f.file("/trip/late.bin", "c-late")
        f.reconcile() // the new runtime's first look takes its marks
        f.reconcile()

        assertTrue("/trip/late.bin" in f.liveTree(), "⚠⚠ held back by the old runtime's pull count")
    }

    // ---- guard 4: only on the realm's current key ------------------------------------------------------------

    @Test
    fun aDeviceBehindARotation_publishesNothing() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        // Another owner device rotated: this device's current key is already retired.
        f.ctx.saveData(
            RetainedRealmKey.create(f.proxy.tContext, realm, sha256(WRAPPED).toHexLower(), WRAPPED, retiredAt = 5L),
        )
        f.file("/trip/new.bin", "c-new")
        f.delete("/trip/doc.bin")
        repeat(2) { f.reconcile() }
        assertTrue("/trip/new.bin" !in f.liveTree(), "⚠⚠ published on a retired key")
        assertEquals("root", f.parentOf("r-doc"))
    }

    // ---- guard 5: content first, and a failure holds the row -------------------------------------------------

    @Test
    fun aFailedCopy_writesNoRow_andIsTriedAgain() = runTest {
        val f = Fixture(backgroundScope, placeFails = setOf("c-new"))
        f.shared()
        f.file("/trip/new.bin", "c-new")
        f.reconcile()
        assertTrue("/trip/new.bin" !in f.liveTree(), "⚠⚠ a row named content that never reached the realm")
        val tries = f.placed.count { it == "c-new" }
        f.reconcile()
        assertTrue(f.placed.count { it == "c-new" } > tries, "⚠ the row is held, never dropped: the next pass copies again")
    }

    // ---- guard 6: the shared folder itself gone pauses the share ---------------------------------------------

    @Test
    fun theSharedFolderDeleted_pausesTheShare_andRemovesNothing() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        f.delete("/trip/inner/deep.bin")
        f.delete("/trip/doc.bin")
        f.delete("/trip/inner")
        f.delete("/trip")
        repeat(2) { f.reconcile() }
        assertTrue(f.reconciler.isPaused(realm))
        assertEquals(
            mapOf("/trip" to "root", "/trip/doc.bin" to "r-doc", "/trip/inner" to "r-inner", "/trip/inner/deep.bin" to "r-deep"),
            f.liveTree(),
            "⚠⚠ deleting the shared folder emptied every member's copy",
        )
    }

    @Test
    fun aPausedShare_wakesWhenItsFolderComesBack() = runTest {
        val f = Fixture(backgroundScope)
        f.folder("/elsewhere")
        f.row("root", SharedFile.ROOT_PARENT, "trip", isFolder = true)
        f.row("r-doc", "root", "doc.bin", contentId = "c-doc")
        // The share's first pass finds its folder not here (yet).
        f.reconciler.passAll()
        f.reconcile()
        assertTrue(f.reconciler.isPaused(realm))
        // A pass with nothing changed finds it the same.
        f.reconcile()
        f.folder("/trip")
        f.file("/trip/doc.bin", "c-doc")
        f.reconcile()
        assertTrue(!f.reconciler.isPaused(realm), "⚠⚠ the share stayed paused after its folder came back")
        assertEquals("r-doc", f.liveTree()["/trip/doc.bin"])
    }

    /**
     * SL-8's D9: a share that failed (a file's content not on the relay yet) leaves a realm with no rows and no
     * `Placement` (Drive mounts only after a share succeeds), so its pass pauses it. The retry's rows and mount must wake
     * it, and what the owner adds afterwards must reach members.
     */
    @Test
    fun aShareThatFailedAndWasRetried_isNotLeftPaused() = runTest {
        val f = Fixture(backgroundScope)
        f.ctx.deleteData(DataId.StringDataId.create(f.proxy.tContext, Placement.ID, realm))
        f.folder("/trip")
        f.file("/trip/doc.bin", "c-doc")
        f.reconciler.passAll()
        f.reconcile()
        assertTrue(f.reconciler.isPaused(realm), "the failed share: nothing to publish into")

        // The retry: `ShareFolderIntoRealm`'s rows, then Drive's mount.
        f.row("root", SharedFile.ROOT_PARENT, "trip", isFolder = true)
        f.row("r-doc", "root", "doc.bin", contentId = "c-doc")
        f.ctx.saveData(Entity.create<Placement>(f.proxy.tContext, Placement.create(f.proxy.tContext, realm, "/", "trip")))
        f.reconcile()
        assertTrue(!f.reconciler.isPaused(realm), "⚠⚠ the retried share stayed paused")

        f.file("/trip/later.bin", "c-later")
        f.reconcile()
        assertTrue("/trip/later.bin" in f.liveTree(), "an add after the retry reaches members")
    }

    @Test
    fun aFileWhereTheSharedFolderWas_pausesTheShare() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        f.delete("/trip/inner/deep.bin")
        f.delete("/trip/doc.bin")
        f.delete("/trip/inner")
        f.delete("/trip")
        f.file("/trip", "c-other")
        repeat(2) { f.reconcile() }
        assertTrue(f.reconciler.isPaused(realm))
        assertEquals("root", f.parentOf("r-doc"), "⚠⚠ a file at the folder's path emptied the share")
    }

    // ---- §10.2's SL-4 residuals ------------------------------------------------------------------------------

    @Test
    fun aRowPublishedWhileTheRealmReadOff_isReEmittedWithItsDescription_onceItReclaims() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        // This device has not yet seen the realm reclaim (another device's backfill is ahead of it).
        f.ctx.database.deleteData(DataId.StringDataId.create(f.proxy.tContext, RealmReclaim.ID, realm))
        f.file("/trip/new.bin", "c-new")
        f.reconcile()
        val id = assertNotNull(f.liveTree()["/trip/new.bin"])
        assertTrue("c-new" !in f.described, "an OFF realm describes nothing")
        assertEquals(false, f.publication(id)?.edged)

        // The marker arrives.
        f.ctx.saveData(RealmReclaim.create(f.proxy.tContext, realm, RealmReclaim.State.COMPLETE))
        val writes = f.rowWrites.count { it == id }
        f.reconcile()
        assertTrue("c-new" in f.described, "⚠⚠ described before its edge goes out")
        assertTrue(f.rowWrites.count { it == id } > writes, "⚠⚠ a row written with no edge is re-emitted once the realm reclaims")
        assertEquals(true, f.publication(id)?.edged)
    }

    @Test
    fun aRowSavedAfterTheBackfillsScan_isDescribedBeforeItsEdge() = runTest {
        val f = Fixture(backgroundScope)
        f.ctx.saveData(RealmReclaim.create(f.proxy.tContext, realm, RealmReclaim.State.WRITING))
        f.row("root", SharedFile.ROOT_PARENT, "trip", isFolder = true)
        // Saved while the realm reads WRITING, by a path that described nothing (a share on a device that read OFF).
        f.row("late", "root", "late.bin", contentId = "c-late")
        f.files.pass(realm)
        f.realmPull()
        f.files.pass(realm)
        assertTrue("c-late" in f.described, "⚠⚠ WRITING re-emitted an edge for content nothing described")
    }

    @Test
    fun aRowWhoseContentCannotBeDescribed_isNotReEmittedWithAnEdge() = runTest {
        val f = Fixture(backgroundScope, backfillPlaceFails = setOf("c-late"))
        f.ctx.saveData(RealmReclaim.create(f.proxy.tContext, realm, RealmReclaim.State.WRITING))
        f.row("root", SharedFile.ROOT_PARENT, "trip", isFolder = true)
        f.row("late", "root", "late.bin", contentId = "c-late")
        val writes = f.rowWrites.count { it == "late" }
        f.files.pass(realm)
        f.realmPull()
        f.files.pass(realm)
        assertEquals(writes, f.rowWrites.count { it == "late" }, "⚠⚠ an edge went out for content that is not described")
        assertEquals(RealmReclaim.State.WRITING, f.files.reclaimState(realm), "and the realm waits for it")
    }

    // ---- a wait that returned because the emit consumer is gone sealed nothing ------------------------------

    @Test
    fun anEdgeReEmitWhoseConsumerIsGone_isNotRecorded_andGoesAgainOnTheNextPass() = runTest {
        val f = Fixture(backgroundScope)
        f.ctx.saveData(RealmReclaim.create(f.proxy.tContext, realm, RealmReclaim.State.WRITING))
        f.row("root", SharedFile.ROOT_PARENT, "trip", isFolder = true)
        f.row("doc", "root", "doc.bin", contentId = "c-doc")
        f.files.pass(realm)
        f.realmPull()

        f.consumerGone = true
        f.files.pass(realm)
        val writes = f.rowWrites.count { it == "doc" }
        f.files.pass(realm)
        assertEquals(
            RealmReclaim.State.WRITING, f.files.reclaimState(realm),
            "⚠⚠ the realm reclaims deleted files' bytes on the strength of an edge nobody queued",
        )
        assertEquals(writes + 1, f.rowWrites.count { it == "doc" }, "the row is not re-emitted on the next pass")

        f.consumerGone = false
        f.files.pass(realm)
        f.files.pass(realm)
        assertEquals(RealmReclaim.State.COMPLETE, f.files.reclaimState(realm), "the realm never finished once its edges were sealed")
    }

    @Test
    fun aWriteWhoseConsumerIsGone_isNotPublished_andIsOnTheNextPass() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        f.file("/trip/new.bin", "c-new")

        f.consumerGone = true
        f.reconcile()
        val id = assertNotNull(f.liveTree()["/trip/new.bin"], "the fixture's pass wrote no row")
        assertEquals(null, f.publication(id), "⚠⚠ a publication says a write went out that nobody sealed")

        f.consumerGone = false
        val writes = f.rowWrites.count { it == id }
        f.reconcile()
        assertEquals(writes + 1, f.rowWrites.count { it == id }, "the row is not sent again on the next pass")
        assertEquals(true, f.publication(id)?.edged, "the next pass did not record the write it sealed")
    }

    @Test
    fun theBackfillsReEmit_sendsTheRowAsStored_notAsItReadIt() = runTest {
        val f = Fixture(backgroundScope)
        f.ctx.saveData(RealmReclaim.create(f.proxy.tContext, realm, RealmReclaim.State.WRITING))
        f.row("root", SharedFile.ROOT_PARENT, "trip", isFolder = true)
        f.row("doc", "root", "doc.bin", contentId = "c-doc")
        f.files.pass(realm)
        f.realmPull()
        // After the re-emit read its rows, another owner device's rename arrives.
        f.files.beforeReEmit = {
            f.files.beforeReEmit = null
            f.ingest("doc", "root", "renamed.bin", contentId = "c-doc")
        }
        f.files.pass(realm)
        assertEquals("renamed.bin", f.nameOf("doc"), "⚠⚠ the re-emit sent the row it read over a newer one")
    }

    // ---- two owner devices -----------------------------------------------------------------------------------

    @Test
    fun twoDevicesAddingTheSameFile_deriveOneId() {
        val a = ShareReconciler.derivedFileId(realm, "root", "x.bin", "c-x")
        assertEquals(a, ShareReconciler.derivedFileId(realm, "root", "x.bin", "c-x"))
        assertEquals(64, a.length, "hex: one path segment (T-GR-09)")
        assertNotEquals(a, ShareReconciler.derivedFileId(realm, "root", "x.bin", "c-x", taken = setOf(a)), "a counter when taken")
        assertNotEquals(a, ShareReconciler.derivedFileId(realm, "root", "x.bin", null), "a folder is not a file")
    }

    @Test
    fun publicationsMerge_toTheHigherRealmRowVersion() = runTest {
        val f = Fixture(backgroundScope)
        fun pub(row: Long, source: Long) = SharePublication.create(
            f.proxy.tContext, realm, "r", "/trip/x", HybridLogicalClock.create(f.proxy.tContext, source, 0L, "p").toStamp().encode(),
            HybridLogicalClock.create(f.proxy.tContext, row, 0L, "d").toStamp().encode(), edged = true,
        )
        val merger = SharePublicationMerger()
        val newer = pub(row = 20, source = 1)
        val older = pub(row = 10, source = 9)
        assertEquals(newer, merger.merge(f.ctx, older, newer))
        assertEquals(newer, merger.merge(f.ctx, newer, older), "the realm row's own winner, whatever arrives last")
    }

    // ---- size and date (`drive-shared-placements.md` §4.3, PL1b) ---------------------------------------------------

    /** `file-large-file-segments.md` §11.12: the size says whether a row names segments, so only the copy sets one over the cut. */
    @Test
    fun aSegmentedFile_isDescribedWithItsSegments_andItsRowCarriesTheIndexsSize_throughARename() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        val indexSize = 20L * 1024 * 1024 * 1024
        f.segmentedNow["c-big"] = indexSize
        // The personal row states no size at all.
        f.file("/trip/inner/big.bin", "c-big")
        f.reconcile()
        val added = assertNotNull(f.liveTree()["/trip/inner/big.bin"])
        assertEquals(indexSize, f.metadataOf(added)?.size)
        assertTrue(f.described.containsAll(listOf("c-big", "c-big-s0", "c-big-s1")), "described: ${f.described}")

        // A date arriving later rewrites the row with no copy: the size stays.
        f.sized("/trip/inner/big.bin", "c-big", size = 5, modified = 9_000)
        f.reconcile()
        assertEquals(SharedFileMetadata(indexSize, 9_000), f.metadataOf(added))
    }

    @Test
    fun aRestore_writesTheIndexsSize_andNeverKeepsASizeOverTheCutForOneObject() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        f.sized("/trip/inner/new.bin", "c-new", size = 12, modified = 1_000)
        f.reconcile()
        val fileId = assertNotNull(f.liveTree()["/trip/inner/new.bin"])
        val parent = assertNotNull(f.parentOf(fileId))
        val indexSize = 20L * 1024 * 1024 * 1024
        fun copy(id: String, size: Long?) = org.tenshu.sync.common.RealmContentCopy(
            refs = listOf("index-$id"), described = false, freed = false, contentId = id,
            segments = if (size == null) emptyList() else listOf(
                org.tenshu.sync.common.RealmContentCopy(listOf("blob-s0"), described = false, freed = false, contentId = "$id-s0"),
            ),
            segmentedSize = size,
        )

        f.copies["c-big"] = copy("c-big", indexSize)
        assertTrue(f.files.restore(realm, fileId, parent, "c-big"))
        assertEquals(SharedFileMetadata(indexSize, 1_000), f.metadataOf(fileId))

        // Back to content that is one object: the size that named segments goes.
        f.copies["c-small"] = copy("c-small", null)
        assertTrue(f.files.restore(realm, fileId, parent, "c-small"))
        assertEquals(SharedFileMetadata(null, 1_000), f.metadataOf(fileId))
    }

    @Test
    fun aReviveOverWhatOnePushTakes_waits_andIsNotCopiedAgain() = runTest {
        val f = Fixture(backgroundScope)
        val segment = List(4_033) { "blob-$it" }
        listOf("s0", "s1", "s2").forEach { f.revivedRefs[it] = segment }

        assertEquals(SharedRealmFiles.Revive.NotNow, f.files.reviveFor(realm, listOf("s0", "s1", "s2")))
        assertEquals(listOf("s0", "s1", "s2"), f.revives)
        assertEquals(SharedRealmFiles.Revive.NotNow, f.files.reviveFor(realm, listOf("s2", "s1", "s0")))
        assertEquals(3, f.revives.size, "the set that did not fit is not copied again")

        // Two segments fit.
        val two = f.files.reviveFor(realm, listOf("s0", "s1"))
        assertTrue(two is SharedRealmFiles.Revive.Revived && two.contents.map { it.contentId } == listOf("s0", "s1"), "two: $two")
    }

    @Test
    fun aFileCopiedAsOneObject_neverCarriesASizeOverTheCut() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        f.sized("/trip/inner/odd.bin", "c-odd", size = 20L * 1024 * 1024 * 1024, modified = 1_000)
        f.reconcile()
        val added = assertNotNull(f.liveTree()["/trip/inner/odd.bin"])
        assertEquals(SharedFileMetadata(null, 1_000), f.metadataOf(added))
    }

    @Test
    fun aFilesSizeAndDate_reachItsRow_andAnEditUpdatesThem() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        f.sized("/trip/inner/new.bin", "c-new", size = 12, modified = 1_000)
        f.reconcile()
        val added = assertNotNull(f.liveTree()["/trip/inner/new.bin"])
        assertEquals(SharedFileMetadata(12, 1_000), f.metadataOf(added), "a new row carries the file's size and date")

        f.sized("/trip/inner/new.bin", "c-new-2", size = 30, modified = 2_000)
        f.reconcile()
        assertEquals(SharedFileMetadata(30, 2_000), f.metadataOf(added), "an edit rewrites them with the content")
        assertEquals(SharedFileMetadata.NONE, f.metadataOf("r-inner"), "a folder carries none")
    }

    @Test
    fun aRowWrittenBeforeTheSlots_getsThem_withoutCopyingContent_andOnlyOnce() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        assertEquals(SharedFileMetadata.NONE, f.metadataOf("r-doc"))
        // The owner's file as an upgraded store holds it: the same content, now with its size and date.
        f.sized("/trip/doc.bin", "c-doc", size = 5, modified = 3_000)
        val placed = f.placed.size
        f.reconcile()
        assertEquals(SharedFileMetadata(5, 3_000), f.metadataOf("r-doc"), "the old row gets the slots")
        assertEquals("c-doc", f.contentOf("r-doc"))
        assertEquals(placed, f.placed.size, "⚠ the same content is not copied again for a size")
        val writes = f.rowWrites.size
        f.reconcile()
        assertEquals(writes, f.rowWrites.size, "⚠⚠ a row that already carries them is not rewritten on every pass")
    }

    @Test
    fun aFileWithNoModifiedDate_carriesItsCreatedDate() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        f.sized("/trip/old.bin", "c-old", size = 7, createdAt = 4_000)
        f.reconcile()
        val id = assertNotNull(f.liveTree()["/trip/old.bin"])
        assertEquals(SharedFileMetadata(7, 4_000), f.metadataOf(id), "the same fallback a personal row shows")
    }

    @Test
    fun aSoftDelete_keepsTheRowsSizeAndDate() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        f.sized("/trip/doc.bin", "c-doc", size = 5, modified = 3_000)
        f.reconcile()
        f.delete("/trip/doc.bin")
        f.reconcile()
        assertEquals(SharedFile.REMOVED_PARENT, f.parentOf("r-doc"))
        assertEquals(SharedFileMetadata(5, 3_000), f.metadataOf("r-doc"), "⚠ a rebuilt row keeps its slots")
    }

    // ---- thumbnails (`drive-shared-placements.md` §11, PL1c) ------------------------------------------------------

    private val list = GetStoredThumbnail.CLASS_LIST
    private val large = GetStoredThumbnail.CLASS_LARGE
    private val xlarge = GetStoredThumbnail.CLASS_XLARGE

    private fun thumb(contentId: String, thumbnailClass: String) =
        deriveContentId(THUMBNAIL_CONTENT_NAMESPACE, contentId, thumbnailClass)

    @Test
    fun aPhotosThumbnails_areCopied_described_andListedOnItsRow() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        f.thumbnailsHeld += listOf(thumb("c-pic", list), thumb("c-pic", large))
        f.file("/trip/pic.jpg", "c-pic")
        f.reconcile()

        val id = assertNotNull(f.liveTree()["/trip/pic.jpg"])
        assertEquals(setOf(list, large), f.thumbnailsOf(id), "the classes the owner holds")
        assertTrue(f.described.containsAll(listOf("c-pic", thumb("c-pic", list), thumb("c-pic", large))),
            "⚠⚠ described with the file, before the row names them: a listed class pushes an edge")
        assertTrue(thumb("c-pic", xlarge) in f.thumbnailAsks, "the class it lacks was asked for")
        assertFalse(thumb("c-pic", xlarge) in f.described, "⚠⚠ and, not held, neither described nor listed")
    }

    @Test
    fun aClassTheOwnerLacked_isAskedAgainOnlyAfterItsBackOff_thenListed() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        f.thumbnailsHeld += listOf(thumb("c-pic", list), thumb("c-pic", large))
        f.file("/trip/pic.jpg", "c-pic")
        f.reconcile()
        val id = assertNotNull(f.liveTree()["/trip/pic.jpg"])

        // The owner's backfill makes the XLARGE later, with no change to the file.
        f.thumbnailsHeld += thumb("c-pic", xlarge)
        val asks = f.thumbnailAsks.size
        val writes = f.rowWrites.size
        f.reconcile()
        assertEquals(asks, f.thumbnailAsks.size, "⚠ not asked again inside its back-off")
        assertEquals(writes, f.rowWrites.size)

        f.clockMs += ShareReconciler.THUMBNAIL_RETRY_MIN_MS
        f.reconcile()
        assertEquals(setOf(list, large, xlarge), f.thumbnailsOf(id), "listed once the owner holds it")
        assertEquals("c-pic", f.contentOf(id), "⚠ the file itself is not copied again")
        assertTrue(thumb("c-pic", xlarge) in f.described)
    }

    @Test
    fun aTryThatPlacesNothing_writesNothing_andTheWaitDoubles() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        f.file("/trip/pic.jpg", "c-pic")
        f.reconcile()
        val id = assertNotNull(f.liveTree()["/trip/pic.jpg"])
        assertEquals(emptySet(), f.thumbnailsOf(id))

        val writes = f.rowWrites.size
        f.clockMs += ShareReconciler.THUMBNAIL_RETRY_MIN_MS
        f.reconcile()
        assertEquals(writes, f.rowWrites.size, "⚠⚠ an unproductive try does not rewrite the row")
        val asks = f.thumbnailAsks.size
        f.clockMs += ShareReconciler.THUMBNAIL_RETRY_MIN_MS
        f.reconcile()
        assertEquals(asks, f.thumbnailAsks.size, "the second wait is twice the first")
        f.clockMs += ShareReconciler.THUMBNAIL_RETRY_MIN_MS
        f.reconcile()
        assertTrue(f.thumbnailAsks.size > asks)
    }

    @Test
    fun aWalkCutAtItsBudget_keepsTheBackOffOfTheRowsPastTheCut() = runTest {
        val f = Fixture(backgroundScope, budget = 2)
        f.shared()
        val photos = (1..5).map { "/trip/p$it.jpg" }
        photos.forEachIndexed { i, path -> f.file(path, "c-p$i") }
        repeat(10) { f.reconcile() }
        assertEquals(photos.toSet(), f.liveTree().keys.filter { it.endsWith(".jpg") }.toSet())

        // Every class comes due; the retry walk is cut at 2 writes a pass, so it takes several passes to reach them all.
        f.clockMs += ShareReconciler.THUMBNAIL_RETRY_MIN_MS
        repeat(10) { f.reconcile() }
        val asks = f.thumbnailAsks.size
        // ⚠⚠ Each was asked once more and its wait doubled: none is due again after the shortest wait.
        f.clockMs += ShareReconciler.THUMBNAIL_RETRY_MIN_MS
        repeat(10) { f.reconcile() }
        assertEquals(asks, f.thumbnailAsks.size, "⚠⚠ a row past the cut lost its back-off: ${f.thumbnailAsks.drop(asks)}")
    }

    @Test
    fun everyThumbnail_goesThroughThePlacerThatRePutsItsChunks() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        f.thumbnailsHeld += listOf(thumb("c-pic", list), thumb("c-pic", large))
        f.file("/trip/pic.jpg", "c-pic")
        f.reconcile()
        assertTrue(f.thumbnailAsks.isNotEmpty())
        assertEquals(f.thumbnailAsks.size, f.thumbnailRePuts.size, "⚠⚠ every thumbnail goes through the placer that re-PUTs")
    }

    @Test
    fun aFileNothingRenders_neverAsksForThumbnails() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        f.file("/trip/notes.txt", "c-notes")
        f.reconcile()
        f.clockMs += ShareReconciler.THUMBNAIL_RETRY_MAX_MS
        f.reconcile()
        assertTrue(f.thumbnailAsks.isEmpty(), "⚠ a share of documents costs no manifest reads: ${f.thumbnailAsks}")
    }

    @Test
    fun anEdit_listsTheNewContentsThumbnails_only() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        f.thumbnailsHeld += listOf(thumb("c-pic", list), thumb("c-pic", large), thumb("c-pic", xlarge))
        f.file("/trip/pic.jpg", "c-pic")
        f.reconcile()
        val id = assertNotNull(f.liveTree()["/trip/pic.jpg"])
        assertEquals(setOf(list, large, xlarge), f.thumbnailsOf(id))

        // The edit's upload made LIST and LARGE; its XLARGE waits for the backfill.
        f.thumbnailsHeld += listOf(thumb("c-pic-2", list), thumb("c-pic-2", large))
        f.file("/trip/pic.jpg", "c-pic-2")
        f.reconcile()
        assertEquals("c-pic-2", f.contentOf(id))
        assertEquals(setOf(list, large), f.thumbnailsOf(id),
            "⚠⚠ the old version's XLARGE is not carried over: its id derives from the old content")
    }

    @Test
    fun aSoftDelete_inAReclaimingRealm_dropsTheThumbnailsWithTheContent() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        f.thumbnailsHeld += listOf(thumb("c-pic", list))
        f.file("/trip/pic.jpg", "c-pic")
        f.reconcile()
        val id = assertNotNull(f.liveTree()["/trip/pic.jpg"])
        assertEquals(setOf(list), f.thumbnailsOf(id))

        f.delete("/trip/pic.jpg")
        f.reconcile()
        assertEquals(SharedFile.REMOVED_PARENT, f.parentOf(id))
        assertEquals("", f.contentOf(id))
        assertEquals(emptySet(), f.thumbnailsOf(id), "a cleared row lists nothing, so every edge goes to none")
    }

    @Test
    fun aRenamedPhoto_keepsItsThumbnails() = runTest {
        val f = Fixture(backgroundScope)
        f.shared()
        f.thumbnailsHeld += listOf(thumb("c-pic", list), thumb("c-pic", large))
        f.file("/trip/pic.jpg", "c-pic")
        f.reconcile()
        val id = assertNotNull(f.liveTree()["/trip/pic.jpg"])

        f.move("/trip/pic.jpg", "/trip/renamed.jpg", "c-pic")
        f.reconcile()
        assertEquals(id, f.liveTree()["/trip/renamed.jpg"], "the same row")
        assertEquals(setOf(list, large), f.thumbnailsOf(id), "⚠ a rename keeps the slot")
    }

    private companion object {
        val WRAPPED = ByteArray(48) { 7 }
    }
}
