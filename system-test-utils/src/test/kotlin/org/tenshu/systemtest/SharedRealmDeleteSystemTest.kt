package org.tenshu.systemtest

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.tenshu.contact.CompleteContactHandshake
import org.tenshu.contact.ContactInvite
import org.tenshu.contact.ContactService
import org.tenshu.contact.TenshuIdentity
import org.tenshu.contact.awaitInviteAck
import org.tenshu.contact.client.contactService
import org.tenshu.contact.completeContactHandshake
import org.tenshu.contact.createContactInvite
import org.tenshu.contact.redeemContactInvite
import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.TByteArray
import org.tenshu.core.TResult
import org.tenshu.core.TString
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.util.InviteLinkPayload
import org.tenshu.core.common.util.sha256
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.file.Data
import org.tenshu.core.file.File
import org.tenshu.core.file.shared.SharedFile
import org.tenshu.core.file.system.createFolder
import org.tenshu.core.file.system.deleteFile
import org.tenshu.core.file.system.listSharedFolder
import org.tenshu.core.file.system.readSharedFile
import org.tenshu.core.file.system.shareFolderIntoRealm
import org.tenshu.core.file.system.uploadFile
import org.tenshu.file.client.fileService
import org.tenshu.identity.Member
import org.tenshu.identity.RealmReclaim
import org.tenshu.identity.RealmRewrap
import org.tenshu.sync.SyncBlock
import org.tenshu.sync.SyncService
import org.tenshu.sync.acceptSharedRealmGrant
import org.tenshu.sync.client.syncService
import org.tenshu.sync.common.SyncBlockEmitterHolder
import org.tenshu.sync.common.keyScopedManifestRefOf
import org.tenshu.sync.common.manifestKeyTag
import org.tenshu.sync.common.manifestRefOf
import org.tenshu.sync.removeSharedRealmMember
import org.tenshu.sync.createSharedRealm
import org.tenshu.sync.grantSharedRealmMembership
import org.tenshu.sync.pollPendingGrants
import org.tenshu.sync.proxy.RealmRegistry
import org.tenshu.sync.proxy.RealmRegistryHolder
import org.tenshu.sync.proxy.SharedRealmFiles
import org.tenshu.sync.proxy.SyncObserver
import org.tenshu.sync.relay.storage.ContentSweepJob
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * SL-4 end to end (`shared-realm-lifecycle.md` §4, the SL-4 list in §11): a delete in a shared realm is a row write,
 * its bytes leave the relay after the sweep, and nothing a member still needs is ever freed.
 *
 * Owner and member are two accounts; the relay runs the production SQLite content plane with its clock moved by the
 * test, so the sweep's grace T passes on demand.
 */
@OptIn(ExperimentalStdlibApi::class)
class SharedRealmDeleteSystemTest {

    private val skew = AtomicLong(0)
    private val relayClock: () -> Long = { System.currentTimeMillis() + skew.get() }

    private val payload = ByteArray(5_000) { (it % 239).toByte() }

    private class Fixture(
        val system: TestSystem,
        val owner: TestClient,
        val member: TestClient,
        val realmId: String,
        val memberId: String,
    )

    // ---- the SL-4 list -------------------------------------------------------------------------------------------

