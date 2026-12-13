package org.tenshu.commerce.store

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * What [CommerceStore.appendInvoice] must do for a Stripe invoice, run against **both** stores
 * ([InMemoryCommerceStoreTest], [PostgresStatutoryInvoiceTest]).
 *
 * ⚠⚠ The invoice table is append-only and kept ~10 years: a second statutory invoice for one Stripe
 * payment, written by a webhook retry racing a slow first delivery, could never be removed (threat
 * model T-CB-19). [unique] makes a Stripe id no other run has used: the Postgres database outlives a test.
 */
internal object StatutoryInvoiceContract {

    fun assertHolds(store: CommerceStore, countFor: (String) -> Int, unique: (String) -> String) {
        aRepeatReturnsTheFirstInvoice(store, countFor, unique("seq"))
        // Many rounds: one round of parallel deliveries rarely lands two inside the check-then-insert window.
        repeat(ROUNDS) { parallelDeliveriesWriteOneInvoice(store, countFor, unique("race-$it")) }
        invoicesWithoutAStripeIdAreNeverMerged(store, unique("acct"))
    }

    private fun draft(stripeId: String?, account: String = "acct") = InvoiceDraft(
        accountId = account, stripeInvoiceId = stripeId, amountMinor = 1_190, currency = "eur",
        vatAmountMinor = 190, vatRateBasisPoints = 1_900, billingCountry = "DE", ipCountry = "DE", issuedAt = 1_000,
    )

    private fun aRepeatReturnsTheFirstInvoice(store: CommerceStore, countFor: (String) -> Int, stripeId: String) {
        val first = store.appendInvoice(draft(stripeId))
        val again = store.appendInvoice(draft(stripeId))
        assertEquals(first.number, again.number, "a redelivery gets the invoice already written")
        assertEquals(1, countFor(stripeId))
    }

    private fun parallelDeliveriesWriteOneInvoice(store: CommerceStore, countFor: (String) -> Int, stripeId: String) {
        val pool = Executors.newFixedThreadPool(DELIVERIES)
        val start = CountDownLatch(1)
        try {
            val numbers = (0 until DELIVERIES).map {
                pool.submit<Long> { start.await(); store.appendInvoice(draft(stripeId)).number }
            }
            start.countDown()
            assertEquals(1, numbers.map { it.get(30, TimeUnit.SECONDS) }.toSet().size, "every delivery sees one invoice")
            assertEquals(1, countFor(stripeId), "$DELIVERIES parallel deliveries of one Stripe invoice")
        } finally {
            pool.shutdownNow()
        }
    }

    private fun invoicesWithoutAStripeIdAreNeverMerged(store: CommerceStore, account: String) {
        val a = store.appendInvoice(draft(null, account))
        val b = store.appendInvoice(draft(null, account))
        assertNotEquals(a.number, b.number, "no Stripe id, no identity to deduplicate on")
    }

    private const val DELIVERIES = 16
    private const val ROUNDS = 20
}
