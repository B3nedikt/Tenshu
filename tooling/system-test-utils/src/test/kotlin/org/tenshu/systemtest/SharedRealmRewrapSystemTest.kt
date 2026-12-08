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
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.common.util.InviteLinkPayload
import org.tenshu.core.common.util.sha256
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.file.shared.SharedFile
import org.tenshu.core.file.shared.SharedFileRow
import org.tenshu.core.file.system.createFolder
import org.tenshu.core.file.system.listSharedFolder
import org.tenshu.core.file.system.readSharedFile
import org.tenshu.core.file.system.shareFolderIntoRealm
import org.tenshu.core.file.system.uploadFile
import org.tenshu.core.security.SyncCryptoManager
import org.tenshu.file.client.fileService
import org.tenshu.identity.GrantedMembership
import org.tenshu.identity.Member
import org.tenshu.identity.RealmRewrap
import org.tenshu.identity.RetainedRealmKey
import org.tenshu.identity.SharedRealmMembership
import org.tenshu.sync.SyncBlock
import org.tenshu.sync.SyncService
import org.tenshu.sync.acceptSharedRealmGrant
import org.tenshu.sync.client.syncService
import org.tenshu.sync.common.EnvelopeAuth
import org.tenshu.sync.common.keyScopedManifestRefOf
import org.tenshu.sync.common.manifestKeyTag
import org.tenshu.sync.common.manifestRefOf
import org.tenshu.sync.createSharedRealm
import org.tenshu.sync.grantSharedRealmMembership
import org.tenshu.sync.pollPendingGrants
import org.tenshu.sync.proxy.RealmRegistry
import org.tenshu.sync.proxy.RealmRegistryHolder
import org.tenshu.sync.removeSharedRealmMember
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * A rotation re-seals the live folder (`shared-realm-lifecycle.md` §5.6, the SL-3 list in §11): an owner device
 * re-emits every live row under the new key and writes a key-scoped copy of every live manifest, so a member invited
 * after a removal reads what was there before it, while nobody's older way in is taken away.
 */
@OptIn(ExperimentalStdlibApi::class)
class SharedRealmRewrapSystemTest {

    /** The share: one file at the top, one a folder down. */
    private val files = mapOf("doc.bin" to byteArrayOf(0x11, 0x12, 0x13), "deep.bin" to byteArrayOf(0x21, 0x22, 0x23, 0x24))

    private class Share(
        val system: TestSystem,
        val owner: TestClient,
        val realmId: String,
        val members: Map<String, TestClient>,
        val memberIds: MutableMap<String, String>,
        val ownerFingerprint: String,
    )

    // ---- §11: a member invited after a removal reads every live file ----------------------------------------------

    @Test
    fun aMemberInvitedAfterARemoval_readsEveryLiveFile(): Unit = runBlocking {
        withShare(listOf("bob", "dave")) { share ->
            share.remove("bob")

            share.invite("dave")

            share.awaitReadsEverything(share.members.getValue("dave"))
            val rewrap = assertNotNull(share.owner.rewrap(share.realmId), "the owner recorded the pass")
            assertEquals(share.owner.currentKeyId(share.realmId), rewrap.keyId.get())
            // ⚠⚠ The pass re-sends every row it re-sealed: a re-save of a bare composite would strip each file's size
            // and date (`drive-shared-placements.md` §4.3), so a member invited after the rotation would list none.
            assertEquals(
                files.mapValues { (_, bytes) -> bytes.size.toLong() },
                share.members.getValue("dave").sizes(share.realmId),
                "a member invited after the rotation lists every file's size",
            )
        }
    }

    // ---- §11: a remaining member without Kr′ still reads everything it could --------------------------------------

    @Test
    fun aRemainingMemberWhoNeverGetsTheNewKey_stillReadsEverything(): Unit = runBlocking {
        withShare(listOf("bob", "carol", "dave"), joined = listOf("bob", "carol")) { share ->
            val carol = share.members.getValue("carol")
            val carolKeys = assertNotNull(carol.runtimeKeys(share.realmId))
            // ⚠ The owner loses its roster row for Carol, so no re-key reaches her: not at the rotation, not by the
            // catch-up, not as the answer to a key request. What an ungrantable contact does in production.
            share.owner.sessionContext.deleteData(
                DataId.StringDataId.create(share.owner.sessionContext.context, GrantedMembership.ID, share.memberIds.getValue("carol")),
                WriteOrigin.SYNC_INGEST,
            )
            val originals = share.contentIds().associateWith { share.relayBlob(manifestRefOf(it)) }

            share.remove("bob")
            share.invite("dave")
            share.awaitReadsEverything(share.members.getValue("dave"))
            repeat(4) { share.round() }

            assertEquals(carolKeys, carol.runtimeKeys(share.realmId), "Carol is still on the old key")
            for ((contentId, before) in originals) {
                assertContentEquals(before, share.relayBlob(manifestRefOf(contentId)), "the original manifest is untouched")
            }
            carol.forgetBytes(share.realmId)
            share.awaitReadsEverything(carol)
        }
    }

