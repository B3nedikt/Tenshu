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
import org.tenshu.core.TBoolean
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
import org.tenshu.core.file.shared.SharedFile
import org.tenshu.core.file.system.createFolder
import org.tenshu.core.file.system.deleteFile
import org.tenshu.core.file.system.listSharedFolder
import org.tenshu.core.file.system.mountSharedRealm
import org.tenshu.core.file.system.moveFile
import org.tenshu.core.file.system.readSharedFile
import org.tenshu.core.file.system.replaceFile
import org.tenshu.core.file.system.shareFolderIntoRealm
import org.tenshu.core.file.system.uploadFile
import org.tenshu.file.client.fileService
import org.tenshu.identity.Member
import org.tenshu.identity.RealmRewrap
import org.tenshu.identity.SharePublication
import org.tenshu.sync.acceptSharedRealmGrant
import org.tenshu.sync.client.syncService
import org.tenshu.sync.createSharedRealm
import org.tenshu.sync.grantSharedRealmMembership
import org.tenshu.sync.pollPendingGrants
import org.tenshu.sync.proxy.RealmRegistry
import org.tenshu.sync.proxy.RealmRegistryHolder
import org.tenshu.sync.proxy.ShareReconciler
import org.tenshu.sync.removeSharedRealmMember
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * SL-5 end to end (`shared-realm-lifecycle.md` §3, the SL-5 list in §11): a shared folder stays live. Owner and member
 * are two accounts against the in-process relay with real crypto; the member only ever reads.
 *
 * The guards themselves, at the moments a running system reaches by luck, are `ShareReconcilerTest`.
 */
@OptIn(ExperimentalStdlibApi::class)
class SharedRealmLiveFolderSystemTest {

    private val doc = ByteArray(4_000) { (it % 211).toByte() }
    private val deep = ByteArray(6_000) { (it % 197).toByte() }
    private val added = ByteArray(3_000) { (it % 181).toByte() }
    private val edited = ByteArray(5_000) { (it % 173).toByte() }

    private class Fixture(
        val system: TestSystem,
        val owner: TestClient,
        val member: TestClient,
        val realmId: String,
        val memberId: String,
    )

    @Test
    fun addsEditsRenamesMovesDeletesAndARestore_atDepth_reachTheMember(): Unit = withShare {
        awaitTree("the first share") { it.keys == setOf("/doc.bin", "/inner", "/inner/deep.bin") }
        val firstIds = memberTree()

        fs.uploadFile("/trip/inner", "new.bin", added) as TResult.Success
        awaitReads("/inner/new.bin", added)
        val newId = memberTree().getValue("/inner/new.bin")

        fs.replaceFile("/trip/inner", "deep.bin", edited) as TResult.Success
        awaitReads("/inner/deep.bin", edited)
        assertEquals(firstIds.getValue("/inner/deep.bin"), memberTree().getValue("/inner/deep.bin"), "an edit keeps the row")

        fs.moveFile("/trip/doc.bin", "/trip/renamed.bin") as TResult.Success
        awaitTree("the rename") { "/renamed.bin" in it && "/doc.bin" !in it }
        assertEquals(firstIds.getValue("/doc.bin"), memberTree().getValue("/renamed.bin"), "a rename keeps the row")

        fs.moveFile("/trip/inner/new.bin", "/trip/new.bin") as TResult.Success
        awaitTree("the move") { "/new.bin" in it && "/inner/new.bin" !in it }
        assertEquals(newId, memberTree().getValue("/new.bin"), "a move keeps the row")

        fs.createFolder("/trip/inner/sub") as TResult.Success
        fs.uploadFile("/trip/inner/sub", "x.bin", added) as TResult.Success
        awaitReads("/inner/sub/x.bin", added)
        val xId = memberTree().getValue("/inner/sub/x.bin")
        fs.moveFile("/trip/inner/sub", "/trip/sub") as TResult.Success
        awaitTree("the folder move") { "/sub/x.bin" in it && "/inner/sub" !in it }
        assertEquals(xId, memberTree().getValue("/sub/x.bin"), "a file inside a moved folder keeps its row")

        fs.deleteFile("/trip/inner/deep.bin") as TResult.Success
        awaitTree("the delete at depth") { "/inner/deep.bin" !in it }

        // Into Trash and back: the same row returns, so the member sees the file they had.
        fs.createFolder("/Trash") as TResult.Success
        fs.moveFile("/trip/renamed.bin", "/Trash/renamed.bin") as TResult.Success
        awaitTree("the move to Trash") { "/renamed.bin" !in it }
        fs.moveFile("/Trash/renamed.bin", "/trip/renamed.bin") as TResult.Success
        awaitReads("/renamed.bin", doc)
        assertEquals(firstIds.getValue("/doc.bin"), memberTree().getValue("/renamed.bin"), "a restore revives the same row")
        assertEquals(
            setOf("/renamed.bin", "/inner", "/new.bin", "/sub", "/sub/x.bin"),
            memberTree().keys,
            "nothing else came or went",
        )
    }

