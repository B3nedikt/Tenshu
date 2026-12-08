package org.tenshu.sync.proxy

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import org.tenshu.core.TString
import org.tenshu.core.common.util.toStamp
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.relation.installRelationMaintainer
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.file.shared.SharedFile
import org.tenshu.core.file.shared.SharedFileThumbnails
import org.tenshu.core.security.SyncCryptoManager
import org.tenshu.core.security.syncCryptoManager
import org.tenshu.file.common.fileServiceCommonModule
import org.tenshu.identity.OwnedRealmMaster
import org.tenshu.identity.RealmReclaim
import org.tenshu.identity.common.identityServiceCommonModule
import org.tenshu.sync.common.RealmContext
import org.tenshu.sync.common.RevivedContent
import org.tenshu.sync.common.syncServiceCommonModule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The reclaim backfill's ordering rules (`shared-realm-lifecycle.md` §4.3, §4.6, §4.7), at the moments a running
 * system only reaches by luck.
 */
class SharedRealmFilesBackfillTest {

    private val realm = "realm-1"

    private inner class Fixture(
        scope: CoroutineScope,
        val sourced: (String) -> Boolean? = { true },
        val readable: (String) -> Boolean = { true },
        val placeFails: Set<String> = emptySet(),
        rotated: Boolean = false,
    ) {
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
        /** Every reap the backfill asked the realm's relay for. */
        val reaps = mutableListOf<org.tenshu.sync.common.ReapRemoval>()
        private val store = object : org.tenshu.sync.common.ContentBlobStore {
            override suspend fun putChunk(ref: String, ciphertext: ByteArray) = error("not used")
            override suspend fun getChunk(ref: String) = error("not used")
            override suspend fun reapRemovals(removals: List<org.tenshu.sync.common.ReapRemoval>): Boolean {
                reaps += removals
                return true
            }
        }
        val registry = RealmRegistry(manager, contentBlobStoreFactory = { store }).also {
            it.register(
                RealmContext(
                    ownerId = realm,
                    deviceId = manager.currentDeviceId,
                    derivedKeys = SyncCryptoManager.DerivedKeys(ByteArray(32) { 1 }, ByteArray(32) { 2 }),
                    deviceSigningKeyPair = crypto.generateDeviceSigningKeyPair(),
                    masterKeyPair = null,
                    retiredKeys = if (rotated) {
                        listOf(org.tenshu.sync.common.RetiredRealmKeys(SyncCryptoManager.DerivedKeys(ByteArray(32) { 3 }, ByteArray(32) { 4 }), 1L))
                    } else {
                        emptyList()
                    },
                ),
                relay = MockSyncRelay(proxy.tContext, simulateLatency = false),
            )
        }
        /** Contents described, in the order of each one-request describe. */
        val asked = mutableListOf<String>()
        val placedIds = mutableListOf<String>()
        /** The property each placed content went under. */
        val placedProperties = mutableMapOf<String, String>()
        /** Thumbnail content ids the owner's personal store holds; any other answers `Unsourced`. */
        val thumbnailsHeld = mutableSetOf<String>()
        /** Each row's version (its latest write's HLC), as a device holding it would read it. */
        val versions = mutableMapOf<String, org.tenshu.core.time.HybridLogicalClock>()
        val revives = mutableMapOf<String, RealmContentDescribe>()
        val files = SharedRealmFiles(
            sessionContext = ctx,
            realmRegistry = registry,
            placer = { contentId, _, propertyId ->
                placedIds += contentId
                placedProperties[contentId] = propertyId
                when {
                    contentId in placeFails -> RealmContentDescribe.Failed
                    propertyId != SharedFile.DATA_PROPERTY_ID && contentId !in thumbnailsHeld -> RealmContentDescribe.Unsourced
                    else -> RealmContentDescribe.Described(listOf("blob-x"))
                }
            },
            describeAll = { _, contents -> asked += contents.keys; true },
            rowVersion = { id -> versions[(id as DataId.StringDataId).keyValue.get().substringAfter("::")] },
            copier = { _, _ -> null },
            reviver = { contentId, _ -> revives.getValue(contentId) },
            sourced = { contentId -> sourced(contentId) },
            readable = { contentId, _ -> readable(contentId) },
            awaitEmitIdle = { org.tenshu.sync.common.EmitWaitResult.Sealed },
            nowMs = { 0L },
            scope = scope,
            passIntervalMs = 0L,
        )

        init {
            ctx.saveData(OwnedRealmMaster.create(proxy.tContext, realm, ByteArray(32), ByteArray(64)))
            save("root", SharedFile.ROOT_PARENT, isFolder = true, contentId = "")
        }

        fun save(fileId: String, parent: String, isFolder: Boolean = false, contentId: String, thumbnails: Set<String> = emptySet()) {
            ctx.saveData(
                Entity.create<SharedFile>(
                    context = proxy.tContext,
                    composite = SharedFile.create(proxy.tContext, realm, fileId, parent, fileId, isFolder, contentId),
                ) { SharedFileThumbnails.applyTo(this, thumbnails) },
            )
        }

        fun thumbnailsOf(fileId: String): Set<String> = ctx.database.getData(
            DataId.StringDataId.create(proxy.tContext, SharedFile.ID, SharedFile.compositeKey(realm, fileId)),
            asEntity = true,
        )?.let(SharedFileThumbnails::ofRow).orEmpty()

        /** The `fileId` of every `SharedFile` saved from now on. */
        fun recordSaves(): List<String> {
            val saved = mutableListOf<String>()
            ctx.proxy.observerRegistry.add(object : org.tenshu.core.common.proxy.DataObserver {
                override fun onDataSaved(data: org.tenshu.core.Data, origin: org.tenshu.core.common.proxy.WriteOrigin) {
                    val entity = data as? Entity<*> ?: return
                    if (entity.type.get() == SharedFile.ID) saved += entity.getFieldValue<TString>(SharedFile.Field.FILE_ID).get()
                }
                override fun onDataDeleted(dataId: DataId, origin: org.tenshu.core.common.proxy.WriteOrigin) = Unit
            })
            return saved
        }

        /** Something still waiting in the realm's outbound queue. */
        fun queueABlock() {
            val queue = org.tenshu.core.common.proxy.ArrayDatabaseReference(
                arrayId = DataId.RelationDataId.create(
                    context = proxy.tContext,
                    type = org.tenshu.sync.SyncBlock.ID,
                    relationId = RealmRegistry.pendingBlocksRelationId(org.tenshu.sync.SyncService.Collections.PENDING_BLOCKS, realm),
                ),
                isEntity = false,
                elementSchemaId = org.tenshu.sync.SyncBlock.ID,
            )
            ctx.database.addToArray(
                queue,
                org.tenshu.sync.SyncBlock.create(
                    context = proxy.tContext,
                    blockId = "queued",
                    ownerId = realm,
                    hlc = org.tenshu.core.time.HybridLogicalClock.create(proxy.tContext, 1L, 0L, "d"),
                    encryptedPayload = byteArrayOf(1),
                    targetEntityIdHash = "holder",
                ),
            )
        }

        fun completePull() {
            val pulls = registry.runtimeFor(realm)!!.pulls
            pulls.finish(pulls.begin(), complete = true)
        }

        fun contentOf(fileId: String): String? = (ctx.database.getData(
            DataId.StringDataId.create(proxy.tContext, SharedFile.ID, SharedFile.compositeKey(realm, fileId)),
            asEntity = true,
        ) as? Entity<*>)?.getFieldValue<TString>(SharedFile.Field.CONTENT_ID)?.get()
    }

