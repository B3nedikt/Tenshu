package org.tenshu.systemtest

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import org.tenshu.contact.CompleteContactHandshake
import org.tenshu.contact.ContactService
import org.tenshu.contact.TenshuIdentity
import org.tenshu.contact.awaitInviteAck
import org.tenshu.contact.client.contactService
import org.tenshu.contact.completeContactHandshake
import org.tenshu.contact.createContactInvite
import org.tenshu.contact.redeemContactInvite
import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.TResult
import org.tenshu.core.TString
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.relation.relationReference
import org.tenshu.core.common.util.InviteLinkPayload
import org.tenshu.core.common.util.sha256
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.identity.Member
import org.tenshu.identity.client.identityService
import org.tenshu.identity.getRealmMembers
import org.tenshu.identity.getRealmInvitations
import org.tenshu.identity.getPendingAcceptances
import org.tenshu.sync.acceptSharedRealmGrant
import org.tenshu.sync.client.syncService
import org.tenshu.sync.createSharedRealm
import org.tenshu.sync.grantSharedRealmMembership
import org.tenshu.sync.pollPendingGrants
import org.tenshu.sync.proxy.RealmRegistryHolder
import org.tenshu.sync.removeSharedRealmMember
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * GR-3 headline proof (`shared-realm-membership-grant.md` §6 phase map, §10): the full
 * cross-user membership grant between **two independent users** over the live dev relay
 * with **real crypto** — the integration-risk concentration the proposal flags.
 *
 *   1. Alice and Bob complete a contact handshake (both hold each other's identity +
 *      the persisted grant seed, GR-3 D8);
 *   2. Alice creates a shared realm and grants Bob membership (mints A26, signs the
 *      capability, wraps Kr to Bob's A13, drops the sealed grant);
 *   3. Bob accepts (picks up + unseals, persists A26 + membership, registers the realm
 *      with a fresh per-realm device key, admits that device, and drops a sealed acceptance back);
 *   4. Alice's poll picks the acceptance up and **she** writes Bob's `Member` row (RO D7);
 *   5. Alice removes Bob (master-signed revocation; the relay purges his device).
 */
@OptIn(ExperimentalStdlibApi::class)
class GrantSharedRealmSystemTest {

    /**
     * PR review (Codex): granting the same contact the same realm twice before they accept leaves two waits on one
     * acceptance address. The acceptance must reach the grant it names, and Bob must end up a member — not stuck
     * "invited" because the older wait picked up and discarded the newer grant's acceptance.
     */
    @Test
    fun aDoubleGrant_beforeAcceptance_stillEndsWithOneMemberAndNoInvitation(): Unit = runBlocking {
        val system = TestSystem.builder().build()
        try {
            val alice = system.client("alice", TestClientRole.RealmHost)
            val bob = system.client("bob", TestClientRole.RealmHost)
            alice.bootstrapAsHost(deviceName = "Alice Laptop")
            bob.bootstrapAsHost(deviceName = "Bob Phone")
            completeHandshake(system, alice, bob)
            val bobFingerprint = alice.identityRows().single().first
            val aliceFingerprint = bob.identityRows().single().first
            val bobPersonId = alice.identityRow(bobFingerprint)!!.stringField(TenshuIdentity.Field.PERSON_ID)!!
            val realmId = ((alice.tenshuClient.syncService.createSharedRealm() as TResult.Success).value as TString).get()

            // The mailbox has one slot, so the second grant replaces the first only if no poll of Bob's lands between
            // them. Holding his grant lock keeps his sync cycle's poll out; the other order is the test below.
            val bobGrantOps = bob.koinApp.koin.get<RealmRegistryHolder>().realmRegistry!!.grantOps
            val secondAuthorityHex = bobGrantOps.withLock {
                alice.tenshuClient.syncService.grantSharedRealmMembership(realmId, bobPersonId, label = "Trip")
                ((alice.tenshuClient.syncService
                    .grantSharedRealmMembership(realmId, bobPersonId, label = "Trip") as TResult.Success).value!!).get()
            }
            assertEquals(2, alice.invitationIds(realmId).size, "both grants wait")

            bob.tenshuClient.syncService.pollPendingGrants()
            bob.tenshuClient.syncService.acceptSharedRealmGrant(aliceFingerprint).let { assertTrue(it is TResult.Success, "$it") }

            val acceptedMemberId = sha256(secondAuthorityHex.hexToByteArray()).toHexString()
            system.advanceUntil(timeout = 25.seconds) {
                alice.tenshuClient.syncService.pollPendingGrants()
                alice.memberRow(realmId, acceptedMemberId) != null
            }
            assertNotNull(alice.memberRow(realmId, acceptedMemberId), "Bob is a member under the grant he accepted")
            assertEquals(emptyList(), alice.invitationIds(realmId), "and no invitation is left waiting")
        } finally {
            system.shutdown()
        }
    }

    /**
     * The other order: Bob's sync cycle picks the first grant up before the second lands. He joins under the first, the
     * second stays in the slot, and when it is picked up it changes nothing: same key, same member authority.
     */
    @Test
    fun aPollBetweenTwoGrants_endsWithOneMemberUnderTheFirstGrant(): Unit = runBlocking {
        val system = TestSystem.builder().build()
        try {
            val alice = system.client("alice", TestClientRole.RealmHost)
            val bob = system.client("bob", TestClientRole.RealmHost)
            alice.bootstrapAsHost(deviceName = "Alice Laptop")
            bob.bootstrapAsHost(deviceName = "Bob Phone")
            completeHandshake(system, alice, bob)
            val bobFingerprint = alice.identityRows().single().first
            val aliceFingerprint = bob.identityRows().single().first
            val bobPersonId = alice.identityRow(bobFingerprint)!!.stringField(TenshuIdentity.Field.PERSON_ID)!!
            val realmId = ((alice.tenshuClient.syncService.createSharedRealm() as TResult.Success).value as TString).get()

            val firstAuthorityHex = ((alice.tenshuClient.syncService
                .grantSharedRealmMembership(realmId, bobPersonId, label = "Trip") as TResult.Success).value!!).get()
            bob.tenshuClient.syncService.pollPendingGrants()
            val secondAuthorityHex = ((alice.tenshuClient.syncService
                .grantSharedRealmMembership(realmId, bobPersonId, label = "Trip") as TResult.Success).value!!).get()
            bob.tenshuClient.syncService.acceptSharedRealmGrant(aliceFingerprint).let { assertTrue(it is TResult.Success, "$it") }

            val memberId = sha256(firstAuthorityHex.hexToByteArray()).toHexString()
            system.advanceUntil(timeout = 25.seconds) {
                alice.tenshuClient.syncService.pollPendingGrants()
                alice.memberRow(realmId, memberId) != null
            }
            assertEquals(emptyList(), alice.invitationIds(realmId), "no invitation is left waiting")

            bob.tenshuClient.syncService.pollPendingGrants()
            val stored = bob.sessionContext.database.getData(
                DataId.StringDataId.create(bob.sessionContext.context, org.tenshu.identity.MemberAuthorityKey.ID, realmId),
            ) as org.tenshu.identity.MemberAuthorityKey
            assertEquals(firstAuthorityHex, stored.publicKey.get().toHexString(), "the leftover grant changed nothing")
            val stillHeld = bob.sessionContext.database.getArrayData(
                bob.sessionContext.relationReference(org.tenshu.identity.IdentityService.Relations.PENDING_GRANTS),
            )?.toList().orEmpty()
            assertEquals(emptyList(), stillHeld, "and it is dropped, so it cannot block this contact's next grant")

            // ⚠⚠ A leftover with no wait left is not revoked: with nothing tying it to Bob, it could be another member
            // whose row this device has not pulled yet (threat model T-GR-11, residual 4).
            alice.tenshuClient.syncService.removeSharedRealmMember(realmId, memberId).let { assertTrue(it is TResult.Success, "$it") }
            val revoked = system.membershipStore.revocations(realmId).map { it.memberAuthorityPublicKey.toHexString() }.toSet()
            assertEquals(setOf(firstAuthorityHex), revoked, "the leftover ${secondAuthorityHex.take(8)} stays")
        } finally {
            system.shutdown()
        }
    }

    /**
     * ⚠⚠ A member invited again holds a second key the owner still waits on. Removing them revokes it too, so a later
     * accept of that grant cannot restore access, whatever the owner devices' clocks said. Another person's
     * invitation stays.
     */
    /** ⚠⚠ Cancelling one of two grants to someone who has not accepted yet cancels the other too. */
    @Test
    fun cancellingADoubleGrant_revokesBothKeys(): Unit = runBlocking {
        val system = TestSystem.builder().build()
        try {
            val alice = system.client("alice", TestClientRole.RealmHost)
            val bob = system.client("bob", TestClientRole.RealmHost)
            alice.bootstrapAsHost(deviceName = "Alice Laptop")
            bob.bootstrapAsHost(deviceName = "Bob Phone")
            completeHandshake(system, alice, bob)
            val bobFingerprint = alice.identityRows().single().first
            val bobPersonId = alice.identityRow(bobFingerprint)!!.stringField(TenshuIdentity.Field.PERSON_ID)!!
            val realmId = ((alice.tenshuClient.syncService.createSharedRealm() as TResult.Success).value as TString).get()
            val bobGrantOps = bob.koinApp.koin.get<RealmRegistryHolder>().realmRegistry!!.grantOps
            val (firstHex, secondHex) = bobGrantOps.withLock {
                ((alice.tenshuClient.syncService
                    .grantSharedRealmMembership(realmId, bobPersonId, label = "Trip") as TResult.Success).value!!).get() to
                    ((alice.tenshuClient.syncService
                        .grantSharedRealmMembership(realmId, bobPersonId, label = "Trip") as TResult.Success).value!!).get()
            }
            assertEquals(2, alice.invitationIds(realmId).size)

            alice.tenshuClient.syncService.removeSharedRealmMember(realmId, sha256(secondHex.hexToByteArray()).toHexString())
                .let { assertTrue(it is TResult.Success, "$it") }

            val revoked = system.membershipStore.revocations(realmId).map { it.memberAuthorityPublicKey.toHexString() }.toSet()
            assertEquals(setOf(firstHex, secondHex), revoked)
        } finally {
            system.shutdown()
        }
    }

    /** ⚠⚠ A refused revocation of the waiting key fails the whole removal, before anything is revoked or rotated. */
    @Test
    fun aRefusedRevocationOfTheWaitingKey_failsTheRemovalCleanly(): Unit = runBlocking {
        val refused = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val system = TestSystem.builder().membershipStore { store ->
            object : org.tenshu.sync.relay.mailbox.MembershipRegistry by store {
                override fun appendRevocation(
                    record: org.tenshu.sync.relay.mailbox.MembershipRegistry.RevocationRecord,
                    maxOnRecord: Int,
                ): Boolean {
                    check(record.memberAuthorityPublicKey.toHexString() != refused.get()) { "store refused" }
                    return store.appendRevocation(record, maxOnRecord)
                }
            }
        }.build()
        try {
            val alice = system.client("alice", TestClientRole.RealmHost)
            val bob = system.client("bob", TestClientRole.RealmHost)
            alice.bootstrapAsHost(deviceName = "Alice Laptop")
            bob.bootstrapAsHost(deviceName = "Bob Phone")
            completeHandshake(system, alice, bob)
            val bobFingerprint = alice.identityRows().single().first
            val bobPersonId = alice.identityRow(bobFingerprint)!!.stringField(TenshuIdentity.Field.PERSON_ID)!!
            val realmId = ((alice.tenshuClient.syncService.createSharedRealm() as TResult.Success).value as TString).get()
            val bobGrantOps = bob.koinApp.koin.get<RealmRegistryHolder>().realmRegistry!!.grantOps
            val (firstHex, secondHex) = bobGrantOps.withLock {
                ((alice.tenshuClient.syncService
                    .grantSharedRealmMembership(realmId, bobPersonId, label = "Trip") as TResult.Success).value!!).get() to
                    ((alice.tenshuClient.syncService
                        .grantSharedRealmMembership(realmId, bobPersonId, label = "Trip") as TResult.Success).value!!).get()
            }
            refused.set(firstHex)

            val first = alice.tenshuClient.syncService.removeSharedRealmMember(realmId, sha256(secondHex.hexToByteArray()).toHexString())

            assertFalse(first is TResult.Success, "the removal must fail")
            assertEquals(emptySet(), system.membershipStore.revocations(realmId).map { it.memberAuthorityPublicKey.toHexString() }.toSet())
            refused.set(null)
            alice.tenshuClient.syncService.removeSharedRealmMember(realmId, sha256(secondHex.hexToByteArray()).toHexString())
                .let { assertTrue(it is TResult.Success, "the retry: $it") }
            assertEquals(
                setOf(firstHex, secondHex),
                system.membershipStore.revocations(realmId).map { it.memberAuthorityPublicKey.toHexString() }.toSet(),
            )
        } finally {
            system.shutdown()
        }
    }

    @Test
    fun removingAMemberInvitedAgain_revokesTheWaitingKey_andKeepsOthersInvitations(): Unit = runBlocking {
        val system = TestSystem.builder().build()
        try {
            val alice = system.client("alice", TestClientRole.RealmHost)
            val bob = system.client("bob", TestClientRole.RealmHost)
            val carol = system.client("carol", TestClientRole.RealmHost)
            alice.bootstrapAsHost(deviceName = "Alice Laptop")
            bob.bootstrapAsHost(deviceName = "Bob Phone")
            carol.bootstrapAsHost(deviceName = "Carol Phone")
            completeHandshake(system, alice, bob)
            val bobFingerprint = alice.identityRows().single().first
            completeHandshake(system, alice, carol)
            val carolFingerprint = alice.identityRows().map { it.first }.single { it != bobFingerprint }
            val aliceFingerprint = bob.identityRows().single().first
            val bobPersonId = alice.identityRow(bobFingerprint)!!.stringField(TenshuIdentity.Field.PERSON_ID)!!
            val carolPersonId = alice.identityRow(carolFingerprint)!!.stringField(TenshuIdentity.Field.PERSON_ID)!!
            val realmId = ((alice.tenshuClient.syncService.createSharedRealm() as TResult.Success).value as TString).get()

            val firstAuthorityHex = ((alice.tenshuClient.syncService
                .grantSharedRealmMembership(realmId, bobPersonId, label = "Trip") as TResult.Success).value!!).get()
            bob.tenshuClient.syncService.pollPendingGrants()
            bob.tenshuClient.syncService.acceptSharedRealmGrant(aliceFingerprint).let { assertTrue(it is TResult.Success, "$it") }
            val memberId = sha256(firstAuthorityHex.hexToByteArray()).toHexString()
            system.advanceUntil(timeout = 25.seconds) {
                alice.tenshuClient.syncService.pollPendingGrants()
                alice.memberRow(realmId, memberId) != null
            }
            val againHex = ((alice.tenshuClient.syncService
                .grantSharedRealmMembership(realmId, bobPersonId, label = "Trip") as TResult.Success).value!!).get()
            val carolHex = ((alice.tenshuClient.syncService
                .grantSharedRealmMembership(realmId, carolPersonId, label = "Trip") as TResult.Success).value!!).get()
            assertEquals(2, alice.invitationIds(realmId).size)

            alice.tenshuClient.syncService.removeSharedRealmMember(realmId, memberId).let { assertTrue(it is TResult.Success, "$it") }

            val revoked = system.membershipStore.revocations(realmId).map { it.memberAuthorityPublicKey.toHexString() }.toSet()
            assertEquals(setOf(firstAuthorityHex, againHex), revoked, "Bob's waiting key is revoked, Carol's is not")
            assertEquals(listOf(sha256(carolHex.hexToByteArray()).toHexString()), alice.invitationIds(realmId))
        } finally {
            system.shutdown()
        }
    }

    /**
     * `ENTITLEMENT_ENFORCE` gates the acceptance drop (maintainer decision 2026-11-12: kept, no exemption). A
     * member with no account accepts; the relay refuses the drop (`402`); the acceptance stays queued, marked
     * `needsAccount` so the app can say "create a free account" — never dropped, never silent. Once the member
     * holds an entitlement, the next poll delivers it, and the owner writes their row.
     */
    @Test
    fun anAcceptanceRefusedForWantOfAnAccount_staysQueued_andGoesThroughOnceThereIsOne(): Unit = runBlocking {
        val enforcing = org.tenshu.sync.relay.RelayConfig(
            devMode = false,
            bindHost = "127.0.0.1",
            port = 0,
            entitlementIssuerPublicKeyB64 = kotlin.io.encoding.Base64.Default.encode(org.tenshu.identity.EntitlementSignature.DEV_PUBLIC_KEY),
            entitlementEnforce = true,
        )
        val system = TestSystem.builder().relayConfig(enforcing).build()
        try {
            val alice = system.client("alice", TestClientRole.RealmHost)
            val bob = system.client("bob", TestClientRole.RealmHost)
            alice.bootstrapAsHost(deviceName = "Alice Laptop")
            bob.bootstrapAsHost(deviceName = "Bob Phone")
            alice.seedDevEntitlement() // the owner has an account; Bob, not yet
            completeHandshake(system, alice, bob)
            val bobFingerprint = alice.identityRows().single().first
            val aliceFingerprint = bob.identityRows().single().first
            val bobPersonId = alice.identityRow(bobFingerprint)!!.stringField(TenshuIdentity.Field.PERSON_ID)!!
            val realmId = ((alice.tenshuClient.syncService.createSharedRealm() as TResult.Success).value as TString).get()
            val authorityHex = ((alice.tenshuClient.syncService
                .grantSharedRealmMembership(realmId, bobPersonId, label = "Trip") as TResult.Success).value!!).get()
            val bobMemberId = sha256(authorityHex.hexToByteArray()).toHexString()

            bob.tenshuClient.syncService.pollPendingGrants()
            bob.tenshuClient.syncService.acceptSharedRealmGrant(aliceFingerprint).let { assertTrue(it is TResult.Success, "$it") }
            val queued = bob.pendingAcceptances()
            assertEquals(listOf(realmId to true), queued, "refused for want of an account: kept, and marked so")

            alice.tenshuClient.syncService.pollPendingGrants()
            assertEquals(listOf(bobMemberId), alice.invitationIds(realmId), "the owner still waits for Bob")

            bob.seedDevEntitlement() // Bob creates an account
            system.advanceUntil(timeout = 25.seconds) {
                bob.tenshuClient.syncService.pollPendingGrants() // the queued acceptance is retried
                bob.pendingAcceptances().isEmpty()
            }
            system.advanceUntil(timeout = 25.seconds) {
                alice.tenshuClient.syncService.pollPendingGrants()
                alice.memberRow(realmId, bobMemberId) != null
            }
            assertEquals(emptyList(), alice.invitationIds(realmId), "and is no longer invited")
        } finally {
            system.shutdown()
        }
    }

    /**
     * A member whose device has no account at all: its personal realm never reached the relay, so the relay refuses
     * the acceptance drop `401` (it knows no such device), not `402`. That is the same want of an account
     * (`drive-shared-placements.md` §17.3 (1)): the acceptance stays queued and is marked so, and it goes through once
     * the member has an account and the device registers.
     */
    @Test
    fun anAcceptanceFromADeviceNeverOnTheRelay_isMarkedNeedingAnAccount_andGoesThroughOnceThereIsOne(): Unit = runBlocking {
        val system = TestSystem.builder().build()
        try {
            val bobHasAccount = java.util.concurrent.atomic.AtomicBoolean(false)
            val alice = system.client("alice", TestClientRole.RealmHost)
            val bob = system.client(
                "bob", TestClientRole.RealmHost,
                storageGate = org.tenshu.sync.common.SyncGate { bobHasAccount.get() },
            )
            alice.bootstrapAsHost(deviceName = "Alice Laptop")
            // A first launch with no account: the realm is local only, and nothing registers it on the relay.
            bob.syncManager.initialize(org.tenshu.core.common.util.Bip39.generateMnemonic())
            assertFalse(bob.syncManager.realmRelayRegistered)
            completeHandshake(system, alice, bob)
            val bobFingerprint = alice.identityRows().single().first
            val aliceFingerprint = bob.identityRows().single().first
            val bobPersonId = alice.identityRow(bobFingerprint)!!.stringField(TenshuIdentity.Field.PERSON_ID)!!
            val realmId = ((alice.tenshuClient.syncService.createSharedRealm() as TResult.Success).value as TString).get()
            val authorityHex = ((alice.tenshuClient.syncService
                .grantSharedRealmMembership(realmId, bobPersonId, label = "Trip") as TResult.Success).value!!).get()
            val bobMemberId = sha256(authorityHex.hexToByteArray()).toHexString()

            bob.tenshuClient.syncService.pollPendingGrants()
            bob.tenshuClient.syncService.acceptSharedRealmGrant(aliceFingerprint).let { assertTrue(it is TResult.Success, "$it") }
            assertEquals(listOf(realmId to true), bob.pendingAcceptances(), "refused 401 with no account: kept, and marked so")

            bobHasAccount.set(true) // Bob creates an account; the scheduler registers the realm on its next tick
            system.advanceUntil(timeout = 25.seconds) {
                bob.tenshuClient.syncService.pollPendingGrants()
                bob.pendingAcceptances().isEmpty()
            }
            system.advanceUntil(timeout = 25.seconds) {
                alice.tenshuClient.syncService.pollPendingGrants()
                alice.memberRow(realmId, bobMemberId) != null
            }
        } finally {
            system.shutdown()
        }
    }

    @Test
    fun grantAcceptSyncRemove_overLiveRelay_withRealCrypto(): Unit = runBlocking {
        val system = TestSystem.builder().build()
        try {
            val alice = system.client("alice", TestClientRole.RealmHost)
            val bob = system.client("bob", TestClientRole.RealmHost)
            alice.bootstrapAsHost(deviceName = "Alice Laptop")
            bob.bootstrapAsHost(deviceName = "Bob Phone")

            // 1. Complete a contact handshake so both sides persist the grant seed.
            completeHandshake(system, alice, bob)
            val bobFingerprint = alice.identityRows().single().first
            val aliceFingerprint = bob.identityRows().single().first
            val bobPersonId = alice.identityRow(bobFingerprint)!!
                .stringField(TenshuIdentity.Field.PERSON_ID)!!

            // 2. Alice creates a shared realm + grants Bob.
            val createResult = alice.tenshuClient.syncService.createSharedRealm()
            val realmId = ((createResult as TResult.Success).value as TString).get()

            val grantResult = alice.tenshuClient.syncService
                .grantSharedRealmMembership(realmId, bobPersonId, label = "Holiday photos")
            val authorityPublicKeyHex = ((grantResult as TResult.Success).value!!).get()
            assertTrue(authorityPublicKeyHex.isNotEmpty(), "grant returns the minted A26 public key")
            // The "invited" state (RO D7): until Bob accepts, the owner lists him as an invitation.
            val invitedMemberId = sha256(authorityPublicKeyHex.hexToByteArray()).toHexString()
            assertEquals(listOf(invitedMemberId), alice.invitationIds(realmId), "Bob is invited, not yet a member")

            // 3. Bob polls (GR-6) — the inbound poll discovers + quarantines the grant
            // as a PendingGrant before he accepts it (D4 explicit-accept).
            val pollResult = bob.tenshuClient.syncService.pollPendingGrants()
            val pending = ((pollResult as TResult.Success).value!!).toList()
            assertEquals(1, pending.size, "poll discovers Alice's pending grant")

            // 3b. Bob accepts — consumes the stored PendingGrant (no second mailbox pickup).
            val acceptResult = bob.tenshuClient.syncService.acceptSharedRealmGrant(aliceFingerprint)
            assertEquals(realmId, ((acceptResult as TResult.Success).value!!).get(), "Bob joins the granted realm")

            // 4. RO D7: Alice's poll picks up Bob's acceptance, and she writes his Member row.
            val bobMemberId = sha256(authorityPublicKeyHex.hexToByteArray()).toHexString()
            system.advanceUntil(timeout = 25.seconds) {
                alice.tenshuClient.syncService.pollPendingGrants()
                alice.memberRow(realmId, bobMemberId) != null
            }
            assertNotNull(alice.memberRow(realmId, bobMemberId), "the owner wrote Bob's Member record from his acceptance")
            assertEquals(emptyList(), alice.invitationIds(realmId), "once accepted, Bob is no longer an invitation")
            assertEquals(
                Member.Role.MEMBER,
                alice.memberRow(realmId, bobMemberId)!!.stringField(Member.Fields.ROLE),
            )

            // 4b. getRealmMembers returns the roster: the owner (self-backfilled) + Bob.
            val rosterResult = alice.tenshuClient.identityService.getRealmMembers(realmId)
            val roster = ((rosterResult as TResult.Success).value!!).toList()
            val rosterIds = roster.map { (it as Member).memberId.get() }.toSet()
            assertTrue(bobMemberId in rosterIds, "getRealmMembers includes the new member")
            assertEquals(2, roster.size, "roster = owner + Bob")

            // 5. GR-6 durable owner custody: drop Alice's in-memory realm runtime to
            // simulate a fresh session (the master key is no longer in RAM), then remove
            // Bob by his memberId. removeMember must rehydrate the realm master from the
            // persisted OwnedRealmMaster row and resolve the A26 pub from the
            // GrantedMembership roster — the same-session-only limit GR-6 closes.
            alice.koinApp.koin.get<RealmRegistryHolder>().realmRegistry?.unregister(realmId)
            val removeResult = alice.tenshuClient.syncService
                .removeSharedRealmMember(realmId, bobMemberId)
            assertTrue(
                removeResult is TResult.Success,
                "removal rehydrates the master key cross-session + posts a master-signed revocation",
            )
        } finally {
            system.shutdown()
        }
    }

    /** Drive the CI handshake to completion (mirrors ContactHandshakeSystemTest steps 1–5). */
    private suspend fun completeHandshake(system: TestSystem, alice: TestClient, bob: TestClient) {
        val createResult = alice.tenshuClient.contactService.createContactInvite()
        val link = ((createResult as TResult.Success).value as TString).get()
        val inviteId = InviteLinkPayload.parse(link).inviteIdHex

        bob.tenshuClient.contactService.redeemContactInvite(link, selfAssertedName = "Bob")
        system.advanceUntil(timeout = 20.seconds) {
            alice.inviteStatus(inviteId) == org.tenshu.contact.ContactInvite.Status.REDEEMED
        }
        alice.tenshuClient.contactService.completeContactHandshake(
            inviteId = inviteId,
            decision = CompleteContactHandshake.Decision.ACCEPT,
            shownFingerprint = alice.inviteClaim(inviteId).orEmpty(),
            newPersonName = "Bob",
            selfAssertedName = "Alice",
        )
        bob.tenshuClient.contactService.awaitInviteAck(inviteId).await()
        system.advanceUntil(timeout = 10.seconds) { bob.identityRows().isNotEmpty() }
    }

    private fun TestClient.memberRow(realmId: String, memberId: String): Data? =
        sessionContext.database.getData(
            DataId.StringDataId.create(
                context = sessionContext.context,
                type = Member.ID,
                keyValue = Member.compositeKey(realmId, memberId),
            ),
        )

    private fun TestClient.inviteStatus(inviteId: String): String? =
        readRelation(ContactService.Relations.CONTACT_INVITES, org.tenshu.contact.ContactInvite.ID)
            .firstOrNull { it.stringField(org.tenshu.contact.ContactInvite.Field.INVITE_ID) == inviteId }
            ?.stringField(org.tenshu.contact.ContactInvite.Field.STATUS)

    /** The raw claimed fingerprint a completion prompt would display (contact-service v2). */
    private fun TestClient.inviteClaim(inviteId: String): String? =
        readRelation(ContactService.Relations.CONTACT_INVITES, org.tenshu.contact.ContactInvite.ID)
            .firstOrNull { it.stringField(org.tenshu.contact.ContactInvite.Field.INVITE_ID) == inviteId }
            ?.stringField(org.tenshu.contact.ContactInvite.Field.CLAIMED_FINGERPRINT)

    private fun TestClient.identityRow(fingerprint: String): Data? =
        readRelation(ContactService.Relations.TENSHU_IDENTITIES, TenshuIdentity.ID)
            .firstOrNull { it.stringField(TenshuIdentity.Field.FINGERPRINT) == fingerprint }

    /** `(fingerprint, selfAssertedName)` pairs. */
    private fun TestClient.identityRows(): List<Pair<String, String>> =
        readRelation(ContactService.Relations.TENSHU_IDENTITIES, TenshuIdentity.ID)
            .mapNotNull { data ->
                val fp = data.stringField(TenshuIdentity.Field.FINGERPRINT) ?: return@mapNotNull null
                fp to (data.stringField(TenshuIdentity.Field.SELF_ASSERTED_NAME) ?: "")
            }

    private fun TestClient.readRelation(relationId: String, schemaId: String): List<Data> {
        val ref = ArrayDatabaseReference(
            arrayId = DataId.RelationDataId.create(
                context = sessionContext.context,
                type = TList.ID,
                relationId = relationId,
            ),
            isEntity = false,
            elementSchemaId = schemaId,
        )
        return sessionContext.database.getArrayData(ref)?.toList() ?: emptyList()
    }

    private fun Data.stringField(fieldId: String): String? = when (this) {
        is Entity<*> -> runCatching { getFieldValue<TString>(fieldId).get() }.getOrNull()
        is Composite -> runCatching { getField<TString>(fieldId).get() }.getOrNull()
        else -> null
    }

    private suspend fun TestClient.invitationIds(realmId: String): List<String> =
        (tenshuClient.identityService.getRealmInvitations(realmId) as TResult.Success).value!!.toList().map { it.memberId.get() }

    private suspend fun TestClient.pendingAcceptances(): List<Pair<String, Boolean>> =
        (tenshuClient.identityService.getPendingAcceptances() as TResult.Success).value!!.toList()
            .map { it.realmId.get() to it.needsAccount.get() }

    /** This client's own signed dev-issuer `Entitlement` — what the relay accepts as an account (free tier). */
    private fun TestClient.seedDevEntitlement() {
        val ownerId = syncManager.currentOwnerId!!
        val now = System.currentTimeMillis()
        val unsigned = org.tenshu.identity.EntitlementSignature.SignedEntitlement(
            ownerId = ownerId,
            publisherId = org.tenshu.identity.EntitlementSignature.DEV_PUBLISHER_ID,
            productId = "tenshu.drive.free",
            validFrom = now - 60_000,
            validUntil = now + 3_600_000,
            signature = ByteArray(0),
        )
        val signature = org.tenshu.core.common.security.BouncyCastleEd25519Backend()
            .sign(org.tenshu.identity.EntitlementSignature.DEV_SEED, unsigned.message())
        sessionContext.saveData(
            org.tenshu.identity.Entitlement.create(
                context = sessionContext.context,
                ownerId = unsigned.ownerId,
                publisherId = unsigned.publisherId,
                productId = unsigned.productId,
                validFrom = unsigned.validFrom,
                validUntil = unsigned.validUntil,
                publisherSignature = signature,
            ),
        )
    }
}
