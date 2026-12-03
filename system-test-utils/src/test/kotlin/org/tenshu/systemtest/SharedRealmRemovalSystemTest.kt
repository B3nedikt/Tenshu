package org.tenshu.systemtest

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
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
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.proxy.InMemoryFileDatabase
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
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
import org.tenshu.core.security.SyncCryptoManager
import org.tenshu.file.client.fileService
import org.tenshu.identity.EndedShare
import org.tenshu.identity.IdentityService
import org.tenshu.identity.Member
import org.tenshu.identity.MemberAuthorityKey
import org.tenshu.identity.MembershipRecord
import org.tenshu.identity.SharedRealmMembership
import org.tenshu.identity.client.identityService
import org.tenshu.identity.dismissEndedShare
import org.tenshu.identity.getEndedShares
import org.tenshu.sync.GetChanges
import org.tenshu.sync.GetSyncLog
import org.tenshu.sync.GetSyncLogBefore
import org.tenshu.sync.GetTombstones
import org.tenshu.sync.SyncBlock
import org.tenshu.sync.SyncService
import org.tenshu.sync.acceptSharedRealmGrant
import org.tenshu.sync.client.syncService
import org.tenshu.sync.common.MembershipRevocation
import org.tenshu.sync.common.SyncBlockEmitterHolder
import org.tenshu.sync.createSharedRealm
import org.tenshu.sync.grantSharedRealmMembership
import org.tenshu.sync.openContentStream
import org.tenshu.sync.pollPendingGrants
import org.tenshu.sync.proxy.EnvelopeRejections
import org.tenshu.sync.proxy.RealmRegistry
import org.tenshu.sync.proxy.RealmRegistryHolder
import org.tenshu.sync.proxy.SharedRealmCleanupStep
import org.tenshu.sync.readContentRange
import org.tenshu.sync.relay.mailbox.MembershipRegistry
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
import kotlin.time.Duration.Companion.seconds

/**
 * A removed member's app learns of the removal only from a record the realm master signed, then deletes its
 * copy and says so (`shared-realm-lifecycle.md` §5, the SL-2 list in §11).
 */
@OptIn(ExperimentalStdlibApi::class)
class SharedRealmRemovalSystemTest {

    private val payload = byteArrayOf(0x51, 0x52, 0x53, 0x54, 0x55)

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

    @Test
    fun aRemovedMember_stopsPolling_losesTheFolderAndTheBytes_andIsTold(): Unit = runBlocking {
        withShare { share ->
            assertNotNull(share.member.fileDatabase.readBytes(share.bytePath), "the fixture read the file")
            // What a killed download, or a file whose row never arrived, leaves behind.
            share.member.fileDatabase.writeRawByteArray("/.shared/${share.realmId}/orphan.tenshu-partial", payload)
            val queue = share.member.outboundQueue(share.realmId)
            share.member.queueABlock(share.realmId)
            share.member.koinApp.koin.get<SyncBlockEmitterHolder>().emitter!!.awaitEmitIdle()
            assertTrue(
                share.member.executionContext.database.getArrayData(queue)?.toList().orEmpty().isNotEmpty(),
                "the fixture queued a block",
            )
            share.owner.tenshuClient.syncService.removeSharedRealmMember(share.realmId, share.memberId) as TResult.Success

            share.stepUntilCleaned(share.member)

            assertNull(share.member.fileDatabase.readBytes("/.shared/${share.realmId}/orphan.tenshu-partial"))
            assertTrue(
                share.member.executionContext.database.getArrayData(queue)?.toList().orEmpty().isEmpty(),
                "nothing stays queued for a realm this device left",
            )

            val registry = share.member.registry
            assertFalse(registry.isRegistered(share.realmId), "polling stops")
            assertTrue(share.member.listing(share.realmId, SharedFile.ROOT_PARENT).isEmpty(), "the listing is empty")
            assertNull(share.member.fileDatabase.readBytes(share.bytePath), "the bytes are gone")
            assertNull(share.member.membership(share.realmId))
            assertNull(share.member.authority(share.realmId))
            assertNull(share.member.syncManager.realmDeviceKey(share.realmId), "the stored device key is gone")
            assertNull(share.member.memberRow(share.realmId, share.memberId), "the roster's copy is gone")
            assertTrue(
                share.member.rows(IdentityService.Relations.MEMBERSHIP_RECORDS, MembershipRecord.ID)
                    .none { (it as MembershipRecord).realmId.get() == share.realmId },
                "and the realm's signed records",
            )
            val notice = assertNotNull(share.member.notice(share.realmId))
            assertEquals("trip", notice.name.get())
            assertEquals(EndedShare.Reason.REMOVED, notice.reason.get())
            assertEquals(0, notice.endedAuthority.get().size, "an app never sees the member key")

            repeat(3) { share.round() }
            assertFalse(registry.isRegistered(share.realmId), "and it stays down, so no 401 follows")
        }
    }

    @Test
    fun theNoticeCanBeDismissed(): Unit = runBlocking {
        withShare { share ->
            share.owner.tenshuClient.syncService.removeSharedRealmMember(share.realmId, share.memberId) as TResult.Success
            share.stepUntilCleaned(share.member)

            share.member.tenshuClient.identityService.dismissEndedShare(share.realmId) as TResult.Success

            assertNull(share.member.notice(share.realmId))
        }
    }

    @Test
    fun a401WithNoRecord_deletesNothing(): Unit = runBlocking {
        withShare { share ->
            share.refuseMemberDevice()

            repeat(ROUNDS_WITHOUT_AN_END) { share.round() }

            share.assertKeptEverything()
        }
    }