    /**
     * ⚠⚠ SL-8's D12: on a device, a move and a rename reached members only after Control restarted, while adds and
     * deletes did. Here once the share's reclaim backfill has settled (its `WRITING` step re-sends every row), as on a
     * device that has run for a while.
     */
    @Test
    fun aRenameAndAMove_afterTheBackfillSettled_reachTheMember(): Unit = withShare {
        awaitTree("the first share") { it.keys == setOf("/doc.bin", "/inner", "/inner/deep.bin") }
        val reclaim = requireNotNull(owner.registry.sharedRealmFiles)
        stepUntil("the share's reclaim backfill never settled") {
            reclaim.reclaimState(realmId) == org.tenshu.identity.RealmReclaim.State.COMPLETE
        }
        val firstIds = memberTree()

        fs.moveFile("/trip/doc.bin", "/trip/renamed.bin") as TResult.Success
        awaitTree("the rename") { "/renamed.bin" in it && "/doc.bin" !in it }
        assertEquals(firstIds.getValue("/doc.bin"), memberTree().getValue("/renamed.bin"))

        fs.createFolder("/trip/inner/sub") as TResult.Success
        awaitTree("the new folder") { "/inner/sub" in it }
        fs.moveFile("/trip/inner/deep.bin", "/trip/inner/sub/deep.bin") as TResult.Success
        awaitTree("the move") { "/inner/sub/deep.bin" in it && "/inner/deep.bin" !in it }
        assertEquals(firstIds.getValue("/inner/deep.bin"), memberTree().getValue("/inner/sub/deep.bin"))
    }

    @Test
    fun aShareMadeBeforeTheReconciler_goesLive_withItsRowsMatched(): Unit = withShare {
        awaitTree("the first share") { it.keys == setOf("/doc.bin", "/inner", "/inner/deep.bin") }
        val ids = memberTree()
        // The share's own rows (no publication yet) are adopted: published, never written again or duplicated.
        stepUntil("the owner never published the share's rows") {
            ids.values.all { publication(it) != null }
        }
        assertEquals(ids, memberTree(), "⚠⚠ adopting the share changed or duplicated its rows")
        fs.uploadFile("/trip", "late.bin", added) as TResult.Success
        awaitReads("/late.bin", added)
        assertEquals(ids + ("/late.bin" to memberTree().getValue("/late.bin")), memberTree())
    }

