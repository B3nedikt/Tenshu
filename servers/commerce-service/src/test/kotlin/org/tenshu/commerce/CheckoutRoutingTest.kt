package org.tenshu.commerce

import org.tenshu.commerce.stripe.CheckoutEnd
import io.ktor.client.HttpClient
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import org.tenshu.commerce.routing.CheckoutResponse
import org.tenshu.commerce.routing.PortalResponse
import org.tenshu.commerce.routing.STRIPE_STARTS_PER_HOUR
import org.tenshu.commerce.routing.StripeSupport
import org.tenshu.commerce.store.InMemoryCommerceStore
import org.tenshu.commerce.store.Rail
import org.tenshu.commerce.stripe.BillingSubscription
import org.tenshu.commerce.stripe.ChargeRefund
import org.tenshu.commerce.stripe.CheckoutSession
import org.tenshu.commerce.stripe.CheckoutSessionRequest
import org.tenshu.commerce.stripe.InvoicePaymentEvidence
import org.tenshu.commerce.stripe.StripeClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlin.test.Test
import kotlin.test.assertEquals

/** HTTP coverage for `/commerce/checkout` + `/commerce/portal` (§6) with a fake [StripeClient]. */
class CheckoutRoutingTest {

    private val json = Json { ignoreUnknownKeys = true }
    private val store = InMemoryCommerceStore()

    private class FakeStripeClient(
        val checkoutUrl: String? = "https://checkout.stripe.com/c/pay/cs_1",
        val portalUrl: String? = "https://billing.stripe.com/p/session/bps_1",
    ) : StripeClient {
        var lastCheckout: CheckoutSessionRequest? = null
        var subscriptions: List<BillingSubscription>? = emptyList()
        var customerGone = false
        override suspend fun isCustomerGone(customerId: String): Boolean = customerGone
        val billingAskedOf = mutableListOf<String>()
        val ended = mutableListOf<String>()
        var end: CheckoutEnd? = CheckoutEnd.Unused
        override suspend fun endCheckoutSession(sessionId: String): CheckoutEnd? {
            ended += sessionId
            return end
        }
        var whileCreating: suspend () -> Unit = {}
        override suspend fun createCheckoutSession(request: CheckoutSessionRequest): CheckoutSession? {
            lastCheckout = request
            whileCreating()
            return checkoutUrl?.let { CheckoutSession("cs_${++created}", it) }
        }
        private var created = 0

        override suspend fun createPortalSession(customerId: String, returnUrl: String): String? = portalUrl

        // Not exercised here; closure/cancellation lives in SubscriptionCancellerTest.
        override suspend fun billingSubscriptions(customerId: String): List<BillingSubscription>? {
            billingAskedOf += customerId
            return subscriptions
        }
        override suspend fun refundsForCharge(paymentRef: String): List<ChargeRefund>? = emptyList()
        override suspend fun invoicePaymentEvidence(invoiceId: String): InvoicePaymentEvidence? = null
        override suspend fun cancelActiveSubscriptions(customerId: String): Int = 0
    }

    private fun support(client: StripeClient) = StripeSupport(
        client = client,
        priceIds = mapOf(ProductCatalog.BASIC to "price_basic", ProductCatalog.PREMIUM to "price_premium"),
        webhookSecret = "whsec_test",
        successUrl = "tenshu://ok",
        cancelUrl = "tenshu://no",
        portalReturnUrl = "tenshu://back",
    )

    private fun appTest(stripe: StripeSupport?, block: suspend (HttpClient) -> Unit) = testApplication {
        application { module(store = store, stripe = stripe, now = { FIXED_NOW }) }
        block(client)
    }

    @Test
    fun checkout_knownProduct_returnsUrl() {
        val account = store.createAccount("buyer@b.com", Rail.Free, FIXED_NOW)
        val token = "buyer-session"
        store.createSession(SessionTokens.hash(token), account.id, FIXED_NOW, FIXED_NOW + 100_000)
        val fake = FakeStripeClient()
        appTest(support(fake)) { client ->
            val response = client.post("/commerce/checkout") {
                contentType(ContentType.Application.Json)
                setBody("""{"ownerId":"owner-1","productId":"${ProductCatalog.BASIC}","withdrawalAcknowledged":true,"tosVersion":"2026-08-06","sessionToken":"$token"}""")
            }
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(
                "https://checkout.stripe.com/c/pay/cs_1",
                json.decodeFromString<CheckoutResponse>(response.bodyAsText()).checkoutUrl,
            )
            assertEquals("price_basic", fake.lastCheckout?.priceId)
            assertEquals("owner-1", fake.lastCheckout?.ownerId)
            // The webhook grants by this, and the address on the hosted page is the account's own.
            assertEquals(account.id, fake.lastCheckout?.accountId)
            assertEquals("buyer@b.com", fake.lastCheckout?.customerEmail)
        }
    }

