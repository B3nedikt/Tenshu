package org.tenshu.commerce.store

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * What [CommerceStore.spendRedemptionUse] must do, written once and run against **both** stores
 * ([InMemoryCommerceStoreTest], [PostgresRedemptionSpendTest]) so the fake every routing test runs
 * on cannot quietly disagree with the SQL production runs on (threat model T-CB-18).
 *
 * [unique] makes a code hash no other run has used: the Postgres database outlives a test.
 */
internal object RedemptionSpendContract {

    fun assertHolds(store: CommerceStore, unique: (String) -> String) {
        spendsUpToMaxUsesAndNoFurther(store, unique("seq"))
        refusesAnUnknownCode(store, unique("unknown"))
        honoursExpiryToTheMillisecond(store, unique("expiry"))
        parallelSpendersNeverExceedMaxUses(store, unique("race"), maxUses = 1)
        parallelSpendersNeverExceedMaxUses(store, unique("race-many"), maxUses = 5)
    }

    private fun spendsUpToMaxUsesAndNoFurther(store: CommerceStore, hash: String) {
        store.putRedemptionCode(RedemptionCode(hash, productId = "p", maxUses = 2, usedCount = 0))

        assertTrue(store.spendRedemptionUse(hash, NOW))
        assertTrue(store.spendRedemptionUse(hash, NOW))
        assertFalse(store.spendRedemptionUse(hash, NOW), "maxUses reached")
        assertEquals(2, store.getRedemptionCode(hash)?.usedCount, "a refused spend counts nothing")
    }

    private fun refusesAnUnknownCode(store: CommerceStore, hash: String) {
        assertFalse(store.spendRedemptionUse(hash, NOW))
        assertEquals(null, store.getRedemptionCode(hash), "and does not create it")
    }

    /** The same boundary as [RedemptionCode.isRedeemable]: usable at `expiresAt`, not after it. */
    private fun honoursExpiryToTheMillisecond(store: CommerceStore, hash: String) {
        store.putRedemptionCode(RedemptionCode(hash, productId = "p", maxUses = 5, usedCount = 0, expiresAt = NOW))

        assertFalse(store.spendRedemptionUse(hash, NOW + 1), "expired")
        assertEquals(0, store.getRedemptionCode(hash)?.usedCount)
        assertTrue(store.spendRedemptionUse(hash, NOW), "the last valid instant")
    }

    /** ⚠⚠ The invariant: however many spend at once, exactly [maxUses] of them are told yes. */
    private fun parallelSpendersNeverExceedMaxUses(store: CommerceStore, hash: String, maxUses: Int) {
        store.putRedemptionCode(RedemptionCode(hash, productId = "p", maxUses = maxUses, usedCount = 0))
        val pool = Executors.newFixedThreadPool(SPENDERS)
        val start = CountDownLatch(1)
        try {
            val results = (0 until SPENDERS).map {
                pool.submit<Boolean> {
                    start.await()
                    store.spendRedemptionUse(hash, NOW)
                }
            }
            start.countDown()
            val spent = results.map { it.get(30, TimeUnit.SECONDS) }.count { it }

            assertEquals(maxUses, spent, "$SPENDERS parallel spenders of a $maxUses-use code")
            assertEquals(maxUses, store.getRedemptionCode(hash)?.usedCount)
        } finally {
            pool.shutdownNow()
        }
    }

    private const val NOW = 1_000_000L
    private const val SPENDERS = 16
}
