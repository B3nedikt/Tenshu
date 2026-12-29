package org.tenshu.commerce.store

import java.sql.DriverManager
import org.tenshu.core.common.entitlement.RealmMasterProof
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * SL-7's store half (`shared-realm-lifecycle.md` §7.2, §7.4), one contract for both backends: the proof kept on a
 * `realm_allowance` row, the move to `realm_closure_due` at a self-service deletion, what the closure sweep lists, and
 * the contested closures.
 *
 * ⚠ The Postgres half runs only with `COMMERCE_TEST_DATABASE_URL` set; without it those tests return at once and pass.
 */
class OwnerClosureStoreTest {
    private val url: String? = System.getenv("COMMERCE_TEST_DATABASE_URL")?.takeIf { it.isNotBlank() }

    private fun both(block: (CommerceStore) -> Unit) {
        block(InMemoryCommerceStore())
        val jdbc = url ?: return
        CommerceDatabase(jdbc).use { db -> block(PostgresCommerceStore(db)) }
    }

    private fun unique(prefix: String) = "$prefix-${System.nanoTime()}"

    private fun CommerceStore.newAccount(): String =
        createAccount("${unique("closure")}@example.com", Rail.Free, createdAt = 1_000L).id

    private fun proof(tag: Int = 1) = RealmMasterProof(
        masterPublicKey = ByteArray(32) { tag.toByte() },
        signature = ByteArray(64) { (tag + 1).toByte() },
        sessionHash = "ab".repeat(32),
        requestedBytes = 100,
        issuedAtMs = 77,
    )

    private fun CommerceStore.closureOf(realmId: String): SharedRealmClosure? = sharedRealmClosures().singleOrNull { it.realmId == realmId }

    @Test
    fun anOperatorsClose_listsTheShare_withItsProof_andAReopenEndsIt() = both { store ->
        val owner = store.newAccount()
        val realm = unique("realm")
        assertIs<RealmAllowanceResult.Granted>(store.reserveRealmAllowance(owner, realm, 100, 1_000, 1, proof()))
        assertNull(store.closureOf(realm), "an open account's share is not closing")

        store.closeAccount(owner, closedAt = 5_000)
        assertEquals(SharedRealmClosure(realm, 5_000, proof()), store.closureOf(realm))

        store.reopenAccount(owner)
        assertNull(store.closureOf(realm), "a reopen simply ends it")
    }

    /**
     * ⚠⚠ What the stranger-binding guard reads (`shared-realm-lifecycle.md` §10.1): a realm is a known share while any of
     * its three rows exists (allowance, closure due, released), and never before its first granted reservation.
     */
    @Test
    fun aRealmIsAKnownShare_fromItsFirstReservation_throughItsClosure_andItsRelease() = both { store ->
        val owner = store.newAccount()
        val realm = unique("realm")
        val never = unique("realm")
        assertTrue(!store.isKnownShare(realm), "nothing reserved yet")
        assertIs<RealmAllowanceResult.LimitReached>(store.reserveRealmAllowance(owner, realm, 2_000, 1_000, 1, proof()))
        assertTrue(!store.isKnownShare(realm), "a refused first request claims nothing")

        store.reserveRealmAllowance(owner, realm, 100, 1_000, 2, proof())
        assertTrue(store.isKnownShare(realm), "an allowance row")
        store.eraseAccount(owner, erasedAt = 9_000)
        assertEquals(realm, store.closureOf(realm)?.realmId)
        assertTrue(store.isKnownShare(realm), "a due row, with no allowance row left")
        store.completeRealmRelease(realm, releasedAt = 10_000)
        assertTrue(store.isKnownShare(realm), "a released realm")
        assertTrue(!store.isKnownShare(never))
    }