    @Test
    fun aDeletedFile_leavesTheRelayAfterTheSweep_andItsQuotaIsReleased(): Unit = withShare {
        val (wrapper, doc) = share("/trip")
        // At once when this device had pulled the realm before sharing (`admitRealmRows`), else by the backfill.
        stepUntil("the share never started reclaiming") { files.reclaimState(realmId) == RealmReclaim.State.COMPLETE }
        val contentId = contentOf(owner, doc)
        awaitEdge(contentId)
        val refs = system.contentRefs.refsOf(realmId, contentId)
        assertTrue(refs.isNotEmpty(), "the copy was described")
        val index = system.contentBlobs.blobIndex(realmId)
        assertTrue(refs.all { it in index }, "every described ref is stored in the realm")
        val usedBefore = system.contentBlobs.bytesUsed(realmId)
        val contentBytes = refs.sumOf { index.getValue(it).byteLen }

        assertEquals(1, files.remove(realmId, doc))
        stepUntil("the member's listing never dropped the file") { memberNames(wrapper).isEmpty() }
        stepUntil("the content never lost its last edge") { system.contentEdges.unreferencedSince(realmId, contentId) != null }
        assertEquals(contentBytes, system.contentFreeing!!.heldBytes(realmId), "held at once, so no longer charged")

        assertEquals(0, sweep.runOnce().freed, "nothing is freed before T")
        skew.addAndGet(T)
        assertTrue(sweep.runOnce().freed >= 1)
        val after = system.contentBlobs.blobIndex(realmId)
        assertTrue((refs - manifestRefOf(contentId)).none { it in after }, "the realm's chunks left the relay")
        assertTrue(system.contentBlobs.bytesUsed(realmId) < usedBefore, "the realm's stored total dropped")
        assertEquals(0L, system.contentFreeing!!.heldBytes(realmId))
    }

    @Test
    fun aShareBeforeTheRealmsFirstPull_leavesTheMarkerToTheBackfill(): Unit = runBlocking {
        val system = TestSystem.builder()
            .stepped()
            .durableContentPlane(Files.createTempDirectory("sl4-fresh").toFile(), relayClock, graceMs = T)
            .build()
        try {
            val owner = system.client("owner", TestClientRole.RealmHost)
            owner.bootstrapAsHost(deviceName = "Owner")
            val fs = owner.tenshuClient.fileService.defaultFileSystem
            fs.createFolder("/trip") as TResult.Success
            fs.uploadFile("/trip", "doc.bin", payload) as TResult.Success
            system.sync(owner)
            val realmId = ((owner.tenshuClient.syncService.createSharedRealm() as TResult.Success).value as TString).get()
            // No tick since: this device has never pulled the realm, so "holds no row" proves nothing yet.
            fs.shareFolderIntoRealm("/trip", realmId).let { assertTrue(it is TResult.Success, "share: $it") }
            val files = requireNotNull(owner.registry.sharedRealmFiles)
            assertEquals(RealmReclaim.State.OFF, files.reclaimState(realmId), "⚠⚠ not fresh before a complete pull")

            system.syncUntil("the backfill never completed", maxRounds = MAX_ROUNDS) {
                delay(SETTLE_MS)
                system.syncClock!!.advance(11.minutes)
                files.reclaimState(realmId) == RealmReclaim.State.COMPLETE
            }
        } finally {
            system.shutdown()
        }
    }

