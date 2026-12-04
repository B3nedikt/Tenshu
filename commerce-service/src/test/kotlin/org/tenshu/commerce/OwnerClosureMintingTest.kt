package org.tenshu.commerce

import kotlinx.coroutines.test.runTest
import org.tenshu.commerce.store.InMemoryCommerceStore
import org.tenshu.commerce.store.Rail
import org.tenshu.commerce.store.RealmAllowanceResult
import org.tenshu.core.common.entitlement.RealmMasterProof
import org.tenshu.core.common.security.AccountClosureClaims
import org.tenshu.core.common.security.AccountClosureScope
import org.tenshu.core.common.security.AccountOwnerWitness
import org.tenshu.core.common.security.BouncyCastleEd25519Backend
import org.tenshu.core.common.security.decodeAccountClosureToken
import org.tenshu.identity.EntitlementSignature
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * SL-7's records (`shared-realm-lifecycle.md` §7.2, §7.4): a shared realm a closed account paid for gets a record with
 * its master proof and no witness, and a contested personal closure gets one only behind the flag.
 */
class OwnerClosureMintingTest {
    private val day = 24L * 60 * 60 * 1000
    private val ed = BouncyCastleEd25519Backend()

    private fun config(contested: Boolean = false) =
        CommerceConfig.fromEnv { if (it == "ACCOUNT_CLOSURE_CONTESTED_MINT") contested.toString() else null }

    private fun minter(store: InMemoryCommerceStore, contested: Boolean = false): AccountClosureMinter {
        val cfg = config(contested)
        return AccountClosureMinter(cfg, IssuerKeypair(cfg.issuerSeed, ed), store)
    }

    private fun decode(token: String, nowMs: Long): AccountClosureClaims =
        decodeAccountClosureToken(token, nowMs / 1000) { _, message, signature ->
            ed.verify(EntitlementSignature.COMMERCE_PUBLIC_KEY, message, signature)
        }

    private val proof = RealmMasterProof(ByteArray(32) { 1 }, ByteArray(64) { 2 }, "ab".repeat(32), 100, 7)

    /** A store with one closed account that paid for [realm], holding [proof]. */
    private fun closedShare(realm: String = "realm-1", erase: Boolean = false): InMemoryCommerceStore {
        val store = InMemoryCommerceStore()
        val account = store.createAccount("owner@example.com", Rail.Free, createdAt = 0).id
        store.bindOwner(account, "personal-1", boundAt = 0)
        store.reserveRealmAllowance(account, realm, 100, 1_000, 1, proof)
        store.closeAccount(account, closedAt = 3 * day)
        if (erase) store.eraseAccount(account, erasedAt = 4 * day)
        return store
    }

    @Test
    fun aClosedAccountsShare_getsARecordWithItsMasterProof_andNoWitness() {
        for (erase in listOf(false, true)) {
            val records = minter(closedShare(erase = erase)).mintAll(nowMs = 10 * day)
            val shared = records.single { it.sharedRealm }
            val claims = decode(shared.token, 10 * day)
            assertEquals("realm-1", claims.ownerId)
            assertEquals(AccountClosureScope.SHARED_REALM, claims.scope)
            assertEquals(proof, claims.masterProof)
            assertEquals(3 * day / 1000, claims.closedAtSec, "the closure's own time, erase=$erase")
            // ⚠⚠ What keeps the realm on a relay without SL-7: there is nothing for it to have witnessed.
            assertNull(claims.accountWitness)
            assertNull(claims.heldUntilSec)
            // ⚠⚠ Short-lived: a reclaim or a reopen stops the minting, and the last record must stop erasing soon after.
            assertEquals(2 * 60 * 60 + AccountClosureMinter.IAT_BACKDATE_SEC, claims.expiresAtSec - claims.issuedAtSec)
            // ⚠⚠ The members' notice: the same closure, no proof, a scope nothing erases on.
            val notice = decode(claims.notice!!, 10 * day)
            assertEquals(AccountClosureScope.SHARED_REALM_NOTICE, notice.scope)
            assertEquals("realm-1", notice.ownerId)
            assertEquals(claims.closedAtSec, notice.closedAtSec)
            assertNull(notice.masterProof)
            assertNull(notice.accountWitness)
        }
    }

    /** An open binding older than the closure holds it for the grace, like any other. */
    @Test
    fun anOpenBindingOlderThanTheClosure_holdsFor30DaysAfterTheClosure() {
        val records = minter(contestedStore(boundAt = 5 * day), contested = true).mintAll(nowMs = 20 * day)
        assertEquals((10 + 30) * day / 1000, decode(records.single().token, 20 * day).heldUntilSec)
    }