    /** ⚠⚠ The move: deleting the row, as before SL-7, would keep the realm for ever and lose it before the grace ends. */
    @Test
    fun aSelfServiceDeletion_movesTheShareToTheDueTable_keepingItsClosureTime() = both { store ->
        val owner = store.newAccount()
        val realm = unique("realm")
        store.reserveRealmAllowance(owner, realm, 100, 1_000, 1, proof())
        store.closeAccount(owner, closedAt = 4_000)

        assertTrue(store.eraseAccount(owner, erasedAt = 9_000))

        assertEquals(
            SharedRealmClosure(realm, ErasedAccounts.DAY_MS, proof()), store.closureOf(realm),
            "the earlier closure's time, rounded up to the day",
        )
        assertEquals(0, store.totalRealmAllowanceBytes(owner), "the A30 link is gone")
    }

    /**
     * SL-8's D14: a dev stack that shortens the grace rounds the due row's closure time to less than a day, so its run sees
     * the erasure the same day. Both stores, the same rule.
     */
    @Test
    fun aDevRounding_roundsTheDueRowsClosureTimeToIt() {
        val minute = 60_000L
        val stores = buildList<CommerceStore> {
            add(InMemoryCommerceStore(dueRoundingMs = minute))
            url?.let { add(PostgresCommerceStore(CommerceDatabase(it), dueRoundingMs = minute)) }
        }
        for (store in stores) {
            val owner = store.newAccount()
            val realm = unique("realm")
            store.reserveRealmAllowance(owner, realm, 100, 1_000, 1, proof())
            store.closeAccount(owner, closedAt = 4 * minute + 1)
            store.eraseAccount(owner, erasedAt = 9 * minute)
            assertEquals(5 * minute, store.closureOf(realm)?.closedAt, "${store::class.simpleName}: rounded up to the minute")
        }
    }

    /** ⚠⚠ What survives names no account: the due table has no column that could. */
    @Test
    fun theDueTableHoldsNoAccountId() {
        val jdbc = url ?: return
        CommerceDatabase(jdbc).use { }
        DriverManager.getConnection(jdbc).use { conn ->
            val columns = conn.createStatement().use { st ->
                st.executeQuery(
                    "SELECT column_name FROM information_schema.columns WHERE table_name = 'realm_closure_due'",
                ).use { rs -> buildSet { while (rs.next()) add(rs.getString(1)) } }
            }
            assertEquals(
                setOf(
                    "realm_id", "master_public_key", "proof_signature", "proof_session_hash", "proof_bytes",
                    "proof_issued_at", "closed_at",
                ),
                columns,
            )
        }
    }

    @Test
    fun aShareWithNoStoredProof_isKept_byEitherClose() = both { store ->
        val operatorClosed = store.newAccount()
        val deleted = store.newAccount()
        val realmA = unique("realm")
        val realmB = unique("realm")
        store.reserveRealmAllowance(operatorClosed, realmA, 100, 1_000, 1)
        store.reserveRealmAllowance(deleted, realmB, 100, 1_000, 1)

        store.closeAccount(operatorClosed, closedAt = 5_000)
        store.eraseAccount(deleted, erasedAt = 5_000)

        assertNull(store.closureOf(realmA))
        assertNull(store.closureOf(realmB))
    }

    @Test
    fun aRowGainsItsProofAtItsNextRenewal_andARenewalWithoutOneKeepsIt() = both { store ->
        val owner = store.newAccount()
        val realm = unique("realm")
        store.reserveRealmAllowance(owner, realm, 100, 1_000, 1)
        store.reserveRealmAllowance(owner, realm, 100, 1_000, 2, proof(tag = 3))
        store.reserveRealmAllowance(owner, realm, 100, 1_000, 3)
        store.closeAccount(owner, closedAt = 6_000)
        assertEquals(proof(tag = 3), store.closureOf(realm)?.proof)
    }