    // ---- §11: the removed member can open nothing re-sealed --------------------------------------------------------

    @Test
    fun theRemovedMember_canOpenNothingReSealed(): Unit = runBlocking {
        withShare(listOf("bob", "dave")) { share ->
            val bobKeys = assertNotNull(share.members.getValue("bob").runtimeKeys(share.realmId))
            // Held until what the removal sealed under the old key (its revocation record) is pushed, so the count
            // below is taken when nothing sealed before the rotation is still on its way.
            share.owner.registry.rewrapCheckpoint = { throw IllegalStateException("not yet") }
            share.remove("bob")
            val current = assertNotNull(share.owner.runtimeKeys(share.realmId))
            assertNotEquals(bobKeys, current)
            share.system.syncUntil("the owner never pushed what the removal sealed", maxRounds = MAX_ROUNDS) {
                delay(SETTLE_MS)
                share.owner.outboundQueueIsEmpty(share.realmId)
            }
            val underOldKeyAtRotation = share.blocksOpeningUnder(bobKeys)
            share.owner.registry.rewrapCheckpoint = null

            share.invite("dave")
            share.awaitReadsEverything(share.members.getValue("dave"))

            val crypto: SyncCryptoManager = share.owner.koinApp.koin.get()
            for (contentId in share.contentIds()) {
                val copy = assertNotNull(
                    share.relayBlob(keyScopedManifestRefOf(contentId, manifestKeyTag(current.sharedIdentityKey))),
                    "a key-scoped copy under the new key",
                )
                assertNull(runCatching { crypto.decrypt(copy, bobKeys.sharedIdentityKey) }.getOrNull(), "Bob cannot open it")
                assertNull(
                    share.relayBlob(keyScopedManifestRefOf(contentId, manifestKeyTag(bobKeys.sharedIdentityKey))),
                    "nothing is ever sealed under a retired key's tag",
                )
            }
            assertTrue(share.blocksOpeningUnder(current) >= share.liveRowCount(), "every live row went out again under the new key")
            assertEquals(underOldKeyAtRotation, share.blocksOpeningUnder(bobKeys), "and nothing new under the old one")
        }
    }

    // ---- §11: a pass interrupted on one owner device is finished by another ----------------------------------------

    @Test
    fun aPassInterruptedAfterOneFile_isFinishedByTheOwnersOtherDevice(): Unit = interruptedPass(leavesBeforeTheCrash = 1)

    /** ⚠ Also the case of a rotation made by an owner app without SL-3: it re-seals nothing at all. */
    @Test
    fun aRotationThatReSealedNothing_isFinishedByTheOwnersOtherDevice(): Unit = interruptedPass(leavesBeforeTheCrash = 0)

    private fun interruptedPass(leavesBeforeTheCrash: Int): Unit = runBlocking {
        withShare(listOf("bob", "dave"), withOwnerTablet = true) { share ->
            val tablet = share.system.clients.single { it.deviceId.startsWith("owner-tablet") }
            share.system.syncUntil("the tablet never ran the realm", maxRounds = MAX_ROUNDS) {
                delay(SETTLE_MS)
                tablet.runtimeKeys(share.realmId) != null
            }
            var resealed = 0
            share.owner.registry.rewrapCheckpoint = {
                if (resealed++ >= leavesBeforeTheCrash) throw IllegalStateException("the owner's app died mid-pass")
            }

            share.remove("bob")
            share.owner.tenshuClient.syncService.pollPendingGrants()
            assertNull(share.owner.rewrap(share.realmId), "the pass did not finish on the owner")
            share.grant("dave")
            val dave = share.members.getValue("dave")
            // The rotation itself reached the tablet before the owner's first device died.
            share.system.syncUntil("the tablet never got the new key", maxRounds = MAX_ROUNDS) {
                share.system.syncClock!!.advance(3.minutes)
                delay(SETTLE_MS)
                tablet.currentKeyId(share.realmId) == share.owner.currentKeyId(share.realmId)
            }
            assertNull(share.owner.rewrap(share.realmId), "the owner never finished the pass")

            // From here the owner's first device is gone: only its tablet answers.
            val alive = listOf(tablet) + share.members.values
            share.system.syncUntil("the tablet never finished the pass", devices = alive, maxRounds = MAX_ROUNDS) {
                share.system.syncClock!!.advance(3.minutes)
                delay(SETTLE_MS)
                tablet.tenshuClient.syncService.pollPendingGrants()
                dave.tenshuClient.syncService.pollPendingGrants()
                tablet.rewrap(share.realmId)?.keyId?.get() == tablet.currentKeyId(share.realmId)
            }
            share.awaitReadsEverything(dave, devices = alive, ownerDevice = tablet)
        }
    }

