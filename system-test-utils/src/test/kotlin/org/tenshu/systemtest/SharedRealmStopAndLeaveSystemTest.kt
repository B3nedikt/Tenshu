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
import org.tenshu.core.file.placement.Placement
import org.tenshu.core.file.shared.SharedFile
import org.tenshu.core.file.system.createFolder
import org.tenshu.core.file.system.listSharedFolder
import org.tenshu.core.file.system.readSharedFile
import org.tenshu.core.file.system.shareFolderIntoRealm
import org.tenshu.core.file.system.uploadFile
import org.tenshu.core.security.SyncCryptoManager
import org.tenshu.file.client.fileService
import org.tenshu.identity.EndedShare
import org.tenshu.identity.Member
import org.tenshu.identity.MemberAuthorityKey
import org.tenshu.identity.OwnedRealmMaster
import org.tenshu.identity.RealmStop
import org.tenshu.identity.SharedRealmMembership
import org.tenshu.identity.client.identityService
import org.tenshu.identity.getEndedShares
import org.tenshu.sync.acceptSharedRealmGrant
import org.tenshu.sync.client.syncService
import org.tenshu.sync.common.RealmDeletion
import org.tenshu.sync.common.RealmStopAnswer
import org.tenshu.sync.common.SyncRelay
import org.tenshu.sync.createSharedRealm
import org.tenshu.sync.grantSharedRealmMembership
import org.tenshu.sync.leaveSharedRealm
import org.tenshu.sync.pollPendingGrants
import org.tenshu.sync.removeSharedRealmMember
import org.tenshu.sync.proxy.RealmRegistry
import org.tenshu.sync.proxy.RealmRegistryHolder
import org.tenshu.sync.stopSharingRealm
import org.tenshu.sync.undoStopSharingRealm
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes

/**
 * SL-6 of `shared-realm-lifecycle.md` (§6, §8.2) against the in-process relay with real crypto: a member leaves, and the
 * owner stops sharing, holds, undoes, and lets the hold run out.
 */
@OptIn(ExperimentalStdlibApi::class)
class SharedRealmStopAndLeaveSystemTest {

    private val payload = byteArrayOf(0x41, 0x42, 0x43, 0x44)

    private class Fixture(
        val system: TestSystem,
        val owner: TestClient,
        val member: TestClient,
        val realmId: String,
        val memberId: String,
        val memberPersonId: String,
        val ownerFingerprint: String,
        val fileId: String,
    )

    // ---- Leave (§6.1) ------------------------------------------------------------------------------------------------

    /** The member leaves and goes offline for good; the owner's next poll removes them and rotates the key. */
    @Test
    fun aMemberWhoLeaves_isRemovedOnTheOwnersNextPoll_evenAfterGoingOffline(): Unit = runBlocking {
        withShare { share ->
            val keyBefore = share.owner.ownMembership(share.realmId)!!.wrappedMasterKey.get()

            share.member.tenshuClient.syncService.leaveSharedRealm(share.realmId).let {
                assertTrue(it is TResult.Success, "leave: $it")
            }

            // Here at once, with no record: the member's own decision.
            val notice = assertNotNull(share.member.notice(share.realmId))
            assertEquals(EndedShare.Reason.LEFT, notice.reason.get())
            assertTrue(notice.cleanedUp.get())
            assertFalse(share.member.registry.isRegistered(share.realmId), "polling stops")
            assertNull(share.member.fileDatabase.readBytes(share.bytePath), "the bytes are gone")
            assertNull(share.member.authority(share.realmId))

            // ⚠ The member never syncs again. The notice waits in the mailbox for the owner.
            repeat(3) {
                share.system.syncClock!!.advance(3.minutes)
                share.system.sync(share.owner)
                delay(SETTLE_MS)
            }
            share.system.syncUntil("the owner never acted on the leave", devices = listOf(share.owner), maxRounds = MAX_ROUNDS) {
                share.system.syncClock!!.advance(1.minutes)
                share.owner.tenshuClient.syncService.pollPendingGrants()
                delay(SETTLE_MS)
                share.owner.memberRow(share.realmId, share.memberId) == null
            }
            assertTrue(
                share.system.membershipStore.revocations(share.realmId).any {
                    sha256(it.memberAuthorityPublicKey).toHexString() == share.memberId
                },
                "the owner's revocation is at the relay",
            )
            val keyAfter = share.owner.ownMembership(share.realmId)!!.wrappedMasterKey.get()
            assertFalse(keyBefore.contentEquals(keyAfter), "the key rotated")
        }
    }

