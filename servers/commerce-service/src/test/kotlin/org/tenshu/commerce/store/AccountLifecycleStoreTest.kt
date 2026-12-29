package org.tenshu.commerce.store

import java.sql.DriverManager
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What a closure, a reopening and an erasure leave of an account's sessions and realm binding (threat model T-CB-15,
 * T-CB-20), and what a second account for one address does: one contract for both backends.
 *
 * ⚠ The Postgres half runs only with `COMMERCE_TEST_DATABASE_URL` set; without it those tests return at once and pass.
 */
class AccountLifecycleStoreTest {
    private val url: String? = System.getenv("COMMERCE_TEST_DATABASE_URL")?.takeIf { it.isNotBlank() }

    private fun both(block: (CommerceStore) -> Unit) {
        block(InMemoryCommerceStore())
        val jdbc = url ?: return
        CommerceDatabase(jdbc).use { db -> block(PostgresCommerceStore(db)) }
    }

    private fun unique(prefix: String) = "$prefix-${System.nanoTime()}"

    private fun CommerceStore.newAccount(email: String = "${unique("life")}@example.com"): String =
        createAccount(email, Rail.Free, createdAt = 1_000L).id

    private fun CommerceStore.openSession(accountId: String): String =
        unique("session").also { assertTrue(createSession(it, accountId, createdAt = 1_000, expiresAt = 900_000)) }

    @Test
    fun aClosure_endsTheAccountsSessions_andNobodyElses() = both { store ->
        val closing = store.newAccount()
        val other = store.newAccount()
        val sessions = List(2) { store.openSession(closing) }
        val othersSession = store.openSession(other)

        store.closeAccount(closing, closedAt = 2_000)

        sessions.forEach { assertNull(store.getSession(it)) }
        assertNotNull(store.getSession(othersSession))
    }

    @Test
    fun aStoreSubscription_findsItsAccount_theOpenOneFirst() = both { store ->
        val token = unique("play-token")
        val (closed, open) = List(2) { store.newAccount() }
        for (id in listOf(closed, open)) store.setStoreRail(id, Rail.IapGoogle, token)
        store.closeAccount(closed, closedAt = 2_000)
        assertEquals(open, store.findAccountByStoreRef(token)?.id)
        assertNull(store.findAccountByStoreRef(unique("unknown")))
    }

    @Test
    fun aRepeatedClosure_endsASessionOpenedSince_andKeepsItsStamp() = both { store ->
        val account = store.newAccount()
        store.closeAccount(account, closedAt = 2_000)
        val since = store.openSession(account)

        store.closeAccount(account, closedAt = 3_000)

        assertNull(store.getSession(since))
        assertEquals(2_000, store.findAccountById(account)?.closedAt)
    }

    /** One opened while the account was closed moved no binding, so it may be held by a device in another realm. */
    @Test
    fun aReopening_endsTheSessionsOpenedWhileClosed_butOfAnOpenAccountItEndsNone() = both { store ->
        val account = store.newAccount()
        val whileOpen = store.openSession(account)
        store.reopenAccount(account)
        assertNotNull(store.getSession(whileOpen), "an account that is not closed has nothing to reopen")

        store.closeAccount(account, closedAt = 2_000)
        val whileClosed = store.openSession(account)
        store.reopenAccount(account)

        assertNull(store.getSession(whileClosed))
        assertEquals(AccountStatus.Active, store.findAccountById(account)?.status)
    }

    /** ⚠⚠ The closure sweep names the realm to erase by this binding. */
    @Test
    fun aClosedAccountsBinding_doesNotMove_untilItIsReopened() = both { store ->
        val account = store.newAccount()
        val closedRealm = unique("realm")
        val newRealm = unique("realm")
        assertTrue(store.bindOwner(account, closedRealm, boundAt = 1_000))
        store.closeAccount(account, closedAt = 2_000)

        assertFalse(store.bindOwner(account, newRealm, boundAt = 3_000))

        assertEquals(closedRealm, store.liveOwner(account))
        assertTrue(store.closedAccountsWithOwners().any { it.accountId == account && it.ownerId == closedRealm })
        assertEquals(emptyList(), store.accountIdsForOwner(newRealm))

        store.reopenAccount(account)
        assertTrue(store.bindOwner(account, newRealm, boundAt = 4_000))
        assertEquals(newRealm, store.liveOwner(account))
    }

    @Test
    fun anErasedAccount_isNeitherVerified_norSignedInTo() = both { store ->
        val account = store.newAccount()
        assertTrue(store.markEmailVerified(account, 1_500))
        store.eraseAccount(account, erasedAt = 2_000)

        assertFalse(store.markEmailVerified(account, 3_000))
        assertNull(store.findAccountById(account)?.emailVerifiedAt, "erasure cleared it, and it stays cleared")
        val late = unique("session")
        assertFalse(store.createSession(late, account, createdAt = 3_000, expiresAt = 900_000))
        assertNull(store.getSession(late))
    }

    @Test
    fun aSecondAccountForOneAddress_isRefused_andTheFirstStands() = both { store ->
        val email = "${unique("life")}@example.com"
        val first = store.newAccount(email)

        assertFailsWith<AccountExistsException> { store.newAccount(email) }

        assertEquals(first, store.findAccountByEmail(email)?.id)
    }

    /** ⚠⚠ Postgres only: the closure holds the row but has not committed, so an unlocked read still sees an open account. */
    @Test
    fun aBindingWaitsForAClosureUnderWay_andIsThenRefused() = duringAnUncommittedUpdate(
        update = "UPDATE account SET status = 'Closed', closed_at = 2000 WHERE id = ?",
    ) { store, account -> store.bindOwner(account, unique("realm"), boundAt = 3_000) }

    @Test
    fun aSessionWaitsForAnErasureUnderWay_andIsThenRefused() = duringAnUncommittedUpdate(
        update = "UPDATE account SET status = 'Closed', closed_at = 2000, erased_at = 2000 WHERE id = ?",
    ) { store, account -> store.createSession(unique("session"), account, createdAt = 3_000, expiresAt = 900_000) }

    /** Runs [write] against an account whose row another transaction has updated, and commits that once [write] waits for it. */
    private fun duringAnUncommittedUpdate(update: String, write: (CommerceStore, String) -> Boolean) {
        val jdbc = url ?: return
        CommerceDatabase(jdbc).use { db ->
            val store = PostgresCommerceStore(db)
            val account = store.newAccount()
            DriverManager.getConnection(jdbc).use { holder ->
                holder.autoCommit = false
                val holderPid = holder.createStatement().use { st ->
                    st.executeQuery("SELECT pg_backend_pid()").use { it.next(); it.getInt(1) }
                }
                holder.prepareStatement(update).use { ps ->
                    ps.setString(1, account)
                    assertEquals(1, ps.executeUpdate())
                }
                val written = CompletableFuture.supplyAsync { write(store, account) }
                // No fixed wait: it ends on the write blocked behind the holder, or on the write having got past it.
                while (!written.isDone && !db.isBlockedBy(holderPid)) Thread.onSpinWait()
                assertFalse(written.isDone, "it must not be decided before the other transaction is")
                holder.commit()
                assertFalse(written.get(30, TimeUnit.SECONDS))
            }
        }
    }

    private fun CommerceDatabase.isBlockedBy(pid: Int): Boolean = withConnection { conn ->
        conn.prepareStatement("SELECT 1 FROM pg_stat_activity WHERE ? = ANY(pg_blocking_pids(pid))").use { ps ->
            ps.setInt(1, pid)
            ps.executeQuery().use { it.next() }
        }
    }
}
