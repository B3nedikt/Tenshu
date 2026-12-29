package org.tenshu.commerce.store

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The erasure SQL against a **real Postgres** (`PostgresCommerceStore` is otherwise verified only by
 * hand — its doc says so). Opt-in: runs only when `COMMERCE_TEST_DATABASE_URL` names a throwaway
 * database, e.g.
 *
 * ```
 * docker run -d --rm --name pg -e POSTGRES_PASSWORD=pw -e POSTGRES_DB=commerce -p 127.0.0.1:55432:5432 postgres:16-alpine
 * COMMERCE_TEST_DATABASE_URL='jdbc:postgresql://127.0.0.1:55432/commerce?user=postgres&password=pw' \
 *   ./gradlew :commerce-service:test --tests '*PostgresAccountErasure*'
 * ```
 *
 * ⚠ Without the variable every test returns at once and **passes** — a green run of this class
 * proves nothing unless the variable was set. ⚠ Never point it at a database you care about: the
 * test writes accounts into it.
 */
class PostgresAccountErasureTest {

    private val url: String? = System.getenv("COMMERCE_TEST_DATABASE_URL")?.takeIf { it.isNotBlank() }

    private fun withStore(block: (PostgresCommerceStore) -> Unit) {
        val jdbc = url ?: return
        CommerceDatabase(jdbc).use { db -> block(PostgresCommerceStore(db)) }
    }

    private fun unique(prefix: String) = "$prefix-${System.nanoTime()}"

    @Test
    fun erasureRemovesThePersonAndKeepsTheLedger() = withStore { store ->
        val email = "${unique("pg")}@example.com"
        val owner = unique("owner")
        val account = store.createAccount(email, Rail.Free, createdAt = 1_000L, displayName = "Pat")
        store.markEmailVerified(account.id, 1_001L)
        store.bindOwner(account.id, owner, 1_002L)
        store.attachStripeCustomer(account.id, unique("cus"))
        store.createSession("h-${account.id}", account.id, 1_003L, Long.MAX_VALUE)
        store.putEmailVerification(email, "x", Long.MAX_VALUE)
        store.putEmailVerification(ErasedAccounts.deletionOtpKey(email), "y", Long.MAX_VALUE)
        store.setMarketingConsent(MarketingConsent(account.id, granted = true, changedAt = 1_004L))
        store.recordAcceptance(Acceptance(account.id, "v1", "v1", 1_005L, ip = "203.0.113.9"))
        val invoice = store.appendInvoice(
            InvoiceDraft(account.id, unique("in"), 1190, "eur", 190, 1900, "DE", "DE", 1_006L),
        )

        assertTrue(store.eraseAccount(account.id, 2_000L))

        val erased = assertNotNull(store.findAccountById(account.id))
        assertEquals(AccountStatus.Closed, erased.status)
        assertEquals(2_000L, erased.closedAt)
        assertEquals(2_000L, erased.erasedAt)
        assertEquals(ErasedAccounts.tombstoneFor(account.id), erased.emailNormalised)
        assertNull(erased.emailVerifiedAt)
        assertNull(erased.displayName)
        assertNotNull(erased.stripeCustomerId)
        assertNull(store.findAccountByEmail(email))
        assertNull(store.getSession("h-${account.id}"))
        assertNull(store.getEmailVerification(email))
        assertNull(store.getEmailVerification(ErasedAccounts.deletionOtpKey(email)))
        assertEquals(invoice.number, store.findInvoiceByStripeId(invoice.stripeInvoiceId!!)?.number)
        assertEquals(account.id, store.findInvoiceByStripeId(invoice.stripeInvoiceId!!)?.accountId)
        assertTrue(store.closedAccountsWithOwners().any { it.accountId == account.id && it.ownerId == owner })

        // Idempotent, and terminal.
        assertFalse(store.eraseAccount(account.id, 3_000L))
        store.reopenAccount(account.id)
        assertEquals(erased, store.findAccountById(account.id))
    }

    @Test
    fun anEarlierClosureKeepsItsStamp() = withStore { store ->
        val account = store.createAccount("${unique("pg")}@example.com", Rail.Free, createdAt = 1_000L)
        store.closeAccount(account.id, 1_500L)
        assertTrue(store.eraseAccount(account.id, 9_000L))
        assertEquals(1_500L, store.findAccountById(account.id)?.closedAt)
    }

