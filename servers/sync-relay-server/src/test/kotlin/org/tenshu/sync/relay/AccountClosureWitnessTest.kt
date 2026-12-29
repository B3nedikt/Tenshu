package org.tenshu.sync.relay

import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import org.tenshu.core.common.security.AccountClosureClaims
import org.tenshu.core.common.security.AccountOwnerWitness
import org.tenshu.core.common.security.BouncyCastleEd25519Backend
import org.tenshu.core.common.security.EntitlementTokenClaims
import org.tenshu.core.common.security.encodeAccountClosureToken
import org.tenshu.core.common.security.encodeEntitlementToken
import org.tenshu.sync.relay.auth.KnownDevicesStore
import org.tenshu.sync.relay.auth.RelayEntitlementVerifier.Companion.ENTITLEMENT_HEADER
import org.tenshu.sync.relay.mailbox.AccountWitnessStore
import org.tenshu.sync.relay.mailbox.ContentBlobStore
import org.tenshu.sync.relay.mailbox.MembershipRegistry
import org.tenshu.sync.relay.mailbox.MembershipStore
import org.tenshu.sync.relay.mailbox.RealmStore
import org.tenshu.sync.relay.storage.RelayDatabase
import org.tenshu.sync.relay.storage.SqliteAccountWitnessStore
import org.tenshu.sync.relay.storage.SqliteMembershipStore
import java.io.File
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A closure erases a realm only for an account that realm's own, still-admitted device used (threat
 * model T-CB-15). Commerce takes an account's `ownerId` on the client's word, so a signed record alone
 * proves nothing.
 */
@OptIn(ExperimentalEncodingApi::class)
class AccountClosureWitnessTest {

    private val day = 24L * 60 * 60 * 1000
    private val ed = BouncyCastleEd25519Backend()
    private val issuerSeed = ByteArray(32) { (it + 65).toByte() }
    private val aliceWitness = AccountOwnerWitness.of("account-1", "alice")

    private val store = ContentBlobStore().apply { put("alice", "blob-1", ByteArray(10), nowMs = 0) }
    private val witnesses = AccountWitnessStore()
    private val devices = KnownDevicesStore().apply { register("alice", "alice-phone", ByteArray(32)) }
    private val realms = RealmStore().apply {
        createIfAbsent(RealmStore.RealmRecord("alice", ByteArray(32), 0))
    }
    private val membership = MembershipStore()

    private fun config(released: Set<String> = emptySet(), enforce: Boolean = true) = RelayConfig(
        devMode = true,
        bindHost = "127.0.0.1",
        port = 8080,
        entitlementIssuerPublicKeyB64 = Base64.Default.encode(ed.derivePublicKey(issuerSeed)),
        entitlementEnforce = enforce,
        accountClosureReclaim = true,
        accountClosureGraceMs = 0,
        accountClosureReleasedOwners = released,
    )

    private fun closure(witness: String?, ownerId: String = "alice", closedAtSec: Long = 1_000) =
        AccountClosureClaims(
            ownerId = ownerId,
            closedAtSec = closedAtSec,
            issuedAtSec = closedAtSec,
            expiresAtSec = closedAtSec + 3_600,
            accountWitness = witness,
        )

    private fun reclaim(claims: AccountClosureClaims, cfg: RelayConfig = config()) =
        AccountClosureReclaimer(
            AccountErasure(listOf(store, realms, witnesses)),
            cfg,
            witnesses,
            devices,
            realms,
            membership,
            org.tenshu.core.common.security.BouncyCastleEd25519Backend(),
            org.tenshu.sync.relay.mailbox.CredentialIssuanceStore(),
        ).reclaimIfDue(claims, nowMs = 365 * day)

    private fun assertHeld(outcome: AccountClosureReclaimer.Outcome) {
        assertIs<AccountClosureReclaimer.Outcome.NotWitnessed>(outcome)
        assertEquals(1, store.blobCount("alice"), "nothing was deleted")
    }

    private fun token(ownerId: String?, witness: String?): String {
        val nowSec = System.currentTimeMillis() / 1000
        return encodeEntitlementToken(
            EntitlementTokenClaims(
                ownerId = ownerId,
                tier = "tenshu.drive.free",
                quotaBytes = 1_000,
                issuedAtSec = nowSec - 5,
                expiresAtSec = nowSec + 3_600,
                accountWitness = witness,
            ),
        ) { message -> ed.sign(issuerSeed, message) }
    }

    @Test
    fun `a closure no device of the owner witnessed deletes nothing`() {
        assertHeld(reclaim(closure(aliceWitness)))
    }

    @Test
    fun `a record with no witness deletes nothing`() {
        witnesses.record("alice", aliceWitness, "alice-phone")

        assertHeld(reclaim(closure(witness = null)))
    }

    @Test
    fun `another account's witness for the same owner deletes nothing`() {
        witnesses.record("alice", aliceWitness, "alice-phone")

        assertHeld(reclaim(closure(AccountOwnerWitness.of("account-2", "alice"))))
    }