    /** ⚠⚠ The owner owns the folder: leaving is not theirs to do, and refuses before anything is signed. */
    @Test
    fun anOwnerCannotLeave_theyStopSharingInstead(): Unit = runBlocking {
        withShare { share ->
            val result = share.owner.tenshuClient.syncService.leaveSharedRealm(share.realmId)
            assertTrue(result is TResult.Failure, "an owner leaving: $result")
            assertNotNull(share.owner.ownedMaster(share.realmId))
        }
    }

    // ---- Stop sharing (§6.2) -----------------------------------------------------------------------------------------

    @Test
    fun stopSharing_endsTheMembersAccessAtOnce_holds_andErasesAfterTheHold(): Unit = runBlocking {
        withShare { share ->
            val personalBefore = share.owner.personalFile()
            share.owner.tenshuClient.syncService.stopSharingRealm(share.realmId).let {
                assertTrue(it is TResult.Success, "stop: $it")
            }

            // The owner: inert, custody kept.
            val stop = assertNotNull(share.owner.realmStop(share.realmId))
            assertEquals(RealmStop.State.HOLDING, stop.state.get())
            assertTrue(stop.erasesAt.toEpochMilliseconds() > stop.deletedAt.toEpochMilliseconds())
            assertFalse(share.owner.registry.isRegistered(share.realmId), "the owner's runtime is down")
            assertNotNull(share.owner.ownedMaster(share.realmId), "the master key is kept through the hold")
            assertNotNull(share.owner.ownMembership(share.realmId), "and the wrapped realm key")
            share.owner.registry.restoreMissingRealms()
            assertFalse(share.owner.registry.isRegistered(share.realmId), "the restorer leaves a stopped realm alone")
            val grant = share.owner.tenshuClient.syncService.grantSharedRealmMembership(share.realmId, share.memberPersonId, "Trip")
            assertTrue(grant is TResult.Failure, "no grant into a stopped folder: $grant")

            // The member: refused, reads the signed record, ends as STOPPED.
            share.stepUntilCleaned(share.member)
            val notice = assertNotNull(share.member.notice(share.realmId))
            assertEquals(EndedShare.Reason.STOPPED, notice.reason.get())
            assertNull(share.member.fileDatabase.readBytes(share.bytePath))
            assertFalse(share.member.registry.isRegistered(share.realmId))

            // The bytes stay through the hold.
            assertNotNull(share.system.realmStore.get(share.realmId), "not erased before the hold ends")
            assertEquals(0, share.system.runRealmStopSweep())

            // Past the hold: erased at the relay, then the custody goes from the owner's devices.
            assertEquals(1, share.system.runRealmStopSweep(advanceBy = 8.days))
            assertNull(share.system.realmStore.get(share.realmId), "the realm is erased")
            share.system.syncUntil("the owner never noticed the erasure", devices = listOf(share.owner), maxRounds = MAX_ROUNDS) {
                share.system.syncClock!!.advance(1.days)
                delay(SETTLE_MS)
                share.owner.ownedMaster(share.realmId) == null
            }
            assertTrue(RealmStop.State.isErased(share.owner.realmStop(share.realmId)?.state?.get()))
            assertNull(share.owner.ownMembership(share.realmId), "the wrapped key is gone too")
            assertNull(share.owner.placement(share.realmId))
            assertContentEquals(personalBefore, share.owner.personalFile(), "the owner's own files are untouched")
        }
    }