    @Test
    fun aDeviceStillCatchingUp_movesNoRealmForward() = runTest {
        val f = Fixture(backgroundScope)
        f.save("doc", "root", contentId = "c1")

        repeat(3) { f.files.pass(realm) }
        assertEquals(RealmReclaim.State.OFF, f.files.reclaimState(realm), "⚠⚠ no complete pull of the realm yet")
        assertTrue(f.asked.isEmpty(), "nothing is described from a store that may be partial")

        // A pull that started after the backfill first looked, and left nothing waiting.
        f.completePull()
        f.files.pass(realm)

        assertEquals(RealmReclaim.State.WRITING, f.files.reclaimState(realm))
        assertEquals(listOf("c1"), f.asked)
    }

    /**
     * ⚠⚠ The review of SL-8's D9/D12: a realm that re-registers gets a runtime whose pull count starts again at 0. A mark
     * kept from the old runtime held the backfill back until the new one had pulled as often again.
     */
    @Test
    fun aReRegisteredRuntime_doesNotHoldTheBackfillBack() = runTest {
        val f = Fixture(backgroundScope)
        f.save("doc", "root", contentId = "c1")
        repeat(50) { f.completePull() }
        f.files.pass(realm) // takes the mark, at the old runtime's count of 50
        val old = f.registry.runtimeFor(realm)!!
        f.registry.register(old.context, old.relay)

        f.files.pass(realm) // the new runtime's first look
        f.completePull()
        f.files.pass(realm)

        assertEquals(RealmReclaim.State.WRITING, f.files.reclaimState(realm), "⚠⚠ held back by the old runtime's count")
    }