    @Test
    fun aForgedRevocation_deletesNothing(): Unit = runBlocking {
        withShare { share ->
            val attacker = share.crypto.generateDeviceSigningKeyPair()
            val authority = assertNotNull(share.member.authority(share.realmId)).publicKey.get()
            val message = MembershipRevocation.message(share.realmId, authority, 1L, 9_000L)
            share.plantRecord(authority, signature = share.crypto.signEd25519(attacker.privateKey, message))
            share.refuseMemberDevice()
            val rejectedBefore = EnvelopeRejections.blockCount

            repeat(ROUNDS_WITHOUT_AN_END) { share.round() }

            share.assertKeptEverything()
            assertEquals(1, EnvelopeRejections.blockCount - rejectedBefore, "counted, and asked once in this hour")
        }
    }

    @Test
    fun aRevocationSignedForAnotherRealm_deletesNothing(): Unit = runBlocking {
        withShare { share ->
            val otherMaster = share.crypto.generateDeviceSigningKeyPair()
            val authority = assertNotNull(share.member.authority(share.realmId)).publicKey.get()
            val message = MembershipRevocation.message("another-realm", authority, 1L, 9_000L)
            share.plantRecord(authority, signature = share.crypto.signEd25519(otherMaster.privateKey, message))
            share.refuseMemberDevice()

            repeat(ROUNDS_WITHOUT_AN_END) { share.round() }

            share.assertKeptEverything()
        }
    }

    @Test
    fun aRevocationOfAnEarlierGrant_doesNotEndALaterInvitation(): Unit = runBlocking {
        withShare { share ->
            val firstAuthority = assertNotNull(share.member.authority(share.realmId)).publicKey.get()
            share.owner.tenshuClient.syncService.removeSharedRealmMember(share.realmId, share.memberId) as TResult.Success
            share.stepUntilCleaned(share.member)
            val again = share.reinvite()
            assertNotEquals(firstAuthority.toHexString(), share.member.authority(share.realmId)!!.publicKey.get().toHexString())

            repeat(ROUNDS_WITHOUT_AN_END) { share.round() }

            assertTrue(share.member.registry.isRegistered(share.realmId), "the old key's record ended nothing")
            assertNotNull(share.member.membership(share.realmId))
            assertNull(share.member.notice(share.realmId), "accepting the new invitation cleared the notice")
            assertNotNull(share.owner.memberRow(share.realmId, again))
        }
    }

    @Test
    fun aReinvitationInTheSameSession_bindsAndReads(): Unit = runBlocking {
        withShare { share ->
            share.owner.tenshuClient.syncService.removeSharedRealmMember(share.realmId, share.memberId) as TResult.Success
            share.stepUntilCleaned(share.member)

            share.reinvite()

            share.assertReadsNewContent()
        }
    }

    /**
     * ⚠⚠ Finding 7 of the share lifecycle's final review. The cleanup deletes the membership and the member key locally,
     * and a synced membership row can come back without the key (another of the member's devices re-saved it, or this
     * device was set up later). Read as a re-key, a re-invitation was spent there: the pickup is destructive, and the
     * device never joined. It must be an invitation like any other.
     */
    @Test
    fun aMembershipRowThatCameBackWithoutItsKey_doesNotSpendAReinvitation(): Unit = runBlocking {
        withShare { share ->
            val wrapped = assertNotNull(share.member.membership(share.realmId)).wrappedMasterKey.get()
            share.owner.tenshuClient.syncService.removeSharedRealmMember(share.realmId, share.memberId) as TResult.Success
            share.stepUntilCleaned(share.member)
            share.member.executionContext.saveData(
                SharedRealmMembership.create(share.member.executionContext.context, share.realmId, wrapped, SharedRealmMembership.Role.MEMBER),
            )
            assertNull(share.member.authority(share.realmId), "the fixture left a membership with no member key")

            share.reinvite()

            assertNotNull(share.member.authority(share.realmId), "the invitation's member key was adopted")
            share.assertReadsNewContent()
        }
    }

    /** ⚠⚠ The grant lands before the app learned of the removal, so it holds the old key and membership. */
    @Test
    fun aReinvitationBeforeTheAppLearned_bindsAndReads(): Unit = runBlocking {
        withShare { share ->
            val oldAuthority = assertNotNull(share.member.authority(share.realmId)).publicKey.get()
            share.owner.tenshuClient.syncService.removeSharedRealmMember(share.realmId, share.memberId) as TResult.Success
            val authorityHex = ((share.owner.tenshuClient.syncService
                .grantSharedRealmMembership(share.realmId, share.memberPersonId, label = "Trip") as TResult.Success)
                .value!!).get()

            share.system.syncUntil("the new invitation never became a card", devices = listOf(share.member, share.owner), maxRounds = MAX_ROUNDS) {
                share.system.syncClock!!.advance(3.minutes)
                delay(SETTLE_MS)
                val cards = (share.member.tenshuClient.syncService.pollPendingGrants() as TResult.Success).value!!.toList()
                if (share.member.membership(share.realmId) != null) {
                    assertTrue(cards.isEmpty(), "no card for a folder the app still believes it is in")
                }
                cards.isNotEmpty() && share.member.membership(share.realmId) == null
            }
            share.member.tenshuClient.syncService.acceptSharedRealmGrant(share.ownerFingerprint) as TResult.Success

            val newAuthority = assertNotNull(share.member.authority(share.realmId)).publicKey.get()
            assertEquals(authorityHex, newAuthority.toHexString())
            assertNotEquals(oldAuthority.toHexString(), newAuthority.toHexString())
            share.awaitMemberRow(sha256(newAuthority).toHexString())
            share.assertReadsNewContent()
        }
    }