    @Test
    fun undoDuringTheHold_restoresTheShare_andNobodyWhoHadAccessGetsBackIn(): Unit = runBlocking {
        withShare { share ->
            share.owner.tenshuClient.syncService.stopSharingRealm(share.realmId) as TResult.Success
            share.stepUntilCleaned(share.member)
            val stopped = assertNotNull(share.owner.realmStop(share.realmId))
            val deletion = RealmDeletion(share.realmId, stopped.deletedAt.toEpochMilliseconds(), stopped.signature.get())
            val keyBefore = share.owner.ownMembership(share.realmId)!!.wrappedMasterKey.get()

            share.owner.tenshuClient.syncService.undoStopSharingRealm(share.realmId).let {
                assertTrue(it is TResult.Success, "undo: $it")
            }

            assertEquals(RealmStop.State.CANCELLED, share.owner.realmStop(share.realmId)?.state?.get())
            assertTrue(share.owner.registry.isRegistered(share.realmId), "the share is live again")
            assertTrue(
                share.system.membershipStore.revocations(share.realmId).any {
                    sha256(it.memberAuthorityPublicKey).toHexString() == share.memberId
                },
                "everyone who had access is revoked",
            )
            assertNull(share.owner.memberRow(share.realmId, share.memberId))
            assertFalse(keyBefore.contentEquals(share.owner.ownMembership(share.realmId)!!.wrappedMasterKey.get()), "rotated")

            // ⚠⚠ Re-posting the deletion standing served is refused, or anyone could undo the cancel.
            val relay: SyncRelay = share.owner.koinApp.koin.get()
            assertIs<RealmStopAnswer.Cancelled>(relay.stopSharedRealm(deletion, shareRecord = null))

            // The hold no longer runs.
            assertEquals(0, share.system.runRealmStopSweep(advanceBy = 8.days))
            assertNotNull(share.system.realmStore.get(share.realmId), "a cancelled stop erases nothing")

            // The share takes writes again, and an invitation after the undo joins and reads them.
            share.reinvite()
            share.assertReadsNewContent()
        }
    }

    /**
     * ⚠⚠ Codex: a cancel the relay confirmed whose restore has not finished (`RESTORING`) is still inert to every owner
     * operation but the restore. A removal there would rotate and re-key the old roster with capabilities newer than the
     * cancelled stop, letting them back in before the restore revokes them.
     */
    @Test
    fun aRemovalWhileAnUndoIsStillRestoring_isRefused(): Unit = runBlocking {
        withShare { share ->
            share.owner.tenshuClient.syncService.stopSharingRealm(share.realmId) as TResult.Success
            share.stepUntilCleaned(share.member)
            val stopped = assertNotNull(share.owner.realmStop(share.realmId))
            // What an undo leaves when the relay confirmed the cancel and the restore then failed.
            share.owner.executionContext.saveData(
                RealmStop.create(
                    share.owner.executionContext.context, share.realmId, stopped.deletedAt.toEpochMilliseconds(),
                    stopped.signature.get(), stopped.erasesAt.toEpochMilliseconds(), RealmStop.State.RESTORING,
                ),
            )
            val keyBefore = share.owner.ownMembership(share.realmId)!!.wrappedMasterKey.get()

            val removal = share.owner.tenshuClient.syncService.removeSharedRealmMember(share.realmId, share.memberId)

            assertTrue(removal is TResult.Failure, "a removal mid-restore is refused: $removal")
            assertContentEquals(keyBefore, share.owner.ownMembership(share.realmId)!!.wrappedMasterKey.get(), "nothing rotated")
            assertEquals(RealmStop.State.RESTORING, share.owner.realmStop(share.realmId)?.state?.get())
        }
    }

