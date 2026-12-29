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
import org.tenshu.core.common.proxy.ExternalPropertyWriter
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.common.util.InviteLinkPayload
import org.tenshu.core.common.util.sha256
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.file.shared.SharedFile
import org.tenshu.core.file.system.createFolder
import org.tenshu.core.file.system.listSharedFolder
import org.tenshu.core.file.system.readSharedFile
import org.tenshu.core.file.system.shareFolderIntoRealm
import org.tenshu.core.file.system.uploadFile
import org.tenshu.file.client.fileService
import org.tenshu.identity.EndedShare
import org.tenshu.identity.Member
import org.tenshu.identity.client.identityService
import org.tenshu.identity.getEndedShares
import org.tenshu.sync.acceptSharedRealmGrant
import org.tenshu.sync.client.syncService
import org.tenshu.sync.closeContentStream
import org.tenshu.sync.createSharedRealm
import org.tenshu.sync.grantSharedRealmMembership
import org.tenshu.sync.openContentStream
import org.tenshu.sync.pollPendingGrants
import org.tenshu.sync.readContentRange
import org.tenshu.sync.relay.mailbox.ContentBlobStore
import org.tenshu.sync.proxy.RealmRegistryHolder
import org.tenshu.sync.proxy.SharedRealmCleanupStep
import org.tenshu.sync.removeSharedRealmMember
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * A member's verified copy of a shared file (`drive-streaming-preview.md` §3.6): a stream read whole keeps one, the
 * next open is served from it with no relay, and it is never served as content the row no longer names.
 *
 * "No relay" here is the relay holding none of the realm's blobs, which is what a stream sees when it cannot reach
 * the relay at all: the manifest is a blob too, so nothing can open from it. The two-emulator run in
 * `shared-realm-lifecycle.md` §11 stops the relay for real.
 */
@OptIn(ExperimentalStdlibApi::class)
class SharedFileVerifiedCopySystemTest {

    /** Two chunks and a bit, so "in order" means more than one chunk. */
    private val payload = ByteArray(2 * 2 * 1024 * 1024 + 1_000) { (it * 31 + 7).toByte() }

    private class Fixture(
        val system: TestSystem,
        val owner: TestClient,
        val member: TestClient,
        val realmId: String,
        val memberId: String,
        val fileId: String,
        val emptyFileId: String,
    )

    @Test
    fun aFileReadWholeOnce_opensWithNoRelay(): Unit = runBlocking {
        withShare { share ->
            share.forgetCopy()
            assertContentEquals(payload, share.streamWhole(), "the first open streams from the relay")
            assertNotNull(share.member.fileDatabase.readBytes(share.recordPath), "and keeps a verified copy")
            assertNull(share.member.fileDatabase.readBytes("${share.bytePath}.tenshu-streamed"), "with no partial")

            share.dropRelayContent()

            assertContentEquals(payload, share.streamWhole(), "the second open needs no relay")
        }
    }

    @Test
    fun aResolvedFile_isAVerifiedCopyToo(): Unit = runBlocking {
        withShare { share ->
            // The fixture read the file through `ReadSharedFile`, the reassembling path.
            assertNotNull(share.member.fileDatabase.readBytes(share.recordPath))
            share.dropRelayContent()
            assertContentEquals(payload, share.streamWhole())
        }
    }