    /**
     * `ShareFolderIntoRealm` run a second time before the live folder has looked at the share: what a caller does
     * after a first run whose result it never got. The member must see one folder, and the share must still go live.
     */
    @Test
    fun theShareRunAgainRightAway_showsTheMemberOneFolder_andStillGoesLive(): Unit = withShare {
        fs.shareFolderIntoRealm("/trip", realmId).let { assertTrue(it is TResult.Success, "the second run: $it") }

        awaitTree("the share") { it.keys == setOf("/doc.bin", "/inner", "/inner/deep.bin") }
        val ids = memberTree()
        stepUntil("the owner never published the share's rows") { ids.values.all { publication(it) != null } }
        assertEquals(1, memberRows(SharedFile.ROOT_PARENT).size, "the member sees the shared folder twice")
        assertEquals(ids, memberTree())
        assertReads(ids.getValue("/doc.bin"), doc)

        fs.replaceFile("/trip/inner", "deep.bin", edited) as TResult.Success
        awaitReads("/inner/deep.bin", edited)
        assertEquals(ids, memberTree(), "an edit after the second run changed or added a row")
    }

    /**
     * And run again once the share is live, with every row published. The run writes each row again from this device,
     * which the live folder must read as explained, or the folder's later changes would stop reaching the member.
     */
    @Test
    fun theShareRunAgainOnceItIsLive_leavesTheMemberTheRowsTheyHad_andTheFolderStaysLive(): Unit = withShare {
        awaitTree("the first share") { it.keys == setOf("/doc.bin", "/inner", "/inner/deep.bin") }
        val ids = memberTree()
        stepUntil("the owner never published the share's rows") { ids.values.all { publication(it) != null } }

        fs.shareFolderIntoRealm("/trip", realmId).let { assertTrue(it is TResult.Success, "the second run: $it") }
        repeat(ROUNDS) { round() }

        assertEquals(1, memberRows(SharedFile.ROOT_PARENT).size, "the member sees the shared folder twice")
        assertEquals(ids, memberTree(), "the second run changed or duplicated the member's rows")

        fs.moveFile("/trip/doc.bin", "/trip/renamed.bin") as TResult.Success
        awaitTree("the rename") { "/renamed.bin" in it && "/doc.bin" !in it }
        assertEquals(ids.getValue("/doc.bin"), memberTree().getValue("/renamed.bin"), "a rename keeps the row")
        fs.uploadFile("/trip", "late.bin", added) as TResult.Success
        awaitReads("/late.bin", added)
        assertEquals(setOf("/renamed.bin", "/inner", "/inner/deep.bin", "/late.bin"), memberTree().keys)
    }

    @Test
    fun deletingTheSharedFolder_pausesTheShare_andRemovesNothing(): Unit = withShare {
        awaitTree("the first share") { it.keys == setOf("/doc.bin", "/inner", "/inner/deep.bin") }
        val ids = memberTree()
        fs.deleteFile("/trip") as TResult.Success
        stepUntil("the reconciler never noticed the folder was gone") { reconciler.isPaused(realmId) }
        repeat(ROUNDS) { round() }
        assertEquals(ids, memberTree(), "⚠⚠ deleting the shared folder emptied the member's copy")
        assertReads(ids.getValue("/doc.bin"), doc)
    }

    /**
     * ⚠⚠ SL-5's entry precondition 1 for SL-3's re-seal (§10.2): a row whose version moved between the pass's walk and
     * its re-save is not re-sent stale over the newer write.
     */
    @Test
    fun theReSealPass_doesNotResendARowOverAWriteThatLandedMidPass(): Unit = withShare {
        awaitTree("the first share") { it.keys == setOf("/doc.bin", "/inner", "/inner/deep.bin") }
        val docId = memberTree().getValue("/doc.bin")
        val registry = owner.registry
        // ⚠ The live folder would rightly put the personal name back; held off this row so only the pass writes it.
        reconciler.beforeWrite = { _, fileId -> check(fileId != docId) { "held for the test" } }
        // Another write of the leaf lands while the pass copies a manifest, at every leaf it reaches, so one of them is
        // the leaf's own: between the pass reading the row and re-saving it.
        var landed = 0
        registry.rewrapCheckpoint = { realm ->
            if (realm == realmId) {
                val row = assertNotNull(rowOf(owner, docId))
                landed++
                saveRow(owner, docId, parent = text(row, SharedFile.Field.PARENT_FILE_ID)!!, name = "landed-$landed.bin",
                    contentId = text(row, SharedFile.Field.CONTENT_ID)!!)
            }
        }
        owner.tenshuClient.syncService.removeSharedRealmMember(realmId, memberId) as TResult.Success
        system.syncUntil("the re-seal pass never reached the leaves", maxRounds = MAX_ROUNDS) {
            system.syncClock!!.advance(3.minutes)
            delay(SETTLE_MS)
            owner.tenshuClient.syncService.pollPendingGrants()
            landed >= 2
        }
        registry.rewrapCheckpoint = null
        assertEquals("landed-$landed.bin", text(rowOf(owner, docId)!!, SharedFile.Field.NAME), "⚠⚠ the pass re-sent a row over a newer write")
        stepUntil("the pass never finished once the row stopped moving") {
            owner.tenshuClient.syncService.pollPendingGrants()
            owner.executionContext.database.getData(
                DataId.StringDataId.create(owner.executionContext.context, RealmRewrap.ID, realmId),
            ) != null
        }
    }