    /**
     * An earlier refusal with no record means the `401` path will not ask again for an hour. So only the grant
     * itself can reveal a removal in that hour, and it must survive the polls until it does.
     */
    @Test
    fun aReinvitationDuringTheQuietHour_isSettledByThePoll(): Unit = runBlocking {
        withShare { share ->
            share.refuseMemberDevice()
            repeat(3) { share.round() }
            assertTrue(share.member.registry.isRegistered(share.realmId), "it re-admitted itself")

            share.owner.tenshuClient.syncService.removeSharedRealmMember(share.realmId, share.memberId) as TResult.Success
            ((share.owner.tenshuClient.syncService
                .grantSharedRealmMembership(share.realmId, share.memberPersonId, label = "Trip") as TResult.Success)
                .value!!).get()

            var cards = emptyList<Any>()
            repeat(QUIET_HOUR_ROUNDS) {
                if (cards.isNotEmpty()) return@repeat
                share.system.syncClock!!.advance(1.minutes)
                share.system.sync(share.member)
                delay(SETTLE_MS)
                cards = (share.member.tenshuClient.syncService.pollPendingGrants() as TResult.Success).value!!.toList()
            }

            assertTrue(cards.isNotEmpty(), "the invitation never became a card inside the quiet hour")
            assertNull(share.member.membership(share.realmId), "and the old access ended first")
        }
    }

    /**
     * ⚠⚠ A grant the owner sent before the removal (a double grant that reached the member late) is a leftover,
     * not an invitation: accepting it would re-admit the member under a key the owner never revoked.
     */
    @Test
    fun aGrantSentBeforeTheRemoval_neverBecomesACard(): Unit = runBlocking {
        withShare { share ->
            ((share.owner.tenshuClient.syncService
                .grantSharedRealmMembership(share.realmId, share.memberPersonId, label = "Trip") as TResult.Success)
                .value!!).get()
            share.owner.tenshuClient.syncService.removeSharedRealmMember(share.realmId, share.memberId) as TResult.Success

            repeat(MAX_ROUNDS / 4) {
                share.system.syncClock!!.advance(3.minutes)
                share.system.sync(*share.system.clients.toTypedArray())
                delay(SETTLE_MS)
                val cards = (share.member.tenshuClient.syncService.pollPendingGrants() as TResult.Success).value!!.toList()
                assertTrue(cards.isEmpty(), "a grant from before the removal was offered as an invitation")
            }

            assertTrue(share.member.notice(share.realmId)?.cleanedUp?.get() == true, "access still ended")
            assertNull(share.member.membership(share.realmId))
            val held = share.member.rows(IdentityService.Relations.PENDING_GRANTS, org.tenshu.identity.PendingGrant.ID)
            assertEquals(emptyList(), held, "and the leftover is gone, so it cannot block this contact's next grant")
        }
    }

    /** The leftover is still held when access ends, and the member taps accept before any poll drops it. */
    @Test
    fun aGrantSentBeforeTheRemoval_cannotBeAccepted(): Unit = runBlocking {
        withShare { share ->
            ((share.owner.tenshuClient.syncService
                .grantSharedRealmMembership(share.realmId, share.memberPersonId, label = "Trip") as TResult.Success)
                .value!!).get()
            share.owner.tenshuClient.syncService.removeSharedRealmMember(share.realmId, share.memberId) as TResult.Success
            // Picked up now, so it is held. The sync cycle's next poll is 30 s of its clock away.
            share.member.tenshuClient.syncService.pollPendingGrants()

            repeat(8) {
                if (share.member.notice(share.realmId)?.cleanedUp?.get() == true) return@repeat
                share.system.syncClock!!.advance(3.seconds)
                share.system.sync(share.member)
                delay(SETTLE_MS)
            }
            assertTrue(share.member.notice(share.realmId)?.cleanedUp?.get() == true, "access never ended")
            // ⚠⚠ Reading the notice must not lift the guard the journal carries.
            share.member.tenshuClient.identityService.dismissEndedShare(share.realmId) as TResult.Success
            assertNull(share.member.notice(share.realmId))

            val accepted = share.member.tenshuClient.syncService.acceptSharedRealmGrant(share.ownerFingerprint)
            assertTrue(accepted is TResult.Failure<*>, "a leftover from before the removal was accepted: $accepted")
            assertTrue("$accepted".contains("before you were removed"), "refused as a leftover: $accepted")
            assertNull(share.member.membership(share.realmId))
        }
    }

    /** The member taps the contact's accept with no poll having run, so the grant comes straight from the mailbox. */
    @Test
    fun aReinvitationAcceptedDirectly_endsTheOldAccessFirst(): Unit = runBlocking {
        withShare { share ->
            share.owner.tenshuClient.syncService.removeSharedRealmMember(share.realmId, share.memberId) as TResult.Success
            val authorityHex = ((share.owner.tenshuClient.syncService
                .grantSharedRealmMembership(share.realmId, share.memberPersonId, label = "Trip") as TResult.Success)
                .value!!).get()
            // The relay's mailbox is single-pickup: the first accept stores the grant as a card it can come back to.
            share.system.syncUntil("the accept never went through", devices = listOf(share.member), maxRounds = MAX_ROUNDS) {
                share.system.syncClock!!.advance(3.minutes)
                delay(SETTLE_MS)
                share.member.tenshuClient.syncService.pollPendingGrants()
                share.member.tenshuClient.syncService.acceptSharedRealmGrant(share.ownerFingerprint) is TResult.Success &&
                    share.member.authority(share.realmId)?.publicKey?.get()?.toHexString() == authorityHex
            }

            share.assertReadsNewContent()
        }
    }

