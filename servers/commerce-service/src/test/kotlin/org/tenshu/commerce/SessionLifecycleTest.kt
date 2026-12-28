package org.tenshu.commerce

import io.ktor.client.HttpClient
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import org.tenshu.commerce.store.Account
import org.tenshu.commerce.store.AccountExistsException
import org.tenshu.commerce.store.CommerceStore
import org.tenshu.commerce.store.InMemoryCommerceStore
import org.tenshu.commerce.store.Rail
import org.tenshu.commerce.store.Session
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * How a commerce session ends (threat model T-CB-20): the refresh never brings back a session that
 * was deleted, a session has an absolute lifetime however often it is refreshed, and a client can end
 * its own session or every session of its account. And how it lasts: using it renews it.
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
        clock.set(signedInAt + Session.MAX_LIFETIME_MS - ttlMs / 2)
        inner.extendSession(hash, clock.get() + 1) // kept alive by refreshes we do not replay one by one
        assertEquals(HttpStatusCode.OK, client.refresh(token))
        assertEquals(signedInAt + Session.MAX_LIFETIME_MS, inner.getSession(hash)?.expiresAt)

        clock.set(signedInAt + Session.MAX_LIFETIME_MS + 1)
        assertEquals(HttpStatusCode.Unauthorized, client.refresh(token))
        assertNull(inner.getSession(hash))
    }

    @Test
    fun aSessionStoredPastTheCapIsInvalidAtEveryGate_notOnlyAtTheRefresh() = appTest { client ->
        // A session refreshed before the cap existed carries an expiry past it; the gates must not trust it.
        val token = client.registerAndVerify(sender, "legacy@example.com", ownerId = "owner-x")
        val hash = SessionTokens.hash(token)
        val signedInAt = assertNotNull(inner.getSession(hash)).createdAt
        inner.extendSession(hash, signedInAt + Session.MAX_LIFETIME_MS * 2)

        clock.set(signedInAt + Session.MAX_LIFETIME_MS + 1)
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

    // ── renewed by use ──────────────────────────────────────────────────────
    // Installed apps call no refresh of their own: what keeps them signed in is asking for their plan.

    private suspend fun HttpClient.entitlement(kind: String, token: String) = post("/commerce/entitlement/$kind") {
        contentType(ContentType.Application.Json)
        setBody("""{"sessionToken":"$token"}""")
    }.status

    private fun expiryOf(token: String) = assertNotNull(inner.getSession(SessionTokens.hash(token))).expiresAt

    @Test
    fun askingForThePlanKeepsADeviceSignedIn() = appTest { client ->
        for (kind in listOf("token", "mint")) {
            val token = client.registerAndVerify(sender, "$kind@example.com", ownerId = "owner-$kind")
            // Four TTLs, asking every half TTL: without a renewal the second ask is the last one answered.
            repeat(8) {
                clock.addAndGet(ttlMs / 2 + 1)
                assertEquals(HttpStatusCode.OK, client.entitlement(kind, token), "$kind, ask ${it + 1}")
                assertEquals(clock.get() + ttlMs, expiryOf(token))
            }
            clock.addAndGet(ttlMs + 1)
            assertEquals(HttpStatusCode.Unauthorized, client.entitlement(kind, token), "a device that stopped asking is signed out")
        }
    }

    @Test
    fun useNeverRenewsASessionPastItsAbsoluteLifetime() = appTest { client ->
        val token = client.registerAndVerify(sender, "cap@example.com", ownerId = "owner-c")
        val hash = SessionTokens.hash(token)
        val endOfLife = assertNotNull(inner.getSession(hash)).createdAt + Session.MAX_LIFETIME_MS

        clock.set(endOfLife - ttlMs / 2)
        inner.extendSession(hash, clock.get() + 1)
        assertEquals(HttpStatusCode.OK, client.entitlement("token", token))
        assertEquals(endOfLife, expiryOf(token))

        clock.set(endOfLife + 1)
        assertEquals(HttpStatusCode.Unauthorized, client.entitlement("token", token))
    }

    @Test
    fun aBusyDeviceCostsOneWritePerStep_notOnePerRequest() {
        var writes = 0
        val counting = object : CommerceStore by inner {
            override fun extendSession(tokenHash: String, expiresAt: Long): Boolean {
                writes++
                return inner.extendSession(tokenHash, expiresAt)
            }
        }
        appTest(counting) { client ->
            val token = client.registerAndVerify(sender, "busy@example.com", ownerId = "owner-b")
            repeat(5) { assertEquals(HttpStatusCode.OK, client.entitlement("token", token)) }
            assertEquals(0, writes, "nothing to gain yet")

            clock.addAndGet(ttlMs / 30)
            repeat(5) { assertEquals(HttpStatusCode.OK, client.entitlement("token", token)) }
            assertEquals(1, writes)
        }
    }

    @Test
    fun useNeverShortensASession() = appTest { client ->
        // What a TTL lowered in the configuration would do to the sign-ins given out before it.
        val token = client.registerAndVerify(sender, "longer@example.com", ownerId = "owner-s")
        val given = clock.get() + ttlMs * 10
        inner.extendSession(SessionTokens.hash(token), given)

        assertEquals(HttpStatusCode.OK, client.entitlement("token", token))
        assertEquals(given, expiryOf(token))
    }

    @Test
    fun aSignOutRacingARenewalWins_andNothingIsIssued() {
        // The session is deleted after the gate read it and before the renewal is written.
        val racing = object : CommerceStore by inner {
            override fun extendSession(tokenHash: String, expiresAt: Long): Boolean {
                inner.deleteSession(tokenHash)
                return inner.extendSession(tokenHash, expiresAt)
            }
        }
        appTest(racing) { client ->
            val token = client.registerAndVerify(sender, "race@example.com", ownerId = "owner-r")
            clock.addAndGet(ttlMs / 2)

            assertEquals(HttpStatusCode.Unauthorized, client.entitlement("token", token))
            assertNull(inner.getSession(SessionTokens.hash(token)))
        }
    }

    @Test
    fun aRefusedRequestRenewsNothing() = appTest { client ->
        client.registerAndVerify(sender, "closed@example.com", ownerId = "owner-x")
        inner.closeAccount(assertNotNull(inner.findAccountByEmail("closed@example.com")).id, clock.get())
        val token = client.registerAndVerify(sender, "closed@example.com", ownerId = "owner-x")
        val before = expiryOf(token)
        clock.addAndGet(ttlMs / 2)

        assertEquals(HttpStatusCode.Forbidden, client.entitlement("token", token))
        assertEquals(before, expiryOf(token))
    }

    /** The erasure commits after /verify found the account, at each of its two writes that name it. */
    @Test
    fun anErasureDuringASignInWins_andLeavesNoSession() {
        val atTheStamp = object : CommerceStore by inner {
            override fun markEmailVerified(accountId: String, verifiedAt: Long): Boolean {
                inner.eraseAccount(accountId, clock.get())
                return inner.markEmailVerified(accountId, verifiedAt)
            }
        }
        val atTheSession = object : CommerceStore by inner {
            override fun createSession(tokenHash: String, accountId: String, createdAt: Long, expiresAt: Long): Boolean {
                inner.eraseAccount(accountId, clock.get())
                return inner.createSession(tokenHash, accountId, createdAt, expiresAt)
            }
        }
        for ((name, racing) in listOf("stamp" to atTheStamp, "session" to atTheSession)) appTest(racing) { client ->
            val email = "$name@example.com"
            client.post("/commerce/account/register") {
                contentType(ContentType.Application.Json)
                setBody("""{"email":"$email","tosVersion":"v1","privacyVersion":"v1"}""")
            }
            val accountId = assertNotNull(inner.findAccountByEmail(email)).id

            val verified = client.post("/commerce/account/verify") {
                contentType(ContentType.Application.Json)
                setBody("""{"email":"$email","code":"${sender.lastCode(email)}","ownerId":"owner-e"}""")
            }

            assertEquals(HttpStatusCode.Unauthorized, verified.status, name)
            assertEquals(0, inner.countActiveSessions(accountId, clock.get()), name)
            assertNull(inner.findAccountById(accountId)?.emailVerifiedAt, name)
        }
    }

    /** A double tap on "send me a code": both requests look before either inserts. */
    @Test
    fun twoRegistrationsOfOneNewAddressAtOnce_areOneAccount() {
        var other: String? = null
        val racing = object : CommerceStore by inner {
            override fun findAccountByEmail(emailNormalised: String): Account? {
                val found = inner.findAccountByEmail(emailNormalised)
                if (other == null) other = inner.createAccount(emailNormalised, Rail.Free, clock.get()).id
                return found
            }
        }
        appTest(racing) { client ->
            val response = client.post("/commerce/account/register") {
                contentType(ContentType.Application.Json)
                setBody("""{"email":"tap@example.com","tosVersion":"v1","privacyVersion":"v1"}""")
            }
            assertEquals(HttpStatusCode.Accepted, response.status)
            assertEquals(other, inner.findAccountByEmail("tap@example.com")?.id)
        }
    }

    /** A session that outlives the reopening must be the realm's it was opened in, or it mints for the other one. */
    @Test
    fun aReopeningDuringASignIn_bindsTheRealmSignedInFrom() {
        val racing = object : CommerceStore by inner {
            override fun createSession(tokenHash: String, accountId: String, createdAt: Long, expiresAt: Long): Boolean {
                inner.reopenAccount(accountId)
                return inner.createSession(tokenHash, accountId, createdAt, expiresAt)
            }
        }
        appTest(racing) { client ->
            client.registerAndVerify(sender, "back@example.com", ownerId = "owner-before")
            val accountId = assertNotNull(inner.findAccountByEmail("back@example.com")).id
            inner.closeAccount(accountId, clock.get())

            val token = client.registerAndVerify(sender, "back@example.com", ownerId = "owner-after")

            assertNotNull(inner.getSession(SessionTokens.hash(token)))
            assertEquals("owner-after", inner.liveOwner(accountId))
        }
    }

    /** The double tap again, and the expiry sweep takes the first one's account before the second reads it. */
    @Test
    fun aRegistrationWhoseRivalIsExpired_makesItsOwnAccount() {
        var raced = false
        val racing = object : CommerceStore by inner {
            override fun createAccount(emailNormalised: String, rail: Rail, createdAt: Long, displayName: String?): Account {
                if (raced) return inner.createAccount(emailNormalised, rail, createdAt, displayName)
                raced = true
                throw AccountExistsException()
            }
        }
        appTest(racing) { client ->
            val response = client.post("/commerce/account/register") {
                contentType(ContentType.Application.Json)
                setBody("""{"email":"swept@example.com","tosVersion":"v1","privacyVersion":"v1"}""")
            }
            assertEquals(HttpStatusCode.Accepted, response.status)
            assertNotNull(inner.findAccountByEmail("swept@example.com"))
        }
    }
}