    /**
     * `file-large-file-segments.md` §11.14's open check: a member streams a shared file stored as segments. The cut is
     * one chunk, so the payload is three segments.
     */
    @Test
    fun aSegmentedFile_isStreamedInOrder_acrossASegmentBoundary_andFromItsEnd(): Unit = runBlocking {
        val cut = 2L * 1024 * 1024
        withShare(cut = cut) { share ->
            share.forgetCopy()
            val sync = share.member.tenshuClient.syncService
            assertContentEquals(payload, share.streamWhole(), "in order, from the relay, through every segment")

            share.forgetCopy()
            val handle = share.open()
            try {
                // A read that starts in one segment and ends in the next.
                val across = (sync.readContentRange(handle, cut - 500, 1_000) as TResult.Success).value!!.get()
                assertContentEquals(payload.copyOfRange((cut - 500).toInt(), (cut - 500).toInt() + across.size), across)
                assertEquals(1_000, across.size, "one read, served from both segments")
                // And the end first, as a player does: the last segment alone.
                val tail = (sync.readContentRange(handle, payload.size - 100L, 100) as TResult.Success).value!!.get()
                assertContentEquals(payload.copyOfRange(payload.size - 100, payload.size), tail)
            } finally {
                sync.closeContentStream(handle)
            }
        }
    }

    @Test
    fun aStreamReadInPart_keepsNothing(): Unit = runBlocking {
        withShare { share ->
            share.forgetCopy()
            val sync = share.member.tenshuClient.syncService
            val handle = share.open()
            assertNotNull((sync.readContentRange(handle, 0L, 1024) as TResult.Success).value)
            sync.closeContentStream(handle)

            assertNull(share.member.fileDatabase.readBytes(share.recordPath), "no record")
            assertNull(share.member.fileDatabase.readBytes(share.bytePath), "no bytes")
            assertNull(share.member.fileDatabase.readBytes("${share.bytePath}.tenshu-streamed"), "no partial")
        }
    }

    @Test
    fun aStreamThatOnlySeeks_keepsNothing(): Unit = runBlocking {
        withShare { share ->
            share.forgetCopy()
            val sync = share.member.tenshuClient.syncService
            val handle = share.open()
            // What a player does first with a moov-at-tail MP4: the end, before anything else.
            assertNotNull((sync.readContentRange(handle, payload.size - 100L, 100) as TResult.Success).value)
            sync.closeContentStream(handle)

            assertNull(share.member.fileDatabase.readBytes(share.recordPath), "no record")
            assertNull(share.member.fileDatabase.readBytes("${share.bytePath}.tenshu-streamed"), "no partial")
        }
    }

    /** ⚠⚠ The byte path is keyed by file, not content: an owner's edit leaves the old bytes where they were. */
    @Test
    fun aCopyOfContentTheRowNoLongerNames_isNotServed(): Unit = runBlocking {
        withShare { share ->
            assertNotNull(share.member.fileDatabase.readBytes(share.recordPath))
            share.dropRelayContent()
            share.pointRowAt("content-the-owner-wrote-since")

            assertNull(share.tryOpen(), "the old bytes are not served as the new content")
        }
    }

    @Test
    fun aCopyChangedOnDisk_failsAWholeRead(): Unit = runBlocking {
        withShare { share ->
            share.dropRelayContent()
            val tampered = payload.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
            share.member.fileDatabase.writeRawByteArray(share.bytePath, tampered)

            val sync = share.member.tenshuClient.syncService
            val handle = share.open()
            var offset = 0L
            var failed = false
            while (offset < payload.size) {
                val read = (sync.readContentRange(handle, offset, READ) as? TResult.Success)?.value?.get()
                if (read == null) {
                    failed = true
                    break
                }
                offset += read.size
            }
            assertTrue(failed, "a whole read of changed bytes never completes")
        }
    }

    /** ⚠⚠ A player seeks: a changed chunk it reads first is refused, not served, and the copy is dropped. */
    @Test
    fun aSeekIntoAChangedChunk_isRefused(): Unit = runBlocking {
        withShare { share ->
            share.dropRelayContent()
            val chunk = 2 * 1024 * 1024
            val tampered = payload.copyOf().also { it[chunk + 10] = (it[chunk + 10] + 1).toByte() }
            share.member.fileDatabase.writeRawByteArray(share.bytePath, tampered)

            val sync = share.member.tenshuClient.syncService
            val handle = share.open()
            val read = sync.readContentRange(handle, chunk.toLong(), 1024)
            assertTrue(read is TResult.Failure<*> || (read as TResult.Success).value == null, "was $read")
            assertNull(share.member.fileDatabase.readBytes(share.recordPath), "the copy loses its record")
        }
    }