    /** ⚠ The refusal window belonged to the old device key, and must not hold back the new one. */
    @Test
    fun aReinvitation_isNotHeldBackByTheOldRefusalWindow(): Unit = runBlocking {
        withShare { share ->
            share.owner.tenshuClient.syncService.removeSharedRealmMember(share.realmId, share.memberId) as TResult.Success
            share.stepUntilCleaned(share.member)

            share.reinviteWithoutTime()

            share.assertReadsNewContent(advanceTime = false)
        }
    }

    /**
     * ⚠⚠ The download is already writing when the cleanup runs. The file it finishes must not reappear.
     */
    @Test
    fun aDownloadInFlight_cannotRestoreTheBytes(): Unit = runBlocking {
        val gated = GatedFileDatabase()
        withShare(memberFiles = gated) { share ->
            share.member.fileDatabase.deleteFile(share.bytePath)
            gated.armFor(share.bytePath)
            val download = async(Dispatchers.Default) {
                share.member.tenshuClient.fileService.defaultFileSystem.readSharedFile(share.realmId, share.fileId)
            }
            gated.entered.await()

            share.owner.tenshuClient.syncService.removeSharedRealmMember(share.realmId, share.memberId) as TResult.Success
            share.stepUntilCleaned(share.member)
            gated.release.complete(Unit)
            download.await()

            assertNull(share.member.fileDatabase.readBytes(share.bytePath), "the finished download put nothing back")
            assertNull(share.member.fileDatabase.readBytes("${share.bytePath}.tenshu-partial"), "and left no partial")
        }
    }

    /** ⚠ The first read is cached, so only the end of access can stop the second. */
    @Test
    fun anOpenStream_endsWithTheAccess(): Unit = runBlocking {
        withShare { share ->
            val sync = share.member.tenshuClient.syncService
            val opening = assertNotNull((sync.openContentStream(
                entityType = SharedFile.ID,
                entityKey = SharedFile.compositeKey(share.realmId, share.fileId),
                propertyId = SharedFile.DATA_PROPERTY_ID,
            ) as TResult.Success).value)
            val handle = opening.handle.get()
            val first = sync.readContentRange(handle, 0L, payload.size) as TResult.Success
            assertContentEquals(payload, first.value?.get())

            share.owner.tenshuClient.syncService.removeSharedRealmMember(share.realmId, share.memberId) as TResult.Success
            share.stepUntilCleaned(share.member)

            val second = sync.readContentRange(handle, 0L, payload.size)
            assertTrue(second is TResult.Failure<*> || (second as TResult.Success).value == null, "was $second")
        }
    }

    @Test
    fun aCrashAtEachCleanupStep_resumes(): Unit = runBlocking {
        for (step in SharedRealmCleanupStep.entries) {
            withShare { share ->
                val registry = share.member.registry
                var crashes = 0
                registry.cleanupCheckpoint = {
                    if (it == step && crashes == 0) {
                        crashes++
                        error("crash at $step")
                    }
                }
                share.owner.tenshuClient.syncService.removeSharedRealmMember(share.realmId, share.memberId) as TResult.Success

                share.system.syncUntil("never crashed at $step", devices = listOf(share.member), maxRounds = MAX_ROUNDS) {
                    share.system.syncClock!!.advance(3.minutes)
                    delay(SETTLE_MS)
                    crashes == 1
                }
                // What a restart does: the runtimes are gone, and only stored rows remain.
                registry.unregisterAll()
                registry.restoreMissingRealms()
                assertFalse(registry.isRegistered(share.realmId), "the restorer brought back an ended realm at $step")
                // A membership save landing mid-cleanup must not bring it back either.
                share.member.membership(share.realmId)?.let { share.member.executionContext.saveData(it) }
                assertFalse(registry.isRegistered(share.realmId), "a save brought back an ended realm at $step")
                share.stepUntilCleaned(share.member)

                assertFalse(registry.isRegistered(share.realmId), step.name)
                assertNull(share.member.fileDatabase.readBytes(share.bytePath), step.name)
                assertNull(share.member.membership(share.realmId), step.name)
                assertNull(share.member.authority(share.realmId), step.name)
                assertNull(share.member.syncManager.realmDeviceKey(share.realmId), step.name)
            }
        }
    }

    /**
     * ⚠⚠ After a restart the observer remembers the key it bound under. A re-invitation accepted on this same device
     * must not look like another device's new key when its row comes back from the personal stream.
     */
    @Test
    fun aReinvitationAfterARestart_keepsThisDevicesKey(): Unit = runBlocking {
        withShare { share ->
            val registry = share.member.registry
            registry.unregisterAll()
            registry.restoreMissingRealms()
            share.system.syncUntil("the restart never brought the realm back", maxRounds = MAX_ROUNDS) {
                delay(SETTLE_MS)
                registry.isRegistered(share.realmId)
            }
            share.owner.tenshuClient.syncService.removeSharedRealmMember(share.realmId, share.memberId) as TResult.Success
            share.stepUntilCleaned(share.member)
            share.reinvite()
            val deviceBefore = assertNotNull(registry.runtimeFor(share.realmId)).context.deviceId

            // What the personal stream does: the accepting device's own row arrives back from sync.
            val row = assertNotNull(share.member.authority(share.realmId))
            share.member.executionContext.saveData(row, origin = WriteOrigin.SYNC_INGEST)
            delay(SETTLE_MS * 4)

            assertEquals(deviceBefore, registry.runtimeFor(share.realmId)?.context?.deviceId, "rebound under a new key")
            share.assertReadsNewContent()
        }
    }