    /**
     * ⚠⚠ The release names the realm's master public key, which only `OwnedRealmMaster` holds: an owner device keeps that
     * row past the erasure until commerce confirms the release, and asks again until it does (§8.2).
     */
    @Test
    fun afterTheErasure_theMasterStaysUntilCommerceReleasesTheAllowance(): Unit = runBlocking {
        var commerceAnswer = org.tenshu.sync.proxy.SharedRealmEntitlements.Release.FAILED
        val releases = mutableListOf<RealmDeletion>()
        val issuer = object : org.tenshu.sync.proxy.RealmEntitlementIssuer {
            override suspend fun issue(realmId: String, master: SyncCryptoManager.KeyPair, requestedBytes: Long) = null
            override suspend fun release(deletion: RealmDeletion, masterPublicKey: ByteArray): org.tenshu.sync.proxy.SharedRealmEntitlements.Release {
                releases += deletion
                return commerceAnswer
            }
        }
        withShare(ownerIssuer = { issuer }) { share ->
            share.owner.tenshuClient.syncService.stopSharingRealm(share.realmId) as TResult.Success
            assertTrue(releases.isNotEmpty(), "the release is handed to commerce at the stop")
            assertEquals(1, share.system.runRealmStopSweep(advanceBy = 8.days))

            share.system.syncUntil("the owner never noticed the erasure", devices = listOf(share.owner), maxRounds = MAX_ROUNDS) {
                share.system.syncClock!!.advance(1.days)
                delay(SETTLE_MS)
                RealmStop.State.isErased(share.owner.realmStop(share.realmId)?.state?.get())
            }
            assertNull(share.owner.ownMembership(share.realmId), "the wrapped key goes at once")
            assertNotNull(share.owner.ownedMaster(share.realmId), "the master stays while commerce has not released")
            assertEquals(RealmStop.State.ERASED, share.owner.realmStop(share.realmId)?.state?.get())

            commerceAnswer = org.tenshu.sync.proxy.SharedRealmEntitlements.Release.RELEASED
            share.system.syncUntil("the owner never released", devices = listOf(share.owner), maxRounds = MAX_ROUNDS) {
                share.system.syncClock!!.advance(5.minutes)
                delay(SETTLE_MS)
                share.owner.ownedMaster(share.realmId) == null
            }
            assertEquals(RealmStop.State.RELEASED, share.owner.realmStop(share.realmId)?.state?.get())
            assertTrue(releases.all { it.realmId == share.realmId && it.deletedAt == releases.first().deletedAt })
        }
    }

    /**
     * ⚠⚠ Independent review, 2026-11-25: after an undo the relay refuses any capability issued at or before the cancelled
     * stop. A stop signed by an owner device whose clock runs a day fast must not block every invitation for that day:
     * a grant signs past the newest stop it knows (the synced `RealmStop`).
     */
    @Test
    fun anInvitationAfterUndoingAStopFromAFastClock_isAdmitted(): Unit = runBlocking {
        withShare { share ->
            val crypto: SyncCryptoManager = share.owner.koinApp.koin.get()
            val master = share.owner.ownedMaster(share.realmId)!!
            val ahead = System.currentTimeMillis() + 1.days.inWholeMilliseconds
            val deletion = RealmDeletion(
                share.realmId, ahead,
                crypto.signEd25519(master.masterPrivateKey.get(), RealmDeletion.message(share.realmId, ahead)),
            )
            // What another owner device with a fast clock did: its stop reached the relay, its row reached this device.
            val relay: SyncRelay = share.owner.koinApp.koin.get()
            assertIs<RealmStopAnswer.Holding>(relay.stopSharedRealm(deletion, shareRecord = null))
            share.owner.executionContext.saveData(
                RealmStop.create(
                    share.owner.executionContext.context, share.realmId, ahead, deletion.signature, ahead + 1, RealmStop.State.HOLDING,
                ),
            )
            share.stepUntilCleaned(share.member)

            share.owner.tenshuClient.syncService.undoStopSharingRealm(share.realmId).let {
                assertTrue(it is TResult.Success, "undo: $it")
            }
            assertEquals(RealmStop.State.CANCELLED, share.owner.realmStop(share.realmId)?.state?.get())

            share.reinvite()
            share.assertReadsNewContent()
        }
    }

    /** The stop is refused for a realm the relay has no sign was ever shared: one signature cannot erase a personal realm. */
    @Test
    fun aStopOfARealmNobodyWasInvitedTo_isRefused(): Unit = runBlocking {
        val system = TestSystem.builder().stepped().build()
        try {
            val owner = system.client("owner", TestClientRole.RealmHost)
            owner.bootstrapAsHost(deviceName = "Owner")
            val realmId = ((owner.tenshuClient.syncService.createSharedRealm() as TResult.Success).value as TString).get()

            val result = owner.tenshuClient.syncService.stopSharingRealm(realmId)

            assertTrue(result is TResult.Failure, "a stop with no share evidence: $result")
            assertNull(owner.realmStop(realmId))
            assertNotNull(owner.ownedMaster(realmId))
            assertEquals(0, system.runRealmStopSweep(advanceBy = 8.days))
            assertNotNull(system.realmStore.get(realmId))
        } finally {
            system.shutdown()
        }
    }

