package org.tenshu.commerce.store

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [CommerceStore.extendSession] against a **real Postgres**: it must move an existing session and
 * never create one (threat model T-CB-20). ⚠ Without `COMMERCE_TEST_DATABASE_URL` this returns at once
 * and passes (the gate sets it; see [PostgresSuitesRunTest]).
 */
class PostgresSessionExtendTest {

    private val url: String? = System.getenv("COMMERCE_TEST_DATABASE_URL")?.takeIf { it.isNotBlank() }

    @Test
    fun extendingMovesAnExistingSession_andNeverCreatesOne() {
        val jdbc = url ?: return
        CommerceDatabase(jdbc).use { db ->
            val store = PostgresCommerceStore(db)
            val live = "live-${System.nanoTime()}"
            val gone = "gone-${System.nanoTime()}"
            store.createSession(live, "acct", createdAt = 1_000, expiresAt = 2_000)

            assertTrue(store.extendSession(live, 9_000))
            assertEquals(9_000, store.getSession(live)?.expiresAt)
            assertEquals(1_000, store.getSession(live)?.createdAt, "the sign-in time is not moved")

            // The absolute lifetime holds in SQL too, for a row whose expiry was slid past it.
            val legacy = "legacy-${System.nanoTime()}"
            val account = "acct-${System.nanoTime()}"
            store.createSession(legacy, account, createdAt = 1_000, expiresAt = 1_000 + Session.MAX_LIFETIME_MS * 2)
            assertEquals(1, store.countActiveSessions(account, 1_000 + Session.MAX_LIFETIME_MS))
            assertEquals(0, store.countActiveSessions(account, 1_000 + Session.MAX_LIFETIME_MS + 1))

            assertFalse(store.extendSession(gone, 9_000))
            assertNull(store.getSession(gone), "⚠⚠ a deleted session is never brought back")
        }
    }
}