    /**
     * ⚠⚠ Finding 3 of the share lifecycle's final review. Rows one owner device queued (offline here; a `402`, a `507` or
     * a hold alike) drain under the retired key after another owner device rotated and recorded its pass. A member
     * invited later holds only the new key and could open none of them, and the recorded pass never ran again. The
     * device that carried the queue across the rotation must re-seal under the new key itself.
     */
    @Test
    fun rowsQueuedAcrossAnotherOwnerDevicesRotation_reachAMemberInvitedLater(): Unit = runBlocking {
        withShare(listOf("bob", "dave"), withOwnerTablet = true) { share ->
            val tablet = share.system.clients.single { it.deviceId.startsWith("owner-tablet") }
            share.system.syncUntil("the tablet never ran the realm", maxRounds = MAX_ROUNDS) {
                delay(SETTLE_MS)
                tablet.runtimeKeys(share.realmId) != null
            }
            // The tablet goes offline and shares one more file: its rows wait in its queue, under the current key.
            val late = byteArrayOf(0x51, 0x52, 0x53, 0x54)
            val tabletFiles = tablet.tenshuClient.fileService.defaultFileSystem
            tabletFiles.createFolder("/later") as TResult.Success
            tabletFiles.uploadFile("/later", "late.bin", late) as TResult.Success
            tabletFiles.shareFolderIntoRealm("/later", share.realmId).let { assertTrue(it is TResult.Success, "share: $it") }
            assertFalse(tablet.outboundQueueIsEmpty(share.realmId), "the fixture queued the tablet's rows")

            // Meanwhile the owner's phone rotates and records its pass for the new key.
            val online = listOf(share.owner) + share.members.values
            share.remove("bob")
            share.system.syncUntil("the phone never recorded its pass", devices = online, maxRounds = MAX_ROUNDS) {
                share.system.syncClock!!.advance(3.minutes)
                delay(SETTLE_MS)
                share.owner.tenshuClient.syncService.pollPendingGrants()
                share.owner.rewrap(share.realmId)?.keyId?.get() == share.owner.currentKeyId(share.realmId)
            }

            // The tablet comes back: it adopts the new key, and its queue drains under the old one.
            share.grant("dave")
            val dave = share.members.getValue("dave")
            share.system.syncUntil("dave never read the tablet's file", maxRounds = MAX_ROUNDS) {
                share.system.syncClock!!.advance(3.minutes)
                delay(SETTLE_MS)
                share.owner.tenshuClient.syncService.pollPendingGrants()
                tablet.tenshuClient.syncService.pollPendingGrants()
                dave.tenshuClient.syncService.pollPendingGrants()
                val fileId = dave.leaves(share.realmId)["late.bin"] ?: return@syncUntil false
                val read = dave.tenshuClient.fileService.defaultFileSystem.readSharedFile(share.realmId, fileId)
                read is TResult.Success && (read.value as? TByteArray)?.get()?.contentEquals(late) == true
            }
        }
    }

    // ---- condition 2: a member who adopts Kr2 before the gen-2 pass finishes keeps everything ----------------------

    @Test
    fun aMemberOnTheNewestKeyBeforeItsPassFinished_opensEverythingThroughItsOlderKey(): Unit = runBlocking {
        withShare(listOf("bob", "carol", "dave"), joined = listOf("bob", "carol")) { share ->
            share.remove("bob")
            share.invite("dave")
            val dave = share.members.getValue("dave")
            share.awaitReadsEverything(dave)
            val kr1 = assertNotNull(dave.runtimeKeys(share.realmId))

            // The second rotation's pass never gets past its first file.
            share.owner.registry.rewrapCheckpoint = { throw IllegalStateException("the owner's app died mid-pass") }
            share.remove("carol")
            val kr2 = assertNotNull(share.owner.runtimeKeys(share.realmId))
            assertNotEquals(kr1, kr2)
            share.system.syncUntil("Dave never adopted the newest key", maxRounds = MAX_ROUNDS) {
                share.system.syncClock!!.advance(3.minutes)
                delay(SETTLE_MS)
                share.owner.tenshuClient.syncService.pollPendingGrants()
                dave.tenshuClient.syncService.pollPendingGrants()
                dave.runtimeKeys(share.realmId) == kr2
            }
            for (contentId in share.contentIds()) {
                assertNull(
                    share.relayBlob(keyScopedManifestRefOf(contentId, manifestKeyTag(kr2.sharedIdentityKey))),
                    "the newest key's pass has not re-sealed anything",
                )
            }
            assertNotEquals(share.owner.currentKeyId(share.realmId), share.owner.rewrap(share.realmId)?.keyId?.get())

            dave.forgetBytes(share.realmId)
            share.awaitReadsEverything(dave)
        }
    }