    /** An invitee who never accepted holds the key in their grant: stopping revokes it, which is also the evidence. */
    @Test
    fun aShareWhoseOnlyInviteeNeverAccepted_canStillBeStopped(): Unit = runBlocking {
        val system = TestSystem.builder().stepped().build()
        try {
            val owner = system.client("owner", TestClientRole.RealmHost)
            val invitee = system.client("invitee", TestClientRole.RealmHost)
            owner.bootstrapAsHost(deviceName = "Owner")
            invitee.bootstrapAsHost(deviceName = "Invitee")
            handshake(system, owner, invitee)
            val realmId = ((owner.tenshuClient.syncService.createSharedRealm() as TResult.Success).value as TString).get()
            owner.tenshuClient.syncService.grantSharedRealmMembership(realmId, owner.personIdFor(invitee), "Trip") as TResult.Success

            owner.tenshuClient.syncService.stopSharingRealm(realmId).let { assertTrue(it is TResult.Success, "stop: $it") }

            assertEquals(RealmStop.State.HOLDING, owner.realmStop(realmId)?.state?.get())
            assertTrue(system.membershipStore.revocations(realmId).isNotEmpty(), "the waiting key is revoked")
        } finally {
            system.shutdown()
        }
    }

    // ---- fixture --------------------------------------------------------------------------------------------------------