    /**
     * After a removal's rotation (SL-3) every holder has a new name at the relay, and SL-3's pass writes a key-scoped
     * manifest copy. A file deleted after it still leaves the relay, copy included (`shared-realm-lifecycle.md` §4.7).
     */
    @Test
    fun aFileDeletedAfterARotation_stillLeavesTheRelay_withItsKeyScopedCopy(): Unit = withShare {
        val (_, doc) = share("/trip")
        val contentId = contentOf(owner, doc)
        stepUntil("the share never started reclaiming") { files.reclaimState(realmId) == RealmReclaim.State.COMPLETE }
        awaitEdge(contentId)

        owner.tenshuClient.syncService.removeSharedRealmMember(realmId, memberId) as TResult.Success
        val current = assertNotNull(owner.registry.runtimeFor(realmId)).context.derivedKeys
        val scoped = keyScopedManifestRefOf(contentId, manifestKeyTag(current.sharedIdentityKey))
        stepUntil("the re-seal pass never finished") {
            owner.tenshuClient.syncService.pollPendingGrants()
            owner.executionContext.database.getData(
                DataId.StringDataId.create(owner.executionContext.context, RealmRewrap.ID, realmId),
            ) != null && scoped in system.contentBlobs.blobIndex(realmId)
        }
        stepUntil("the key-scoped copy never joined the description") { scoped in system.contentRefs.refsOf(realmId, contentId) }

        // ⚠⚠ SL-3's write-once original (§5.6): after a personal re-emit changes the chunks, sharing the content again
        // must leave the original, which members on the old key read, exactly as it was.
        val original = assertNotNull(system.contentBlobs.get(realmId, manifestRefOf(contentId)))
        reEmitPersonal("/trip/doc.bin")
        owner.tenshuClient.fileService.defaultFileSystem.shareFolderIntoRealm("/trip", realmId)
            .let { assertTrue(it is TResult.Success, "share again: $it") }
        assertContentEquals(original, system.contentBlobs.get(realmId, manifestRefOf(contentId)), "⚠⚠ the original was rewritten")

        // The second share wrote the row the first one made, so there is one row to delete.
        assertEquals(listOf(realmId to doc), files.liveFilesNamed("doc.bin"), "sharing again added a row")
        files.liveFilesNamed("doc.bin").forEach { (realm, fileId) -> files.remove(realm, fileId) }
        stepUntil("⚠⚠ the pre-rotation edge never went") { system.contentEdges.unreferencedSince(realmId, contentId) != null }
        skew.addAndGet(T)
        sweep.runOnce()
        assertEquals(setOf(contentId), system.contentFreeing!!.freedAmong(realmId, listOf(contentId)))
        assertTrue(scoped !in system.contentBlobs.blobIndex(realmId), "the key-scoped copy left with the content")
    }

    @Test
    fun twoRowsSharingAContent_keepItUntilTheLastGoes(): Unit = withShare {
        val (_, first) = share("/trip")
        val second = plantTwin(of = first)
        val contentId = contentOf(owner, first)
        assertEquals(contentId, contentOf(owner, second), "precondition: both rows name one content")
        awaitHolders(contentId, 2)

        files.remove(realmId, first)
        stepUntil("the first delete never reached the relay") { system.contentEdges.holdersOf(realmId, contentId).size == 1 }
        skew.addAndGet(T)
        sweep.runOnce()
        assertTrue(system.contentFreeing!!.freedAmong(realmId, listOf(contentId)).isEmpty(), "the second row keeps it")
        assertMemberReads(second)

        files.remove(realmId, second)
        stepUntil("the second delete never reached the relay") { system.contentEdges.unreferencedSince(realmId, contentId) != null }
        skew.addAndGet(T)
        sweep.runOnce()
        assertEquals(setOf(contentId), system.contentFreeing!!.freedAmong(realmId, listOf(contentId)), "freed once the last went")
    }

    @Test
    fun aLegacyTwin_keepsItsBytes_whenTheOtherIsDeletedBeforeTheBackfill(): Unit = withShare {
        // An unsourced leaf holds the realm at OFF, so the twins below are rows from before reclamation.
        plantLegacyRow(contentId = GHOST)
        val (_, first) = share("/trip", expectedWrappers = 2)
        val twin = plantTwin(of = first)
        val contentId = contentOf(owner, first)
        assertEquals(contentId, contentOf(owner, twin), "precondition: both rows name one content")
        assertEquals(RealmReclaim.State.OFF, files.reclaimState(realmId), "precondition: rows from before reclamation")
        // ⚠ Deleted while OFF: the row keeps its content, so the backfill gives it an edge like its twin's.
        files.remove(realmId, first)
        assertEquals(contentId, contentOfOrNull(owner, first), "a delete before COMPLETE keeps the content")
        // Deleting the unsourced leaf lets the backfill run.
        files.remove(realmId, "ghost")

        stepUntil("the backfill never completed") { files.reclaimState(realmId) == RealmReclaim.State.COMPLETE }
        stepUntil("the edges never settled") { system.contentEdges.holdersOf(realmId, contentId).size == 1 }
        skew.addAndGet(T)
        sweep.runOnce()
        assertTrue(system.contentFreeing!!.freedAmong(realmId, listOf(contentId)).isEmpty(), "the twin keeps it")
        assertMemberReads(twin)
    }