    // ---- guards ----------------------------------------------------------------------------------------------------

    /** R3: a file whose manifest cannot be re-sealed is not re-emitted, and the pass stays open until it can be. */
    @Test
    fun aFileWhoseManifestCannotBeReSealed_staysHidden_andThePassStaysOpenUntilItCan(): Unit = runBlocking {
        withShare(listOf("bob", "dave")) { share ->
            val deepRef = manifestRefOf(share.contentIdOf("deep.bin"))
            val deepManifest = assertNotNull(share.relayBlob(deepRef))
            share.system.contentBlobs.dropRefs(share.realmId, listOf(deepRef))
            share.remove("bob")
            share.invite("dave")
            val dave = share.members.getValue("dave")

            share.awaitReads(dave, setOf("doc.bin"))
            repeat(4) { share.round() }
            assertFalse("deep.bin" in dave.leaves(share.realmId), "a row whose content a new member cannot open is not sent")
            assertNull(share.owner.rewrap(share.realmId), "the pass is not recorded as finished")
            // ⚠⚠ A pass that cannot finish runs again on every poll; it must not re-send the share each time.
            val current = assertNotNull(share.owner.runtimeKeys(share.realmId))
            val sentUnderTheNewKey = share.blocksOpeningUnder(current)
            repeat(6) { share.round() }
            assertEquals(sentUnderTheNewKey, share.blocksOpeningUnder(current), "a repeat re-sends nothing it already sent")

            share.system.contentBlobs.put(share.realmId, deepRef, deepManifest)
            share.awaitReadsEverything(dave)
            assertEquals(share.owner.currentKeyId(share.realmId), share.owner.rewrap(share.realmId)?.keyId?.get())
        }
    }

    /** §5.6: a row moved out of the tree before the rotation (SL-4's soft delete) is not sent to a later member. */
    @Test
    fun aRowDeletedBeforeTheRotation_isNotSentToALaterMember(): Unit = runBlocking {
        withShare(listOf("bob", "dave")) { share ->
            val owner = share.owner
            val deep = share.ownerRows().single { it.text(SharedFile.Field.NAME) == "deep.bin" }
            val deepId = deep.text(SharedFile.Field.FILE_ID)!!
            // What SL-4's soft delete writes: the same row under the `.removed` parent. Its old parent still lists it.
            owner.sessionContext.saveData(
                Entity.create<SharedFile>(
                    context = owner.sessionContext.context,
                    composite = SharedFile.create(
                        context = owner.sessionContext.context,
                        realmId = share.realmId,
                        fileId = deepId,
                        parentFileId = ".removed",
                        name = "deep.bin",
                        isFolder = false,
                        contentId = deep.text(SharedFile.Field.CONTENT_ID)!!,
                    ),
                ),
            )
            share.remove("bob")
            share.invite("dave")
            val dave = share.members.getValue("dave")
            share.awaitReads(dave, setOf("doc.bin"))
            share.system.syncUntil("the pass never finished", maxRounds = MAX_ROUNDS) {
                share.system.syncClock!!.advance(3.minutes)
                delay(SETTLE_MS)
                owner.tenshuClient.syncService.pollPendingGrants()
                owner.rewrap(share.realmId)?.keyId?.get() == owner.currentKeyId(share.realmId)
            }
            repeat(4) { share.round() }

            assertNull(
                dave.sessionContext.database.getData(
                    DataId.StringDataId.create(dave.sessionContext.context, SharedFile.ID, SharedFile.compositeKey(share.realmId, deepId)),
                ),
                "a deleted row's name never reaches a member invited later",
            )
        }
    }

    /** §5.6: content shared again after a rotation leaves the original manifest alone, for members on the old key. */
    @Test
    fun sharingTheSameContentAgainAfterARotation_neverTakesItFromAMemberOnTheOldKey(): Unit = runBlocking {
        withShare(listOf("bob", "carol", "dave"), joined = listOf("bob", "carol")) { share ->
            val carol = share.members.getValue("carol")
            share.owner.sessionContext.deleteData(
                DataId.StringDataId.create(share.owner.sessionContext.context, GrantedMembership.ID, share.memberIds.getValue("carol")),
                WriteOrigin.SYNC_INGEST,
            )
            val originals = share.contentIds().associateWith { share.relayBlob(manifestRefOf(it)) }
            share.remove("bob")
            share.invite("dave")
            share.awaitReadsEverything(share.members.getValue("dave"))

            // The same files, shared into the same realm again (what a retried share does).
            share.owner.tenshuClient.fileService.defaultFileSystem.shareFolderIntoRealm("/trip", share.realmId)
                .let { assertTrue(it is TResult.Success, "re-share: $it") }
            repeat(4) { share.round() }

            for ((contentId, before) in originals) {
                assertContentEquals(before, share.relayBlob(manifestRefOf(contentId)), "the original manifest is untouched")
            }
            carol.forgetBytes(share.realmId)
            share.awaitReadsEverything(carol)
        }
    }