    /**
     * ⚠⚠ Every source is checked before anything is described. A realm left `OFF` holding descriptions with no edge is
     * what a relay's first armed sweep seeds onto the clock (`ContentFreeing.seedClockOnce`), freeing live files T later.
     */
    @Test
    fun oneUnsourcedLeaf_meansNothingIsDescribed() = runTest {
        val f = Fixture(backgroundScope, sourced = { it != "ghost" })
        f.save("doc", "root", contentId = "c1")
        f.save("ghost-row", "root", contentId = "ghost")

        f.files.pass(realm)
        f.completePull()
        f.files.pass(realm)

        assertEquals(RealmReclaim.State.OFF, f.files.reclaimState(realm))
        assertTrue(f.asked.isEmpty(), "⚠⚠ described before the scan finished: ${f.asked}")
    }

    /** ⚠⚠ A device behind on the realm could drop the edges of a row another owner device has since restored. */
    @Test
    fun aDeviceStillCatchingUp_dropsNoDeletedRowsEdges() = runTest {
        val f = Fixture(backgroundScope)
        f.ctx.saveData(RealmReclaim.create(f.proxy.tContext, realm, RealmReclaim.State.COMPLETE))
        f.save("doc", SharedFile.REMOVED_PARENT, contentId = "c1")
        val version = org.tenshu.core.time.HybridLogicalClock.create(f.proxy.tContext, 5_000L, 2L, "owner-device")
        f.versions["doc"] = version

        repeat(3) { f.files.pass(realm) }
        assertTrue(f.reaps.isEmpty(), "nothing is reaped before a complete pull")

        f.completePull()
        f.files.pass(realm)
        assertEquals(1, f.reaps.size, "the deleted row's one name, on a realm never rotated: ${f.reaps}")
        assertEquals("c1", f.contentOf("doc"), "⚠⚠ through the relay's reap, never a row write that would re-send its name")
        // ⚠⚠ At the row's own version, the same on every device, so a later restore is always above it.
        assertEquals(version.toStamp().encode(), f.reaps.single().hlc)
    }

    /**
     * ⚠⚠ `WRITING` re-sends only a row a member on the current key can open (SL-3's rule, §5.6), and stays at `WRITING`
     * until every live row has gone out with its edge.
     */
    @Test
    fun aRowNoMemberCanOpen_isNotReSent_andHoldsTheRealmAtWriting() = runTest {
        val f = Fixture(backgroundScope, readable = { it != "sealed-away" })
        f.save("doc", "root", contentId = "c1")
        f.save("hidden", "root", contentId = "sealed-away")
        val saved = mutableListOf<String>()
        f.ctx.proxy.observerRegistry.add(object : org.tenshu.core.common.proxy.DataObserver {
            override fun onDataSaved(data: org.tenshu.core.Data, origin: org.tenshu.core.common.proxy.WriteOrigin) {
                val entity = data as? Entity<*>
                val fileId = if (entity != null && entity.type.get() == SharedFile.ID) {
                    entity.getFieldValue<TString>(SharedFile.Field.FILE_ID).get()
                } else {
                    (data as? SharedFile)?.fileId?.get()
                }
                fileId?.let(saved::add)
            }
            override fun onDataDeleted(dataId: DataId, origin: org.tenshu.core.common.proxy.WriteOrigin) = Unit
        })
        f.ctx.saveData(RealmReclaim.create(f.proxy.tContext, realm, RealmReclaim.State.WRITING))
        f.files.pass(realm)
        f.completePull()
        repeat(4) { f.files.pass(realm) }

        assertEquals(listOf("doc"), saved, "⚠⚠ a row no member on the current key can open is never re-sent")
        assertEquals(RealmReclaim.State.WRITING, f.files.reclaimState(realm), "not COMPLETE while a live row has no edge")
    }

    /** ⚠⚠ No reap while the realm's queue holds anything: the delete, or a twin's push, may not have landed. */
    @Test
    fun aRealmWithABlockQueued_reapsNothing() = runTest {
        val f = Fixture(backgroundScope)
        f.ctx.saveData(RealmReclaim.create(f.proxy.tContext, realm, RealmReclaim.State.COMPLETE))
        f.save("doc", SharedFile.REMOVED_PARENT, contentId = "c1")
        f.versions["doc"] = org.tenshu.core.time.HybridLogicalClock.create(f.proxy.tContext, 5_000L, 0L, "owner-device")
        f.queueABlock()
        f.files.pass(realm)
        f.completePull()
        repeat(3) { f.files.pass(realm) }
        assertTrue(f.reaps.isEmpty(), "${f.reaps}")
    }

    /** ⚠⚠ A row no member on the current key can open is not deleted: the write would send its name (SL-3, §5.6). */
    @Test
    fun aRowHeldBackByARotation_isNotWrittenByADelete() = runTest {
        val f = Fixture(backgroundScope, readable = { it != "sealed-away" }, rotated = true)
        f.save("hidden", "root", contentId = "sealed-away")
        assertEquals(0, f.files.remove(realm, "hidden"))
        assertEquals("sealed-away", f.contentOf("hidden"))
    }

