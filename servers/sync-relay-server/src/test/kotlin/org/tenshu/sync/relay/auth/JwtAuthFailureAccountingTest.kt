package org.tenshu.sync.relay.auth

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.tenshu.core.common.security.Ed25519Backend
import org.tenshu.core.common.security.JwtClaims
import org.tenshu.core.common.security.encodeJwt
import org.tenshu.core.security.stubEd25519Signature
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * What [JwtAuthenticator] charges to the [AuthFailureLimiter], and whom a spent budget refuses.
 *
 * ⚠⚠ The limiter once saw only header-less requests: a bad signature, an unknown device and an
 * expired token each answered `401` directly, so the storm it was built for — a device whose
 * registration is gone, i.e. *unknown device* — was never counted, while a spent budget still
 * refused every *valid* token from that IP unverified. Each test here fails against that shape.
 */
class JwtAuthFailureAccountingTest {

    private val goodKey = "good-device-key".encodeToByteArray()
    private val now = 1_000L

    /** Counts verifications, so a test can see when the relay skipped the Ed25519 work. */
    private class CountingBackend : Ed25519Backend by StubEd25519Backend() {
        var verifies = 0
        override fun verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
            verifies++
            return signature.contentEquals(stubEd25519Signature(publicKey, message))
        }
    }

    private fun token(owner: String, device: String, key: ByteArray, iat: Long = now - 10, exp: Long = now + 60) =
        encodeJwt(JwtClaims(owner, device, iat, exp)) { msg -> stubEd25519Signature(key, msg) }

    private fun app(limit: Int, backend: Ed25519Backend): io.ktor.server.application.Application.() -> Unit = {
        val store = KnownDevicesStore().apply {
            register("owner", "good", goodKey)
            register("owner", "victim", "victim-key".encodeToByteArray())
        }
        val authenticator = JwtAuthenticator(
            store,
            backend,
            nowEpochSec = { now },
            authFailureLimiter = AuthFailureLimiter(limitPerHour = limit, nowMs = { 0L }),
        )
        routing {
            get("/protected") {
                authenticator.require(call) ?: return@get
                call.respondText("ok")
            }
        }
    }

    private suspend fun HttpClient.call(bearer: String?): HttpResponse =
        get("/protected") { if (bearer != null) header(HttpHeaders.Authorization, "Bearer $bearer") }

    @Test
    fun anUnknownDevicesFailuresSpendTheBudget() = testApplication {
        application(app(limit = 3, backend = CountingBackend()))
        val gone = token("owner", "deregistered", "whatever".encodeToByteArray())

        repeat(3) { assertNull(client.call(gone).headers[HttpHeaders.RetryAfter]) }

        assertEquals("60", client.call(gone).headers[HttpHeaders.RetryAfter], "the unknown-device storm must be counted")
    }

    @Test
    fun badSignaturesAndExpiredTokensSpendTheBudgetToo() = testApplication {
        application(app(limit = 3, backend = CountingBackend()))
        val forged = token("owner", "victim", "not-the-victims-key".encodeToByteArray())
        val expired = token("owner", "good", goodKey, iat = now - 120, exp = now - 60)

        client.call(forged)
        client.call(expired)
        client.call(forged)

        assertEquals("60", client.call(null).headers[HttpHeaders.RetryAfter])
    }

    @Test
    fun aGoodTokenIsStillVerifiedFromAnOverBudgetIp() = testApplication {
        application(app(limit = 3, backend = CountingBackend()))
        // A neighbour behind the same NAT spends the IP's budget without even sending a token.
        repeat(10) { client.call(null) }

        val ok = client.call(token("owner", "good", goodKey))

        assertEquals(HttpStatusCode.OK, ok.status, "a shared IP must not lock a healthy device out")
    }

    @Test
    fun aPeerForgingADevicesClaimsNeverLocksThatDeviceOut() = testApplication {
        // ⚠⚠ A per-claimed-device bucket, consulted under an over-budget IP, let a peer sharing the
        // victim's address keep the victim locked out by forging its (iss, sub) at the refill rate.
        // A token naming a registered device is always verified now; nothing else is safe.
        val backend = CountingBackend()
        application(app(limit = 3, backend = backend))
        val forged = token("owner", "victim", "not-the-victims-key".encodeToByteArray())
        repeat(50) {
            val r = client.call(forged)
            assertEquals(HttpStatusCode.Unauthorized, r.status)
        }
        assertEquals("60", client.call(forged).headers[HttpHeaders.RetryAfter], "past the budget it is advised")

        assertEquals(HttpStatusCode.OK, client.call(token("owner", "victim", "victim-key".encodeToByteArray())).status)
        assertEquals(52, backend.verifies, "every token naming a registered device was verified")
    }

    @Test
    fun anUnknownDeviceNeverCostsASignatureCheck() = testApplication {
        val backend = CountingBackend()
        application(app(limit = 3, backend = backend))
        repeat(20) { client.call(token("owner", "deregistered", "whatever".encodeToByteArray())) }
        assertEquals(0, backend.verifies)
    }

    @Test
    fun ipv6IsChargedByItsSlash64() = testApplication {
        // Unit-level: the key the authenticator charges is the network key, not the address.
        assertEquals(
            clientNetworkKey("2001:db8:1:2:aaaa::1"),
            clientNetworkKey("2001:db8:1:2:bbbb::9"),
            "two addresses in one /64 must share a budget",
        )
    }
}