    /**
     * ⚠⚠ iOS route 1: another app's process ended the realm in the store both share. This process still has it
     * registered, so it drops it too, and deletes the bytes it holds.
     */
    @Test
    fun aRealmEndedByAnotherProcess_isDroppedHere(): Unit = runBlocking {
        withShare { share ->
            val registry = share.member.registry
            val authority = assertNotNull(share.member.authority(share.realmId)).publicKey.get()
            share.member.executionContext.saveData(
                EndedShare.create(
                    context = share.member.executionContext.context,
                    realmId = share.realmId,
                    name = "Trip",
                    reason = EndedShare.Reason.REMOVED,
                    endedAt = 1L,
                    endedAuthority = authority,
                    revokedAt = 1L,
                    learnedFromRecord = true,
                    cleanedUp = true,
                    dismissed = false,
                ),
            )
            assertTrue(registry.isRegistered(share.realmId))

            // ⚠ Not while a grant operation runs: an accept registers a moment before it stores the new key.
            registry.grantOps.withLock { registry.resumeEndedRealms() }
            assertTrue(registry.isRegistered(share.realmId), "dropped during a grant operation")

            registry.resumeEndedRealms()

            assertFalse(registry.isRegistered(share.realmId), "still registered in this process")
            assertNull(share.member.fileDatabase.readBytes(share.bytePath), "the bytes stayed")
        }
    }

    @Test
    fun aFileSavedToTheMembersOwnDrive_survives(): Unit = runBlocking {
        withShare { share ->
            val ownFiles = share.member.tenshuClient.fileService.defaultFileSystem
            ownFiles.createFolder("/saved") as TResult.Success
            ownFiles.uploadFile("/saved", "copy.bin", payload) as TResult.Success
            share.owner.tenshuClient.syncService.removeSharedRealmMember(share.realmId, share.memberId) as TResult.Success

            share.stepUntilCleaned(share.member)

            assertContentEquals(payload, share.member.fileDatabase.readBytes("/saved/copy.bin")?.get())
        }
    }

    @Test
    fun anotherMemberStaysIn(): Unit = runBlocking {
        withShare { share ->
            val staying = share.system.client("staying", TestClientRole.RealmHost)
            staying.bootstrapAsHost(deviceName = "Staying")
            handshake(share.system, share.owner, staying)
            val stayingPerson = share.owner.personIdFor(staying)
            val stayingAuthority = ((share.owner.tenshuClient.syncService
                .grantSharedRealmMembership(share.realmId, stayingPerson, label = "Trip") as TResult.Success).value!!).get()
            staying.tenshuClient.syncService.pollPendingGrants()
            staying.tenshuClient.syncService.acceptSharedRealmGrant(share.ownerFingerprint) as TResult.Success
            share.awaitMemberRow(sha256(stayingAuthority.hexToByteArray()).toHexString())

            share.owner.tenshuClient.syncService.removeSharedRealmMember(share.realmId, share.memberId) as TResult.Success
            share.stepUntilCleaned(share.member)

            assertTrue(staying.registry.isRegistered(share.realmId))
            assertNotNull(staying.membership(share.realmId))
            assertNull(staying.notice(share.realmId))
        }
    }

    /** The second device ends itself on its own refusal: the first deletes its rows locally and emits nothing. */
    @Test
    fun theMembersOtherDevice_followsAndCleansUp(): Unit = runBlocking {
        val system = TestSystem.builder().stepped().build()
        try {
            val owner = system.client("owner", TestClientRole.RealmHost)
            val first = system.client("first", TestClientRole.RealmHost)
            val second = system.client("second", TestClientRole.JoiningDevice)
            owner.bootstrapAsHost(deviceName = "Owner")
            system.pair(first, second, hostName = "First", joinerName = "Second")
            val share = establish(system, owner, first)
            system.syncUntil("the second device never joined", maxRounds = MAX_ROUNDS) {
                delay(SETTLE_MS)
                second.registry.isRegistered(share.realmId) && second.authority(share.realmId) != null
            }

            owner.tenshuClient.syncService.removeSharedRealmMember(share.realmId, share.memberId) as TResult.Success

            system.syncUntil("the second device never cleaned up", maxRounds = MAX_ROUNDS) {
                system.syncClock!!.advance(3.minutes)
                delay(SETTLE_MS)
                second.notice(share.realmId)?.cleanedUp?.get() == true &&
                    first.notice(share.realmId)?.cleanedUp?.get() == true
            }
            assertFalse(second.registry.isRegistered(share.realmId))
            assertNull(second.membership(share.realmId))
            assertNull(second.syncManager.realmDeviceKey(share.realmId))
            assertNull(second.fileDatabase.readBytes("/.shared/${share.realmId}/${share.fileId}"))

            // ⚠ Invited again, on the first device: the second's own notice and journal must not hold it down.
            val again = ((owner.tenshuClient.syncService
                .grantSharedRealmMembership(share.realmId, share.memberPersonId, label = "Trip") as TResult.Success)
                .value!!).get()
            first.tenshuClient.syncService.pollPendingGrants()
            first.tenshuClient.syncService.acceptSharedRealmGrant(share.ownerFingerprint) as TResult.Success
            system.syncUntil("the second device never rejoined", maxRounds = MAX_ROUNDS) {
                system.syncClock!!.advance(3.minutes)
                delay(SETTLE_MS)
                second.authority(share.realmId)?.publicKey?.get()?.toHexString() == again &&
                    second.registry.isRegistered(share.realmId) &&
                    second.notice(share.realmId) == null
            }
        } finally {
            system.shutdown()
        }
    }