    /** ⚠⚠ The sweep mints first; a share reclaimed since must not be posted (the relay would erase it). */
    @Test
    fun aShareReclaimedAfterTheMint_isNotPosted() = runTest {
        val store = closedShare(erase = true)
        val posted = mutableListOf<String>()
        AccountClosureDelivery(
            minter(store),
            stillDue = { record ->
                // The owner takes the share back between the mint and this post.
                store.reserveRealmAllowance(store.createAccount("back@example.com", Rail.Free, 0).id, "realm-1", 100, 1_000, 5, proof)
                !record.sharedRealm || store.isSharedRealmClosureDue(record.ownerId)
            },
        ) { posted += it; AccountClosureDelivery.Reply(200, """{"status":"reclaimed"}""") }.deliverOnce(nowMs = 40 * day)
        assertTrue(posted.none { decode(it, 40 * day).scope == AccountClosureScope.SHARED_REALM }, "the personal record still goes")
        assertEquals(1, posted.size)
    }

    // --- §7.4 -------------------------------------------------------------------------------------------------------

    private fun contestedStore(boundAt: Long): InMemoryCommerceStore {
        val store = InMemoryCommerceStore()
        val closed = store.createAccount("a@example.com", Rail.Free, createdAt = 0).id
        val open = store.createAccount("b@example.com", Rail.Free, createdAt = 0).id
        store.bindOwner(closed, "owner-1", boundAt = 0)
        store.closeAccount(closed, closedAt = 10 * day)
        store.bindOwner(open, "owner-1", boundAt = boundAt)
        return store
    }

    /** ⚠⚠ Off by default: a relay without the contested hold would erase on such a record. */
    @Test
    fun withTheFlagOff_aContestedOwnerGetsNoRecord_asBefore() {
        assertTrue(minter(contestedStore(boundAt = 12 * day)).mintAll(nowMs = 20 * day).isEmpty())
        assertEquals(false, config().accountClosureContestedMint, "the shipped default")
    }

    @Test
    fun withTheFlagOn_aContestedRecord_isHeldFor30DaysAfterTheClosure() {
        val records = minter(contestedStore(boundAt = 12 * day), contested = true).mintAll(nowMs = 20 * day)
        val claims = decode(records.single().token, 20 * day)
        assertEquals("owner-1", claims.ownerId)
        assertEquals((10 + 30) * day / 1000, claims.heldUntilSec)
        assertTrue(claims.contested)
        assertEquals(10 * day / 1000, claims.closedAtSec)
        assertTrue(claims.accountWitness != null, "the ordinary brakes still apply at the relay")
    }

    /** ⚠⚠ Decision 12.13: a stranger opening accounts later cannot push the hold past the closure's own 30 days. */
    @Test
    fun aLaterOpenBinding_neverExtendsTheHold() {
        val records = minter(contestedStore(boundAt = 35 * day), contested = true).mintAll(nowMs = 36 * day)
        assertEquals((10 + 30) * day / 1000, decode(records.single().token, 36 * day).heldUntilSec)
    }

    @Test
    fun anUncontestedClosure_carriesNoHold() {
        val store = InMemoryCommerceStore()
        val closed = store.createAccount("a@example.com", Rail.Free, createdAt = 0).id
        store.bindOwner(closed, "owner-1", boundAt = 0)
        store.closeAccount(closed, closedAt = day)
        val claims = decode(minter(store, contested = true).mintAll(nowMs = 2 * day).single().token, 2 * day)
        assertNull(claims.heldUntilSec)
        assertEquals(AccountOwnerWitness.of(closed, "owner-1"), claims.accountWitness)
    }

    // --- delivery --------------------------------------------------------------------------------------------------

    @Test
    fun aSharedRealmTheRelayReportsReclaimed_isReleased_andNoLongerMinted() = runTest {
        val store = closedShare(erase = true)
        val delivery = AccountClosureDelivery(
            minter(store),
            onSharedRealmErased = { realmId, nowMs -> store.completeRealmRelease(realmId, nowMs) },
        ) { AccountClosureDelivery.Reply(200, """{"blobsDropped":1,"bytesFreed":9,"rowsErased":3,"status":"reclaimed"}""") }

        delivery.deliverOnce(nowMs = 40 * day)

        assertTrue(minter(store).mintAll(nowMs = 41 * day).none { it.sharedRealm })
        assertEquals(RealmAllowanceResult.Released, store.reserveRealmAllowance("x", "realm-1", 1, 1_000, 42 * day, proof))
    }