    @Test
    fun aRealmHeldByAnOpenAccountIsNotMintedFor() = withStore { store ->
        val owner = unique("owner")
        val gone = store.createAccount("${unique("pg")}@example.com", Rail.Free, createdAt = 1_000L)
        val back = store.createAccount("${unique("pg")}@example.com", Rail.Free, createdAt = 1_000L)
        store.bindOwner(gone.id, owner, 1_001L)
        store.eraseAccount(gone.id, 2_000L)
        assertTrue(store.closedAccountsWithOwners().any { it.ownerId == owner })

        store.bindOwner(back.id, owner, 3_000L)
        assertTrue(store.closedAccountsWithOwners().none { it.ownerId == owner })
    }

    @Test
    fun aCustomerIsRemembered_onlyWhereThereIsNone_andTheRailStays() = withStore { store ->
        val customer = unique("cus")
        val account = store.createAccount("${unique("pg")}@example.com", Rail.Free, createdAt = 1_000L)
        store.setStoreRail(account.id, Rail.IapGoogle, "tok")
        store.rememberStripeCustomer(account.id, customer)
        store.rememberStripeCustomer(account.id, unique("cus-other"))
        assertEquals(customer to Rail.IapGoogle, store.findAccountById(account.id)!!.let { it.stripeCustomerId to it.rail })
    }

    /** What reaches a closed account is cancelled, so the customer of an open one must never be answered with the other. */
    @Test
    fun aCustomerOnTwoAccounts_isTheOpenOnes() = withStore { store ->
        val customer = unique("cus")
        val closed = store.createAccount("${unique("pg")}@example.com", Rail.Free, createdAt = 1_000L)
        val open = store.createAccount("${unique("pg")}@example.com", Rail.Free, createdAt = 2_000L)
        listOf(closed, open).forEach { store.attachStripeCustomer(it.id, customer) }
        store.closeAccount(closed.id, 3_000L)
        assertEquals(open.id, store.findAccountByStripeCustomerId(customer)?.id)
    }

    /** The page outlives the account: it is how the sweep finds a closed account that has no customer yet. */
    @Test
    fun anOpenCheckout_survivesErasure_andKeepsTheAccountInTheBillingSweep() = withStore { store ->
        val account = store.createAccount("${unique("pg")}@example.com", Rail.Free, createdAt = 1_000L)
        assertEquals(null, store.openCheckoutSession(account.id))
        assertTrue(store.replaceOpenCheckoutSession(account.id, expected = null, sessionId = "cs_1"))
        assertFalse(store.replaceOpenCheckoutSession(account.id, expected = null, sessionId = "cs_2"), "another is on record")
        store.eraseAccount(account.id, 2_000L)
        assertFalse(store.replaceOpenCheckoutSession(account.id, expected = "cs_1", sessionId = "cs_2"), "no page for a closed account")
        assertEquals("cs_1", store.openCheckoutSession(account.id))
        assertTrue(store.closedAccountsWithBilling(1_500L).any { it.id == account.id })
        assertTrue(store.replaceOpenCheckoutSession(account.id, expected = "cs_1", sessionId = null))
        assertEquals(null, store.openCheckoutSession(account.id))
        assertFalse(store.closedAccountsWithBilling(1_500L).any { it.id == account.id })
    }

    /** The in-memory twin is tested by `GooglePlayRoutingTest`; this is the same question asked of the SQL. */
    @Test
    fun onlyAnOpenAccountWithBothPlansRunning_owesARailSwitch() = withStore { store ->
        fun account(google: Long, stripe: Long) = store.createAccount("${unique("pg")}@example.com", Rail.Free, createdAt = 1_000L).also { account ->
            store.attachStripeCustomer(account.id, unique("cus"))
            store.setStoreRail(account.id, Rail.IapGoogle, "tok")
            for ((source, until) in listOf(EntitlementSource.IapGoogle to google, EntitlementSource.Stripe to stripe)) {
                store.appendEntitlementHistory(EntitlementHistory(account.id, "p", 1_000L, until, source, 1_000L))
            }
        }
        val owed = account(google = 5_000L, stripe = 5_000L)
        val googleOver = account(google = 1_500L, stripe = 5_000L)
        val done = account(google = 5_000L, stripe = 1_500L)
        val closed = account(google = 5_000L, stripe = 5_000L).also { store.closeAccount(it.id, 1_800L) }
        val found = store.accountsBilledByGoogleAndStripe(2_000L).map { it.id }.toSet()
        assertEquals(setOf(owed.id), found.intersect(listOf(owed, googleOver, done, closed).map { it.id }.toSet()))
    }
}