    /** A pass over no rows (a realm whose rows this device has not got) is never recorded as finished. */
    @Test
    fun aRealmWithNoRowsHere_recordsNoPass(): Unit = runBlocking {
        val system = TestSystem.builder().stepped().build()
        try {
            val owner = system.client("owner", TestClientRole.RealmHost)
            val bob = system.client("bob", TestClientRole.RealmHost)
            owner.bootstrapAsHost(deviceName = "Owner")
            bob.bootstrapAsHost(deviceName = "bob")
            handshake(system, owner, bob)
            val realmId = ((owner.tenshuClient.syncService.createSharedRealm() as TResult.Success).value as TString).get()
            val share = Share(system, owner, realmId, mapOf("bob" to bob), mutableMapOf(), sha256(owner.syncManager.getRealmEncryptionKeyPair()!!.publicKey).toHexString())
            share.invite("bob")
            share.remove("bob")

            repeat(6) { share.round() }

            assertNull(owner.rewrap(realmId), "nothing was walked, so nothing is recorded")
        } finally {
            system.shutdown()
        }
    }

    /** T-R-09: a key-scoped copy is taken only as the manifest of the content it was asked for. */
    @Test
    fun aKeyScopedCopyServedForOtherContent_isRefused(): Unit = runBlocking {
        withShare(listOf("bob", "dave")) { share ->
            share.remove("bob")
            share.invite("dave")
            val dave = share.members.getValue("dave")
            share.awaitReadsEverything(dave)
            val tag = manifestKeyTag(assertNotNull(share.owner.runtimeKeys(share.realmId)).sharedIdentityKey)
            val docRef = keyScopedManifestRefOf(share.contentIdOf("doc.bin"), tag)
            val deepCopy = assertNotNull(share.relayBlob(keyScopedManifestRefOf(share.contentIdOf("deep.bin"), tag)))

            share.system.contentBlobs.put(share.realmId, docRef, deepCopy)
            dave.forgetBytes(share.realmId)

            val docId = dave.leaves(share.realmId).getValue("doc.bin")
            val first = dave.tenshuClient.fileService.defaultFileSystem.readSharedFile(share.realmId, docId)
            assertNull((first as? TResult.Success)?.value, "no bytes, and above all not deep.bin's, as doc.bin")
            // ⚠ The owner's re-describe after the pass (SL-4, §4.7) rewrites a key-scoped copy that does not open as its
            // content, so a later read may get doc.bin's own bytes back. It must never get deep.bin's.
            repeat(4) {
                share.round()
                val value = (dave.tenshuClient.fileService.defaultFileSystem.readSharedFile(share.realmId, docId) as? TResult.Success)?.value
                // ⚠ On the raw value: a refusal, or exactly doc.bin's bytes, and nothing else at all.
                assertTrue(
                    value == null || (value is org.tenshu.core.TByteArray && value.get().contentEquals(files.getValue("doc.bin"))),
                    "never another file's bytes as doc.bin: $value",
                )
            }
        }
    }

    /** ⚠⚠ A device behind another owner device's rotation re-seals nothing and records nothing. */
    @Test
    fun anOwnerDeviceBehindARotation_reSealsNothing(): Unit = runBlocking {
        withShare(listOf("bob", "dave")) { share ->
            share.remove("bob")
            share.invite("dave")
            share.awaitReadsEverything(share.members.getValue("dave"))
            val owner = share.owner
            owner.sessionContext.deleteData(
                DataId.StringDataId.create(owner.sessionContext.context, RealmRewrap.ID, share.realmId),
                WriteOrigin.SYNC_INGEST,
            )
            // What another owner device's rotation looks like from here before its new key arrives.
            val wrapped = assertNotNull(owner.wrappedKey(share.realmId))
            val stuckKeyId = sha256(wrapped).toHexString()
            fun retire(atMillis: Long) = owner.sessionContext.saveData(
                RetainedRealmKey.create(owner.sessionContext.context, share.realmId, stuckKeyId, wrapped, retiredAt = atMillis),
            )
            retire(atMillis = System.currentTimeMillis())

            repeat(4) { owner.tenshuClient.syncService.pollPendingGrants() }

            assertNull(owner.rewrap(share.realmId), "a device on a retired key records no pass")

            // That rotation was abandoned after all: the gate finishes it with a fresh key, inside the same poll.
            retire(atMillis = System.currentTimeMillis() - 3 * 24 * 3_600_000L)
            share.system.syncUntil("the abandoned rotation was never finished", maxRounds = MAX_ROUNDS) {
                delay(SETTLE_MS)
                owner.tenshuClient.syncService.pollPendingGrants()
                if (owner.currentKeyId(share.realmId) == stuckKeyId) return@syncUntil false
                assertNotEquals(stuckKeyId, owner.rewrap(share.realmId)?.keyId?.get(), "no pass is recorded under a retired key")
                true
            }
            share.system.syncUntil("the recovery's key was never re-sealed", maxRounds = MAX_ROUNDS) {
                share.system.syncClock!!.advance(3.minutes)
                delay(SETTLE_MS)
                owner.tenshuClient.syncService.pollPendingGrants()
                owner.rewrap(share.realmId)?.keyId?.get() == owner.currentKeyId(share.realmId)
            }
            share.awaitReadsEverything(share.members.getValue("dave"))
        }
    }