    @Test
    fun `a witness recorded for another owner does not carry over`() {
        witnesses.record("bob", aliceWitness, "alice-phone")

        assertHeld(reclaim(closure(aliceWitness)))
    }

    /** ⚠⚠ Why the owner is hashed in: an attacker's real account must not vouch for a realm it re-binds to. */
    @Test
    fun `an account witnessed on its own realm cannot close a realm it re-binds to`() {
        witnesses.record("attacker-realm", AccountOwnerWitness.of("attacker-account", "attacker-realm"), "laptop")

        assertHeld(reclaim(closure(AccountOwnerWitness.of("attacker-account", "alice"))))
    }

    /** ⚠⚠ An ex-partner's paired laptop: removing it must withdraw what it vouched for. */
    @Test
    fun `a removed device no longer vouches for a closure`() {
        devices.register("alice", "old-laptop", ByteArray(32))
        witnesses.record("alice", aliceWitness, "old-laptop")

        devices.revoke("alice", "old-laptop")

        assertHeld(reclaim(closure(aliceWitness)))
    }

    @Test
    fun `one admitted device is enough when another was removed`() {
        devices.register("alice", "old-laptop", ByteArray(32))
        witnesses.record("alice", aliceWitness, "old-laptop")
        witnesses.record("alice", aliceWitness, "alice-phone")
        devices.revoke("alice", "old-laptop")

        assertIs<AccountClosureReclaimer.Outcome.Reclaimed>(reclaim(closure(aliceWitness)))
        assertEquals(0, store.blobCount("alice"))
    }

    @Test
    fun `the witnessed account's closure erases the owner and its witness`() {
        witnesses.record("alice", aliceWitness, "alice-phone")

        assertIs<AccountClosureReclaimer.Outcome.Reclaimed>(reclaim(closure(aliceWitness)))

        assertEquals(0, store.blobCount("alice"))
        assertTrue(witnesses.devices("alice", aliceWitness).isEmpty(), "closure leaves no witness row behind")
    }

    /** ⚠⚠ Row phase committed, byte phase died: the witness is gone but the next post must finish. */
    @Test
    fun `an interrupted erasure still finishes on the next post`() {
        realms.eraseOwner("alice")
        assertTrue(realms.isErased("alice"))

        assertIs<AccountClosureReclaimer.Outcome.Reclaimed>(reclaim(closure(aliceWitness)))

        assertEquals(0, store.blobCount("alice"), "the leftover bytes were removed")
    }

    /** ⚠⚠ A member authenticates as the realm, so a member's own account must not close it. */
    @Test
    fun `a realm with a member is never erased by a closure`() {
        membership.recordAdmission("alice", ByteArray(32), "member-phone")
        witnesses.record("alice", aliceWitness, "alice-phone")

        assertHeld(reclaim(closure(aliceWitness)))
    }

    /** ⚠⚠ A revoke racing an admit can wipe a live member's admission row; its revocation remains. */
    @Test
    fun `a realm whose only trace of a member is a revocation is not erased`() {
        membership.appendRevocation(
            MembershipRegistry.RevocationRecord("alice", ByteArray(32), 1, 1, ByteArray(64)),
        )
        witnesses.record("alice", aliceWitness, "alice-phone")

        assertHeld(reclaim(closure(aliceWitness)))
    }

    @Test
    fun `an operator release frees only the named owner`() {
        assertHeld(reclaim(closure(witness = null), config(released = setOf("bob"))))

        assertIs<AccountClosureReclaimer.Outcome.Reclaimed>(
            reclaim(closure(witness = null), config(released = setOf("alice"))),
        )
        assertEquals(0, store.blobCount("alice"))
    }

    @Test
    fun `an operator release cannot free a shared realm`() {
        membership.recordAdmission("alice", ByteArray(32), "member-phone")

        assertHeld(reclaim(closure(witness = null), config(released = setOf("alice"))))
    }

    @Test
    fun `released owners parse from the environment`() {
        val parsed = RelayConfig.fromEnv { name ->
            if (name == "ACCOUNT_CLOSURE_RELEASED_OWNERS") " alice, bob ,," else null
        }

        assertEquals(setOf("alice", "bob"), parsed.accountClosureReleasedOwners)
    }

    @Test
    fun `an owner device presenting its token is the witness`() = testApplication {
        val recorded = AccountWitnessStore()
        application {
            testModule(config(), knownDevices = devices, accountWitnessStore = recorded, ed25519 = ed)
        }

        val response = client.post("/sync/push/probe") {
            header("X-Dev-Owner", "alice")
            header("X-Dev-Device", "alice-phone")
            header(ENTITLEMENT_HEADER, token("alice", aliceWitness))
        }

        assertEquals(HttpStatusCode.NoContent, response.status)
        assertEquals(setOf("alice-phone"), recorded.devices("alice", aliceWitness))
    }