    /** A record whose chunk digests do not fold to its whole-file hash vouches for nothing. */
    @Test
    fun aRecordInconsistentWithItsHash_isNotServed(): Unit = runBlocking {
        withShare { share ->
            share.dropRelayContent()
            val lines = share.member.fileDatabase.readBytes(share.recordPath)!!.get().decodeToString().split('\n')
            val forged = lines.toMutableList().also { it[it.size - 1] = "0".repeat(64) }.joinToString("\n")
            share.member.fileDatabase.writeRawByteArray(share.recordPath, forged.encodeToByteArray())

            assertNull(share.tryOpen())
        }
    }

    /** An empty file is one empty chunk nobody reads: opening it online must still keep its copy. */
    @Test
    fun anEmptyFileOpenedOnce_opensWithNoRelay(): Unit = runBlocking {
        withShare { share ->
            val key = SharedFile.compositeKey(share.realmId, share.emptyFileId)
            val emptyPath = "/.shared/${share.realmId}/${share.emptyFileId}"
            val sync = share.member.tenshuClient.syncService
            share.member.fileDatabase.deleteFile(emptyPath + ExternalPropertyWriter.VERIFIED_COPY_RECORD_SUFFIX)
            share.member.fileDatabase.deleteFile(emptyPath)

            suspend fun open(): String? = (sync.openContentStream(
                entityType = SharedFile.ID,
                entityKey = key,
                propertyId = SharedFile.DATA_PROPERTY_ID,
            ) as? TResult.Success)?.value?.handle?.get()

            sync.closeContentStream(assertNotNull(open(), "opens online"))
            assertNotNull(share.member.fileDatabase.readBytes(emptyPath + ExternalPropertyWriter.VERIFIED_COPY_RECORD_SUFFIX))

            share.dropRelayContent()
            assertNotNull(open(), "and again with no relay")
        }
    }

    /** A copy that fails its hash is dropped, so the file is not unopenable until the share ends. */
    @Test
    fun aCopyThatFailsItsHash_isDropped_andTheRelayServesTheNextOpen(): Unit = runBlocking {
        withShare { share ->
            val tampered = payload.copyOf().also { it[0] = (it[0] + 1).toByte() }
            share.member.fileDatabase.writeRawByteArray(share.bytePath, tampered)

            assertNull(share.streamWhole(), "the changed copy fails a whole read")
            assertNull(share.member.fileDatabase.readBytes(share.recordPath), "and loses its record")

            assertContentEquals(payload, share.streamWhole(), "the next open streams from the relay")
            assertNotNull(share.member.fileDatabase.readBytes(share.recordPath), "and keeps a good copy")
            assertContentEquals(payload, share.member.fileDatabase.readBytes(share.bytePath)?.get())
        }
    }

    /** ⚠⚠ A stream that opened before an owner's edit finishes after it: its copy is of content the row left. */
    @Test
    fun aStreamOpenedBeforeAnEdit_keepsNoCopy(): Unit = runBlocking {
        withShare { share ->
            share.forgetCopy()
            val sync = share.member.tenshuClient.syncService
            val handle = share.open()
            var offset = 0L
            while (offset < payload.size - READ) {
                offset += (sync.readContentRange(handle, offset, READ) as TResult.Success).value!!.get().size
            }
            share.pointRowAt("content-the-owner-wrote-since")
            while (offset < payload.size) {
                offset += (sync.readContentRange(handle, offset, READ) as TResult.Success).value!!.get().size
            }
            sync.closeContentStream(handle)

            assertNull(share.member.fileDatabase.readBytes(share.recordPath), "no record")
            assertNull(share.member.fileDatabase.readBytes(share.bytePath), "no bytes")
            assertNull(share.member.fileDatabase.readBytes("${share.bytePath}.tenshu-streamed"), "no partial")
        }
    }