    @Test
    fun aDeleteDuringTheBackfill_keepsItsContent_untilEveryEdgeLanded(): Unit = withShare {
        plantLegacyRow(contentId = GHOST)
        val (_, first) = share("/trip", expectedWrappers = 2)
        val twin = plantTwin(of = first)
        val contentId = contentOf(owner, first)
        files.remove(realmId, "ghost")
        stepUntil("the backfill never started writing edges") { files.reclaimState(realmId) == RealmReclaim.State.WRITING }

        // The edges are queued and cannot land: the relay answers this device's writes with a 402, as for a lapsed share.
        val deviceId = assertNotNull(owner.registry.runtimeFor(realmId)).context.deviceId
        val lapse = byteArrayOf(0x4c, 0x41, 0x50, 0x53, 0x45)
        system.membershipStore.recordAdmission(realmId, lapse, deviceId)
        files.remove(realmId, first)
        assertEquals(contentId, contentOfOrNull(owner, first), "⚠⚠ a delete before COMPLETE keeps its content")
        repeat(ROUNDS_WITHOUT_EDGES) { round() }
        assertEquals(RealmReclaim.State.WRITING, files.reclaimState(realmId), "⚠⚠ not COMPLETE while edges are still queued")
        assertEquals(contentId, contentOfOrNull(owner, first))

        system.membershipStore.clearAdmissions(realmId, lapse)
        stepUntil("the backfill never completed") { files.reclaimState(realmId) == RealmReclaim.State.COMPLETE }
        stepUntil("the edges never settled") { system.contentEdges.holdersOf(realmId, contentId).size == 1 }
        skew.addAndGet(T)
        sweep.runOnce()
        assertTrue(system.contentFreeing!!.freedAmong(realmId, listOf(contentId)).isEmpty(), "the twin keeps it")
        assertMemberReads(twin)
    }

    @Test
    fun aRealmWithAnUnsourcedLeaf_emitsNoEdges(): Unit = withShare {
        plantLegacyRow(contentId = GHOST)
        val (_, doc) = share("/trip", expectedWrappers = 2)
        val contentId = contentOf(owner, doc)
        repeat(ROUNDS_WITHOUT_EDGES) { round() }
        assertEquals(RealmReclaim.State.OFF, files.reclaimState(realmId), "a leaf with no personal source keeps it off")
        assertTrue(system.contentEdges.holdersOf(realmId, contentId).isEmpty(), "no row of the realm pushed an edge")
        // ⚠⚠ Nor a description: an `OFF` realm's described, edge-less content is what a relay's first armed sweep
        // seeds onto the clock, and it would free this live file T later.
        assertTrue(system.contentRefs.refsOf(realmId, contentId).isEmpty(), "an OFF realm describes nothing")

        files.remove(realmId, doc)
        repeat(ROUNDS_WITHOUT_EDGES) { round() }
        skew.addAndGet(T)
        sweep.runOnce()
        assertTrue(system.contentFreeing!!.freedAmong(realmId, listOf(contentId)).isEmpty(), "nothing is freed, so nothing goes uncharged")
        assertTrue(system.contentRefs.refsOf(realmId, contentId).all { it in system.contentBlobs.blobIndex(realmId) })
    }

