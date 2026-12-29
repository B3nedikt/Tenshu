package org.tenshu.mail.server

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The budgets on the anonymous read and ack routes (`mail-private-email-service.md` §3.10 *M1b-1 as
 * built*), through the real HTTP layer and keyed the way production keys them: by the
 * `X-Forwarded-For` Caddy sets.
 */
class AnonymousRateLimitsTest {

    private val inbox = "00112233445566778899aabbccddeeff"
    private val address = "fedcba98765432100123456789abcdef"
    private val edgeSecret = "edge-secret-for-tests"
    private val edgeHash = EdgeAuth.sha256(edgeSecret.encodeToByteArray()).joinToString("") { "%02x".format(it) }

    private fun config(read: Int = 3, ack: Int = 2) =
        devConfig().copy(edgeCredentialSha256Hex = edgeHash, readRateLimitPerMinute = read, ackRateLimitPerMinute = ack)

    private suspend fun ApplicationTestBuilder.read(path: String, ip: String = "198.51.100.7"): HttpResponse =
        client.get(path) { header("X-Forwarded-For", ip) }

    private suspend fun ApplicationTestBuilder.ack(path: String, ip: String = "198.51.100.7"): HttpResponse =
        client.post(path) {
            header("X-Forwarded-For", ip)
            contentType(ContentType.Application.Json)
            setBody("""{"seqs":[1]}""")
        }

    @Test
    fun readsPastTheBudgetAnswer429WithRetryAfter() = testApplication {
        application { module(config(read = 3)) }
        repeat(3) { assertEquals(HttpStatusCode.OK, read("/inbox/$inbox").status, "read ${it + 1} is in budget") }
        val refused = read("/inbox/$inbox")
        assertEquals(HttpStatusCode.TooManyRequests, refused.status)
        val retryAfter = assertNotNull(refused.headers[HttpHeaders.RetryAfter]).toLong()
        assertTrue(retryAfter in 1..60, "Retry-After is $retryAfter s")
        // A chunk fetch spends the same budget: it is refused before it can answer 404.
        assertEquals(HttpStatusCode.TooManyRequests, read("/inbox/$inbox/1/0").status)
    }

    @Test
    fun theM0MailboxAndTheInboxShareOneReadBudget() = testApplication {
        application { module(config(read = 2)) }
        assertEquals(HttpStatusCode.OK, read("/mail/$address").status)
        assertEquals(HttpStatusCode.OK, read("/inbox/$inbox").status)
        assertEquals(HttpStatusCode.TooManyRequests, read("/mail/$address").status)
        assertEquals(HttpStatusCode.TooManyRequests, read("/inbox/$inbox").status)
    }

    @Test
    fun eachClientHasItsOwnBudgetAndAnIpv6SlashSixtyFourIsOneClient() = testApplication {
        application { module(config(read = 1)) }
        assertEquals(HttpStatusCode.OK, read("/inbox/$inbox", ip = "198.51.100.7").status)
        assertEquals(HttpStatusCode.TooManyRequests, read("/inbox/$inbox", ip = "198.51.100.7").status)
        assertEquals(HttpStatusCode.OK, read("/inbox/$inbox", ip = "203.0.113.9").status, "another client is not throttled")

        assertEquals(HttpStatusCode.OK, read("/inbox/$inbox", ip = "2001:db8:1:2::1").status)
        assertEquals(
            HttpStatusCode.TooManyRequests,
            read("/inbox/$inbox", ip = "2001:db8:1:2:ffff::9").status,
            "another address in the same /64 is the same client",
        )
        assertEquals(HttpStatusCode.OK, read("/inbox/$inbox", ip = "2001:db8:1:3::1").status, "another /64 is another client")
    }

    @Test
    fun acksHaveTheirOwnBudget() = testApplication {
        application { module(config(read = 1, ack = 2)) }
        assertEquals(HttpStatusCode.OK, read("/inbox/$inbox").status)
        assertEquals(HttpStatusCode.TooManyRequests, read("/inbox/$inbox").status)
        // The read budget is spent; acking still works, up to its own budget, on both families.
        assertEquals(HttpStatusCode.NoContent, ack("/inbox/$inbox/ack").status)
        assertEquals(HttpStatusCode.NoContent, ack("/mail/$address/ack").status)
        assertEquals(HttpStatusCode.TooManyRequests, ack("/inbox/$inbox/ack").status)
        assertEquals(HttpStatusCode.TooManyRequests, ack("/mail/$address/ack").status)
    }

    @Test
    fun theEdgesRoutesAreNotBudgeted() = testApplication {
        application { module(config(read = 1, ack = 1)) }
        repeat(5) { i ->
            val staged = client.put("/inbox/$inbox/stage/0123456789abcdef0123456789abcdef/$i") {
                header("X-Forwarded-For", "198.51.100.7")
                header(EdgeAuth.EDGE_HEADER, edgeSecret)
                setBody(byteArrayOf(1, 2, 3))
            }
            assertEquals(HttpStatusCode.NoContent, staged.status)
        }
    }

    @Test
    fun aBudgetOfZeroIsOff() = testApplication {
        application { module(config(read = 0, ack = 0)) }
        repeat(20) {
            assertEquals(HttpStatusCode.OK, read("/inbox/$inbox").status)
            assertEquals(HttpStatusCode.NoContent, ack("/inbox/$inbox/ack").status)
        }
    }

    @Test
    fun theBudgetRefillsOverTime() {
        var now = 0L
        val limiter = ClientRateLimiter(limit = 2, periodMs = 60_000L, nowMs = { now })
        assertEquals(ClientRateLimiter.Decision.Allowed, limiter.tryAcquire("a"))
        assertEquals(ClientRateLimiter.Decision.Allowed, limiter.tryAcquire("a"))
        val limited = limiter.tryAcquire("a")
        assertEquals(ClientRateLimiter.Decision.Limited(retryAfterSeconds = 30), limited)
        now += 30_000L
        assertEquals(ClientRateLimiter.Decision.Allowed, limiter.tryAcquire("a"))
    }

    @Test
    fun theTrackedClientsAreBounded() {
        val limiter = ClientRateLimiter(limit = 1, periodMs = 60_000L, maxTrackedKeys = 3)
        repeat(10) { limiter.tryAcquire("198.51.100.$it") }
        assertEquals(3, limiter.trackedKeyCount)
    }

    @Test
    fun theDefaultsAreOnAndReadFromTheEnvironment() {
        val defaults = MailServerConfig.fromEnv { null }
        assertEquals(MailServerConfig.DEFAULT_READ_RATE_LIMIT_PER_MINUTE, defaults.readRateLimitPerMinute)
        assertEquals(MailServerConfig.DEFAULT_ACK_RATE_LIMIT_PER_MINUTE, defaults.ackRateLimitPerMinute)
        assertTrue(AnonymousRateLimits.fromConfig(defaults).enabled)
        val set = MailServerConfig.fromEnv { mapOf("READ_RATE_LIMIT_PER_MINUTE" to "0", "ACK_RATE_LIMIT_PER_MINUTE" to "7")[it] }
        assertEquals(0, set.readRateLimitPerMinute)
        assertEquals(7, set.ackRateLimitPerMinute)
        assertEquals(null, AnonymousRateLimits.fromConfig(set).read)
    }
}