    /** ⚠⚠ Only a 200 that says it reclaimed: a wrong URL answering 200 must free nothing. */
    @Test
    fun anythingElse_releasesNothing() = runTest {
        for (reply in listOf(AccountClosureDelivery.Reply(200, "ok"), AccountClosureDelivery.Reply(202, """{"status":"within_grace"}"""))) {
            val store = closedShare(erase = true)
            AccountClosureDelivery(
                minter(store),
                onSharedRealmErased = { realmId, nowMs -> store.completeRealmRelease(realmId, nowMs) },
            ) { reply }.deliverOnce(nowMs = 40 * day)
            assertTrue(minter(store).mintAll(nowMs = 41 * day).any { it.sharedRealm }, "after $reply")
        }
    }

    /**
     * ⚠⚠ Codex: a reclaim landing between the re-check and the post was still erased. Against Postgres: while the record
     * is in flight, a reservation of that realm waits; the relay's `200` then releases the realm under the hold (on the
     * holding connection, so its own lock does not deadlock), and the reservation that waited finds it released.
     */
    @Test
    fun aReservationWaitsForAnInFlightPost_andFindsTheRealmReleased() = runTest {
        val jdbc = System.getenv("COMMERCE_TEST_DATABASE_URL")?.takeIf { it.isNotBlank() } ?: return@runTest
        org.tenshu.commerce.store.CommerceDatabase(jdbc).use { db ->
            val store = org.tenshu.commerce.store.PostgresCommerceStore(db)
            val tag = System.nanoTime()
            val realm = "realm-hold-$tag"
            val owner = store.createAccount("hold-$tag@example.com", Rail.Free, createdAt = 0).id
            val returning = store.createAccount("back-$tag@example.com", Rail.Free, createdAt = 0).id
            store.reserveRealmAllowance(owner, realm, 100, 1_000, 1, proof)
            store.eraseAccount(owner, erasedAt = 3 * day)
            val cfg = config()
            val shared = AccountClosureMinter(cfg, IssuerKeypair(cfg.issuerSeed, ed), store)
            var reclaim: java.util.concurrent.CompletableFuture<RealmAllowanceResult>? = null
            AccountClosureDelivery(
                shared,
                onSharedRealmErased = { realmId, nowMs -> store.completeRealmRelease(realmId, nowMs) },
                stillDue = { record -> !record.sharedRealm || store.isSharedRealmClosureDue(record.ownerId) },
                holdingRealm = { realmId, block ->
                    store.holdingRealmAllowance(realmId) { hold -> block { nowMs -> hold.completeRelease(nowMs) } }
                },
            ) { token ->
                if (decode(token, 40 * day).ownerId != realm) return@AccountClosureDelivery AccountClosureDelivery.Reply(202)
                reclaim = java.util.concurrent.CompletableFuture.supplyAsync {
                    store.reserveRealmAllowance(returning, realm, 100, 1_000, 5, proof)
                }
                // A happens-before from Postgres itself: the reservation's backend is queued on an advisory lock.
                java.sql.DriverManager.getConnection(jdbc).use { probe ->
                    // wall-clock: the subject is another transaction blocking; this bound only stops a broken hold hanging.
                    val deadline = System.nanoTime() + 10_000_000_000L
                    while (!reclaim!!.isDone && System.nanoTime() < deadline) {
                        val waiting = probe.createStatement().use { st ->
                            st.executeQuery("SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND NOT granted").use { rs ->
                                rs.next()
                                rs.getInt(1)
                            }
                        }
                        if (waiting > 0) break
                    }
                }
                assertTrue(!reclaim!!.isDone, "the reservation waits for the relay's answer")
                AccountClosureDelivery.Reply(200, """{"status":"reclaimed"}""")
            }.deliverOnce(nowMs = 40 * day)

            assertEquals(RealmAllowanceResult.Released, reclaim!!.get(10, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(store.isRealmReleased(realm))
        }
    }

    @Test
    fun aPersonalRecordAnsweredReclaimed_releasesNoShare() = runTest {
        val store = InMemoryCommerceStore()
        val closed = store.createAccount("a@example.com", Rail.Free, createdAt = 0).id
        store.bindOwner(closed, "owner-1", boundAt = 0)
        store.closeAccount(closed, closedAt = day)
        val released = mutableListOf<String>()
        AccountClosureDelivery(minter(store), onSharedRealmErased = { realmId, _ -> released += realmId }) {
            AccountClosureDelivery.Reply(200, """{"status":"reclaimed"}""")
        }.deliverOnce(nowMs = 40 * day)
        assertTrue(released.isEmpty())
    }
}
