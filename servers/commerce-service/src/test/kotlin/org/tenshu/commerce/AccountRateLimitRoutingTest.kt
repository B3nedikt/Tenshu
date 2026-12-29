package org.tenshu.commerce

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import org.tenshu.commerce.routing.AccountRateLimits
import org.tenshu.commerce.store.InMemoryCommerceStore
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * HTTP coverage for the CE-2 abuse budgets on the account routes.
 *
 * ⚠ Every refusal assertion here also checks that **no OTP was sent** — a limiter that returned
 * 429 while still handing the code to the [EmailSender] would pass a status-only test and buy
 * nothing at all, since the cost this exists to bound is the mail itself.
 */
class AccountRateLimitRoutingTest {

    private val store = InMemoryCommerceStore()
    private val sender = RecordingEmailSender()
    private val clock = AtomicLong(1_000_000L)

    private fun appTest(
        sendPerIpPerHour: Int = 0,
        sendPerEmailPerHour: Int = 0,
        verifyPerEmailPerHour: Int = 0,
        sendGlobalPerDay: Int = 0,
        verifyPerIpPerHour: Int = 0,
        block: suspend (HttpClient) -> Unit,
    ) = testApplication {
        application {
            module(
                store = store,
                emailSender = sender,
                otpTtlMs = 60_000L,
                otpMaxAttempts = 3,
                sessionTtlMs = 3_600_000L,
                now = { clock.get() },
                limits = AccountRateLimits.hourly(
                    sendPerIpPerHour = sendPerIpPerHour,
                    sendPerEmailPerHour = sendPerEmailPerHour,
                    verifyPerEmailPerHour = verifyPerEmailPerHour,
                    sendGlobalPerDay = sendGlobalPerDay,
                    verifyPerIpPerHour = verifyPerIpPerHour,
                ),
            )
        }
        block(client)
    }

    private suspend fun HttpClient.register(email: String, from: String? = null) = post("/commerce/account/register") {
        if (from != null) header("X-Forwarded-For", from)
        contentType(ContentType.Application.Json)
        setBody("""{"email":"$email","tosVersion":"v1","privacyVersion":"v1"}""")
    }

    private suspend fun HttpClient.verify(email: String, code: String, from: String? = null) =
        post("/commerce/account/verify") {
            if (from != null) header("X-Forwarded-For", from)
            contentType(ContentType.Application.Json)
            setBody("""{"email":"$email","code":"$code","ownerId":"owner-1"}""")
        }

    @Test
    fun registerIsUnthrottledWhenBudgetsAreDisabled() = appTest { client ->
        repeat(10) { assertEquals(HttpStatusCode.Accepted, client.register("a@example.com").status) }
    }

    @Test
    fun perEmailSendBudgetStopsMailBombingOneAddress() = appTest(sendPerEmailPerHour = 2) { client ->
        assertEquals(HttpStatusCode.Accepted, client.register("victim@example.com").status)
        assertEquals(HttpStatusCode.Accepted, client.register("victim@example.com").status)

        sender.forget("victim@example.com")
        assertEquals(HttpStatusCode.TooManyRequests, client.register("victim@example.com").status)
        assertNull(sender.lastCode("victim@example.com"), "a refused register must send no mail")

        // A different address is unaffected — the budget is per-recipient, not global.
        assertEquals(HttpStatusCode.Accepted, client.register("other@example.com").status)
    }

    @Test
    fun aRequestRefusedByTheEmailBudgetDoesNotSpendTheSharedIpBudget() =
        appTest(sendPerIpPerHour = 3, sendPerEmailPerHour = 2) { client ->
            // Regression: found by running the real service, not by a unit test. With the naive
            // `tryAcquire(ip) && tryAcquire(email)` conjunction, the third request for a@ — refused
            // on its per-email budget, sending nothing — still consumed a unit of the per-IP
            // budget. One user pressing *resend* because it is failing could then lock every
            // colleague behind the same NAT out of signing up, having caused no mail at all.
            assertEquals(HttpStatusCode.Accepted, client.register("a@example.com").status)
            assertEquals(HttpStatusCode.Accepted, client.register("a@example.com").status)
            assertEquals(HttpStatusCode.TooManyRequests, client.register("a@example.com").status)

            assertEquals(
                HttpStatusCode.Accepted,
                client.register("colleague@example.com").status,
                "a refused request must not charge the shared per-IP budget",
            )
        }

