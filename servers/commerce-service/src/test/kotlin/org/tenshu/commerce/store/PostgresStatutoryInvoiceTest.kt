package org.tenshu.commerce.store

import kotlin.test.Test

/**
 * [StatutoryInvoiceContract] against a **real Postgres**, where the advisory lock that serialises
 * deliveries of one Stripe invoice actually lives. ⚠ Without `COMMERCE_TEST_DATABASE_URL` this returns
 * at once and passes (the gate sets it; see [PostgresSuitesRunTest]).
 */
class PostgresStatutoryInvoiceTest {

    private val url: String? = System.getenv("COMMERCE_TEST_DATABASE_URL")?.takeIf { it.isNotBlank() }

    @Test
    fun oneStripeInvoiceIsOneStatutoryInvoice_andAgreesWithTheInMemoryStore() {
        val jdbc = url ?: return
        CommerceDatabase(jdbc).use { db ->
            val count: (String) -> Int = { stripeId ->
                db.withConnection { conn ->
                    conn.prepareStatement("SELECT count(*) FROM invoice WHERE stripe_invoice_id = ?").use { ps ->
                        ps.setString(1, stripeId)
                        ps.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
                    }
                }
            }
            StatutoryInvoiceContract.assertHolds(PostgresCommerceStore(db), count) { "in_$it-${System.nanoTime()}" }
        }
    }
}