    @Test
    fun aPersonalReEmitWithNewChunks_neverLeavesTheRealmDescribingChunksItDoesNotHold(): Unit = withShare {
        plantLegacyRow(contentId = GHOST)
        val (_, doc) = share("/trip", expectedWrappers = 2)
        val contentId = contentOf(owner, doc)
        val realmChunksBefore = system.contentBlobs.blobIndex(realmId).keys
        // A later personal emit of the same content mints a fresh CEK, so its chunks are new refs.
        reEmitPersonal("/trip/doc.bin")
        val personalOwner = requireNotNull(owner.syncManager.currentOwnerId)
        stepUntil("the personal re-emit never described new chunks") {
            system.contentRefs.refsOf(personalOwner, contentId).any { it !in realmChunksBefore }
        }

        files.remove(realmId, "ghost")
        stepUntil("the backfill never completed") { files.reclaimState(realmId) == RealmReclaim.State.COMPLETE }
        val described = system.contentRefs.refsOf(realmId, contentId)
        val stored = system.contentBlobs.blobIndex(realmId)
        assertTrue(described.isNotEmpty())
        assertTrue(described.all { it in stored }, "every ref the realm describes is one the realm holds: ${described - stored.keys}")
        assertEquals(
            system.contentRefs.refsOf(personalOwner, contentId).toSet(),
            described.toSet(),
            "the realm describes the personal set, which it now holds",
        )
        assertMemberReads(doc)
    }

    @Test
    fun aFileRestoredAfterItsContentWasFreed_reachesMembers(): Unit = withShare {
        val (wrapper, doc) = share("/trip")
        val contentId = contentOf(owner, doc)
        awaitEdge(contentId)
        files.remove(realmId, doc)
        stepUntil("the delete never reached the relay") { system.contentEdges.unreferencedSince(realmId, contentId) != null }
        skew.addAndGet(T)
        sweep.runOnce()
        assertEquals(setOf(contentId), system.contentFreeing!!.freedAmong(realmId, listOf(contentId)))

        assertTrue(files.restore(realmId, doc, wrapper, contentId), "restored")
        stepUntil("the restored file never revived") { system.contentFreeing!!.freedAmong(realmId, listOf(contentId)).isEmpty() }
        stepUntil("the member never listed the restored file") { memberNames(wrapper) == listOf("doc.bin") }
        assertMemberReads(doc)
        assertTrue(system.contentRefs.refsOf(realmId, contentId).all { it in system.contentBlobs.blobIndex(realmId) })
    }

    @Test
    fun aFreedFileWithNoPersonalSource_isNeverRetired(): Unit = withShare {
        val (wrapper, doc) = share("/trip")
        val contentId = contentOf(owner, doc)
        awaitEdge(contentId)
        // Restore copies the content first, so it must still exist; then the personal file goes as well.
        val personalOwner = requireNotNull(owner.syncManager.currentOwnerId)
        files.remove(realmId, doc)
        assertTrue(owner.tenshuClient.fileService.defaultFileSystem.deleteFile("/trip/doc.bin") is TResult.Success<*>)
        stepUntil("neither copy lost its last edge") {
            system.contentEdges.unreferencedSince(realmId, contentId) != null &&
                system.contentEdges.unreferencedSince(personalOwner, contentId) != null
        }
        skew.addAndGet(T)
        sweep.runOnce()
        assertEquals(setOf(contentId), system.contentFreeing!!.freedAmong(personalOwner, listOf(contentId)))

        // The reconciler's own write, as SL-5 would make it once the personal file is back with the same content:
        // here nothing can source it, so the revive must drop the block and leave the row alone.
        saveRow(owner, doc, parent = wrapper, contentId = contentId)
        stepUntil("the refused block never left the queue") { queued(owner) == 0 }
        val row = assertNotNull(rowOf(owner, doc), "⚠⚠ the freed path never retires a SharedFile row")
        assertEquals(wrapper, text(row, SharedFile.Field.PARENT_FILE_ID), "the row stays as it was")
    }

    // ---- fixture -------------------------------------------------------------------------------------------------

    private fun withShare(block: suspend Fixture.() -> Unit) = runBlocking {
        val system = TestSystem.builder()
            .stepped()
            .durableContentPlane(Files.createTempDirectory("sl4-system").toFile(), relayClock, graceMs = T)
            .build()
        try {
            val owner = system.client("owner", TestClientRole.RealmHost)
            val member = system.client("member", TestClientRole.RealmHost)
            owner.bootstrapAsHost(deviceName = "Owner")
            member.bootstrapAsHost(deviceName = "Member")
            establish(system, owner, member).block()
        } finally {
            system.shutdown()
        }
    }