    @Test
    fun perIpSendBudgetBoundsOneSourceAcrossAddresses() = appTest(sendPerIpPerHour = 2) { client ->
        assertEquals(HttpStatusCode.Accepted, client.register("a@example.com").status)
        assertEquals(HttpStatusCode.Accepted, client.register("b@example.com").status)

        sender.forget("c@example.com")
        assertEquals(HttpStatusCode.TooManyRequests, client.register("c@example.com").status)
        assertNull(sender.lastCode("c@example.com"))
    }

    @Test
    fun perEmailVerifyBudgetBoundsGuessingAcrossReIssuedCodes() = appTest(verifyPerEmailPerHour = 3) { client ->
        assertEquals(HttpStatusCode.Accepted, client.register("alice@example.com").status)
        val code = assertNotNull(sender.lastCode("alice@example.com"))

        // Three wrong guesses spend the budget (the per-code attempt burn is 3 here too, but this
        // budget survives the code being re-issued, which the burn does not).
        repeat(3) { assertEquals(HttpStatusCode.Unauthorized, client.verify("alice@example.com", "000000").status) }

        // Even the CORRECT code is now refused — the budget is on the endpoint, not on the guess.
        assertEquals(HttpStatusCode.TooManyRequests, client.verify("alice@example.com", code).status)
    }

    @Test
    fun budgetsRecoverAfterTheWindowElapses() = appTest(sendPerIpPerHour = 1) { client ->
        assertEquals(HttpStatusCode.Accepted, client.register("a@example.com").status)
        assertEquals(HttpStatusCode.TooManyRequests, client.register("a@example.com").status)

        clock.addAndGet(AccountRateLimits.HOUR_MS)
        assertEquals(
            HttpStatusCode.Accepted,
            client.register("a@example.com").status,
            "a spent budget must not be permanent",
        )
    }

    @Test
    fun spellingsOfOneGmailInboxShareItsBudget() = appTest(sendPerEmailPerHour = 2) { client ->
        // Gmail delivers all three to johnsmith@gmail.com; a per-spelling budget would never trip.
        assertEquals(HttpStatusCode.Accepted, client.register("john.smith@gmail.com").status)
        assertEquals(HttpStatusCode.Accepted, client.register("j.o.h.n.s.m.i.t.h@gmail.com").status)
        assertEquals(HttpStatusCode.TooManyRequests, client.register("JohnSmith+tenshu@googlemail.com").status)
        assertNull(sender.lastCode("johnsmith+tenshu@googlemail.com"), "a refused register must send no mail")

        // Dots are only meaningless at Gmail: elsewhere they name a different mailbox.
        assertEquals(HttpStatusCode.Accepted, client.register("john.smith@example.com").status)
        assertEquals(HttpStatusCode.Accepted, client.register("johnsmith@example.com").status)
    }

    @Test
    fun theGlobalDailyBudgetBoundsASourceRotatingAddresses() = appTest(sendGlobalPerDay = 3) { client ->
        // Rotating sources as well as addresses: the shape only the global budget bounds.
        repeat(3) { assertEquals(HttpStatusCode.Accepted, client.register("bot$it@example.com", from = "198.51.100.$it").status) }

        assertEquals(HttpStatusCode.TooManyRequests, client.register("bot3@example.com", from = "198.51.100.3").status)
        assertNull(sender.lastCode("bot3@example.com"), "a refused register must send no mail")

        clock.addAndGet(AccountRateLimits.HOUR_MS)
        assertEquals(HttpStatusCode.TooManyRequests, client.register("bot4@example.com", from = "198.51.100.4").status, "a DAILY budget")
        clock.addAndGet(AccountRateLimits.DAY_MS)
        assertEquals(HttpStatusCode.Accepted, client.register("bot4@example.com", from = "198.51.100.4").status, "but not a permanent one")
    }

    @Test
    fun oneSourceCannotSpendTheWholeDaysBudget() = appTest(sendPerIpPerHour = 50, sendGlobalPerDay = 100) { client ->
        // ⚠⚠ 20/hour from one address spent the 200/day global budget in ten hours, and then nobody
        // could sign in or delete an account until the day rolled (threat model T-CB-11).
        val share = 100 / AccountRateLimits.SOURCES_TO_SPEND_THE_DAY
        repeat(share) { assertEquals(HttpStatusCode.Accepted, client.register("a$it@example.com", from = "203.0.113.7").status) }
        assertEquals(HttpStatusCode.TooManyRequests, client.register("over@example.com", from = "203.0.113.7").status)

        clock.addAndGet(AccountRateLimits.HOUR_MS)
        assertEquals(HttpStatusCode.TooManyRequests, client.register("later@example.com", from = "203.0.113.7").status, "a share of the DAY")
        assertEquals(HttpStatusCode.Accepted, client.register("someone@example.com", from = "203.0.113.8").status, "everyone else still gets a code")
    }