    /**
     * ⚠⚠ The lagging device still holds the old key, whose revocation is genuine. Reading it before a complete
     * personal pull would delete the re-invitation another device already accepted.
     */
    @Test
    fun aLaggingDevice_doesNotCancelAReinvitationAcceptedElsewhere(): Unit = runBlocking {
        val system = TestSystem.builder().stepped().build()
        try {
            val owner = system.client("owner", TestClientRole.RealmHost)
            val first = system.client("first", TestClientRole.RealmHost)
            val personalPullHeld = AtomicBoolean(false)
            val lagging = system.client(
                "lagging",
                TestClientRole.JoiningDevice,
                operationDecorator = { type, implementation ->
                    // Every route the personal stream can arrive by: the merged log, and the two separate lanes.
                    if (type in setOf(GetSyncLog.ID, GetSyncLogBefore.ID, GetChanges.ID, GetTombstones.ID)) {
                        HeldPull(implementation, personalPullHeld)
                    } else {
                        implementation
                    }
                },
            )
            owner.bootstrapAsHost(deviceName = "Owner")
            system.pair(first, lagging, hostName = "First", joinerName = "Lagging")
            val share = establish(system, owner, first)
            system.syncUntil("the lagging device never joined", maxRounds = MAX_ROUNDS) {
                delay(SETTLE_MS)
                lagging.registry.isRegistered(share.realmId) && lagging.authority(share.realmId) != null
            }
            val awake = listOf(owner, first)
            val laggingDeviceBefore = lagging.registry.runtimeFor(share.realmId)?.context?.deviceId
            val oldAuthority = assertNotNull(lagging.authority(share.realmId)).publicKey.get().toHexString()
            personalPullHeld.set(true)

            owner.tenshuClient.syncService.removeSharedRealmMember(share.realmId, share.memberId) as TResult.Success
            system.syncUntil("the first device never cleaned up", devices = awake, maxRounds = MAX_ROUNDS) {
                system.syncClock!!.advance(3.minutes)
                delay(SETTLE_MS)
                first.notice(share.realmId)?.cleanedUp?.get() == true
            }
            val newAuthority = ((owner.tenshuClient.syncService
                .grantSharedRealmMembership(share.realmId, share.memberPersonId, label = "Trip") as TResult.Success)
                .value!!).get()
            first.tenshuClient.syncService.pollPendingGrants()
            first.tenshuClient.syncService.acceptSharedRealmGrant(share.ownerFingerprint) as TResult.Success
            system.syncUntil("the first device's new rows never left", devices = awake, maxRounds = MAX_ROUNDS) {
                delay(SETTLE_MS)
                owner.tenshuClient.syncService.pollPendingGrants()
                owner.memberRow(share.realmId, sha256(newAuthority.hexToByteArray()).toHexString()) != null
            }

            // It still holds the old key, gets a `401`, and reads that key's genuine revocation. Its personal
            // stream has not delivered the new invitation yet, so it must do nothing.
            repeat(ROUNDS_WITHOUT_AN_END) {
                system.syncClock!!.advance(3.minutes)
                system.sync(lagging)
                delay(SETTLE_MS)
            }
            assertEquals(oldAuthority, lagging.authority(share.realmId)?.publicKey?.get()?.toHexString())
            assertNull(lagging.notice(share.realmId), "a genuine record for an old key ended nothing yet")
            assertNotNull(lagging.membership(share.realmId))
            personalPullHeld.set(false)

            system.syncUntil("the lagging device never reached the new key", maxRounds = MAX_ROUNDS) {
                system.syncClock!!.advance(3.minutes)
                delay(SETTLE_MS)
                lagging.authority(share.realmId)?.publicKey?.get()?.toHexString() == newAuthority
            }
            repeat(ROUNDS_WITHOUT_AN_END) {
                system.syncClock!!.advance(3.minutes)
                system.sync(*system.clients.toTypedArray())
                delay(SETTLE_MS)
            }

            assertEquals(newAuthority, first.authority(share.realmId)?.publicKey?.get()?.toHexString(), "the first device keeps it")
            assertNotNull(first.membership(share.realmId))
            assertEquals(newAuthority, lagging.authority(share.realmId)?.publicKey?.get()?.toHexString())
            assertNotEquals(
                laggingDeviceBefore,
                lagging.registry.runtimeFor(share.realmId)?.context?.deviceId,
                "the relay ties a device id to the authority that admitted it, so this one joins under a new key",
            )
            assertNotNull(lagging.membership(share.realmId))
            assertNull(lagging.notice(share.realmId), "nothing ended on the lagging device")
        } finally {
            system.shutdown()
        }
    }

    /**
     * ⚠⚠ Another device's re-invitation reaches this one while its cleanup is mid-way: the realm binds again before
     * the cleanup removes its device key. It recovers with no restart: the revocation freed the old key's device
     * registration, so the next `401` re-admits under the new key, and a dropped runtime is restored on the next tick.
     */
    @Test
    fun aReinvitationArrivingDuringTheCleanup_endsUpSyncing(): Unit = runBlocking {
        // Before the teardown (the realm binds again, then is unregistered) and after the unregister.
        for (step in listOf(SharedRealmCleanupStep.CHECKED, SharedRealmCleanupStep.UNREGISTERED)) {
            reinvitationArrivingAt(step)
        }
    }