    private suspend fun establish(system: TestSystem, owner: TestClient, member: TestClient): Fixture {
        handshake(system, owner, member)
        val ownerFingerprint = sha256(owner.syncManager.getRealmEncryptionKeyPair()!!.publicKey).toHexString()
        val personId = owner.personIdFor(member)
        val realmId = ((owner.tenshuClient.syncService.createSharedRealm() as TResult.Success).value as TString).get()
        val authorityHex = ((owner.tenshuClient.syncService
            .grantSharedRealmMembership(realmId, personId, label = "Trip") as TResult.Success).value!!).get()
        val memberId = sha256(authorityHex.hexToByteArray()).toHexString()
        member.tenshuClient.syncService.pollPendingGrants()
        member.tenshuClient.syncService.acceptSharedRealmGrant(ownerFingerprint) as TResult.Success
        system.syncUntil("the owner never wrote the member's row", maxRounds = MAX_ROUNDS) {
            delay(SETTLE_MS)
            owner.tenshuClient.syncService.pollPendingGrants()
            owner.executionContext.database.getData(
                DataId.StringDataId.create(owner.executionContext.context, Member.ID, Member.compositeKey(realmId, memberId)),
            ) != null
        }
        val fs = owner.tenshuClient.fileService.defaultFileSystem
        fs.createFolder("/trip") as TResult.Success
        fs.uploadFile("/trip", "doc.bin", payload) as TResult.Success
        return Fixture(system, owner, member, realmId, memberId)
    }

    private val Fixture.files: SharedRealmFiles get() = requireNotNull(owner.registry.sharedRealmFiles)

    private val Fixture.sweep: ContentSweepJob get() = requireNotNull(system.contentSweep)

    /** Shares [folder] into the realm and waits until the member lists its file; returns (wrapper id, file id). */
    private suspend fun Fixture.share(folder: String, expectedWrappers: Int = 1): Pair<String, String> {
        val before = memberRows(SharedFile.ROOT_PARENT).mapNotNull { text(it, SharedFile.Field.FILE_ID) }.toSet()
        owner.tenshuClient.fileService.defaultFileSystem.shareFolderIntoRealm(folder, realmId)
            .let { assertTrue(it is TResult.Success, "share: $it") }
        var result: Pair<String, String>? = null
        stepUntil("the member never saw the shared file") {
            val wrappers = memberRows(SharedFile.ROOT_PARENT)
            if (wrappers.size < expectedWrappers) return@stepUntil false
            val wrapper = wrappers.mapNotNull { text(it, SharedFile.Field.FILE_ID) }.firstOrNull { it !in before }
                ?: return@stepUntil false
            val file = memberRows(wrapper).firstOrNull()?.let { text(it, SharedFile.Field.FILE_ID) } ?: return@stepUntil false
            result = wrapper to file
            true
        }
        return result!!
    }

    /** A row from before reclamation: a folder (or, with [contentId], a leaf) the realm held before any marker. */
    private suspend fun Fixture.plantLegacyRow(contentId: String? = null) {
        val wrapper = "legacy"
        saveRow(owner, wrapper, parent = SharedFile.ROOT_PARENT, contentId = "", isFolder = true, name = "old")
        if (contentId != null) saveRow(owner, "ghost", parent = wrapper, contentId = contentId, name = "ghost.bin")
        stepUntil("the member never saw the legacy row") { memberRows(SharedFile.ROOT_PARENT).isNotEmpty() }
    }