    @Test
    fun aParallelBurstCannotOvershootABudget() {
        // ⚠⚠ Peek-then-spend unlocked let every request of a burst pass the peeks before any charge.
        repeat(20) { round ->
            val limits = AccountRateLimits.hourly(sendPerIpPerHour = 3, sendPerEmailPerHour = 0, verifyPerEmailPerHour = 0)
            val pool = java.util.concurrent.Executors.newFixedThreadPool(16)
            val start = java.util.concurrent.CountDownLatch(1)
            try {
                val sent = (0 until 16).map { i ->
                    pool.submit<Boolean> { start.await(); limits.allowSend("198.51.100.9", "r$round-$i@example.com", 0L) }
                }
                start.countDown()
                assertEquals(3, sent.count { it.get(10, java.util.concurrent.TimeUnit.SECONDS) }, "round $round")
            } finally {
                pool.shutdownNow()
            }
        }
    }

    @Test
    fun anIpv6SubscriberSharesOneBudgetAcrossItsSlash64() = appTest(sendPerIpPerHour = 2) { client ->
        assertEquals(HttpStatusCode.Accepted, client.register("x1@example.com", from = "2001:db8:5:6::1").status)
        assertEquals(HttpStatusCode.Accepted, client.register("x2@example.com", from = "2001:db8:5:6::2").status)
        assertEquals(
            HttpStatusCode.TooManyRequests,
            client.register("x3@example.com", from = "2001:db8:5:6:ffff::3").status,
            "a fresh address inside the same /64 is the same source",
        )
        assertEquals(HttpStatusCode.Accepted, client.register("x4@example.com", from = "2001:db8:5:7::1").status)
    }

    @Test
    fun inboxKeyFoldsOnlyWhatTheMailboxIgnores() {
        val key = AccountRateLimits::inboxKey
        assertEquals("johnsmith@gmail.com", key(" J.o.h.n.Smith+x@GoogleMail.com "))
        assertEquals("john.smith@example.com", key("John.Smith+news@example.com"))
        assertEquals("a@b.c", key("a@b.c"))
    }

    /** An address costs nothing to make up, so a budget per address alone never stops one host. */
    @Test
    fun codeChecksAreBudgetedPerSource_signInAndDeletionTogether() = appTest(verifyPerIpPerHour = 3) { client ->
        suspend fun confirm(email: String, from: String) = client.post("/commerce/account/delete/confirm") {
            header("X-Forwarded-For", from)
            contentType(ContentType.Application.Json)
            setBody("""{"email":"$email","code":"000000"}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, client.verify("a1@example.com", "000000", "2001:db8:1:1::1").status)
        assertEquals(HttpStatusCode.Unauthorized, client.verify("a2@example.com", "000000", "2001:db8:1:1::2").status)
        assertEquals(HttpStatusCode.Unauthorized, confirm("a3@example.com", "2001:db8:1:1::3").status)
        assertEquals(HttpStatusCode.TooManyRequests, client.verify("a4@example.com", "000000", "2001:db8:1:1::4").status)
        assertEquals(HttpStatusCode.TooManyRequests, confirm("a5@example.com", "2001:db8:1:1::5").status)
        assertEquals(HttpStatusCode.Unauthorized, client.verify("a6@example.com", "000000", "2001:db8:1:2::1").status)
    }

    /** Past its own budget a source must not reach the per-address table, which refuses newcomers once it is full. */
    @Test
    fun aSourceOverItsBudget_addsNoAddressToTheTable() {
        val perEmail = RateLimiter(limit = 5, windowMs = AccountRateLimits.HOUR_MS)
        val unlimited = RateLimiter(limit = 0, windowMs = AccountRateLimits.HOUR_MS)
        val limits = AccountRateLimits(
            unlimited, unlimited, perEmail, verifyPerSource = RateLimiter(limit = 2, windowMs = AccountRateLimits.HOUR_MS),
        )
        repeat(50) { limits.allowVerify("203.0.113.9", "made-up-$it@example.com", clock.get()) }
        assertEquals(2, perEmail.trackedKeys)
    }
}
