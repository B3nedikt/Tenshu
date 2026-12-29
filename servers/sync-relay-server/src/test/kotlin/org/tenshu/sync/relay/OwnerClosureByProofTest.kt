package org.tenshu.sync.relay

import org.tenshu.core.common.entitlement.RealmAllowanceProof
import org.tenshu.core.common.entitlement.RealmMasterProof
import org.tenshu.core.common.security.AccountClosureClaims
import org.tenshu.core.common.security.AccountClosureScope
import org.tenshu.core.common.security.AccountOwnerWitness
import org.tenshu.core.common.security.BouncyCastleEd25519Backend
import org.tenshu.core.common.security.ownerIdForMasterPublicKey
import org.tenshu.sync.relay.auth.KnownDevicesStore
import org.tenshu.sync.relay.mailbox.AccountWitnessStore
import org.tenshu.sync.relay.mailbox.ContentBlobStore
import org.tenshu.sync.relay.mailbox.CredentialIssuanceStore
import org.tenshu.sync.relay.mailbox.MembershipStore
import org.tenshu.sync.relay.mailbox.RealmStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * SL-7 at the relay (`shared-realm-lifecycle.md` §7.2, §7.4): a shared realm is erased on its owner's closure only on
 * the realm master's proof, and a contested personal closure is held while the realm's own devices use a newer
 * credential, or until its cap.
 *
 * ⚠ Every refusal also asserts the bytes are still there: a decision that answered right while deleting would pass a
 * status-only test.
 */
class OwnerClosureByProofTest {
    private val day = 24L * 60 * 60 * 1000
    private val graceMs = 30 * day
    private val ed = BouncyCastleEd25519Backend()

    private val masterSeed = ByteArray(32) { (it + 1).toByte() }
    private val masterPub = ed.derivePublicKey(masterSeed)
    private val realmId = ownerIdForMasterPublicKey(masterPub)

    private val content = ContentBlobStore().apply {
        put(realmId, "blob-1", ByteArray(10), nowMs = 0)
        put("alice", "blob-1", ByteArray(10), nowMs = 0)
    }
    private val realms = RealmStore().apply {
        createIfAbsent(RealmStore.RealmRecord(realmId, masterPub, 0))
        createIfAbsent(RealmStore.RealmRecord("alice", ByteArray(32), 0))
    }
    private val witnesses = AccountWitnessStore()
    private val devices = KnownDevicesStore().apply { register("alice", "alice-phone", ByteArray(32)) }
    private val membership = MembershipStore().apply {
        // ⚠⚠ The share has a member: before SL-7 that alone kept it for ever.
        recordAdmission(realmId, ByteArray(32) { 9 }, "member-phone")
    }
    private val issuance = CredentialIssuanceStore()
    private val notices = SharedRealmClosureNotices(nowSec = { closedAtSec + 3_000 })

    private val closedAtSec = 1_000_000L
    private val aliceWitness = AccountOwnerWitness.of("account-1", "alice")

    private val reclaimer = AccountClosureReclaimer(
        erasure = AccountErasure(listOf(content, realms, witnesses, membership, issuance)),
        config = RelayConfig(
            devMode = true, bindHost = "127.0.0.1", port = 8080,
            accountClosureReclaim = true, accountClosureGraceMs = graceMs,
        ),
        witnesses = witnesses,
        devices = devices,
        realms = realms,
        membership = membership,
        ed25519 = ed,
        credentialIssuance = issuance,
        notices = notices,
    )

    private fun proof(seed: ByteArray = masterSeed, forRealm: String = realmId, sessionHash: String = "ab".repeat(32)): RealmMasterProof {
        val message = RealmAllowanceProof.messageForSessionHash(forRealm, sessionHash, 268_435_456, 42)
        return RealmMasterProof(ed.derivePublicKey(seed), ed.sign(seed, message), sessionHash, 268_435_456, 42)
    }

    private fun sharedRecord(proof: RealmMasterProof? = proof(), scope: String? = AccountClosureScope.SHARED_REALM) =
        AccountClosureClaims(
            ownerId = realmId, closedAtSec = closedAtSec, issuedAtSec = closedAtSec, expiresAtSec = closedAtSec + 3_600,
            scope = scope, masterProof = proof,
        )

    private fun notice(scope: String = AccountClosureScope.SHARED_REALM_NOTICE) = SharedRealmClosureNotices.Notice(
        "the-notice",
        AccountClosureClaims(realmId, closedAtSec, closedAtSec, closedAtSec + 3_600, scope = scope),
    )

