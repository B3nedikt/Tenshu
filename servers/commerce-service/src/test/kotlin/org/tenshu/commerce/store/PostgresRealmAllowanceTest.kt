package org.tenshu.commerce.store

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The realm-allowance SQL against a **real Postgres** (`commerce-billing-plane.md` §10). Opt-in, like
 * [PostgresAccountErasureTest]: ⚠ without `COMMERCE_TEST_DATABASE_URL` every test returns at once and
 * passes, so a green run proves nothing unless the variable was set.
 */
class PostgresRealmAllowanceTest {

    private val url: String? = System.getenv("COMMERCE_TEST_DATABASE_URL")?.takeIf { it.isNotBlank() }

    private fun withStore(block: (PostgresCommerceStore) -> Unit) {
        val jdbc = url ?: return
        CommerceDatabase(jdbc).use { db -> block(PostgresCommerceStore(db)) }
    }

    private fun unique(prefix: String) = "$prefix-${System.nanoTime()}"

    private fun PostgresCommerceStore.newAccount(): String =
        createAccount("${unique("allowance")}@example.com", Rail.Free, createdAt = 1_000L, displayName = null).id

    @Test
    fun anAllowanceGrowsNeverShrinks_andARealmHasOnePayer() = withStore { store ->
        val payer = store.newAccount()
        val other = store.newAccount()
        val realm = unique("realm")

        assertEquals(RealmAllowanceResult.Granted(100), store.reserveRealmAllowance(payer, realm, 100, 1_000, 1))
        assertEquals(RealmAllowanceResult.Granted(100), store.reserveRealmAllowance(payer, realm, 50, 1_000, 2))
        assertEquals(RealmAllowanceResult.Granted(300), store.reserveRealmAllowance(payer, realm, 300, 1_000, 3))
        assertEquals(RealmAllowanceResult.HeldByAnotherAccount, store.reserveRealmAllowance(other, realm, 10, 1_000, 4))
        assertEquals(300, store.totalRealmAllowanceBytes(payer))
        assertEquals(0, store.totalRealmAllowanceBytes(other))
    }

    @Test
    fun aRefusedFirstRequestClaimsNoRealm() = withStore { store ->
        val refused = store.newAccount()
        val next = store.newAccount()
        val realm = unique("realm")

        assertEquals(RealmAllowanceResult.LimitReached, store.reserveRealmAllowance(refused, realm, 2_000, 1_000, 1))

        assertEquals(0, store.totalRealmAllowanceBytes(refused))
        assertIs<RealmAllowanceResult.Granted>(store.reserveRealmAllowance(next, realm, 100, 1_000, 2))
    }