    private suspend fun reinvitationArrivingAt(step: SharedRealmCleanupStep) {
        val system = TestSystem.builder().stepped().build()
        try {
            val owner = system.client("owner", TestClientRole.RealmHost)
            val first = system.client("first", TestClientRole.RealmHost)
            val second = system.client("second", TestClientRole.JoiningDevice)
            owner.bootstrapAsHost(deviceName = "Owner")
            system.pair(first, second, hostName = "First", joinerName = "Second")
            val share = establish(system, owner, first)
            system.syncUntil("the second device never joined", maxRounds = MAX_ROUNDS) {
                delay(SETTLE_MS)
                second.registry.isRegistered(share.realmId) && second.authority(share.realmId) != null
            }
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            second.registry.cleanupCheckpoint = {
                if (it == step && entered.complete(Unit)) {
                    runBlocking { release.await() }
                }
            }
            val firstOnly = listOf(owner, first)

            owner.tenshuClient.syncService.removeSharedRealmMember(share.realmId, share.memberId) as TResult.Success
            system.syncUntil("neither device began its cleanup", maxRounds = MAX_ROUNDS) {
                system.syncClock!!.advance(3.minutes)
                delay(SETTLE_MS)
                entered.isCompleted && first.notice(share.realmId)?.cleanedUp?.get() == true
            }
            val newAuthority = ((owner.tenshuClient.syncService
                .grantSharedRealmMembership(share.realmId, share.memberPersonId, label = "Trip") as TResult.Success)
                .value!!).get()
            first.tenshuClient.syncService.pollPendingGrants()
            first.tenshuClient.syncService.acceptSharedRealmGrant(share.ownerFingerprint) as TResult.Success
            system.syncUntil("the owner never wrote the new row", devices = firstOnly, maxRounds = MAX_ROUNDS) {
                delay(SETTLE_MS)
                owner.tenshuClient.syncService.pollPendingGrants()
                owner.memberRow(share.realmId, sha256(newAuthority.hexToByteArray()).toHexString()) != null
            }
            system.syncUntil("the new key never reached the second device", maxRounds = MAX_ROUNDS) {
                delay(SETTLE_MS)
                second.authority(share.realmId)?.publicKey?.get()?.toHexString() == newAuthority &&
                    second.registry.isRegistered(share.realmId)
            }
            release.complete(Unit)

            val fresh = byteArrayOf(0x61, 0x62)
            val files = owner.tenshuClient.fileService.defaultFileSystem
            files.createFolder("/later") as TResult.Success
            files.uploadFile("/later", "new.bin", fresh) as TResult.Success
            files.shareFolderIntoRealm("/later", share.realmId).let { assertTrue(it is TResult.Success, "share: $it") }
            system.syncUntil("the second device never synced again after a pause at $step", maxRounds = MAX_ROUNDS) {
                system.syncClock!!.advance(3.minutes)
                delay(SETTLE_MS)
                val wrapper = second.listing(share.realmId, SharedFile.ROOT_PARENT)
                    .firstOrNull { it.text(SharedFile.Field.NAME) == "later" } ?: return@syncUntil false
                val child = second.listing(share.realmId, wrapper.text(SharedFile.Field.FILE_ID)!!).firstOrNull()
                    ?: return@syncUntil false
                val read = second.tenshuClient.fileService.defaultFileSystem
                    .readSharedFile(share.realmId, child.text(SharedFile.Field.FILE_ID)!!)
                read is TResult.Success && (read.value as? TByteArray)?.get()?.contentEquals(fresh) == true
            }
            assertEquals(newAuthority, second.authority(share.realmId)?.publicKey?.get()?.toHexString())
            assertNull(second.notice(share.realmId), "nothing ended on the second device")
        } finally {
            system.shutdown()
        }
    }

    /** A personal pull that fails while held: the device's own stream is behind. */
    private class HeldPull(
        private val inner: OperationImplementation,
        private val held: AtomicBoolean,
    ) : AsyncOperationImplementation {
        override suspend fun <T : Data?> execute(
            executionContext: ExecutionContext,
            operationContext: OperationContext?,
            implementationFactory: OperationImplementationFactory,
            caller: Any?,
            params: Map<String, Data>?,
        ): T {
            if (held.get()) error("personal pull held")
            return (inner as AsyncOperationImplementation)
                .execute(executionContext, operationContext, implementationFactory, caller, params)
        }
    }

    /** Holds one file's write open, so a test can run the cleanup while a download is mid-flight. */
    private class GatedFileDatabase(
        private val files: InMemoryFileDatabase = InMemoryFileDatabase(),
    ) : FileDatabase by files {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        @Volatile
        private var armedFor: String? = null

        fun armFor(path: String) {
            armedFor = "$path.tenshu-partial"
        }

        override fun writeBytesRange(filePath: String, offset: Long, bytes: ByteArray) {
            files.writeBytesRange(filePath, offset, bytes)
            if (filePath == armedFor) {
                armedFor = null
                entered.complete(Unit)
                runBlocking { release.await() }
            }
        }
    }