    private fun pastGrace() = closedAtSec * 1_000 + graceMs
    private fun withinGrace() = closedAtSec * 1_000 + graceMs - 1

    private fun assertKept(outcome: AccountClosureReclaimer.Outcome, owner: String = realmId) {
        assertEquals(1, content.blobCount(owner), "nothing was deleted ($outcome)")
    }

    // --- §7.2: a shared realm, on the master proof ---------------------------------------------------------------

    @Test
    fun aSharedRealmWithItsMastersProof_isErasedPastGrace_thoughItHadMembers() {
        val outcome = reclaimer.reclaimIfDue(sharedRecord(), pastGrace(), notice = notice())
        assertIs<AccountClosureReclaimer.Outcome.Reclaimed>(outcome)
        assertEquals(0, content.blobCount(realmId))
        assertEquals(1, content.blobCount("alice"), "only the realm the record names")
    }

    @Test
    fun withinTheGrace_nothingIsErased_andMembersCanBeToldWhen() {
        val outcome = reclaimer.reclaimIfDue(sharedRecord(), withinGrace(), notice = notice())
        assertIs<AccountClosureReclaimer.Outcome.WithinGrace>(outcome)
        assertKept(outcome)
        assertEquals("the-notice", notices.current(realmId)?.token, "kept for standing")
    }

    @Test
    fun aRecordWithNoProof_keepsTheRealm() {
        val outcome = reclaimer.reclaimIfDue(sharedRecord(proof = null), pastGrace(), notice = notice())
        assertIs<AccountClosureReclaimer.Outcome.NoMasterProof>(outcome)
        assertKept(outcome)
        assertNull(notices.current(realmId), "a member is never told of an erasure the relay would not carry out")
    }

    /** ⚠⚠ A stranger can sign with their own key; only the realm's stored key counts. */
    @Test
    fun aStrangersProof_signedByAnotherKey_keepsTheRealm() {
        val outcome = reclaimer.reclaimIfDue(sharedRecord(proof(seed = ByteArray(32) { 7 })), pastGrace())
        assertIs<AccountClosureReclaimer.Outcome.NoMasterProof>(outcome)
        assertKept(outcome)
    }

    @Test
    fun aProofNamingTheStoredKey_butNotSignedByIt_keepsTheRealm() {
        val genuine = proof()
        val forged = RealmMasterProof(masterPub, ByteArray(64) { 1 }, genuine.sessionHash, genuine.requestedBytes, genuine.issuedAtMs)
        val outcome = reclaimer.reclaimIfDue(sharedRecord(forged), pastGrace())
        assertIs<AccountClosureReclaimer.Outcome.NoMasterProof>(outcome)
        assertKept(outcome)
    }

    /** The signed message names the realm: the master's proof for one realm does not erase another. */
    @Test
    fun aProofTheMasterSignedForAnotherRealm_keepsThisOne() {
        val outcome = reclaimer.reclaimIfDue(sharedRecord(proof(forRealm = "some-other-realm")), pastGrace())
        assertIs<AccountClosureReclaimer.Outcome.NoMasterProof>(outcome)
        assertKept(outcome)
    }

    @Test
    fun aProofAlteredAfterSigning_keepsTheRealm() {
        val genuine = proof()
        val altered = RealmMasterProof(masterPub, genuine.signature, genuine.sessionHash, genuine.requestedBytes + 1, genuine.issuedAtMs)
        val outcome = reclaimer.reclaimIfDue(sharedRecord(altered), pastGrace())
        assertIs<AccountClosureReclaimer.Outcome.NoMasterProof>(outcome)
        assertKept(outcome)
    }

    /** ⚠⚠ A personal realm has a master key too, held by whoever holds the recovery phrase. */
    @Test
    fun aRealmAnAccountsTokenWasPresentedFor_isPersonal_andNeverErasedOnAShareProof() {
        witnesses.record(realmId, AccountOwnerWitness.of("account-9", realmId), "owner-phone")
        val outcome = reclaimer.reclaimIfDue(sharedRecord(), pastGrace())
        assertIs<AccountClosureReclaimer.Outcome.NoMasterProof>(outcome)
        assertKept(outcome)
    }

    @Test
    fun aScopeThisRelayDoesNotKnow_keepsTheRealm() {
        val outcome = reclaimer.reclaimIfDue(sharedRecord(scope = "something_new"), pastGrace())
        assertIs<AccountClosureReclaimer.Outcome.NoMasterProof>(outcome)
        assertKept(outcome)
    }