    /** ⭐ The owner's way back: proving the master key during the grace clears the due row. */
    @Test
    fun aReservationDuringTheGrace_clearsTheDueRow_andTheShareCarriesOn() = both { store ->
        val owner = store.newAccount()
        val returning = store.newAccount()
        val realm = unique("realm")
        store.reserveRealmAllowance(owner, realm, 100, 1_000, 1, proof())
        store.eraseAccount(owner, erasedAt = 5_000)

        assertIs<RealmAllowanceResult.Granted>(store.reserveRealmAllowance(returning, realm, 100, 1_000, 6, proof(tag = 2)))

        assertNull(store.closureOf(realm))
        assertEquals(100, store.totalRealmAllowanceBytes(returning))
    }

    /** ⚠ Only a granted one: a total that cannot hold the share leaves the erasure due. */
    @Test
    fun aRefusedReservation_leavesTheErasureDue() = both { store ->
        val owner = store.newAccount()
        val returning = store.newAccount()
        val realm = unique("realm")
        store.reserveRealmAllowance(owner, realm, 500, 1_000, 1, proof())
        store.eraseAccount(owner, erasedAt = 5_000)

        assertEquals(RealmAllowanceResult.LimitReached, store.reserveRealmAllowance(returning, realm, 500, 100, 6, proof(tag = 2)))

        assertEquals(ErasedAccounts.DAY_MS, store.closureOf(realm)?.closedAt)
    }

    @Test
    fun aReleasedRealm_isNoLongerListed_andCanNeverReserveAgain() = both { store ->
        val owner = store.newAccount()
        val realm = unique("realm")
        store.reserveRealmAllowance(owner, realm, 100, 1_000, 1, proof())
        store.eraseAccount(owner, erasedAt = 5_000)

        store.completeRealmRelease(realm, releasedAt = 9_000)

        assertNull(store.closureOf(realm))
        assertEquals(RealmAllowanceResult.Released, store.reserveRealmAllowance(store.newAccount(), realm, 1, 1_000, 10, proof()))
    }

    /** ⚠ To the millisecond, the due row's time would join it back to the pseudonymous account row. */
    @Test
    fun theDueRowsTime_isRoundedUpToTheDay() = both { store ->
        val owner = store.newAccount()
        val realm = unique("realm")
        store.reserveRealmAllowance(owner, realm, 100, 1_000, 1, proof())
        store.closeAccount(owner, closedAt = 3 * ErasedAccounts.DAY_MS + 1)
        store.eraseAccount(owner, erasedAt = 5 * ErasedAccounts.DAY_MS)
        assertEquals(4 * ErasedAccounts.DAY_MS, store.closureOf(realm)?.closedAt)
        assertEquals(3 * ErasedAccounts.DAY_MS, ErasedAccounts.dueClosedAt(3 * ErasedAccounts.DAY_MS), "a day boundary stays")
    }

    /**
     * ⚠⚠ A due row beside a live allowance row is stale (a reclaim under an image that did not clear it, or the race the
     * erasure's lock closes): the allowance decides, and the due row goes, or the sweep would erase a reclaimed share.
     */
    @Test
    fun aDueRowBesideALiveAllowance_isNotListed_andGoes() {
        val jdbc = url ?: return
        CommerceDatabase(jdbc).use { db ->
            val store = PostgresCommerceStore(db)
            val owner = store.newAccount()
            val reclaimer = store.newAccount()
            val realm = unique("realm")
            store.reserveRealmAllowance(owner, realm, 100, 1_000, 1, proof())
            store.eraseAccount(owner, erasedAt = 5_000)
            // What an SL-6 image's reservation leaves: a live row, and the due row untouched.
            DriverManager.getConnection(jdbc).use { conn ->
                conn.prepareStatement(
                    "INSERT INTO realm_allowance (realm_id, account_id, bytes, updated_at) VALUES (?, ?, 100, 6)",
                ).use { ps -> ps.setString(1, realm); ps.setString(2, reclaimer); ps.executeUpdate() }
            }

            assertNull(store.closureOf(realm))
            assertEquals(false, store.isSharedRealmClosureDue(realm))
            DriverManager.getConnection(jdbc).use { conn ->
                conn.prepareStatement("SELECT 1 FROM realm_closure_due WHERE realm_id = ?").use { ps ->
                    ps.setString(1, realm)
                    assertEquals(false, ps.executeQuery().use { it.next() }, "the stale due row was deleted")
                }
            }
            assertEquals(100, store.totalRealmAllowanceBytes(reclaimer), "the reclaimer's share is untouched")
        }
    }