    /**
     * A second live row naming the content of [of], in a folder of its own at the realm root: two rows, one content.
     * Saved as a row, since sharing a folder again writes the rows it already has. Returns the twin's id.
     */
    private suspend fun Fixture.plantTwin(of: String): String {
        saveRow(owner, "twin-folder", parent = SharedFile.ROOT_PARENT, contentId = "", isFolder = true, name = "trip")
        saveRow(owner, "twin", parent = "twin-folder", contentId = contentOf(owner, of))
        stepUntil("the member never saw the twin row") { memberRows("twin-folder").isNotEmpty() }
        return "twin"
    }

    private fun Fixture.saveRow(
        client: TestClient,
        fileId: String,
        parent: String,
        contentId: String,
        isFolder: Boolean = false,
        name: String = "doc.bin",
    ) {
        client.executionContext.saveData(
            Entity.create<SharedFile>(
                context = client.executionContext.context,
                composite = SharedFile.create(
                    context = client.executionContext.context,
                    realmId = realmId,
                    fileId = fileId,
                    parentFileId = parent,
                    name = name,
                    isFolder = isFolder,
                    contentId = contentId,
                ),
            ),
        )
    }

    /** What `emitFileContentNow` does on a revive or a repair: the same content, a fresh CEK, new chunk refs. */
    private suspend fun Fixture.reEmitPersonal(path: String) {
        val observer = owner.koinApp.koin.get<SyncBlockEmitterHolder>().fileContentEmitter as SyncObserver
        val id = DataId.StringDataId.create(owner.executionContext.context, File.ID, path)
        assertTrue(observer.repairFileContent(targetEntityId = id, propertyId = File.Data.id, filePath = path), "re-emitted")
    }

    private suspend fun Fixture.awaitEdge(contentId: String) = awaitHolders(contentId, 1)

    private suspend fun Fixture.awaitHolders(contentId: String, count: Int) =
        stepUntil("the realm never held $count edge(s) for the content") {
            system.contentEdges.holdersOf(realmId, contentId).size == count &&
                system.contentRefs.refsOf(realmId, contentId).isNotEmpty()
        }

    private suspend fun Fixture.assertMemberReads(fileId: String) {
        stepUntil("the member never read the file") {
            val read = member.tenshuClient.fileService.defaultFileSystem.readSharedFile(realmId, fileId)
            read is TResult.Success && (read.value as? TByteArray)?.get()?.contentEquals(payload) == true
        }
        val read = member.tenshuClient.fileService.defaultFileSystem.readSharedFile(realmId, fileId) as TResult.Success
        assertContentEquals(payload, (read.value as TByteArray).get())
    }

    private suspend fun Fixture.memberNames(parent: String): List<String> =
        memberRows(parent).mapNotNull { text(it, SharedFile.Field.NAME) }

    private suspend fun Fixture.memberRows(parent: String): List<Data> =
        (member.tenshuClient.fileService.defaultFileSystem.listSharedFolder(realmId, parent) as? TResult.Success)
            ?.value?.toList().orEmpty()

    private fun Fixture.rowOf(client: TestClient, fileId: String): Data? = client.executionContext.database.getData(
        DataId.StringDataId.create(client.executionContext.context, SharedFile.ID, SharedFile.compositeKey(realmId, fileId)),
        asEntity = true,
    )

    private fun Fixture.contentOfOrNull(client: TestClient, fileId: String): String? =
        rowOf(client, fileId)?.let { text(it, SharedFile.Field.CONTENT_ID) }?.takeIf { it.isNotBlank() }

    private fun Fixture.contentOf(client: TestClient, fileId: String): String =
        assertNotNull(contentOfOrNull(client, fileId), "the row names no content")

    private fun Fixture.queued(client: TestClient): Int = client.executionContext.database.getArrayData(
        ArrayDatabaseReference(
            arrayId = DataId.RelationDataId.create(
                context = client.executionContext.context,
                type = SyncBlock.ID,
                relationId = RealmRegistry.pendingBlocksRelationId(SyncService.Collections.PENDING_BLOCKS, realmId),
            ),
            isEntity = false,
            elementSchemaId = SyncBlock.ID,
        ),
    )?.toList()?.size ?: 0