    @Test
    fun `a relay that gates nothing still records the witness`() = testApplication {
        val recorded = AccountWitnessStore()
        application {
            testModule(config(enforce = false), knownDevices = devices, accountWitnessStore = recorded, ed25519 = ed)
        }

        client.post("/sync/push/probe") {
            header("X-Dev-Owner", "alice")
            header("X-Dev-Device", "alice-phone")
            header(ENTITLEMENT_HEADER, token("alice", aliceWitness))
        }

        assertEquals(setOf("alice-phone"), recorded.devices("alice", aliceWitness))
    }

    @Test
    fun `a token bound to another owner is refused and witnesses nothing`() = testApplication {
        val recorded = AccountWitnessStore()
        val bobs = AccountOwnerWitness.of("account-1", "bob")
        application {
            testModule(config(), knownDevices = devices, accountWitnessStore = recorded, ed25519 = ed)
        }

        val response = client.post("/sync/push/probe") {
            header("X-Dev-Owner", "alice")
            header("X-Dev-Device", "alice-phone")
            header(ENTITLEMENT_HEADER, token("bob", bobs))
        }

        assertEquals(HttpStatusCode.Forbidden, response.status)
        assertTrue(recorded.devices("alice", bobs).isEmpty())
    }

    /** The whole member attack through the real routes: its token is accepted, its closure is not. */
    @Test
    fun `a member presenting its own account's token cannot close the shared realm`() = testApplication {
        val blobs = ContentBlobStore().apply { put("realm", "blob-1", ByteArray(10), nowMs = 0) }
        val recorded = AccountWitnessStore()
        val members = MembershipStore().apply { recordAdmission("realm", ByteArray(32), "member-phone") }
        val memberWitness = AccountOwnerWitness.of("member-account", "realm")
        application {
            testModule(
                config(),
                contentBlobStore = blobs,
                membershipStore = members,
                knownDevices = KnownDevicesStore().apply { register("realm", "member-phone", ByteArray(32)) },
                accountWitnessStore = recorded,
                ed25519 = ed,
            )
        }
        client.post("/sync/push/probe") {
            header("X-Dev-Owner", "realm")
            header("X-Dev-Device", "member-phone")
            header(ENTITLEMENT_HEADER, token("realm", memberWitness))
        }
        val nowSec = System.currentTimeMillis() / 1000
        val record = encodeAccountClosureToken(
            closure(memberWitness, ownerId = "realm", closedAtSec = nowSec - 10)
                .copy(issuedAtSec = nowSec - 5, expiresAtSec = nowSec + 3_600),
        ) { message -> ed.sign(issuerSeed, message) }

        val response = client.post("/sync/account/closure") { setBody(record) }

        assertEquals(HttpStatusCode.Accepted, response.status)
        assertEquals(1, blobs.blobCount("realm"))
    }

    @Test
    fun `the route answers 202 for a closure it will not act on`() = testApplication {
        application {
            testModule(config(), contentBlobStore = store, ed25519 = ed)
        }
        val nowSec = System.currentTimeMillis() / 1000
        val record = encodeAccountClosureToken(
            closure(aliceWitness, closedAtSec = nowSec - 10).copy(issuedAtSec = nowSec - 5, expiresAtSec = nowSec + 3_600),
        ) { message -> ed.sign(issuerSeed, message) }

        val response = client.post("/sync/account/closure") { setBody(record) }

        assertEquals(HttpStatusCode.Accepted, response.status)
        assertTrue("not_witnessed" in response.bodyAsText())
        assertEquals(1, store.blobCount("alice"))
    }

    @Test
    fun `durable stores keep witnesses across a restart and see member history`() {
        val file = File.createTempFile("relay-witness-test", ".db")
        try {
            RelayDatabase("jdbc:sqlite:${file.absolutePath}").use { db ->
                SqliteAccountWitnessStore(db).record("alice", aliceWitness, "alice-phone")
                SqliteMembershipStore(db).appendRevocation(
                    MembershipRegistry.RevocationRecord("shared", ByteArray(32), 1, 1, ByteArray(64)),
                )
            }
            RelayDatabase("jdbc:sqlite:${file.absolutePath}").use { db ->
                val restarted = SqliteAccountWitnessStore(db)
                assertEquals(setOf("alice-phone"), restarted.devices("alice", aliceWitness))
                assertTrue(restarted.devices("bob", aliceWitness).isEmpty())
                assertTrue(SqliteMembershipStore(db).hasMemberHistory("shared"))
                assertFalse(SqliteMembershipStore(db).hasMemberHistory("alice"))

                assertEquals(1, restarted.eraseOwner("alice"))

                assertTrue(SqliteAccountWitnessStore(db).devices("alice", aliceWitness).isEmpty())
            }
        } finally {
            file.delete()
            File("${file.absolutePath}-wal").delete()
            File("${file.absolutePath}-shm").delete()
        }
    }
}
