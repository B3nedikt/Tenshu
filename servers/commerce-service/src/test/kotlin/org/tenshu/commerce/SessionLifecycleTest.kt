package org.tenshu.commerce

import io.ktor.client.HttpClient
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import org.tenshu.commerce.routing.MAX_SESSION_LIFETIME_MS
import org.tenshu.commerce.store.CommerceStore
import org.tenshu.commerce.store.InMemoryCommerceStore
import org.tenshu.commerce.store.Session
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * How a commerce session ends (threat model T-CB-20): the refresh never brings back a session that
 * was deleted, a session has an absolute lifetime however often it is refreshed, and a client can end
 * its own session or every session of its account.
 */
class SessionLifecycleTest {

    private val inner = InMemoryCommerceStore()
    private val sender = RecordingEmailSender()
    private val clock = AtomicLong(1_000_000L)
    private val ttlMs = 3_600_000L

    private fun appTest(store: CommerceStore = inner, block: suspend (HttpClient) -> Unit) = testApplication {
        application {
            module(store = store, emailSender = sender, sessionTtlMs = ttlMs, now = { clock.get() })
        }
        block(client)
    }

    private suspend fun HttpClient.refresh(token: String) = post("/commerce/account/session") {
        contentType(ContentType.Application.Json)
        setBody("""{"sessionToken":"$token"}""")
    }.status

    private suspend fun HttpClient.signOut(token: String, everywhere: Boolean = false) = post("/commerce/account/signout") {
        contentType(ContentType.Application.Json)
        setBody("""{"sessionToken":"$token","everywhere":$everywhere}""")
    }.status

    @Test
    fun aRefreshRacingAnErasureNeverBringsTheSessionBack() {
        // ⚠⚠ The refresh read the row and then upserted it, so an erasure (or a sign-out) that deleted
        // the session in between was undone. This store deletes it exactly there.
        val racing = object : CommerceStore by inner {
            override fun getSession(tokenHash: String): Session? =
                inner.getSession(tokenHash).also { if (it != null) inner.deleteSession(tokenHash) }
        }
        appTest(racing) { client ->
            val token = client.registerAndVerify(sender, "erased@example.com", ownerId = "owner-e")

            assertEquals(HttpStatusCode.Unauthorized, client.refresh(token))
            assertNull(inner.getSession(SessionTokens.hash(token)), "the deleted session stays deleted")
        }
    }

    @Test
    fun aSessionNeverOutlivesItsAbsoluteLifetime_howeverOftenItIsRefreshed() = appTest { client ->
        val token = client.registerAndVerify(sender, "long@example.com", ownerId = "owner-l")
        val hash = SessionTokens.hash(token)
        val signedInAt = assertNotNull(inner.getSession(hash)).createdAt

        // Refreshed right up to the cap, it is still alive, but its expiry is held at the cap.
        clock.set(signedInAt + MAX_SESSION_LIFETIME_MS - ttlMs / 2)
        inner.extendSession(hash, clock.get() + 1) // kept alive by refreshes we do not replay one by one
        assertEquals(HttpStatusCode.OK, client.refresh(token))
        assertEquals(signedInAt + MAX_SESSION_LIFETIME_MS, inner.getSession(hash)?.expiresAt)

        clock.set(signedInAt + MAX_SESSION_LIFETIME_MS + 1)
        assertEquals(HttpStatusCode.Unauthorized, client.refresh(token))
        assertNull(inner.getSession(hash))
    }

    @Test
    fun aSessionStoredPastTheCapIsInvalidAtEveryGate_notOnlyAtTheRefresh() = appTest { client ->
        // A session refreshed before the cap existed carries an expiry past it; the gates must not trust it.
        val token = client.registerAndVerify(sender, "legacy@example.com", ownerId = "owner-x")
        val hash = SessionTokens.hash(token)
        val signedInAt = assertNotNull(inner.getSession(hash)).createdAt
        inner.extendSession(hash, signedInAt + MAX_SESSION_LIFETIME_MS * 2)

        clock.set(signedInAt + MAX_SESSION_LIFETIME_MS + 1)
        val session = assertNotNull(inner.getSession(hash))
        assertEquals(false, session.isValid(clock.get()))
        assertEquals(0, inner.countActiveSessions(session.accountId, clock.get()))
        assertEquals(HttpStatusCode.Unauthorized, client.refresh(token))
    }

    @Test
    fun signOutEndsThisSession_andEverywhereEndsEveryOne() = appTest { client ->
        val phone = client.registerAndVerify(sender, "two@example.com", ownerId = "owner-2")
        val laptop = client.registerAndVerify(sender, "two@example.com", ownerId = "owner-2")
        val tablet = client.registerAndVerify(sender, "two@example.com", ownerId = "owner-2")

        assertEquals(HttpStatusCode.OK, client.signOut(phone))
        assertEquals(HttpStatusCode.Unauthorized, client.refresh(phone))
        assertEquals(HttpStatusCode.OK, client.refresh(laptop), "only the one session ended")

        assertEquals(HttpStatusCode.OK, client.signOut(laptop, everywhere = true))
        assertEquals(HttpStatusCode.Unauthorized, client.refresh(laptop))
        assertEquals(HttpStatusCode.Unauthorized, client.refresh(tablet), "a lost device's session ends too")
    }

    @Test
    fun anExpiredTokenCannotSignOutEverywhere() = appTest { client ->
        val old = client.registerAndVerify(sender, "backup@example.com", ownerId = "owner-b")
        inner.extendSession(SessionTokens.hash(old), clock.get() - 1) // expired, still in the table
        val live = client.registerAndVerify(sender, "backup@example.com", ownerId = "owner-b")

        assertEquals(HttpStatusCode.OK, client.signOut(old, everywhere = true))
        assertEquals(HttpStatusCode.OK, client.refresh(live), "a token from an old backup ends nothing current")
    }

    @Test
    fun signingOutAnUnknownTokenIsAQuiet200() = appTest { client ->
        assertEquals(HttpStatusCode.OK, client.signOut("not-a-token", everywhere = true))
    }
}