    /** ⚠ A scoped record never falls through to the personal rules, whatever it carries. */
    @Test
    fun aScopedRecord_isNotErasedByTheOperatorRelease() {
        val released = AccountClosureReclaimer(
            erasure = AccountErasure(listOf(content, realms)),
            config = RelayConfig(
                devMode = true, bindHost = "127.0.0.1", port = 8080,
                accountClosureReclaim = true, accountClosureGraceMs = graceMs, accountClosureReleasedOwners = setOf(realmId),
            ),
            witnesses = witnesses, devices = devices, realms = realms, membership = MembershipStore(),
            ed25519 = ed, credentialIssuance = issuance,
        )
        val outcome = released.reclaimIfDue(sharedRecord(scope = "something_new"), pastGrace())
        assertIs<AccountClosureReclaimer.Outcome.NoMasterProof>(outcome)
        assertKept(outcome)
    }

    @Test
    fun anErasedRealm_answersReclaimed_soCommerceCanReleaseIt() {
        realms.eraseOwner(realmId)
        assertIs<AccountClosureReclaimer.Outcome.Reclaimed>(reclaimer.reclaimIfDue(sharedRecord(proof = null), pastGrace()))
    }

    @Test
    fun theNoticeGoesWithTheErasure() {
        reclaimer.reclaimIfDue(sharedRecord(), withinGrace(), notice = notice())
        assertNotNull(notices.current(realmId))
        reclaimer.reclaimIfDue(sharedRecord(), pastGrace(), notice = notice())
        assertNull(notices.current(realmId))
    }

    // --- §7.4: a contested personal closure ------------------------------------------------------------------------

    private fun contested(heldUntilSec: Long) = AccountClosureClaims(
        ownerId = "alice", closedAtSec = closedAtSec, issuedAtSec = closedAtSec, expiresAtSec = closedAtSec + 3_600,
        accountWitness = aliceWitness, heldUntilSec = heldUntilSec,
    )

    private val heldUntilSec = closedAtSec + 60 * 24 * 3_600

    @Test
    fun aContestedClosure_waitsForItsCap_thenErases() {
        witnesses.record("alice", aliceWitness, "alice-phone")
        val beforeCap = reclaimer.reclaimIfDue(contested(heldUntilSec), heldUntilSec * 1_000 - 1)
        assertEquals(AccountClosureReclaimer.Outcome.ContestedHold(heldUntilSec * 1_000), beforeCap)
        assertKept(beforeCap, "alice")

        assertIs<AccountClosureReclaimer.Outcome.Reclaimed>(reclaimer.reclaimIfDue(contested(heldUntilSec), heldUntilSec * 1_000))
        assertEquals(0, content.blobCount("alice"))
    }

    /** ⚠⚠ The returning owner: a credential issued after the closure, presented by the realm's own device. */
    @Test
    fun aContestedClosure_isHeld_pastItsCap_whileANewerCredentialWasPresented() {
        witnesses.record("alice", aliceWitness, "alice-phone")
        issuance.raise("alice", closedAtSec * 1_000 + AccountClosureReclaimer.CONTESTED_CREDENTIAL_MARGIN_MS + 1)
        val outcome = reclaimer.reclaimIfDue(contested(heldUntilSec), heldUntilSec * 1_000 + 365 * day)
        assertEquals(AccountClosureReclaimer.Outcome.ContestedHold(untilMs = null), outcome)
        assertKept(outcome, "alice")
    }

    /**
     * A credential the closed account was issued before it closed proves nothing about an open one, and nor does one
     * minted at the moment of the close (`closed` is in whole seconds): it would hold the erasure for good.
     */
    @Test
    fun aCredentialIssuedBeforeTheClosure_orWithinAMinuteOfIt_doesNotHoldIt() {
        witnesses.record("alice", aliceWitness, "alice-phone")
        issuance.raise("alice", closedAtSec * 1_000 + AccountClosureReclaimer.CONTESTED_CREDENTIAL_MARGIN_MS)
        assertIs<AccountClosureReclaimer.Outcome.Reclaimed>(reclaimer.reclaimIfDue(contested(heldUntilSec), heldUntilSec * 1_000))
    }

    /** The cap only adds a hold: the grace and the witness still stand before it. */
    @Test
    fun aContestedClosure_pastItsCap_stillNeedsItsWitness() {
        val outcome = reclaimer.reclaimIfDue(contested(closedAtSec), pastGrace())
        assertIs<AccountClosureReclaimer.Outcome.NotWitnessed>(outcome)
        assertKept(outcome, "alice")
    }

