package org.tenshu.commerce.store

import kotlin.test.Test

/**
 * [RedemptionSpendContract] against a **real Postgres**: the conditional `UPDATE` that makes a
 * redemption code single-use under concurrency is SQL, and the in-memory store proves nothing about
 * it. Opt-in, like [PostgresAccountErasureTest] (which has the `docker run` line): ⚠ without
 * `COMMERCE_TEST_DATABASE_URL` the test returns at once and passes, so a green run proves nothing
 * unless the variable was set.
 */
class PostgresRedemptionSpendTest {

    private val url: String? = System.getenv("COMMERCE_TEST_DATABASE_URL")?.takeIf { it.isNotBlank() }

    @Test
    fun spendingAUseIsAtomic_andAgreesWithTheInMemoryStore() {
        val jdbc = url ?: return
        CommerceDatabase(jdbc).use { db ->
            RedemptionSpendContract.assertHolds(PostgresCommerceStore(db)) { "$it-${System.nanoTime()}" }
        }
    }
}