    /** ⚠⚠ The pool's invariant: concurrent shares must not together reserve more than the limit. */
    @Test
    fun concurrentRealmsCannotOverdrawTheLimit() = withStore { store ->
        val account = store.newAccount()
        val threads = 16
        val pool = Executors.newFixedThreadPool(threads)
        val start = CountDownLatch(1)
        try {
            val results = (0 until threads).map { index ->
                pool.submit<RealmAllowanceResult> {
                    start.await()
                    store.reserveRealmAllowance(account, unique("realm-$index"), 100, 500, 1)
                }
            }
            start.countDown()
            val granted = results.map { it.get(30, TimeUnit.SECONDS) }.count { it is RealmAllowanceResult.Granted }
            assertEquals(5, granted)
            assertEquals(500, store.totalRealmAllowanceBytes(account))
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun overflowDowngradeAndClosedHolder() = withStore { store ->
        val account = store.newAccount()
        val realm = unique("realm")
        assertEquals(RealmAllowanceResult.Granted(400), store.reserveRealmAllowance(account, realm, 400, 500, 1))
        assertEquals(
            RealmAllowanceResult.LimitReached,
            store.reserveRealmAllowance(account, unique("realm"), Long.MAX_VALUE, 500, 2),
        )
        assertEquals(RealmAllowanceResult.LimitReached, store.reserveRealmAllowance(account, realm, 400, 100, 3))

        val next = store.newAccount()
        assertEquals(RealmAllowanceResult.HeldByAnotherAccount, store.reserveRealmAllowance(next, realm, 10, 500, 4))
        store.closeAccount(account, 5)
        assertEquals(RealmAllowanceResult.Granted(10), store.reserveRealmAllowance(next, realm, 10, 500, 6))
        assertEquals(0, store.totalRealmAllowanceBytes(account))
    }

    @Test
    fun erasureRemovesTheAccountToRealmLink() = withStore { store ->
        val account = store.newAccount()
        store.reserveRealmAllowance(account, unique("realm"), 100, 1_000, 1)

        store.eraseAccount(account, 2_000L)

        assertEquals(0, store.totalRealmAllowanceBytes(account))
    }

    /** §8.2: a release deletes the allowance and refuses the realm for good, and its mark holds no account id. */
    @Test
    fun aReleasedRealmIsGone_andCanNeverReserveAgain() = withStore { store ->
        val payer = store.newAccount()
        val realm = unique("realm")
        assertEquals(RealmAllowanceResult.Granted(100), store.reserveRealmAllowance(payer, realm, 100, 1_000, 1))

        store.markRealmReleasing(PendingRealmRelease(realm, ByteArray(32) { 1 }, 5L, ByteArray(64) { 2 }, 6L))
        assertEquals(listOf(realm), store.pendingRealmReleases().map { it.realmId }.filter { it == realm })
        assertEquals(100, store.totalRealmAllowanceBytes(payer), "marked is not released")

        store.completeRealmRelease(realm, releasedAt = 7L)
        assertEquals(0, store.totalRealmAllowanceBytes(payer))
        assertEquals(true, store.isRealmReleased(realm))
        assertEquals(emptyList(), store.pendingRealmReleases().filter { it.realmId == realm })
        assertEquals(RealmAllowanceResult.Released, store.reserveRealmAllowance(payer, realm, 100, 1_000, 8))
        // Idempotent.
        store.completeRealmRelease(realm, releasedAt = 9L)
    }

    /**
     * ⚠⚠ From the Codex review: a renewal racing the release must never leave a released realm holding an allowance.
     * Each round races one release against many renewals of the same realm; whichever order the database picks,
     * a released realm ends with no allowance row.
     */
    @Test
    fun aRenewalRacingTheReleaseNeverReservesAReleasedRealm() = withStore { store ->
        val account = store.newAccount()
        val pool = Executors.newFixedThreadPool(9)
        try {
            repeat(20) {
                val realm = unique("race")
                store.reserveRealmAllowance(account, realm, 100, 10_000, 1)
                val start = CountDownLatch(1)
                val renewals = (0 until 8).map {
                    pool.submit<RealmAllowanceResult> {
                        start.await()
                        store.reserveRealmAllowance(account, realm, 200, 10_000, 2)
                    }
                }
                val release = pool.submit {
                    start.await()
                    store.completeRealmRelease(realm, 3)
                }
                start.countDown()
                release.get(30, TimeUnit.SECONDS)
                renewals.forEach { it.get(30, TimeUnit.SECONDS) }
                assertTrue(store.isRealmReleased(realm))
                assertEquals(
                    RealmAllowanceResult.Released,
                    store.reserveRealmAllowance(account, realm, 100, 10_000, 4),
                )
                assertEquals(0L, store.totalRealmAllowanceBytes(account), "no allowance survives a release")
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun aClearedMarkKeepsTheAllowance() = withStore { store ->
        val payer = store.newAccount()
        val realm = unique("realm")
        store.reserveRealmAllowance(payer, realm, 100, 1_000, 1)
        store.markRealmReleasing(PendingRealmRelease(realm, ByteArray(32), 5L, ByteArray(64), 6L))

        store.clearRealmReleasing(realm, 5L)

        assertEquals(100, store.totalRealmAllowanceBytes(payer))
        assertEquals(false, store.isRealmReleased(realm))
    }
}