    @Test
    fun theCopy_goesWithTheAccess_andAnOpenLocalStreamEnds(): Unit = runBlocking {
        withShare { share ->
            share.dropRelayContent()
            val sync = share.member.tenshuClient.syncService
            val handle = share.open()
            assertNotNull((sync.readContentRange(handle, 0L, READ) as TResult.Success).value)

            share.owner.tenshuClient.syncService.removeSharedRealmMember(share.realmId, share.memberId) as TResult.Success
            share.stepUntilCleaned()

            val after = sync.readContentRange(handle, 0L, READ)
            assertTrue(after is TResult.Failure<*> || (after as TResult.Success).value == null, "was $after")
            assertNull(share.member.fileDatabase.readBytes(share.recordPath), "the record is gone")
            assertNull(share.member.fileDatabase.readBytes(share.bytePath), "and the bytes")
            assertNull(share.tryOpen(), "nothing opens")
        }
    }

    /**
     * ⚠⚠ Halted after the realm is unregistered and before its bytes go: the copy is still on disk, and neither
     * an open local stream nor a new open may serve it. Only the end of access stands between them.
     */
    @Test
    fun aCleanupHaltedBeforeTheBytesGo_servesNothing(): Unit = runBlocking {
        withShare { share ->
            share.dropRelayContent()
            val sync = share.member.tenshuClient.syncService
            val handle = share.open()
            assertNotNull((sync.readContentRange(handle, 0L, READ) as TResult.Success).value)
            val registry = requireNotNull(share.member.koinApp.koin.get<RealmRegistryHolder>().realmRegistry)
            var crashes = 0
            registry.cleanupCheckpoint = {
                if (it == SharedRealmCleanupStep.QUEUE_DROPPED) {
                    crashes++
                    error("halted at $it")
                }
            }

            share.owner.tenshuClient.syncService.removeSharedRealmMember(share.realmId, share.memberId) as TResult.Success
            share.system.syncUntil("the cleanup never reached its halt", devices = listOf(share.member), maxRounds = MAX_ROUNDS) {
                share.system.syncClock!!.advance(3.minutes)
                delay(SETTLE_MS)
                crashes > 0
            }

            assertNotNull(share.member.fileDatabase.readBytes(share.bytePath), "the fixture halted with the copy on disk")
            assertNotNull(share.member.fileDatabase.readBytes(share.recordPath), "and its record")
            val after = sync.readContentRange(handle, READ.toLong(), READ)
            assertTrue(after is TResult.Failure<*> || (after as TResult.Success).value == null, "the open stream ended: $after")
            assertNull(share.tryOpen(), "and nothing opens")
            registry.cleanupCheckpoint = {}
        }
    }

    // --- fixture --------------------------------------------------------------------------------------------

    private val Fixture.bytePath get() = "/.shared/$realmId/$fileId"
    private val Fixture.recordPath get() = bytePath + ExternalPropertyWriter.VERIFIED_COPY_RECORD_SUFFIX

    private fun Fixture.forgetCopy() {
        member.fileDatabase.deleteFile(bytePath)
        member.fileDatabase.deleteFile(recordPath)
    }

    private fun Fixture.dropRelayContent() {
        (system.contentBlobs as ContentBlobStore).clear()
    }

    /** What an owner's edit does to the member's row once it lands: the same file names other content. */
    private fun Fixture.pointRowAt(contentId: String) {
        val context = member.sessionContext.context
        member.sessionContext.saveData(
            Entity.create<SharedFile>(
                context = context,
                composite = SharedFile.create(
                    context = context,
                    realmId = realmId,
                    fileId = fileId,
                    parentFileId = parentOf(fileId),
                    name = "doc.bin",
                    isFolder = false,
                    contentId = contentId,
                ),
            ),
            origin = WriteOrigin.SYNC_INGEST,
        )
    }