    private suspend fun withShare(
        ownerIssuer: ((SyncCryptoManager) -> org.tenshu.sync.proxy.RealmEntitlementIssuer)? = null,
        block: suspend (Fixture) -> Unit,
    ) {
        val system = TestSystem.builder().stepped().build()
        try {
            val owner = system.client("owner", TestClientRole.RealmHost, realmEntitlementIssuer = ownerIssuer)
            val member = system.client("member", TestClientRole.RealmHost)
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
        files.shareFolderIntoRealm("/trip", realmId).let { assertTrue(it is TResult.Success, "share: $it") }

        var fileId: String? = null
        system.syncUntil("the member never saw the file", maxRounds = MAX_ROUNDS) {
            delay(SETTLE_MS)
            val wrapper = member.listing(realmId, SharedFile.ROOT_PARENT).firstOrNull() ?: return@syncUntil false
            fileId = member.listing(realmId, wrapper.text(SharedFile.Field.FILE_ID)!!).firstOrNull()
                ?.text(SharedFile.Field.FILE_ID)
            fileId != null
        }
        system.syncUntil("the member never read the file", maxRounds = MAX_ROUNDS) {
            val read = member.tenshuClient.fileService.defaultFileSystem.readSharedFile(realmId, fileId!!)
            read is TResult.Success && (read.value as? TByteArray)?.get()?.contentEquals(payload) == true
        }
        return Fixture(system, owner, member, realmId, memberId, personId, ownerFingerprint, fileId!!)
    }

    private val Fixture.bytePath get() = "/.shared/$realmId/$fileId"

    @Suppress("unused")
    private val Fixture.crypto: SyncCryptoManager get() = member.koinApp.koin.get()

    private suspend fun Fixture.stepUntilCleaned(client: TestClient) {
        repeat(MAX_ROUNDS) {
            if (client.notice(realmId)?.cleanedUp?.get() == true) return
            system.syncClock!!.advance(3.minutes)
            system.sync(*system.clients.toTypedArray())
            delay(SETTLE_MS)
        }
        assertTrue(client.notice(realmId)?.cleanedUp?.get() == true, "access never ended on ${client.deviceId}")
    }

    private suspend fun Fixture.reinvite() {
        val authorityHex = ((owner.tenshuClient.syncService
            .grantSharedRealmMembership(realmId, memberPersonId, label = "Trip") as TResult.Success).value!!).get()
        val id = sha256(authorityHex.hexToByteArray()).toHexString()
        assertNotEquals(memberId, id)
        system.syncUntil("the re-invitation never reached the member", maxRounds = MAX_ROUNDS) {
            system.syncClock!!.advance(3.minutes)
            delay(SETTLE_MS)
            member.tenshuClient.syncService.pollPendingGrants()
            member.tenshuClient.syncService.acceptSharedRealmGrant(ownerFingerprint) is TResult.Success
        }
        system.syncUntil("the owner never wrote the new row", maxRounds = MAX_ROUNDS) {
            system.syncClock!!.advance(3.minutes)
            delay(SETTLE_MS)
            owner.tenshuClient.syncService.pollPendingGrants()
            owner.memberRow(realmId, id) != null
        }
    }

    private suspend fun Fixture.assertReadsNewContent() {
        val fresh = byteArrayOf(0x71, 0x72, 0x73)
        val files = owner.tenshuClient.fileService.defaultFileSystem
        files.createFolder("/later") as TResult.Success
        files.uploadFile("/later", "new.bin", fresh) as TResult.Success
        files.shareFolderIntoRealm("/later", realmId).let { assertTrue(it is TResult.Success, "share: $it") }
        system.syncUntil("the re-invited member never read new content", maxRounds = MAX_ROUNDS) {
            system.syncClock!!.advance(3.minutes)
            delay(SETTLE_MS)
            val wrapper = member.listing(realmId, SharedFile.ROOT_PARENT)
                .firstOrNull { it.text(SharedFile.Field.NAME) == "later" } ?: return@syncUntil false
            val child = member.listing(realmId, wrapper.text(SharedFile.Field.FILE_ID)!!).firstOrNull()
                ?: return@syncUntil false
            val read = member.tenshuClient.fileService.defaultFileSystem
                .readSharedFile(realmId, child.text(SharedFile.Field.FILE_ID)!!)
            read is TResult.Success && (read.value as? TByteArray)?.get()?.contentEquals(fresh) == true
        }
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

    private val TestClient.registry: RealmRegistry
        get() {
            executionContext
            return requireNotNull(koinApp.koin.get<RealmRegistryHolder>().realmRegistry)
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

    private fun TestClient.personalFile(): ByteArray? = fileDatabase.readBytes("/trip/doc.bin")?.get()

    private inline fun <reified T> TestClient.row(type: String, key: String): T? = executionContext.database.getData(
        DataId.StringDataId.create(executionContext.context, type, key),
    ) as? T

    private fun TestClient.ownMembership(realmId: String): SharedRealmMembership? = row(SharedRealmMembership.ID, realmId)
    private fun TestClient.authority(realmId: String): MemberAuthorityKey? = row(MemberAuthorityKey.ID, realmId)
    private fun TestClient.ownedMaster(realmId: String): OwnedRealmMaster? = row(OwnedRealmMaster.ID, realmId)
    private fun TestClient.realmStop(realmId: String): RealmStop? = row(RealmStop.ID, realmId)
    private fun TestClient.placement(realmId: String): Data? = row(Placement.ID, realmId)

    private fun TestClient.memberRow(realmId: String, memberId: String): Data? = executionContext.database.getData(
        DataId.StringDataId.create(executionContext.context, Member.ID, Member.compositeKey(realmId, memberId)),
    )

    private fun TestClient.invite(inviteId: String): Data? =
        rows(ContactService.Relations.CONTACT_INVITES, ContactInvite.ID)
            .firstOrNull { it.text(ContactInvite.Field.INVITE_ID) == inviteId }

    private fun TestClient.rows(relationId: String, schemaId: String): List<Data> {
        val ref = ArrayDatabaseReference(
            arrayId = DataId.RelationDataId.create(executionContext.context, type = TList.ID, relationId = relationId),
            isEntity = false,
            elementSchemaId = schemaId,
        )
        return executionContext.database.getArrayData(ref)?.toList() ?: emptyList()
    }

    private fun Data.text(fieldId: String): String? = when (this) {
        is Entity<*> -> runCatching { getFieldValue<TString>(fieldId).get() }.getOrNull()
        is Composite -> runCatching { getField<TString>(fieldId).get() }.getOrNull()
        else -> null
    }

    private companion object {
        const val MAX_ROUNDS = 120
        const val SETTLE_MS = 15L
    }
}