    /** ⚠⚠ A pass describes every content in one request, or none: a half-described `OFF` realm is what seeding frees. */
    @Test
    fun aPassThatCannotPlaceEveryContent_describesNothing() = runTest {
        val f = Fixture(backgroundScope, placeFails = setOf("c2"))
        f.save("one", "root", contentId = "c1")
        f.save("two", "root", contentId = "c2")
        f.files.pass(realm)
        f.completePull()
        f.files.pass(realm)
        assertTrue(f.asked.isEmpty(), "⚠⚠ described before every content was placed: ${f.asked}")
        assertEquals(RealmReclaim.State.OFF, f.files.reclaimState(realm))
    }

    /** ⚠⚠ The backfill never writes a deleted row: after a rotation the write would send its name to new members. */
    @Test
    fun theBackfill_neverWritesADeletedRow() = runTest {
        val f = Fixture(backgroundScope, sourced = { it != "gone" })
        f.save("doc", "root", contentId = "c1")
        f.save("old", SharedFile.REMOVED_PARENT, contentId = "gone")
        val saved = f.recordSaves()
        f.files.pass(realm)
        f.completePull()
        repeat(3) { f.files.pass(realm) }
        assertTrue("old" !in saved, "⚠⚠ a deleted row was written: $saved")
    }

    /** ⚠⚠ A live row is never reaped: after a rotation its old name may be its content's only edge. */
    @Test
    fun aLiveRow_isNeverReaped() = runTest {
        val f = Fixture(backgroundScope)
        f.ctx.saveData(RealmReclaim.create(f.proxy.tContext, realm, RealmReclaim.State.COMPLETE))
        f.save("doc", "root", contentId = "c1")
        f.files.pass(realm)
        f.completePull()
        repeat(3) { f.files.pass(realm) }
        assertTrue(f.reaps.isEmpty(), "${f.reaps}")
    }

    /**
     * ⚠⚠ `content_freed` drops a shared block only when the personal relay **answered** that the source is gone
     * (§4.6). A read or upload that merely failed keeps the block queued, or a restored file would never reach members.
     */
    @Test
    fun aReviveThatCouldNotBeMade_keepsTheBlock_andOnlyAMissingSourceDropsIt() = runTest {
        val f = Fixture(backgroundScope)
        f.revives["back"] = RealmContentDescribe.Freed(listOf("blob-1", "blob-m"))
        f.revives["flaky"] = RealmContentDescribe.Failed
        f.revives["gone"] = RealmContentDescribe.Unsourced

        assertEquals(
            SharedRealmFiles.Revive.Revived(listOf(RevivedContent("back", listOf("blob-1", "blob-m")))),
            f.files.reviveFor(realm, listOf("back")),
        )
        assertEquals(SharedRealmFiles.Revive.NotNow, f.files.reviveFor(realm, listOf("back", "flaky")), "⚠⚠ unknown is not gone")
        assertEquals(SharedRealmFiles.Revive.Unsourced, f.files.reviveFor(realm, listOf("back", "gone")))
    }

    // ---- thumbnails (`drive-shared-placements.md` §11.3, PL1c) -----------------------------------------------------

    /**
     * ⚠⚠ A row listing thumbnails turns its edges on with the rest of the realm: each listed class is placed under its
     * own property and described before the row pushes, and one that cannot be placed is dropped from the re-emitted row,
     * so no edge names undescribed content. It never keeps the realm `OFF`.
     */
    @Test
    fun theBackfill_describesListedThumbnails_andDropsOnesItCannotPlace() = runTest {
        val f = Fixture(backgroundScope)
        val list = org.tenshu.core.file.GetStoredThumbnail.CLASS_LIST
        val large = org.tenshu.core.file.GetStoredThumbnail.CLASS_LARGE
        val listId = sharedThumbnailContentId("c1", list)
        val largeId = sharedThumbnailContentId("c1", large)
        f.thumbnailsHeld += listId
        f.save("pic", "root", contentId = "c1", thumbnails = setOf(list, large))
        f.files.pass(realm) // the first look only takes the pull mark
        f.completePull()
        f.files.pass(realm)

        assertEquals(RealmReclaim.State.WRITING, f.files.reclaimState(realm), "⚠ a missing thumbnail holds nothing back")
        assertTrue(f.asked.containsAll(listOf("c1", listId)), "the file and its held thumbnail are described")
        assertTrue(largeId !in f.asked)
        assertEquals(SharedFileThumbnails.propertyId(list), f.placedProperties[listId], "⚠⚠ under its own property")
        assertEquals(SharedFile.DATA_PROPERTY_ID, f.placedProperties["c1"])
        assertEquals(setOf(list), f.thumbnailsOf("pic"), "⚠⚠ the re-emitted row lists only what was described")
    }
}