    /**
     * ⚠⚠ The same pass re-sends a row as stored, never the copy its folder's listing read: that listing is read before the
     * walk goes down into an earlier sibling, and a write can land while it is down there. Here the share lists `inner`
     * before `doc.bin` (the order the folder was filled), so the write lands at `deep.bin`, after `doc.bin` was listed.
     */
    @Test
    fun theReSealPass_resendsTheRowAsStored_notAsItsFolderListedIt(): Unit = withShare {
        awaitTree("the first share") { it.keys == setOf("/doc.bin", "/inner", "/inner/deep.bin") }
        val docId = memberTree().getValue("/doc.bin")
        reconciler.beforeWrite = { _, fileId -> check(fileId != docId) { "held for the test" } }
        var landed = false
        owner.registry.rewrapCheckpoint = { realm ->
            if (realm == realmId && !landed) {
                landed = true
                val row = assertNotNull(rowOf(owner, docId))
                saveRow(owner, docId, parent = text(row, SharedFile.Field.PARENT_FILE_ID)!!, name = "landed.bin",
                    contentId = text(row, SharedFile.Field.CONTENT_ID)!!)
            }
        }
        owner.tenshuClient.syncService.removeSharedRealmMember(realmId, memberId) as TResult.Success
        stepUntil("the re-seal pass never finished") {
            owner.tenshuClient.syncService.pollPendingGrants()
            owner.executionContext.database.getData(
                DataId.StringDataId.create(owner.executionContext.context, RealmRewrap.ID, realmId),
            ) != null
        }
        assertTrue(landed)
        assertEquals("landed.bin", text(rowOf(owner, docId)!!, SharedFile.Field.NAME), "⚠⚠ the pass re-sent its listing's stale copy")
    }

    // ---- fixture -------------------------------------------------------------------------------------------------

    private fun withShare(block: suspend Fixture.() -> Unit) = runBlocking {
        val system = TestSystem.builder()
            .stepped()
            .durableContentPlane(Files.createTempDirectory("sl5-system").toFile(), { System.currentTimeMillis() }, graceMs = 15 * 60_000L)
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
        fs.createFolder("/trip/inner") as TResult.Success
        fs.uploadFile("/trip", "doc.bin", doc) as TResult.Success
        fs.uploadFile("/trip/inner", "deep.bin", deep) as TResult.Success
        system.sync(owner)
        fs.shareFolderIntoRealm("/trip", realmId).let { assertTrue(it is TResult.Success, "share: $it") }
        // What `TenshuFilesRepository.shareFolder` does next: the owner's mount names the shared folder.
        fs.mountSharedRealm(sharedRealmId = realmId, parentPath = "/", name = "trip") as TResult.Success
        return Fixture(system, owner, member, realmId, memberId)
    }

    private val Fixture.fs get() = owner.tenshuClient.fileService.defaultFileSystem