    private suspend fun withShare(memberFiles: FileDatabase? = null, block: suspend (Fixture) -> Unit) {
        val system = TestSystem.builder().stepped().build()
        try {
            val owner = system.client("owner", TestClientRole.RealmHost)
            val member = system.client("member", TestClientRole.RealmHost)
            memberFiles?.let { member.koinApp.koin.declare<FileDatabase>(it, allowOverride = true) }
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

    private val Fixture.crypto: SyncCryptoManager get() = member.koinApp.koin.get()

    private suspend fun Fixture.round() {
        system.syncClock!!.advance(3.minutes)
        system.sync(*system.clients.toTypedArray())
        delay(SETTLE_MS)
    }

    /** ⚠ Checked before the clock moves, so the last refusal's backoff window is still open when this returns. */
    private suspend fun Fixture.stepUntilCleaned(client: TestClient) {
        repeat(MAX_ROUNDS) {
            if (client.notice(realmId)?.cleanedUp?.get() == true) return
            system.syncClock!!.advance(3.minutes)
            system.sync(*system.clients.toTypedArray())
            delay(SETTLE_MS)
        }
        assertTrue(client.notice(realmId)?.cleanedUp?.get() == true, "access never ended on ${client.deviceId}")
    }

    /** What a wiped or misbehaving relay does: this device gets a `401`. */
    private fun Fixture.refuseMemberDevice() {
        val deviceId = assertNotNull(member.registry.runtimeFor(realmId)).context.deviceId
        system.knownDevices.revoke(realmId, deviceId)
    }

    private fun Fixture.plantRecord(authority: ByteArray, signature: ByteArray) {
        system.membershipStore.appendRevocation(
            MembershipRegistry.RevocationRecord(realmId, authority, 1L, 9_000L, signature),
        )
    }

    private suspend fun Fixture.assertKeptEverything() {
        assertNull(member.notice(realmId), "nothing ended")
        assertNotNull(member.membership(realmId), "the membership stays")
        assertNotNull(member.authority(realmId), "the member key stays")
        assertTrue(member.registry.isRegistered(realmId), "the realm stays registered")
        assertTrue(member.listing(realmId, SharedFile.ROOT_PARENT).isNotEmpty(), "the listing stays")
        assertContentEquals(payload, member.fileDatabase.readBytes(bytePath)?.get(), "the bytes stay")
    }

    private suspend fun Fixture.reinvite(): String {
        val authorityHex = ((owner.tenshuClient.syncService
            .grantSharedRealmMembership(realmId, memberPersonId, label = "Trip") as TResult.Success).value!!).get()
        member.tenshuClient.syncService.pollPendingGrants()
        member.tenshuClient.syncService.acceptSharedRealmGrant(ownerFingerprint) as TResult.Success
        val memberRowId = sha256(authorityHex.hexToByteArray()).toHexString()
        awaitMemberRow(memberRowId)
        return memberRowId
    }

    private suspend fun Fixture.reinviteWithoutTime() {
        val authorityHex = ((owner.tenshuClient.syncService
            .grantSharedRealmMembership(realmId, memberPersonId, label = "Trip") as TResult.Success).value!!).get()
        member.tenshuClient.syncService.pollPendingGrants()
        member.tenshuClient.syncService.acceptSharedRealmGrant(ownerFingerprint) as TResult.Success
        val id = sha256(authorityHex.hexToByteArray()).toHexString()
        system.syncUntil("the owner never wrote the new row", maxRounds = MAX_ROUNDS) {
            delay(SETTLE_MS)
            owner.tenshuClient.syncService.pollPendingGrants()
            owner.memberRow(realmId, id) != null
        }
    }

    private fun TestClient.outboundQueue(realmId: String) = ArrayDatabaseReference(
        arrayId = DataId.RelationDataId.create(
            context = executionContext.context,
            type = SyncBlock.ID,
            relationId = RealmRegistry.pendingBlocksRelationId(SyncService.Collections.PENDING_BLOCKS, realmId),
        ),
        isEntity = false,
        elementSchemaId = SyncBlock.ID,
    )

    /** A row a member's device saved into the realm: the relay refuses it, so it stays queued. */
    private fun TestClient.queueABlock(realmId: String) {
        executionContext.saveData(
            Entity.create<SharedFile>(
                context = executionContext.context,
                composite = SharedFile.create(
                    context = executionContext.context,
                    realmId = realmId,
                    fileId = "queued-by-member",
                    parentFileId = "nowhere",
                    name = "queued",
                    isFolder = false,
                ),
            ),
        )
    }

    private suspend fun Fixture.awaitMemberRow(id: String) {
        system.syncUntil("the owner never wrote the new row", maxRounds = MAX_ROUNDS) {
            system.syncClock!!.advance(3.minutes)
            delay(SETTLE_MS)
            owner.tenshuClient.syncService.pollPendingGrants()
            owner.memberRow(realmId, id) != null
        }
    }

    /** Content shared after the re-invitation is under the key the member now holds. */
    private suspend fun Fixture.assertReadsNewContent(advanceTime: Boolean = true) {
        val fresh = byteArrayOf(0x71, 0x72, 0x73)
        val files = owner.tenshuClient.fileService.defaultFileSystem
        files.createFolder("/later") as TResult.Success
        files.uploadFile("/later", "new.bin", fresh) as TResult.Success
        files.shareFolderIntoRealm("/later", realmId).let { assertTrue(it is TResult.Success, "share: $it") }

        system.syncUntil("the re-invited member never read new content", maxRounds = MAX_ROUNDS) {
            if (advanceTime) system.syncClock!!.advance(3.minutes)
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

    private fun TestClient.membership(realmId: String): SharedRealmMembership? = executionContext.database.getData(
        DataId.StringDataId.create(executionContext.context, SharedRealmMembership.ID, realmId),
    ) as? SharedRealmMembership

    private fun TestClient.authority(realmId: String): MemberAuthorityKey? = executionContext.database.getData(
        DataId.StringDataId.create(executionContext.context, MemberAuthorityKey.ID, realmId),
    ) as? MemberAuthorityKey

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
        const val ROUNDS_WITHOUT_AN_END = 8
        const val QUIET_HOUR_ROUNDS = 30

        /** The standing check runs beside the tick, so a round gives it a moment to land. */
        const val SETTLE_MS = 15L
    }
}