    /**
     * ⚠⚠ The owner came back on a new account, which then signed in on another realm: nothing is bound here now, so
     * commerce mints the first closure again as an ordinary record, long past its grace. The realm was used since.
     */
    @Test
    fun anUncontestedClosure_isHeldToo_whileANewerCredentialWasPresented() {
        witnesses.record("alice", aliceWitness, "alice-phone")
        issuance.raise("alice", (closedAtSec + 100) * 1_000)
        val record = contested(heldUntilSec).copy(heldUntilSec = null)
        val outcome = reclaimer.reclaimIfDue(record, pastGrace() + 365 * day)
        assertEquals(AccountClosureReclaimer.Outcome.ContestedHold(untilMs = null), outcome)
        assertKept(outcome, "alice")
    }

    /**
     * ⚠⚠ The hold is against the OLD closure only: closing the newer account still erases, after its own full grace.
     * With the newer account's own witness, as `GET /sync/usage` and every write record it (`OwnerClosureRoutingTest`).
     */
    @Test
    fun theNewerAccountsOwnClosure_erases_onceItsOwnGraceIsOver() {
        val newerWitness = AccountOwnerWitness.of("alices-second-account", "alice")
        witnesses.record("alice", aliceWitness, "alice-phone")
        witnesses.record("alice", newerWitness, "alice-phone")
        issuance.raise("alice", (closedAtSec + 100) * 1_000)
        val secondClosedAtSec = closedAtSec + 90 * 24 * 3_600
        val record = contested(heldUntilSec)
            .copy(heldUntilSec = null, closedAtSec = secondClosedAtSec, accountWitness = newerWitness)

        val early = reclaimer.reclaimIfDue(record, secondClosedAtSec * 1_000 + graceMs - 1)
        assertIs<AccountClosureReclaimer.Outcome.WithinGrace>(early)
        assertKept(early, "alice")

        assertIs<AccountClosureReclaimer.Outcome.Reclaimed>(reclaimer.reclaimIfDue(record, secondClosedAtSec * 1_000 + graceMs))
        assertEquals(0, content.blobCount("alice"))
    }

    private fun releasing(owner: String, membership: MembershipStore = MembershipStore()) = AccountClosureReclaimer(
        erasure = AccountErasure(listOf(content, realms)),
        config = RelayConfig(
            devMode = true, bindHost = "127.0.0.1", port = 8080,
            accountClosureReclaim = true, accountClosureGraceMs = graceMs, accountClosureReleasedOwners = setOf(owner),
        ),
        witnesses = witnesses, devices = devices, realms = realms, membership = membership,
        ed25519 = ed, credentialIssuance = issuance,
    )

    /** A hold with no end that no one can lift would keep a closed account's data for ever. */
    @Test
    fun anOperatorsRelease_liftsTheHoldOfANewerCredential() {
        issuance.raise("alice", (closedAtSec + 100) * 1_000)
        val record = contested(heldUntilSec).copy(heldUntilSec = null)

        assertIs<AccountClosureReclaimer.Outcome.WithinGrace>(releasing("alice").reclaimIfDue(record, pastGrace() - 1))
        assertIs<AccountClosureReclaimer.Outcome.Reclaimed>(releasing("alice").reclaimIfDue(record, pastGrace()))
    }

    /** ⚠⚠ While an open account is bound to the realm, the newer credential is that account's: no release erases it. */
    @Test
    fun anOperatorsRelease_neverLiftsTheHold_whileAnOpenAccountIsBound() {
        issuance.raise("alice", (closedAtSec + 100) * 1_000)
        val outcome = releasing("alice").reclaimIfDue(contested(heldUntilSec), heldUntilSec * 1_000 + 365 * day)
        assertEquals(AccountClosureReclaimer.Outcome.ContestedHold(untilMs = null), outcome)
        assertKept(outcome, "alice")
    }

    @Test
    fun anOperatorsRelease_neverErasesARealmWithMembers() {
        issuance.raise("alice", (closedAtSec + 100) * 1_000)
        val members = MembershipStore().apply { recordAdmission("alice", ByteArray(32) { 5 }, "bob-phone") }
        val outcome = releasing("alice", members).reclaimIfDue(contested(heldUntilSec).copy(heldUntilSec = null), pastGrace())
        assertIs<AccountClosureReclaimer.Outcome.NotWitnessed>(outcome)
        assertKept(outcome, "alice")
    }
}