    /**
     * T-CB-16: no checkout without a signed-in buyer, native included. A session-less checkout let
     * Stripe collect a free-typed address, and the webhook then granted to whoever owned it.
     */
    @Test
    fun checkout_withoutASession_isUnauthorized_andNothingReachesStripe() {
        val fake = FakeStripeClient()
        appTest(support(fake)) { client ->
            for (session in listOf("", ",\"sessionToken\":\"\"", ",\"sessionToken\":\"not-a-session\"")) {
                val response = client.post("/commerce/checkout") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"ownerId":"owner-1","productId":"${ProductCatalog.BASIC}","withdrawalAcknowledged":true,"tosVersion":"2026-08-06"$session}""")
                }
                assertEquals(HttpStatusCode.Unauthorized, response.status, "body suffix: $session")
            }
            assertEquals(null, fake.lastCheckout)
        }
    }

    @Test
    fun checkout_withAnExpiredSession_isUnauthorized() {
        val account = store.createAccount("late@b.com", Rail.Free, FIXED_NOW - 10_000)
        store.createSession(SessionTokens.hash("old-session"), account.id, FIXED_NOW - 10_000, FIXED_NOW - 1)
        val fake = FakeStripeClient()
        appTest(support(fake)) { client ->
            val response = client.post("/commerce/checkout") {
                contentType(ContentType.Application.Json)
                setBody("""{"ownerId":"owner-1","productId":"${ProductCatalog.BASIC}","withdrawalAcknowledged":true,"tosVersion":"2026-08-06","sessionToken":"old-session"}""")
            }
            assertEquals(HttpStatusCode.Unauthorized, response.status)
            assertEquals(null, fake.lastCheckout)
        }
    }

    @Test
    fun checkout_unknownProduct_isBadRequest() = appTest(support(FakeStripeClient())) { client ->
        val response = client.post("/commerce/checkout") {
            contentType(ContentType.Application.Json)
            setBody("""{"ownerId":"owner-1","productId":"tenshu.drive.nonesuch","withdrawalAcknowledged":true,"tosVersion":"2026-08-06"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun checkout_stripeDisabled_isServiceUnavailable() = appTest(stripe = null) { client ->
        val response = client.post("/commerce/checkout") {
            contentType(ContentType.Application.Json)
            setBody("""{"ownerId":"owner-1","productId":"${ProductCatalog.BASIC}","withdrawalAcknowledged":true,"tosVersion":"2026-08-06"}""")
        }
        assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
    }

    @Test
    fun portal_withCustomer_returnsUrl() {
        val account = store.createAccount("a@b.com", Rail.Stripe, FIXED_NOW)
        store.attachStripeCustomer(account.id, "cus_1")
        val token = "session-token"
        store.createSession(SessionTokens.hash(token), account.id, FIXED_NOW, FIXED_NOW + 100_000)

        appTest(support(FakeStripeClient())) { client ->
            val response = client.post("/commerce/portal") {
                contentType(ContentType.Application.Json)
                setBody("""{"sessionToken":"$token"}""")
            }
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(
                "https://billing.stripe.com/p/session/bps_1",
                json.decodeFromString<PortalResponse>(response.bodyAsText()).portalUrl,
            )
        }
    }

    @Test
    fun portal_aCustomerDeletedAtStripe_isNotAnOutage() {
        val account = store.createAccount("gone@b.com", Rail.Stripe, FIXED_NOW)
        store.attachStripeCustomer(account.id, "cus_gone")
        store.createSession(SessionTokens.hash("session-gone"), account.id, FIXED_NOW, FIXED_NOW + 100_000)
        val fake = FakeStripeClient(portalUrl = null)

        appTest(support(fake)) { client ->
            suspend fun portal() = client.post("/commerce/portal") {
                contentType(ContentType.Application.Json)
                setBody("""{"sessionToken":"session-gone"}""")
            }.status
            assertEquals(HttpStatusCode.BadGateway, portal(), "an outage, also for somebody with nothing that bills")
            fake.customerGone = true
            assertEquals(HttpStatusCode.Conflict, portal())
        }
    }

    @Test
    fun portal_noCustomer_isConflict() {
        val account = store.createAccount("c@d.com", Rail.Free, FIXED_NOW)
        val token = "session-token-2"
        store.createSession(SessionTokens.hash(token), account.id, FIXED_NOW, FIXED_NOW + 100_000)

        appTest(support(FakeStripeClient())) { client ->
            val response = client.post("/commerce/portal") {
                contentType(ContentType.Application.Json)
                setBody("""{"sessionToken":"$token"}""")
            }
            assertEquals(HttpStatusCode.Conflict, response.status)
        }
    }

    @Test
    fun portal_invalidSession_isUnauthorized() = appTest(support(FakeStripeClient())) { client ->
        val response = client.post("/commerce/portal") {
            contentType(ContentType.Application.Json)
            setBody("""{"sessionToken":"nope"}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    private companion object {
        const val FIXED_NOW = 1_700_000_000_000L
    }

    private fun buyer(email: String): Pair<String, String> {
        val account = store.createAccount(email, Rail.Free, FIXED_NOW)
        store.createSession(SessionTokens.hash("s-$email"), account.id, FIXED_NOW, FIXED_NOW + 100_000)
        return account.id to "s-$email"
    }

    private suspend fun HttpClient.buy(session: String, product: String = ProductCatalog.BASIC) = post("/commerce/checkout") {
        contentType(ContentType.Application.Json)
        setBody("""{"ownerId":"owner-1","productId":"$product","withdrawalAcknowledged":true,"tosVersion":"2026-08-06","sessionToken":"$session"}""")
    }

    /** Two payable pages are two subscriptions: the checks before them see nothing until one is paid. */
    @Test
    fun aSecondCheckout_endsTheFirst_soOnlyOnePageCanBePaid() {
        val (accountId, session) = buyer("twice@b.com")
        val fake = FakeStripeClient()
        appTest(support(fake)) { client ->
            assertEquals(HttpStatusCode.OK, client.buy(session).status)
            assertEquals(emptyList(), fake.ended)
            assertEquals("cs_1", store.openCheckoutSession(accountId))
            assertEquals(HttpStatusCode.OK, client.buy(session).status)
            assertEquals(listOf("cs_1"), fake.ended)
        }
    }

    /** The webhook may be late, and the account has no customer to ask about yet. */
    @Test
    fun aSecondCheckout_afterTheFirstWasPaid_isRefused_beforeTheWebhookArrives() {
        val (_, session) = buyer("paid@b.com")
        val fake = FakeStripeClient()
        appTest(support(fake)) { client ->
            client.buy(session)
            fake.lastCheckout = null
            fake.end = CheckoutEnd.Completed("cus_new")
            fake.subscriptions = listOf(BillingSubscription("sub_1", listOf("price_basic")))
            val same = client.buy(session)
            assertEquals(HttpStatusCode.Conflict to true, same.status to ("already_subscribed" in same.bodyAsText()))
            val other = client.buy(session, ProductCatalog.PREMIUM)
            assertEquals(HttpStatusCode.Conflict to true, other.status to ("plan_change_required" in other.bodyAsText()))
            assertEquals(listOf("cus_new", "cus_new"), fake.billingAskedOf)
            assertEquals(null, fake.lastCheckout)
            // Bought, and cancelled since: a new purchase is fine.
            fake.subscriptions = emptyList()
            assertEquals(HttpStatusCode.OK, client.buy(session).status)
        }
    }

    /**
     * A bank debit that failed, or is still under way: no event has told us of the buyer, and the refusal sends them to
     * the portal. Without a customer the portal has nothing for them, and they can neither pay nor buy again.
     */
    @Test
    fun aBuyerRefusedOverAnUnpaidPurchase_reachesThePortal() {
        val (accountId, session) = buyer("debit@b.com")
        store.setStoreRail(accountId, Rail.IapGoogle, "tok")
        val fake = FakeStripeClient()
        appTest(support(fake)) { client ->
            client.buy(session)
            fake.end = CheckoutEnd.Completed("cus_debit")
            fake.subscriptions = listOf(BillingSubscription("sub_1", listOf("price_basic")))
            assertEquals(HttpStatusCode.Conflict, client.buy(session).status)
            val portal = client.post("/commerce/portal") {
                contentType(ContentType.Application.Json)
                setBody("""{"sessionToken":"$session"}""")
            }
            assertEquals(HttpStatusCode.OK, portal.status)
            assertEquals(Rail.IapGoogle, store.findAccountById(accountId)?.rail, "nothing is paid, so nothing replaced the Google plan")
        }
    }

    /** Both see the same earlier page, or none, unless one waits for the other. */
    @Test
    fun twoCheckoutsAtOnce_leaveOnePage() {
        val (accountId, session) = buyer("both@b.com")
        val fake = FakeStripeClient()
        val firstIsCreating = CompletableDeferred<Unit>()
        val goOn = CompletableDeferred<Unit>()
        fake.whileCreating = { firstIsCreating.complete(Unit); goOn.await() }
        appTest(support(fake)) { client ->
            coroutineScope {
                val first = async { client.buy(session) }
                firstIsCreating.await()
                val second = async(start = CoroutineStart.UNDISPATCHED) { client.buy(session) }
                goOn.complete(Unit)
                assertEquals(listOf(HttpStatusCode.OK, HttpStatusCode.OK), listOf(first, second).map { it.await().status })
            }
            assertEquals(listOf("cs_1"), fake.ended)
            assertEquals("cs_2", store.openCheckoutSession(accountId))
        }
    }

    /** The closure has looked for open pages already, so nothing else would ever end this one. */
    @Test
    fun aPageMadeWhileTheAccountClosed_isEnded_andNotHandedOut() {
        val (accountId, session) = buyer("closing@b.com")
        val fake = FakeStripeClient()
        fake.whileCreating = { store.closeAccount(accountId, FIXED_NOW) }
        appTest(support(fake)) { client ->
            assertEquals(HttpStatusCode.BadGateway, client.buy(session).status)
            assertEquals(listOf("cs_1"), fake.ended)
            assertEquals(null, store.openCheckoutSession(accountId))
        }
    }

    /** Another instance of the service, during a deploy: the lock is per process, the account row is not. */
    @Test
    fun aPageMadeWhileAnotherInstanceSoldOne_isEnded() {
        val (accountId, session) = buyer("deploy@b.com")
        val fake = FakeStripeClient()
        fake.whileCreating = { store.replaceOpenCheckoutSession(accountId, expected = null, sessionId = "cs_other") }
        appTest(support(fake)) { client ->
            assertEquals(HttpStatusCode.BadGateway, client.buy(session).status)
            assertEquals(listOf("cs_1"), fake.ended)
            assertEquals("cs_other", store.openCheckoutSession(accountId))
        }
    }

    @Test
    fun aSecondCheckout_whenTheFirstCannotBeEnded_isRefused() {
        val (_, session) = buyer("outage@b.com")
        val fake = FakeStripeClient()
        appTest(support(fake)) { client ->
            client.buy(session)
            fake.lastCheckout = null
            fake.end = null
            assertEquals(HttpStatusCode.BadGateway, client.buy(session).status)
            assertEquals(null, fake.lastCheckout)
        }
    }

    /**
     * A finished page whose subscription has ended already (a debit that failed): the account has its customer only since
     * this very request, and a purchase under a second one is reached by no check, no portal and no closure.
     */
    @Test
    fun aPurchaseAfterAFinishedOne_isMadeUnderTheSameCustomer() {
        val (accountId, session) = buyer("again@b.com")
        val fake = FakeStripeClient()
        appTest(support(fake)) { client ->
            client.buy(session)
            assertEquals("again@b.com", fake.lastCheckout?.customerEmail)
            fake.end = CheckoutEnd.Completed("cus_first")

            assertEquals(HttpStatusCode.OK, client.buy(session).status)

            assertEquals("cus_first", fake.lastCheckout?.customerId)
            assertEquals("cus_first", store.findAccountById(accountId)?.stripeCustomerId)
        }
    }

    /** Every start costs calls on the one Stripe key, whose rate limit all customers share. */
    @Test
    fun oneAccount_startsOnlySoManyCheckoutsAnHour_andStillReachesThePortal() {
        val (accountId, session) = buyer("busy@b.com")
        val (_, other) = buyer("calm@b.com")
        store.attachStripeCustomer(accountId, "cus_busy")
        val fake = FakeStripeClient()
        var now = FIXED_NOW
        testApplication {
            application { module(store = store, stripe = support(fake), now = { now }) }
            repeat(STRIPE_STARTS_PER_HOUR) { assertEquals(HttpStatusCode.OK, client.buy(session).status) }
            fake.billingAskedOf.clear()
            val over = client.buy(session)
            assertEquals(HttpStatusCode.TooManyRequests to true, over.status to ("rate_limited" in over.bodyAsText()))
            assertEquals(emptyList(), fake.billingAskedOf, "refused before Stripe is asked anything")
            assertEquals(HttpStatusCode.OK, client.buy(other).status)

            suspend fun portal() = client.post("/commerce/portal") {
                contentType(ContentType.Application.Json)
                setBody("""{"sessionToken":"$session"}""")
            }.status
            repeat(STRIPE_STARTS_PER_HOUR) { assertEquals(HttpStatusCode.OK, portal()) }
            assertEquals(HttpStatusCode.TooManyRequests, portal())

            now += 60 * 60 * 1_000L
            store.createSession(SessionTokens.hash(session), accountId, now, now + 100_000)
            assertEquals(HttpStatusCode.OK, client.buy(session).status)
            assertEquals(HttpStatusCode.OK, portal())
        }
    }
}