    // ---- fixture -------------------------------------------------------------------------------------------------

    private suspend fun withShare(
        people: List<String>,
        joined: List<String> = listOf("bob"),
        withOwnerTablet: Boolean = false,
        block: suspend (Share) -> Unit,
    ) {
        val system = TestSystem.builder().stepped().build()
        try {
            val owner = system.client("owner", TestClientRole.RealmHost)
            val members = people.associateWith { system.client(it, TestClientRole.RealmHost) }
            if (withOwnerTablet) {
                system.pair(owner, system.client("owner-tablet", TestClientRole.JoiningDevice), hostName = "Owner")
            } else {
                owner.bootstrapAsHost(deviceName = "Owner")
            }
            members.forEach { (name, client) -> client.bootstrapAsHost(deviceName = name) }
            members.values.forEach { handshake(system, owner, it) }
            val ownerFingerprint = sha256(owner.syncManager.getRealmEncryptionKeyPair()!!.publicKey).toHexString()
            val realmId = ((owner.tenshuClient.syncService.createSharedRealm() as TResult.Success).value as TString).get()
            val share = Share(system, owner, realmId, members, mutableMapOf(), ownerFingerprint)

            joined.forEach { share.invite(it, read = false) }
            val ownerFiles = owner.tenshuClient.fileService.defaultFileSystem
            ownerFiles.createFolder("/trip") as TResult.Success
            ownerFiles.createFolder("/trip/inner") as TResult.Success
            ownerFiles.uploadFile("/trip", "doc.bin", files.getValue("doc.bin")) as TResult.Success
            ownerFiles.uploadFile("/trip/inner", "deep.bin", files.getValue("deep.bin")) as TResult.Success
            ownerFiles.shareFolderIntoRealm("/trip", realmId).let { assertTrue(it is TResult.Success, "share: $it") }
            joined.forEach { share.awaitReadsEverything(members.getValue(it)) }
            // ⚠ SL-4's reclaim backfill settles first. While it runs, its describe restores a realm manifest the relay
            // lost from the owner's personal copy, which is a repair, not the re-seal pass these tests are about.
            val reclaim = requireNotNull(owner.koinApp.koin.get<org.tenshu.sync.proxy.RealmRegistryHolder>().realmRegistry?.sharedRealmFiles)
            system.syncUntil("the share's reclaim backfill never settled", maxRounds = MAX_ROUNDS) {
                system.syncClock!!.advance(11.minutes)
                delay(SETTLE_MS)
                reclaim.reclaimState(realmId) == org.tenshu.identity.RealmReclaim.State.COMPLETE
            }
            block(share)
        } finally {
            system.shutdown()
        }
    }

    /** Grant [name] membership and wait for the owner to write their row. */
    private suspend fun Share.invite(name: String, read: Boolean = false) {
        grant(name)
        system.syncUntil("the owner never wrote $name's row", maxRounds = MAX_ROUNDS) {
            system.syncClock!!.advance(3.minutes)
            delay(SETTLE_MS)
            owner.tenshuClient.syncService.pollPendingGrants()
            owner.memberRow(realmId, memberIds.getValue(name)) != null
        }
        if (read) awaitReadsEverything(members.getValue(name))
    }

    private suspend fun Share.grant(name: String) {
        val member = members.getValue(name)
        val authorityHex = ((owner.tenshuClient.syncService
            .grantSharedRealmMembership(realmId, owner.personIdFor(member), label = "Trip") as TResult.Success).value!!).get()
        memberIds[name] = sha256(authorityHex.hexToByteArray()).toHexString()
        member.tenshuClient.syncService.pollPendingGrants()
        member.tenshuClient.syncService.acceptSharedRealmGrant(ownerFingerprint) as TResult.Success
    }