    private fun Fixture.parentOf(fileId: String): String {
        val row = member.sessionContext.database.getData(
            DataId.StringDataId.create(member.sessionContext.context, SharedFile.ID, SharedFile.compositeKey(realmId, fileId)),
        )
        return assertNotNull(row?.text(SharedFile.Field.PARENT_FILE_ID))
    }

    private suspend fun Fixture.tryOpen(): String? =
        (member.tenshuClient.syncService.openContentStream(
            entityType = SharedFile.ID,
            entityKey = SharedFile.compositeKey(realmId, fileId),
            propertyId = SharedFile.DATA_PROPERTY_ID,
        ) as? TResult.Success)?.value?.handle?.get()

    private suspend fun Fixture.open(): String = assertNotNull(tryOpen(), "the stream opens")

    /** What Drive's viewer does to make a whole file: bounded reads, in order, to the end. */
    private suspend fun Fixture.streamWhole(): ByteArray? {
        val sync = member.tenshuClient.syncService
        val handle = tryOpen() ?: return null
        try {
            val out = java.io.ByteArrayOutputStream()
            var offset = 0L
            while (offset < payload.size) {
                val read = (sync.readContentRange(handle, offset, READ) as? TResult.Success)?.value?.get()
                    ?: return null
                if (read.isEmpty()) return null
                out.write(read)
                offset += read.size
            }
            return out.toByteArray()
        } finally {
            sync.closeContentStream(handle)
        }
    }

    private suspend fun Fixture.stepUntilCleaned() {
        repeat(MAX_ROUNDS) {
            if (member.notice(realmId)?.cleanedUp?.get() == true) return
            system.syncClock!!.advance(3.minutes)
            system.sync(*system.clients.toTypedArray())
            delay(SETTLE_MS)
        }
        assertTrue(member.notice(realmId)?.cleanedUp?.get() == true, "access never ended")
    }

    /** [cut]: where both devices cut content into segments (`file-large-file-segments.md`); the production cut when null. */
    private suspend fun withShare(cut: Long? = null, block: suspend (Fixture) -> Unit) {
        val system = TestSystem.builder().stepped().build()
        try {
            val owner = system.client("owner", TestClientRole.RealmHost, contentSegmentBytes = cut)
            val member = system.client("member", TestClientRole.RealmHost, contentSegmentBytes = cut)
            owner.bootstrapAsHost(deviceName = "Owner")
            member.bootstrapAsHost(deviceName = "Member")
            block(establish(system, owner, member))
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
            owner.memberRow(realmId, memberId) != null
        }

        val files = owner.tenshuClient.fileService.defaultFileSystem
        files.createFolder("/trip") as TResult.Success
        files.uploadFile("/trip", "doc.bin", payload) as TResult.Success
        files.uploadFile("/trip", "empty.bin", ByteArray(0)) as TResult.Success
        files.shareFolderIntoRealm("/trip", realmId).let { assertTrue(it is TResult.Success, "share: $it") }

        var fileId: String? = null
        var emptyFileId: String? = null
        system.syncUntil("the member never saw the files", maxRounds = MAX_ROUNDS) {
            delay(SETTLE_MS)
            val wrapper = member.listing(realmId, SharedFile.ROOT_PARENT).firstOrNull() ?: return@syncUntil false
            val children = member.listing(realmId, wrapper.text(SharedFile.Field.FILE_ID)!!)
            fun idOf(name: String) =
                children.firstOrNull { it.text(SharedFile.Field.NAME) == name }?.text(SharedFile.Field.FILE_ID)
            fileId = idOf("doc.bin")
            emptyFileId = idOf("empty.bin")
            fileId != null && emptyFileId != null
        }
        system.syncUntil("the member never read the file", maxRounds = MAX_ROUNDS) {
            val read = member.tenshuClient.fileService.defaultFileSystem.readSharedFile(realmId, fileId!!)
            read is TResult.Success && (read.value as? TByteArray)?.get()?.contentEquals(payload) == true
        }
        return Fixture(system, owner, member, realmId, memberId, fileId!!, emptyFileId!!)
    }