    /** ⚠⚠ The erasure takes each realm's own lock, so a reclaim cannot commit between its move and its delete. */
    @Test
    fun anErasureWaitsForAReclaimHoldingTheRealm() {
        val jdbc = url ?: return
        CommerceDatabase(jdbc).use { db ->
            val store = PostgresCommerceStore(db)
            val owner = store.newAccount()
            val realm = unique("realm")
            store.reserveRealmAllowance(owner, realm, 100, 1_000, 1, proof())
            DriverManager.getConnection(jdbc).use { holder ->
                holder.autoCommit = false
                holder.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended(?, 7364))").use { ps ->
                    ps.setString(1, "realm_allowance:$realm")
                    ps.executeQuery().use { it.next() }
                }
                val done = java.util.concurrent.CountDownLatch(1)
                val eraser = Thread { store.eraseAccount(owner, erasedAt = 5_000); done.countDown() }.apply { start() }
                assertEquals(false, done.await(500, java.util.concurrent.TimeUnit.MILLISECONDS), "it waits for the realm's lock")
                holder.commit()
                assertTrue(done.await(10, java.util.concurrent.TimeUnit.SECONDS))
                eraser.join()
            }
            assertEquals(ErasedAccounts.DAY_MS, store.closureOf(realm)?.closedAt)
        }
    }

    /** A checkout moves an account only if it was started after this time (`StripeWebhookRouting`). */
    @Test
    fun theLiveOwnersRun_startsWhenTheAccountLastChangedRealm_notAtTheLastSignIn() = both { store ->
        val account = store.newAccount()
        assertNull(store.liveOwnerSince(account))
        val first = unique("owner")
        val second = unique("owner")
        store.bindOwner(account, first, boundAt = 100)
        store.bindOwner(account, first, boundAt = 150)
        assertEquals(100, store.liveOwnerSince(account), "signing in again on the same realm changes nothing")
        store.bindOwner(account, second, boundAt = 200)
        store.bindOwner(account, second, boundAt = 300)
        assertEquals(200, store.liveOwnerSince(account))
        store.bindOwner(account, first, boundAt = 400)
        assertEquals(400, store.liveOwnerSince(account), "back on the first realm, the run starts again")
    }

    // --- §7.4 -------------------------------------------------------------------------------------------------------

    @Test
    fun aClosedAccountWhoseOwnerAnOpenAccountShares_isContested() = both { store ->
        val owner = unique("owner")
        val closed = store.newAccount()
        val open1 = store.newAccount()
        val open2 = store.newAccount()
        store.bindOwner(closed, owner, boundAt = 100)
        store.bindOwner(open1, owner, boundAt = 200)
        store.bindOwner(open2, owner, boundAt = 300)
        store.closeAccount(closed, closedAt = 1_000)

        assertTrue(store.closedAccountsWithOwners().none { it.ownerId == owner }, "still skipped there")
        val contested = store.contestedClosedAccounts().single { it.ownerId == owner }
        assertEquals(ClosedAccount(closed, owner, 1_000), contested)
    }

    @Test
    fun aClosureNoOpenAccountShares_isNotContested() = both { store ->
        val owner = unique("owner")
        val closed = store.newAccount()
        val alsoClosed = store.newAccount()
        store.bindOwner(closed, owner, boundAt = 100)
        store.bindOwner(alsoClosed, owner, boundAt = 200)
        store.closeAccount(closed, closedAt = 1_000)
        store.closeAccount(alsoClosed, closedAt = 1_000)

        assertTrue(store.contestedClosedAccounts().none { it.ownerId == owner })
        assertEquals(2, store.closedAccountsWithOwners().count { it.ownerId == owner })
    }
}