    private suspend fun Share.remove(name: String) {
        val before = owner.runtimeKeys(realmId)
        owner.tenshuClient.syncService.removeSharedRealmMember(realmId, memberIds.getValue(name)) as TResult.Success
        assertNotEquals(before, owner.runtimeKeys(realmId), "removing $name rotated the key")
    }

    private suspend fun Share.round() {
        system.syncClock!!.advance(3.minutes)
        system.sync(*system.clients.toTypedArray())
        owner.tenshuClient.syncService.pollPendingGrants()
        delay(SETTLE_MS)
    }

    /** Wait until [reader] lists the whole share and reads every file's exact bytes. */
    private suspend fun Share.awaitReadsEverything(
        reader: TestClient,
        devices: List<TestClient> = system.clients,
        ownerDevice: TestClient = owner,
    ) = awaitReads(reader, files.keys, devices, ownerDevice)

    private suspend fun Share.awaitReads(
        reader: TestClient,
        names: Set<String>,
        devices: List<TestClient> = system.clients,
        ownerDevice: TestClient = owner,
    ) {
        var last = emptyMap<String, Boolean>()
        system.syncUntil("${reader.deviceId} never read every file (last: $last)", devices = devices, maxRounds = MAX_ROUNDS) {
            system.syncClock!!.advance(3.minutes)
            delay(SETTLE_MS)
            ownerDevice.tenshuClient.syncService.pollPendingGrants()
            reader.tenshuClient.syncService.pollPendingGrants()
            val leaves = reader.leaves(realmId)
            last = files.filterKeys { it in names }.mapValues { (name, bytes) ->
                val fileId = leaves[name] ?: return@mapValues false
                val read = reader.tenshuClient.fileService.defaultFileSystem.readSharedFile(realmId, fileId)
                read is TResult.Success && (read.value as? TByteArray)?.get()?.contentEquals(bytes) == true
            }
            last.values.all { it }
        }
    }

    /** name → fileId of every leaf [this] lists, walking the tree from the root. */
    private suspend fun TestClient.leaves(realmId: String): Map<String, String> {
        val found = mutableMapOf<String, String>()
        suspend fun walk(parent: String) {
            for (row in listing(realmId, parent)) {
                val fileId = row.text(SharedFile.Field.FILE_ID) ?: continue
                if (row.flag(SharedFile.Field.IS_FOLDER) == true) walk(fileId) else found[row.text(SharedFile.Field.NAME)!!] = fileId
            }
        }
        walk(SharedFile.ROOT_PARENT)
        return found
    }

    /** name → size of every leaf [this] lists, as its row carries it. */
    private suspend fun TestClient.sizes(realmId: String): Map<String, Long?> {
        val found = mutableMapOf<String, Long?>()
        suspend fun walk(parent: String) {
            for (row in listing(realmId, parent).mapNotNull(SharedFileRow::of)) {
                if (row.isFolder) walk(row.fileId) else found[row.name] = row.metadata.size
            }
        }
        walk(SharedFile.ROOT_PARENT)
        return found
    }

    /** Delete [this] device's downloaded bytes of the realm, so the next read fetches from the relay again. */
    private fun TestClient.forgetBytes(realmId: String) {
        assertTrue(fileDatabase.deleteTree("/.shared/$realmId"))
    }

    private fun Share.contentIds(): Set<String> = ownerRows().mapNotNull { row ->
        row.text(SharedFile.Field.CONTENT_ID)?.takeIf { it.isNotEmpty() }
    }.toSet()

    private fun Share.liveRowCount(): Int = ownerRows().size

    private fun Share.contentIdOf(name: String): String =
        ownerRows().single { it.text(SharedFile.Field.NAME) == name }.text(SharedFile.Field.CONTENT_ID)!!

    private fun TestClient.wrappedKey(realmId: String): ByteArray? = (
        sessionContext.database.getData(
            DataId.StringDataId.create(sessionContext.context, SharedRealmMembership.ID, realmId),
        ) as? SharedRealmMembership
        )?.wrappedMasterKey?.get()

    private fun Share.ownerRows(): List<Data> {
        val rows = mutableListOf<Data>()
        fun walk(parent: String) {
            owner.children(realmId, parent).forEach { row ->
                rows += row
                row.text(SharedFile.Field.FILE_ID)?.let(::walk)
            }
        }
        walk(SharedFile.ROOT_PARENT)
        return rows
    }

    private fun Share.relayBlob(ref: String): ByteArray? = system.contentBlobs.get(realmId, ref)