    private suspend fun handshake(system: TestSystem, owner: TestClient, other: TestClient) {
        val link = ((owner.tenshuClient.contactService.createContactInvite() as TResult.Success).value as TString).get()
        val inviteId = InviteLinkPayload.parse(link).inviteIdHex
        other.tenshuClient.contactService.redeemContactInvite(link, selfAssertedName = "Other")
        system.syncUntil("the invite was never redeemed", devices = listOf(owner, other)) {
            owner.invite(inviteId)?.text(ContactInvite.Field.STATUS) == ContactInvite.Status.REDEEMED
        }
        owner.tenshuClient.contactService.completeContactHandshake(
            inviteId = inviteId,
            decision = CompleteContactHandshake.Decision.ACCEPT,
            shownFingerprint = owner.invite(inviteId)?.text(ContactInvite.Field.CLAIMED_FINGERPRINT).orEmpty(),
            newPersonName = "Other",
            selfAssertedName = "Owner",
        )
        other.tenshuClient.contactService.awaitInviteAck(inviteId).await()
        system.syncUntil("the contact never arrived", devices = listOf(owner, other)) {
            other.rows(ContactService.Relations.TENSHU_IDENTITIES, TenshuIdentity.ID).isNotEmpty()
        }
    }

    private fun TestClient.personIdFor(other: TestClient): String {
        val fingerprint = sha256(other.syncManager.getRealmEncryptionKeyPair()!!.publicKey).toHexString()
        return rows(ContactService.Relations.TENSHU_IDENTITIES, TenshuIdentity.ID)
            .first { it.text(TenshuIdentity.Field.FINGERPRINT) == fingerprint }
            .text(TenshuIdentity.Field.PERSON_ID)!!
    }

    private suspend fun TestClient.notice(realmId: String): EndedShare? =
        (tenshuClient.identityService.getEndedShares() as TResult.Success).value?.toList()
            ?.firstOrNull { it.realmId.get() == realmId }

    private suspend fun TestClient.listing(realmId: String, parent: String): List<Data> =
        (tenshuClient.fileService.defaultFileSystem.listSharedFolder(realmId, parent) as? TResult.Success)
            ?.value?.toList().orEmpty()

    private fun TestClient.memberRow(realmId: String, memberId: String): Data? = sessionContext.database.getData(
        DataId.StringDataId.create(sessionContext.context, Member.ID, Member.compositeKey(realmId, memberId)),
    )

    private fun TestClient.invite(inviteId: String): Data? =
        rows(ContactService.Relations.CONTACT_INVITES, ContactInvite.ID)
            .firstOrNull { it.text(ContactInvite.Field.INVITE_ID) == inviteId }

    private fun TestClient.rows(relationId: String, schemaId: String): List<Data> {
        val ref = ArrayDatabaseReference(
            arrayId = DataId.RelationDataId.create(sessionContext.context, type = TList.ID, relationId = relationId),
            isEntity = false,
            elementSchemaId = schemaId,
        )
        return sessionContext.database.getArrayData(ref)?.toList() ?: emptyList()
    }

    private fun Data.text(fieldId: String): String? = when (this) {
        is Entity<*> -> runCatching { getFieldValue<TString>(fieldId).get() }.getOrNull()
        is Composite -> runCatching { getField<TString>(fieldId).get() }.getOrNull()
        else -> null
    }

    private companion object {
        const val MAX_ROUNDS = 120
        const val SETTLE_MS = 15L

        /** Drive's read size (`SHARED_FILE_READ_BYTES`). */
        const val READ = 256 * 1024
    }
}