    private val Fixture.reconciler: ShareReconciler get() = requireNotNull(owner.registry.shareReconciler)

    /** The member's live listing under the share's root folder, as `path → fileId`. */
    private suspend fun Fixture.memberTree(): Map<String, String> {
        val out = mutableMapOf<String, String>()
        suspend fun walk(parent: String, prefix: String) {
            for (row in memberRows(parent)) {
                val id = text(row, SharedFile.Field.FILE_ID) ?: continue
                // ⚠ The member's own reader filters on the current parent; checked here too.
                if (text(row, SharedFile.Field.PARENT_FILE_ID) != parent) continue
                val path = "$prefix/${text(row, SharedFile.Field.NAME)}"
                out[path] = id
                if (bool(row, SharedFile.Field.IS_FOLDER) == true) walk(id, path)
            }
        }
        val wrapper = memberRows(SharedFile.ROOT_PARENT).firstOrNull()?.let { text(it, SharedFile.Field.FILE_ID) } ?: return out
        walk(wrapper, "")
        return out
    }

    private suspend fun Fixture.awaitTree(what: String, predicate: (Map<String, String>) -> Boolean) {
        var last = emptyMap<String, String>()
        stepUntil("the member never saw $what (last: $last)") { memberTree().also { last = it }.let(predicate) }
    }

    private suspend fun Fixture.awaitReads(path: String, bytes: ByteArray) {
        stepUntil("the member never read $path") {
            val id = memberTree()[path] ?: return@stepUntil false
            reads(id, bytes)
        }
    }

    private suspend fun Fixture.assertReads(fileId: String, bytes: ByteArray) {
        stepUntil("the member never read $fileId") { reads(fileId, bytes) }
        val read = member.tenshuClient.fileService.defaultFileSystem.readSharedFile(realmId, fileId) as TResult.Success
        assertContentEquals(bytes, (read.value as TByteArray).get())
    }

    private suspend fun Fixture.reads(fileId: String, bytes: ByteArray): Boolean {
        val read = member.tenshuClient.fileService.defaultFileSystem.readSharedFile(realmId, fileId)
        return read is TResult.Success && (read.value as? TByteArray)?.get()?.contentEquals(bytes) == true
    }

    private suspend fun Fixture.memberRows(parent: String): List<Data> =
        (member.tenshuClient.fileService.defaultFileSystem.listSharedFolder(realmId, parent) as? TResult.Success)
            ?.value?.toList().orEmpty()

    private fun Fixture.publication(fileId: String): Data? = owner.executionContext.database.getData(
        DataId.StringDataId.create(owner.executionContext.context, SharePublication.ID, SharePublication.compositeKey(realmId, fileId)),
    )

    private fun Fixture.rowOf(client: TestClient, fileId: String): Data? = client.executionContext.database.getData(
        DataId.StringDataId.create(client.executionContext.context, SharedFile.ID, SharedFile.compositeKey(realmId, fileId)),
        asEntity = true,
    )

    private fun Fixture.saveRow(client: TestClient, fileId: String, parent: String, name: String, contentId: String) {
        client.executionContext.saveData(
            Entity.create<SharedFile>(
                context = client.executionContext.context,
                composite = SharedFile.create(
                    context = client.executionContext.context,
                    realmId = realmId,
                    fileId = fileId,
                    parentFileId = parent,
                    name = name,
                    isFolder = false,
                    contentId = contentId,
                ),
            ),
        )
    }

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

    private fun bool(row: Data, fieldId: String): Boolean? = when (row) {
        is Entity<*> -> runCatching { row.getFieldValue<TBoolean>(fieldId).get() }.getOrNull()
        is Composite -> runCatching { row.getField<TBoolean>(fieldId).get() }.getOrNull()
        else -> null
    }

    private companion object {
        const val MAX_ROUNDS = 120
        const val ROUNDS = 6

        /** The reconciler runs beside the tick, so a round gives it a moment to land. */
        const val SETTLE_MS = 40L
    }
}