    private fun Share.blocksOpeningUnder(keys: SyncCryptoManager.DerivedKeys): Int {
        val crypto: SyncCryptoManager = owner.koinApp.koin.get()
        return system.syncMailbox.getChanges(realmId, 0L, Int.MAX_VALUE).blocks
            .count { EnvelopeAuth.openSyncBlock(crypto, it, keys.sharedIdentityKey) != null }
    }

    private fun TestClient.children(realmId: String, parent: String): List<Data> {
        val ref = ArrayDatabaseReference(
            arrayId = DataId.EntityPropertyDataId.create(
                context = sessionContext.context,
                type = TList.ID,
                parentEntity = DataId.StringDataId.create(
                    sessionContext.context, SharedFile.ID, SharedFile.compositeKey(realmId, parent),
                ),
                propertyId = SharedFile.CHILDREN_RELATION_ID,
            ),
            isEntity = false,
            elementSchemaId = SharedFile.ID,
        )
        return sessionContext.getArrayData(ref)?.toList().orEmpty()
    }

    private fun TestClient.outboundQueueIsEmpty(realmId: String): Boolean {
        val ref = ArrayDatabaseReference(
            arrayId = DataId.RelationDataId.create(
                context = sessionContext.context,
                type = SyncBlock.ID,
                relationId = RealmRegistry.pendingBlocksRelationId(SyncService.Collections.PENDING_BLOCKS, realmId),
            ),
            isEntity = false,
            elementSchemaId = SyncBlock.ID,
        )
        return sessionContext.database.getArrayData(ref)?.toList().orEmpty().isEmpty()
    }

    private fun TestClient.rewrap(realmId: String): RealmRewrap? = sessionContext.database.getData(
        DataId.StringDataId.create(sessionContext.context, RealmRewrap.ID, realmId),
    ) as? RealmRewrap

    private fun TestClient.currentKeyId(realmId: String): String? = (
        sessionContext.database.getData(
            DataId.StringDataId.create(sessionContext.context, SharedRealmMembership.ID, realmId),
        ) as? SharedRealmMembership
        )?.wrappedMasterKey?.get()?.let { sha256(it).toHexString() }

    private fun TestClient.runtimeKeys(realmId: String): SyncCryptoManager.DerivedKeys? =
        registry.runtimeFor(realmId)?.context?.derivedKeys

    private val TestClient.registry: RealmRegistry
        get() {
            sessionContext
            return requireNotNull(koinApp.koin.get<RealmRegistryHolder>().realmRegistry)
        }

    private suspend fun handshake(system: TestSystem, owner: TestClient, other: TestClient) {
        val link = ((owner.tenshuClient.contactService.createContactInvite() as TResult.Success).value as TString).get()
        val inviteId = InviteLinkPayload.parse(link).inviteIdHex
        other.tenshuClient.contactService.redeemContactInvite(link, selfAssertedName = other.deviceId)
        system.syncUntil("the invite was never redeemed", devices = listOf(owner, other)) {
            owner.invite(inviteId)?.text(ContactInvite.Field.STATUS) == ContactInvite.Status.REDEEMED
        }
        owner.tenshuClient.contactService.completeContactHandshake(
            inviteId = inviteId,
            decision = CompleteContactHandshake.Decision.ACCEPT,
            shownFingerprint = owner.invite(inviteId)?.text(ContactInvite.Field.CLAIMED_FINGERPRINT).orEmpty(),
            newPersonName = other.deviceId,
            selfAssertedName = "Owner",
        )
        other.tenshuClient.contactService.awaitInviteAck(inviteId).await()
        val fingerprint = sha256(owner.syncManager.getRealmEncryptionKeyPair()!!.publicKey).toHexString()
        system.syncUntil("the contact never arrived", devices = listOf(owner, other)) {
            other.rows(ContactService.Relations.TENSHU_IDENTITIES, TenshuIdentity.ID)
                .any { it.text(TenshuIdentity.Field.FINGERPRINT) == fingerprint }
        }
    }

    private fun TestClient.personIdFor(other: TestClient): String {
        val fingerprint = sha256(other.syncManager.getRealmEncryptionKeyPair()!!.publicKey).toHexString()
        return rows(ContactService.Relations.TENSHU_IDENTITIES, TenshuIdentity.ID)
            .first { it.text(TenshuIdentity.Field.FINGERPRINT) == fingerprint }
            .text(TenshuIdentity.Field.PERSON_ID)!!
    }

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

    private fun Data.flag(fieldId: String): Boolean? = when (this) {
        is Entity<*> -> runCatching { getFieldValue<TBoolean>(fieldId).get() }.getOrNull()
        is Composite -> runCatching { getField<TBoolean>(fieldId).get() }.getOrNull()
        else -> null
    }

    private companion object {
        const val MAX_ROUNDS = 120
        const val SETTLE_MS = 15L
    }
}