    private suspend fun Fixture.round() {
        system.syncClock!!.advance(11.minutes)
        system.sync(*system.clients.toTypedArray())
        delay(SETTLE_MS)
    }

    private suspend fun Fixture.stepUntil(what: String, predicate: suspend () -> Boolean) {
        system.syncUntil(what, maxRounds = MAX_ROUNDS) {
            delay(SETTLE_MS)
            if (predicate()) return@syncUntil true
            system.syncClock!!.advance(11.minutes)
            false
        }
    }

    private suspend fun handshake(system: TestSystem, owner: TestClient, other: TestClient) {
        val link = ((owner.tenshuClient.contactService.createContactInvite() as TResult.Success).value as TString).get()
        val inviteId = InviteLinkPayload.parse(link).inviteIdHex
        other.tenshuClient.contactService.redeemContactInvite(link, selfAssertedName = "Other")
        system.syncUntil("the invite was never redeemed", devices = listOf(owner, other)) {
            owner.invite(inviteId)?.let { text(it, ContactInvite.Field.STATUS) } == ContactInvite.Status.REDEEMED
        }
        owner.tenshuClient.contactService.completeContactHandshake(
            inviteId = inviteId,
            decision = CompleteContactHandshake.Decision.ACCEPT,
            shownFingerprint = owner.invite(inviteId)?.let { text(it, ContactInvite.Field.CLAIMED_FINGERPRINT) }.orEmpty(),
            newPersonName = "Other",
            selfAssertedName = "Owner",
        )
        other.tenshuClient.contactService.awaitInviteAck(inviteId).await()
        system.syncUntil("the contact never arrived", devices = listOf(owner, other)) {
            other.rows(ContactService.Relations.TENSHU_IDENTITIES, TenshuIdentity.ID).isNotEmpty()
        }
    }

    private val TestClient.registry: RealmRegistry
        get() = requireNotNull(koinApp.koin.get<RealmRegistryHolder>().realmRegistry)

    private fun TestClient.personIdFor(other: TestClient): String {
        val fingerprint = sha256(other.syncManager.getRealmEncryptionKeyPair()!!.publicKey).toHexString()
        return rows(ContactService.Relations.TENSHU_IDENTITIES, TenshuIdentity.ID)
            .first { text(it, TenshuIdentity.Field.FINGERPRINT) == fingerprint }
            .let { text(it, TenshuIdentity.Field.PERSON_ID)!! }
    }

    private fun TestClient.invite(inviteId: String): Data? =
        rows(ContactService.Relations.CONTACT_INVITES, ContactInvite.ID)
            .firstOrNull { text(it, ContactInvite.Field.INVITE_ID) == inviteId }

    private fun TestClient.rows(relationId: String, schemaId: String): List<Data> {
        val ref = ArrayDatabaseReference(
            arrayId = DataId.RelationDataId.create(executionContext.context, type = TList.ID, relationId = relationId),
            isEntity = false,
            elementSchemaId = schemaId,
        )
        return executionContext.database.getArrayData(ref)?.toList() ?: emptyList()
    }

    private fun text(row: Data, fieldId: String): String? = when (row) {
        is Entity<*> -> runCatching { row.getFieldValue<TString>(fieldId).get() }.getOrNull()
        is Composite -> runCatching { row.getField<TString>(fieldId).get() }.getOrNull()
        else -> null
    }

    private companion object {
        const val T = 15 * 60_000L

        /** A content id with no personal manifest anywhere: an unsourced leaf. */
        val GHOST = "0".repeat(32)
        const val MAX_ROUNDS = 120
        const val ROUNDS_WITHOUT_EDGES = 6

        /** The reclaim pass runs beside the tick, so a round gives it a moment to land. */
        const val SETTLE_MS = 25L
    }
}
