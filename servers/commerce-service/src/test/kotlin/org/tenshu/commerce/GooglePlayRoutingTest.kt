package org.tenshu.commerce

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.yield
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.async
import org.tenshu.commerce.play.GooglePlayClient
import org.tenshu.commerce.play.PlayLookup
import org.tenshu.commerce.play.PlaySubscription
import org.tenshu.commerce.routing.BillingResponse
import org.tenshu.commerce.routing.GooglePlaySupport
import org.tenshu.commerce.routing.PLAY_CHECKS_PER_HOUR
import org.tenshu.commerce.routing.StripeSupport
import org.tenshu.commerce.store.EntitlementHistory
import org.tenshu.commerce.store.EntitlementSource
import org.tenshu.commerce.store.CommerceStore
import org.tenshu.commerce.store.InMemoryCommerceStore
import org.tenshu.commerce.store.Rail
import org.tenshu.commerce.stripe.BillingSubscription
import org.tenshu.commerce.stripe.ChargeRefund
import org.tenshu.commerce.stripe.CheckoutSession
import org.tenshu.commerce.stripe.CheckoutSessionRequest
import org.tenshu.commerce.stripe.InvoicePaymentEvidence
import org.tenshu.commerce.stripe.StripeClient
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Google Play rail (`commerce-store-link-out.md` P2): verify, notifications, and the D6 switches
 * between Google and Stripe in both directions.
 */
class GooglePlayRoutingTest {

    private val store = InMemoryCommerceStore()

    private class FakePlay : GooglePlayClient {
        val subscriptions = mutableMapOf<String, PlaySubscription>()
        var failLookups = false
        var failRevoke = false
        var failAcknowledge = false
        val acknowledged = mutableListOf<String>()
        val revoked = mutableListOf<String>()

        var lookups = 0
        var whileLookingUp: suspend (String) -> Unit = {}

        override suspend fun subscription(purchaseToken: String): PlayLookup {
            lookups++
            whileLookingUp(purchaseToken)
            if (failLookups) return PlayLookup.Failed
            return subscriptions[purchaseToken]?.let { PlayLookup.Found(it) } ?: PlayLookup.NotFound
        }

        override suspend fun acknowledge(subscriptionId: String, purchaseToken: String): Boolean {
            if (failAcknowledge) return false
            acknowledged += purchaseToken
            subscriptions.computeIfPresent(purchaseToken) { _, s -> s.copy(acknowledged = true) }
            return true
        }

        override suspend fun revokeWithProratedRefund(purchaseToken: String): Boolean {
            if (failRevoke) return false
            revoked += purchaseToken
            subscriptions.computeIfPresent(purchaseToken) { _, s -> s.copy(state = "SUBSCRIPTION_STATE_REVOKED") }
            return true
        }

        var failCancel = false
        val cancelled = mutableListOf<String>()

        override suspend fun cancelRenewals(purchaseToken: String): Boolean {
            if (failCancel) return false
            cancelled += purchaseToken
            subscriptions.computeIfPresent(purchaseToken) { _, s -> s.copy(state = "SUBSCRIPTION_STATE_CANCELED") }
            return true
        }
    }

    private class RecordingStripe : StripeClient {
        var billing: List<BillingSubscription> = emptyList()
        /** What bills per customer of a purchase that arrives as an event; [billing] for everybody else. */
        val billingOf = mutableMapOf<String, List<BillingSubscription>>()
        var down = false
        var evidence: InvoicePaymentEvidence? = null
        val railSwitches = mutableListOf<String>()
        override suspend fun createCheckoutSession(request: CheckoutSessionRequest): CheckoutSession? = CheckoutSession("cs_1", "https://checkout.example/cs")
        override suspend fun createPortalSession(customerId: String, returnUrl: String): String? = null
        override suspend fun billingSubscriptions(customerId: String): List<BillingSubscription>? = 
            (billingOf[customerId] ?: if (customerId.startsWith("cus_evt")) listOf(BillingSubscription("sub_$customerId", emptyList())) else billing)
                .takeUnless { down }
        override suspend fun refundsForCharge(paymentRef: String): List<ChargeRefund>? = emptyList()
        override suspend fun invoicePaymentEvidence(invoiceId: String): InvoicePaymentEvidence? = evidence
        override suspend fun cancelActiveSubscriptions(customerId: String): Int = 0
        override suspend fun refundUnusedAndCancel(customerId: String, nowMs: Long): Long {
            railSwitches += customerId
            billing = emptyList()
            return 150
        }
    }

    private val play = FakePlay()
    private val stripeClient = RecordingStripe()
    private val support = GooglePlaySupport(play, GooglePlayConfig.DEFAULT_PRODUCTS, rtdnToken = "rtdn-secret")
    private val stripe = StripeSupport(
        client = stripeClient,
        priceIds = mapOf(ProductCatalog.BASIC to "price_basic", ProductCatalog.PREMIUM to "price_premium"),
        webhookSecret = WEBHOOK_SECRET,
        successUrl = "tenshu://ok",
        cancelUrl = "tenshu://no",
        portalReturnUrl = "tenshu://back",
    )

    private fun appTest(block: suspend (HttpClient) -> Unit) = testApplication {
        application { module(store = store, stripe = stripe, googlePlay = support, now = { FIXED_NOW }) }
        block(client)
    }

    /** A signed-in account bound to [ownerId]; returns (accountId, session token). */
    private fun signedIn(email: String, ownerId: String = "owner-$email"): Pair<String, String> {
        val account = store.createAccount(email, Rail.Free, FIXED_NOW)
        store.bindOwner(account.id, ownerId, FIXED_NOW)
        val token = "session-$email"
        store.createSession(SessionTokens.hash(token), account.id, FIXED_NOW, FIXED_NOW + DAY)
        return account.id to token
    }

    private fun purchase(
        token: String,
        accountId: String,
        productId: String = ProductCatalog.BASIC,
        expiry: Long = FIXED_NOW + MONTH,
        replaces: String? = null,
    ) {
        play.subscriptions[token] = PlaySubscription(
            state = "SUBSCRIPTION_STATE_ACTIVE", productId = productId, expiryMs = expiry,
            obfuscatedAccountId = accountId, acknowledged = false, linkedPurchaseToken = replaces,
        )
    }

    private suspend fun HttpClient.billing(session: String, rail: String): BillingResponse =
        kotlinx.serialization.json.Json { ignoreUnknownKeys = true }.decodeFromString(
            post("/commerce/account/billing") {
                contentType(ContentType.Application.Json)
                setBody("""{"sessionToken":"$session","rail":"$rail"}""")
            }.bodyAsText(),
        )

    private suspend fun HttpClient.verify(session: String, purchaseToken: String): HttpResponse =
        post("/commerce/iap/google/verify") {
            contentType(ContentType.Application.Json)
            setBody("""{"sessionToken":"$session","purchaseToken":"$purchaseToken"}""")
        }

    private suspend fun HttpClient.rtdn(purchaseToken: String, voided: Boolean = false, secret: String = "rtdn-secret"): HttpResponse {
        val inner = if (voided) {
            """{"packageName":"p","voidedPurchaseNotification":{"purchaseToken":"$purchaseToken"}}"""
        } else {
            """{"packageName":"p","subscriptionNotification":{"notificationType":2,"purchaseToken":"$purchaseToken","subscriptionId":"x"}}"""
        }
        val data = Base64.getEncoder().encodeToString(inner.toByteArray())
        return post("/commerce/iap/google/rtdn?token=$secret") {
            contentType(ContentType.Application.Json)
            setBody("""{"message":{"data":"$data","messageId":"1"},"subscription":"s"}""")
        }
    }

    private fun current(accountId: String) = store.currentEntitlement(accountId, FIXED_NOW + 1)

    @Test
    fun verify_booksTheGrantUntilExpiry_andAcknowledges() {
        val (accountId, session) = signedIn("a@example.com")
        purchase("tok-1", accountId)
        appTest { client ->
            assertEquals(HttpStatusCode.OK, client.verify(session, "tok-1").status)
        }
        val grant = assertNotNull(current(accountId))
        assertEquals(ProductCatalog.BASIC, grant.productId)
        assertEquals(EntitlementSource.IapGoogle, grant.source)
        assertEquals(FIXED_NOW + MONTH, grant.validUntil)
        assertEquals(listOf("tok-1"), play.acknowledged)
        assertEquals(Rail.IapGoogle, store.findAccountById(accountId)?.rail)
    }

    @Test
    fun verify_isIdempotent() {
        val (accountId, session) = signedIn("idem@example.com")
        purchase("tok-i", accountId)
        appTest { client ->
            client.verify(session, "tok-i")
            assertEquals(HttpStatusCode.OK, client.verify(session, "tok-i").status)
        }
        assertEquals(1, store.listEntitlementHistory(accountId).count { it.source == EntitlementSource.IapGoogle })
        assertEquals(listOf("tok-i"), play.acknowledged, "already acknowledged: not again")
    }

    /** ⚠⚠ The status is the contract: the app repeats a purchase after a 5xx, and gives it up for good after any 4xx. */
    @Test
    fun verify_hasABudgetPerAccount_andPastItAsksForARetryWithoutAskingPlay() {
        val (_, session) = signedIn("busy@example.com")
        val (otherId, other) = signedIn("other@example.com")
        purchase("tok-o", otherId)
        var now = FIXED_NOW
        testApplication {
            application { module(store = store, stripe = stripe, googlePlay = support, now = { now }) }
            repeat(PLAY_CHECKS_PER_HOUR) { assertEquals(HttpStatusCode.BadRequest, client.verify(session, "unknown-$it").status) }
            val asked = play.lookups
            val over = client.verify(session, "unknown")
            assertEquals(HttpStatusCode.ServiceUnavailable to true, over.status to ("rate_limited" in over.bodyAsText()))
            assertEquals(asked, play.lookups, "refused before Play is asked anything")
            assertEquals(HttpStatusCode.OK, client.verify(other, "tok-o").status)
            assertEquals(HttpStatusCode.OK, client.rtdn("tok-o").status, "Play's own notifications have no budget")

            now += 60 * 60 * 1_000L
            assertEquals(HttpStatusCode.BadRequest, client.verify(session, "unknown").status)
        }
    }

    @Test
    fun verify_aPurchaseForAnotherAccount_isRefusedAndNotAcknowledged() {
        val (_, session) = signedIn("thief@example.com")
        val (victim, _) = signedIn("victim@example.com")
        purchase("tok-v", victim)
        appTest { client ->
            val response = client.verify(session, "tok-v")
            assertEquals(HttpStatusCode.Forbidden, response.status)
            assertTrue("account_mismatch" in response.bodyAsText())
        }
        assertTrue(play.acknowledged.isEmpty())
    }

    @Test
    fun verify_overAnApplePlan_isRefusedAndLeftForPlayToRefund() {
        val (accountId, session) = signedIn("apple@example.com")
        store.appendEntitlementHistory(grant(accountId, ProductCatalog.BASIC, EntitlementSource.IapApple))
        purchase("tok-a", accountId, ProductCatalog.PREMIUM)
        appTest { client ->
            val response = client.verify(session, "tok-a")
            assertEquals(HttpStatusCode.Conflict, response.status)
            assertTrue("billed_by_apple" in response.bodyAsText())
        }
        assertTrue(play.acknowledged.isEmpty(), "unacknowledged ⇒ Play refunds it within three days")
    }

    @Test
    fun verify_anUpgradeFromStripe_refundsAndCancelsStripe() {
        val (accountId, session) = signedIn("switch@example.com")
        store.attachStripeCustomer(accountId, "cus_s")
        store.appendEntitlementHistory(grant(accountId, ProductCatalog.BASIC, EntitlementSource.Stripe))
        stripeClient.billing = listOf(BillingSubscription("sub_1", listOf("price_basic")))
        purchase("tok-s", accountId, ProductCatalog.PREMIUM)
        appTest { client ->
            assertEquals(HttpStatusCode.OK, client.verify(session, "tok-s").status)
        }
        assertEquals(listOf("cus_s"), stripeClient.railSwitches)
        assertEquals(EntitlementSource.IapGoogle, current(accountId)?.source)
        assertTrue(
            store.listEntitlementHistory(accountId).none { it.source == EntitlementSource.Stripe && it.validUntil > FIXED_NOW },
            "the Stripe grant ends with the subscription",
        )
    }

    /** ⚠⚠ The person paid Google, and only the app's plan page would ask again: without the sweep Stripe bills on beside it. */
    @Test
    fun aSwitchFromStripeThatStripeDidNotHear_isFinishedByTheSweep() {
        val (accountId, session) = signedIn("owed@example.com")
        store.attachStripeCustomer(accountId, "cus_o")
        store.appendEntitlementHistory(grant(accountId, ProductCatalog.BASIC, EntitlementSource.Stripe))
        stripeClient.billing = listOf(BillingSubscription("sub_1", listOf("price_basic")))
        purchase("tok-o", accountId, ProductCatalog.PREMIUM)
        stripeClient.down = true
        appTest { client -> assertEquals(HttpStatusCode.BadGateway, client.verify(session, "tok-o").status) }
        fun sweep(atMs: Long = FIXED_NOW + 1) = kotlinx.coroutines.runBlocking { SubscriptionCanceller(store, stripeClient, play, { atMs }).sweepOnce(DAY) }

        assertEquals(1, sweep().failed)
        assertEquals(emptyList(), stripeClient.railSwitches)
        stripeClient.down = false
        assertEquals(1, sweep().reconciled)

        assertEquals(listOf("cus_o"), stripeClient.railSwitches)
        assertEquals(EntitlementSource.IapGoogle, store.currentEntitlement(accountId, FIXED_NOW + 1)?.source)
        assertEquals(0, sweep().examined, "done once")
    }

    private fun sweepNow() = kotlinx.coroutines.runBlocking { SubscriptionCanceller(store, stripeClient, play, { FIXED_NOW + 1 }).sweepOnce(DAY) }

    /** ⚠⚠ Play refunds what nobody acknowledged within three days; stopping Stripe first would leave the person with nothing. */
    @Test
    fun theSweep_acknowledgesTheGooglePurchase_beforeItStopsStripe() {
        val (accountId, session) = signedIn("ack@example.com")
        store.attachStripeCustomer(accountId, "cus_ack")
        store.appendEntitlementHistory(grant(accountId, ProductCatalog.BASIC, EntitlementSource.Stripe))
        stripeClient.billing = listOf(BillingSubscription("sub_1", listOf("price_basic")))
        purchase("tok-ack", accountId, ProductCatalog.PREMIUM)
        play.failAcknowledge = true
        appTest { client -> assertEquals(HttpStatusCode.BadGateway, client.verify(session, "tok-ack").status) }

        assertEquals(1, sweepNow().failed)
        assertEquals(emptyList(), stripeClient.railSwitches)
        play.failAcknowledge = false
        assertEquals(1, sweepNow().reconciled)
        assertEquals(listOf("tok-ack") to listOf("cus_ack"), play.acknowledged to stripeClient.railSwitches)

        // Play says that the Google plan is over, or cancelled, whatever our ledger still says.
        store.appendEntitlementHistory(grant(accountId, ProductCatalog.BASIC, EntitlementSource.Stripe))
        stripeClient.billing = listOf(BillingSubscription("sub_2", listOf("price_basic")))
        for (state in listOf("SUBSCRIPTION_STATE_EXPIRED", "SUBSCRIPTION_STATE_CANCELED")) {
            play.subscriptions["tok-ack"] = play.subscriptions.getValue("tok-ack").copy(state = state)
            assertEquals(0, sweepNow().examined, state)
            assertEquals(1, stripeClient.railSwitches.size, state)
        }
    }

    /** A late invoice or a bank debit can pay a Stripe period after its subscription was cancelled. Nobody would refund it. */
    @Test
    fun theSweep_leavesAPaidStripePeriodAlone_whenNothingBillsThereAnyMore() {
        val (accountId, session) = signedIn("late@example.com")
        store.attachStripeCustomer(accountId, "cus_late")
        purchase("tok-late", accountId, ProductCatalog.BASIC)
        appTest { client -> assertEquals(HttpStatusCode.OK, client.verify(session, "tok-late").status) }
        store.appendEntitlementHistory(grant(accountId, ProductCatalog.PREMIUM, EntitlementSource.Stripe))

        assertEquals(0, sweepNow().examined)
        assertEquals(ProductCatalog.PREMIUM, store.currentEntitlement(accountId, FIXED_NOW + 1)?.productId)
    }

    /** ⚠⚠ The first delivery granted and could not book; the person moved to Google before the second. */
    @Test
    fun anInvoiceThatComesBackOnlyToBeBooked_leavesTheGooglePlanAlone() {
        val (accountId, session) = signedIn("back2@example.com")
        val payload = invoicePaid("evt_b", "back2@example.com", accountId, productId = ProductCatalog.BASIC)
            .replace("\"type\":\"invoice.paid\"", "\"type\":\"invoice.paid\",\"created\":${FIXED_NOW / 1000}")
        purchase("tok-b", accountId, ProductCatalog.PREMIUM)
        appTest { client ->
            assertEquals(HttpStatusCode.ServiceUnavailable, client.postWebhook(payload).status)
            assertEquals(HttpStatusCode.OK, client.verify(session, "tok-b").status)
            stripeClient.evidence = InvoicePaymentEvidence("pi_b", "DE")
            assertEquals(HttpStatusCode.OK, client.postWebhook(payload).status)
        }
        assertEquals(emptyList(), play.revoked)
        assertEquals(EntitlementSource.IapGoogle to Rail.IapGoogle, current(accountId)?.source to store.findAccountById(accountId)?.rail)
        assertEquals("pi_b", store.allInvoices().single().paymentRef)
    }

    @Test
    fun aFirstInvoiceForAPeriodThatIsOver_leavesTheGooglePlanAlone() {
        val (accountId, session) = signedIn("over2@example.com")
        purchase("tok-v", accountId, ProductCatalog.BASIC)
        stripeClient.evidence = InvoicePaymentEvidence("pi_v", "DE")
        val old = FIXED_NOW / 1000 - 40 * 86_400
        val payload = invoicePaid("evt_v", "over2@example.com", accountId)
            .replace("\"start\":${FIXED_NOW / 1000},\"end\":${(FIXED_NOW + MONTH) / 1000}", "\"start\":${old - 86_400},\"end\":$old")
        appTest { client ->
            client.verify(session, "tok-v")
            assertEquals(HttpStatusCode.OK, client.postWebhook(payload).status)
        }
        assertEquals(emptyList(), play.revoked)
        assertEquals(EntitlementSource.IapGoogle, current(accountId)?.source)
    }

    /** ⚠⚠ The Stripe plan is all the person has once the Google one is over. */
    @Test
    fun theSweep_leavesAStripePlanAlone_whereNoGooglePlanRunsBesideIt() {
        val (over, _) = signedIn("over@example.com")
        store.attachStripeCustomer(over, "cus_over")
        store.setStoreRail(over, Rail.IapGoogle, "tok-over")
        store.appendEntitlementHistory(grant(over, ProductCatalog.PREMIUM, EntitlementSource.Stripe))
        store.appendEntitlementHistory(grant(over, ProductCatalog.BASIC, EntitlementSource.IapGoogle).copy(validUntil = FIXED_NOW))
        val (back, _) = signedIn("back@example.com")
        store.setStoreRail(back, Rail.IapGoogle, "tok-back")
        listOf(EntitlementSource.Stripe, EntitlementSource.IapGoogle).forEach { store.appendEntitlementHistory(grant(back, ProductCatalog.BASIC, it)) }
        store.attachStripeCustomer(back, "cus_back")
        stripeClient.billing = listOf(BillingSubscription("sub_1", listOf("price_premium")))

        val report = kotlinx.coroutines.runBlocking { SubscriptionCanceller(store, stripeClient, play, { FIXED_NOW + 1 }).sweepOnce(DAY) }

        assertEquals(0, report.examined)
        assertEquals(emptyList(), stripeClient.railSwitches)
    }

    @Test
    fun verify_theSameOrALowerPlanThanStripe_isRefused() {
        val (accountId, session) = signedIn("down@example.com")
        store.attachStripeCustomer(accountId, "cus_d")
        store.appendEntitlementHistory(grant(accountId, ProductCatalog.PREMIUM, EntitlementSource.Stripe))
        purchase("tok-d", accountId, ProductCatalog.BASIC)
        appTest { client ->
            val response = client.verify(session, "tok-d")
            assertEquals(HttpStatusCode.Conflict, response.status)
            assertTrue("not_an_upgrade" in response.bodyAsText())
        }
        assertTrue(stripeClient.railSwitches.isEmpty())
    }

    @Test
    fun verify_whenPlayIsDown_isRetryable() {
        val (_, session) = signedIn("down2@example.com")
        play.failLookups = true
        appTest { client -> assertEquals(HttpStatusCode.BadGateway, client.verify(session, "tok-x").status) }
    }

    @Test
    fun rtdn_aRenewalExtendsTheGrant() {
        val (accountId, session) = signedIn("renew@example.com")
        purchase("tok-r", accountId)
        appTest { client ->
            client.verify(session, "tok-r")
            play.subscriptions["tok-r"] = play.subscriptions.getValue("tok-r").copy(expiryMs = FIXED_NOW + 2 * MONTH)
            assertEquals(HttpStatusCode.OK, client.rtdn("tok-r").status)
        }
        assertEquals(FIXED_NOW + 2 * MONTH, current(accountId)?.validUntil)
    }

    @Test
    fun rtdn_aRefundEndsTheGrantNow() {
        val (accountId, session) = signedIn("refund@example.com")
        purchase("tok-f", accountId)
        appTest { client ->
            client.verify(session, "tok-f")
            // A refund that ends the subscription: the re-read says revoked, and that decides.
            play.subscriptions["tok-f"] = play.subscriptions.getValue("tok-f").copy(state = "SUBSCRIPTION_STATE_REVOKED")
            assertEquals(HttpStatusCode.OK, client.rtdn("tok-f", voided = true).status)

        }
        assertNull(current(accountId), "nothing left: the account had no Free row in this test")
    }

    @Test
    fun rtdn_anOldTokenNeverEndsTheCurrentPlan() {
        val (accountId, session) = signedIn("upgrade@example.com")
        purchase("tok-old", accountId, ProductCatalog.BASIC)
        purchase("tok-new", accountId, ProductCatalog.PREMIUM, replaces = "tok-old")

        appTest { client ->
            client.verify(session, "tok-old")
            client.verify(session, "tok-new")
            // Play replaced the Basic purchase; the old token now reports expired.
            play.subscriptions["tok-old"] = play.subscriptions.getValue("tok-old").copy(state = "SUBSCRIPTION_STATE_EXPIRED")
            assertEquals(HttpStatusCode.OK, client.rtdn("tok-old").status)
        }
        assertEquals(ProductCatalog.PREMIUM, current(accountId)?.productId)
    }

    @Test
    fun rtdn_wrongSecret_isUnauthorized_andPlayDown_asksForRedelivery() {
        val (accountId, session) = signedIn("sec@example.com")
        purchase("tok-q", accountId)
        appTest { client ->
            client.verify(session, "tok-q")
            assertEquals(HttpStatusCode.Unauthorized, client.rtdn("tok-q", secret = "nope").status)
            play.failLookups = true
            assertEquals(HttpStatusCode.ServiceUnavailable, client.rtdn("tok-q").status)
        }
    }

    @Test
    fun aStripePurchaseOverAGooglePlan_revokesGoogleBeforeBooking() {
        val (accountId, session) = signedIn("buyer@example.com")
        purchase("tok-g", accountId)
        appTest { client ->
            client.verify(session, "tok-g")
            val response = client.postWebhook(invoicePaid("evt_g", "buyer@example.com", accountId))
            assertEquals(HttpStatusCode.OK, response.status)
        }
        assertEquals(listOf("tok-g"), play.revoked)
        assertEquals(EntitlementSource.Stripe, current(accountId)?.source)
    }

    /**
     * ⚠⚠ After a restore every Stripe event is sent again, and the database does not know them. Somebody who bought on
     * Stripe, moved to Google and was paid back must keep the plan that renews.
     */
    @Test
    fun aStripePurchaseThatNoLongerBills_isBooked_andLeavesTheGooglePlanRunning() {
        val (accountId, session) = signedIn("back@example.com")
        purchase("tok-b", accountId)
        appTest { client ->
            client.verify(session, "tok-b")
            stripeClient.billingOf["cus_over"] = emptyList()
            assertEquals(HttpStatusCode.OK, client.postWebhook(checkoutSession("evt_over_cs", "back@example.com", accountId, "paid", customer = "cus_over")).status)
            val invoice = invoicePaid("evt_over", "back@example.com", accountId, customer = "cus_over")
            stripeClient.down = true
            assertEquals(HttpStatusCode.ServiceUnavailable, client.postWebhook(invoice).status, "unknown is not over")
            stripeClient.down = false
            assertEquals(HttpStatusCode.OK, client.postWebhook(invoice).status)
        }
        assertEquals(emptyList(), play.revoked)
        assertEquals(EntitlementSource.IapGoogle, current(accountId)?.source)
        assertFalse(store.listEntitlementHistory(accountId).any { it.source == EntitlementSource.Stripe })
        assertEquals(Rail.IapGoogle, store.findAccountById(accountId)?.rail)
        assertEquals(1, store.allInvoices().count { it.accountId == accountId }, "the sale was one, and belongs in the books")
    }

    /**
     * The invoice of a Stripe plan left behind can be paid long after the move to Google. It buys no plan, so it must
     * not stop the one the person is on, nor make Stripe the rail a later purchase looks at.
     */
    @Test
    fun aLateInvoiceOfAnEarlierStripePlan_leavesTheGooglePlanRunning() {
        val (accountId, session) = signedIn("moved@example.com")
        store.attachStripeCustomer(accountId, "cus_left")
        purchase("tok-m", accountId)
        appTest { client ->
            client.verify(session, "tok-m")
            for (reason in listOf("subscription_cycle", "subscription_update", "manual")) {
                val late = invoicePaid("evt_$reason", "moved@example.com", accountId, customer = "cus_left", reason = reason)
                assertEquals(HttpStatusCode.OK, client.postWebhook(late).status)
                assertEquals(emptyList(), play.revoked, reason)
                assertEquals(Rail.IapGoogle, store.findAccountById(accountId)?.rail, reason)
            }
        }
    }

    /**
     * T-CB-16: paying under someone else's address must not stop THEIR Google subscription. The
     * event names the victim only by email, so it is tied to no account and touches none.
     */
    @Test
    fun aStripePurchaseUnderAnotherAccountsEmail_revokesNothingAndGrantsNothing() {
        val (accountId, session) = signedIn("victim@example.com")
        purchase("tok-v", accountId)
        appTest { client ->
            client.verify(session, "tok-v")
            val response = client.postWebhook(invoicePaid("evt_v", "victim@example.com", accountId = null))
            assertEquals(HttpStatusCode.OK, response.status)
        }
        assertTrue(play.revoked.isEmpty(), "the victim's Google plan must keep running")
        assertEquals(EntitlementSource.IapGoogle, current(accountId)?.source)
        assertFalse(store.listEntitlementHistory(accountId).any { it.source == EntitlementSource.Stripe })
        assertTrue(store.allInvoices().none { it.accountId == accountId })
        assertEquals(null, store.findAccountById(accountId)?.stripeCustomerId)
    }

    @Test
    fun aStripePurchaseOverAGooglePlan_whenRevokeFails_booksNothingAndAsksForRedelivery() {
        val (accountId, session) = signedIn("fail@example.com")
        purchase("tok-h", accountId)
        appTest { client ->
            client.verify(session, "tok-h")
            play.failRevoke = true
            assertEquals(HttpStatusCode.ServiceUnavailable, client.postWebhook(invoicePaid("evt_h", "fail@example.com", accountId)).status)
        }
        assertTrue(store.allInvoices().none { it.accountId == accountId }, "no invoice before Google is stopped")
        assertFalse(store.listEntitlementHistory(accountId).any { it.source == EntitlementSource.Stripe })
    }

    /**
     * ⚠⚠ The Google stop refunds and revokes a live subscription, and it runs before anything is
     * booked. A checkout that completed without its payment (a delayed method) must not reach it:
     * the buyer would lose the plan they hold for one they have not paid for.
     */
    @Test
    fun anUnpaidStripeCheckoutOverAGooglePlan_revokesNothing_untilItIsPaid() {
        val (accountId, session) = signedIn("sepa@example.com")
        purchase("tok-sepa", accountId)
        appTest { client ->
            client.verify(session, "tok-sepa")

            val unpaid = client.postWebhook(checkoutSession("evt_sepa", "sepa@example.com", accountId, "unpaid"))
            assertEquals(HttpStatusCode.OK, unpaid.status)
            assertTrue(play.revoked.isEmpty(), "nothing was paid, so nothing replaces the Google plan")
            assertEquals(EntitlementSource.IapGoogle, current(accountId)?.source)

            // The control: the same session once paid does stop Google, so the above is the gate.
            client.postWebhook(checkoutSession("evt_sepa_paid", "sepa@example.com", accountId, "paid"))
        }
        assertEquals(listOf("tok-sepa"), play.revoked)
        assertEquals(EntitlementSource.Stripe, current(accountId)?.source)
    }

    @Test
    fun verify_aSecondSubscriptionBesideTheHeldOne_isRefusedAndNotAcknowledged() {
        val (accountId, session) = signedIn("twice@example.com")
        purchase("tok-1st", accountId, ProductCatalog.BASIC)
        // Bought without replacing the first (no linkedPurchaseToken): two subscriptions billing.
        purchase("tok-2nd", accountId, ProductCatalog.PREMIUM)
        appTest { client ->
            assertEquals(HttpStatusCode.OK, client.verify(session, "tok-1st").status)
            val response = client.verify(session, "tok-2nd")
            assertEquals(HttpStatusCode.Conflict, response.status)
            assertTrue("google_subscription_not_replaced" in response.bodyAsText())
        }
        assertEquals(listOf("tok-1st"), play.acknowledged, "unacknowledged ⇒ Play refunds the second")
        assertEquals("tok-1st", store.findAccountById(accountId)?.iapOriginalTxnId)
    }

    @Test
    fun verify_aNewSubscriptionAfterTheHeldOneEnded_isAccepted() {
        val (accountId, session) = signedIn("again@example.com")
        purchase("tok-a1", accountId, ProductCatalog.BASIC)
        purchase("tok-a2", accountId, ProductCatalog.PREMIUM)
        appTest { client ->
            client.verify(session, "tok-a1")
            play.subscriptions["tok-a1"] = play.subscriptions.getValue("tok-a1").copy(state = "SUBSCRIPTION_STATE_EXPIRED")
            assertEquals(HttpStatusCode.OK, client.verify(session, "tok-a2").status)
        }
        assertEquals("tok-a2", store.findAccountById(accountId)?.iapOriginalTxnId)
    }

    @Test
    fun rtdn_adoptsAReplacementToken_booksAndAcknowledgesIt() {
        val (accountId, session) = signedIn("inplay@example.com")
        purchase("tok-b", accountId, ProductCatalog.BASIC)
        appTest { client ->
            client.verify(session, "tok-b")
            // Upgraded inside Play; the device never verified the new token.
            purchase("tok-p", accountId, ProductCatalog.PREMIUM, replaces = "tok-b")
            play.subscriptions["tok-b"] = play.subscriptions.getValue("tok-b").copy(state = "SUBSCRIPTION_STATE_EXPIRED")
            assertEquals(HttpStatusCode.OK, client.rtdn("tok-p").status)
            // The old token's EXPIRED arrives after: it no longer speaks for the account.
            assertEquals(HttpStatusCode.OK, client.rtdn("tok-b").status)
        }
        assertEquals("tok-p", store.findAccountById(accountId)?.iapOriginalTxnId)
        assertEquals(ProductCatalog.PREMIUM, current(accountId)?.productId)
        assertTrue("tok-p" in play.acknowledged, "unacknowledged, Play would refund the upgrade")
    }

    @Test
    fun rtdn_aLinkedReSignupOverAnotherAccountsPlan_isNotAdopted_andLeftForPlayToRefund() {
        // A held Google Basic and cancelled it; B, on the same device, then bought on Stripe.
        val (a, sessionA) = signedIn("resign-a@example.com", ownerId = "owner-resign")
        val (b, _) = signedIn("resign-b@example.com", ownerId = "owner-resign")
        purchase("tok-ra", a, ProductCatalog.BASIC)
        appTest { client ->
            client.verify(sessionA, "tok-ra")
            play.subscriptions["tok-ra"] = play.subscriptions.getValue("tok-ra").copy(state = "SUBSCRIPTION_STATE_CANCELED")
            store.appendEntitlementHistory(grant(b, ProductCatalog.PREMIUM, EntitlementSource.Stripe))
            // A re-signs up in Play's subscription centre, without our app: the new token links back.
            purchase("tok-rr", a, ProductCatalog.BASIC, replaces = "tok-ra")
            assertEquals(HttpStatusCode.OK, client.rtdn("tok-rr").status)
        }
        assertEquals("tok-ra", store.findAccountById(a)?.iapOriginalTxnId, "not adopted")
        assertFalse("tok-rr" in play.acknowledged, "unacknowledged ⇒ Play refunds it")
    }

    @Test
    fun rtdn_aLinkedReSignupOnAClosedAccount_isCancelled() {
        val (accountId, session) = signedIn("resign-closed@example.com")
        purchase("tok-cl", accountId)
        appTest { client ->
            client.verify(session, "tok-cl")
            store.closeAccount(accountId, FIXED_NOW)
            purchase("tok-cl2", accountId, replaces = "tok-cl")
            assertEquals(HttpStatusCode.OK, client.rtdn("tok-cl2").status)
        }
        assertTrue("tok-cl2" in play.cancelled)
        assertFalse("tok-cl2" in play.acknowledged)
    }

    @Test
    fun verify_aNewTokenBesideAHeldOneOnHold_isRefused() {
        // Play's queryPurchases does not return a subscription on hold, so the app bought without
        // replacing it; if the old one recovers it would bill again.
        val (accountId, session) = signedIn("onhold@example.com")
        purchase("tok-oh", accountId, ProductCatalog.BASIC)
        purchase("tok-oh2", accountId, ProductCatalog.PREMIUM)
        appTest { client ->
            client.verify(session, "tok-oh")
            for (state in listOf("SUBSCRIPTION_STATE_ON_HOLD", "SUBSCRIPTION_STATE_PAUSED")) {
                play.subscriptions["tok-oh"] = play.subscriptions.getValue("tok-oh").copy(state = state)
                val response = client.verify(session, "tok-oh2")
                assertEquals(HttpStatusCode.Conflict, response.status, state)
                assertTrue("google_subscription_not_replaced" in response.bodyAsText())
            }
        }
        assertEquals("tok-oh", store.findAccountById(accountId)?.iapOriginalTxnId)
    }

    /** The purchase names who it is for; what it replaced does not decide that. */
    @Test
    fun rtdn_aReplacementOfAnotherAccountsPlan_isForTheAccountItNames() {
        val (a, sessionA) = signedIn("owner-a@example.com")
        val (b, _) = signedIn("owner-b@example.com")
        purchase("tok-a", a)
        appTest { client ->
            client.verify(sessionA, "tok-a")
            purchase("tok-x", b, ProductCatalog.PREMIUM, replaces = "tok-a")
            assertEquals(HttpStatusCode.OK, client.rtdn("tok-x").status)
        }
        assertEquals(ProductCatalog.PREMIUM, current(b)?.productId)
        assertEquals("tok-a", store.findAccountById(a)?.iapOriginalTxnId)
        assertEquals(ProductCatalog.BASIC, current(a)?.productId, "until its own token reports the end")
    }

    /** ⚠⚠ The closure stops the subscription on the account. One that comes just before the token is there finds none to stop. */
    @Test
    fun verify_anAccountClosedWhileItsPurchaseIsBooked_isNotAcknowledged() {
        val (accountId, session) = signedIn("closing@example.com")
        purchase("tok-closing", accountId)
        val closing = object : CommerceStore by store {
            override fun setStoreRail(accountId: String, rail: Rail, storeRef: String) {
                store.setStoreRail(accountId, rail, storeRef)
                store.closeAccount(accountId, FIXED_NOW)
            }
        }
        testApplication {
            application { module(store = closing, stripe = stripe, googlePlay = support, now = { FIXED_NOW }) }
            client.verify(session, "tok-closing")
        }
        assertFalse("tok-closing" in play.acknowledged, "unacknowledged, Play gives the money back")
        assertTrue("tok-closing" in play.cancelled)
    }

    /** ⚠⚠ The app was closed while Play charged, and nobody opens it for three days: Play would take the plan away again. */
    @Test
    fun rtdn_aFirstPurchaseTheAppNeverHandedOver_isBookedAndAcknowledged() {
        val (accountId, session) = signedIn("first@example.com")
        purchase("tok-f", accountId)
        appTest { client ->
            assertEquals(HttpStatusCode.OK, client.rtdn("tok-f").status)
            assertEquals(ProductCatalog.BASIC, current(accountId)?.productId)
            assertEquals(listOf("tok-f"), play.acknowledged)
            assertEquals(HttpStatusCode.OK, client.verify(session, "tok-f").status)
        }
        assertEquals(1, store.listEntitlementHistory(accountId).count { it.source == EntitlementSource.IapGoogle })
    }

    @Test
    fun rtdn_aPurchaseThatIsNotAcknowledgedOrLeavesStripeBilling_isAskedForAgain() {
        val (accountId, _) = signedIn("first-retry@example.com")
        store.attachStripeCustomer(accountId, "cus_1")
        purchase("tok-fr", accountId)
        appTest { client ->
            play.failAcknowledge = true
            stripeClient.down = true
            assertEquals(HttpStatusCode.ServiceUnavailable, client.rtdn("tok-fr").status)
            play.failAcknowledge = false
            assertEquals(HttpStatusCode.OK, client.rtdn("tok-fr").status)
            assertEquals(listOf("tok-fr"), play.acknowledged)

            val (other, _) = signedIn("first-stripe@example.com")
            store.attachStripeCustomer(other, "cus_2")
            purchase("tok-fs", other)
            assertEquals(HttpStatusCode.ServiceUnavailable, client.rtdn("tok-fs").status)
        }
    }

    /** ⚠ Google's message about a purchase that ran out before anybody handed it over. */
    @Test
    fun rtdn_anUnknownPurchaseThatNoLongerRuns_isNotBooked() {
        val (accountId, _) = signedIn("late@example.com")
        purchase("tok-late", accountId, expiry = FIXED_NOW - 1)
        appTest { client -> assertEquals(HttpStatusCode.OK, client.rtdn("tok-late").status) }
        assertEquals(emptyList(), store.listEntitlementHistory(accountId))
        assertEquals(emptyList(), play.acknowledged)
    }

    /** ⚠ It may be one that was refused before: booked now, the refund Play owes would be gone. */
    @Test
    fun rtdn_anUnknownPurchaseThatWasCancelled_isLeftToPlaysRefund_butVerifyBooksIt() {
        val (accountId, session) = signedIn("cancelled@example.com")
        purchase("tok-c", accountId)
        play.subscriptions["tok-c"] = play.subscriptions.getValue("tok-c").copy(state = "SUBSCRIPTION_STATE_CANCELED")
        appTest { client ->
            assertEquals(HttpStatusCode.OK, client.rtdn("tok-c").status)
            assertEquals(emptyList(), play.acknowledged)
            assertEquals(HttpStatusCode.OK, client.verify(session, "tok-c").status)
        }
        assertEquals(listOf("tok-c"), play.acknowledged)
    }

    /** ⚠⚠ Closed while Play answered: acknowledged, the money would be gone for a plan nobody has. */
    @Test
    fun aPurchaseOfAnAccountThatClosesMeanwhile_isNotAcknowledged_andDoesNotRenew() {
        val (accountId, _) = signedIn("closing@example.com")
        store.setStoreRail(accountId, Rail.IapGoogle, "tok-ended")
        purchase("tok-cl", accountId)
        play.whileLookingUp = { if (it == "tok-ended") store.closeAccount(accountId, FIXED_NOW) }
        appTest { client ->
            play.failCancel = true
            assertEquals(HttpStatusCode.ServiceUnavailable, client.rtdn("tok-cl").status)
            play.failCancel = false
            assertEquals(HttpStatusCode.OK, client.rtdn("tok-cl").status)
        }
        assertEquals(emptyList(), play.acknowledged)
        assertEquals(listOf("tok-cl"), play.cancelled)
        assertEquals(emptyList(), store.listEntitlementHistory(accountId))
    }

    /** ⚠⚠ Both would find that the old subscription is gone, and book a plan each. */
    @Test
    fun twoPurchasesReportedAtOnce_areBookedOneAfterTheOther() {
        val (accountId, _) = signedIn("twice@example.com")
        store.setStoreRail(accountId, Rail.IapGoogle, "tok-gone")
        purchase("tok-t1", accountId)
        purchase("tok-t2", accountId, ProductCatalog.PREMIUM)
        play.whileLookingUp = { if (it == "tok-gone") repeat(1_000) { yield() } }
        appTest { client ->
            coroutineScope { listOf("tok-t1", "tok-t2").map { async { client.rtdn(it) } }.awaitAll() }
        }
        assertEquals(1, play.acknowledged.size, "the other one is a second subscription beside it, which Play refunds")
    }

    @Test
    fun rtdn_aSecondSubscriptionBesideTheHeldOne_isNotBooked() {
        val (accountId, session) = signedIn("second@example.com")
        purchase("tok-s1", accountId)
        purchase("tok-s2", accountId, ProductCatalog.PREMIUM)
        appTest { client ->
            client.verify(session, "tok-s1")
            assertEquals(HttpStatusCode.OK, client.rtdn("tok-s2").status)
        }
        assertEquals(ProductCatalog.BASIC, current(accountId)?.productId)
        assertEquals(listOf("tok-s1"), play.acknowledged, "unacknowledged ⇒ Play refunds the second")
    }

    /** "Resubscribe" in the Play Store: such a purchase names no account, only the one it continues. */
    @Test
    fun aResubscriptionMadeInThePlayStore_isItsFormerAccounts_alsoWhenItRenews() {
        val (accountId, session) = signedIn("resub@example.com")
        val (_, stranger) = signedIn("resub-other@example.com")
        purchase("tok-r1", accountId)
        appTest { client ->
            client.verify(session, "tok-r1")
            for ((token, how) in listOf<Pair<String, PlaySubscription.() -> PlaySubscription>>(
                "before the end" to { copy(linkedPurchaseToken = "tok-r1") },
                "after the end, by token" to { copy(lapsedPurchaseToken = "before the end") },
                "after the end, by account" to { copy(lapsedAccountId = accountId) },
            )) {
                val previous = store.findAccountById(accountId)!!.iapOriginalTxnId!!
                play.subscriptions[previous] = play.subscriptions.getValue(previous).copy(state = "SUBSCRIPTION_STATE_EXPIRED")
                purchase(token, accountId)
                play.subscriptions[token] = play.subscriptions.getValue(token).copy(obfuscatedAccountId = null).how()
                assertEquals(HttpStatusCode.Forbidden, client.verify(stranger, token).status, token)
                assertEquals(HttpStatusCode.OK, client.rtdn(token).status, token)
                assertEquals(token, store.findAccountById(accountId)?.iapOriginalTxnId)
                assertTrue(token in play.acknowledged, token)
                assertEquals(HttpStatusCode.OK, client.verify(session, token).status, token)
            }
            // Play drops the context once it is acknowledged, and then comes the renewal.
            val last = "after the end, by account"
            play.subscriptions[last] = play.subscriptions.getValue(last).copy(lapsedAccountId = null, expiryMs = FIXED_NOW + 2 * MONTH)
            client.rtdn(last)
        }
        assertEquals(FIXED_NOW + 2 * MONTH, current(accountId)?.validUntil)
    }

    @Test
    fun rtdn_aVoidedNotification_whileTheSubscriptionStaysActive_keepsThePlan() {
        val (accountId, session) = signedIn("void@example.com")
        purchase("tok-vd", accountId)
        appTest { client ->
            client.verify(session, "tok-vd")
            // One renewal refunded; Play still reports the subscription active.
            assertEquals(HttpStatusCode.OK, client.rtdn("tok-vd", voided = true).status)
        }
        assertEquals(ProductCatalog.BASIC, current(accountId)?.productId)
    }

    @Test
    fun rtdn_forAClosedAccount_booksNothing_andCancelsRenewals() {
        val (accountId, session) = signedIn("closed@example.com")
        purchase("tok-c", accountId)
        appTest { client ->
            client.verify(session, "tok-c")
            store.closeAccount(accountId, FIXED_NOW)
            play.subscriptions["tok-c"] = play.subscriptions.getValue("tok-c").copy(expiryMs = FIXED_NOW + 2 * MONTH)
            assertEquals(HttpStatusCode.OK, client.rtdn("tok-c").status)
        }
        assertTrue(
            store.listEntitlementHistory(accountId).none { it.validUntil == FIXED_NOW + 2 * MONTH },
            "a renewal for a closed account books nothing",
        )
        assertEquals(listOf("tok-c"), play.cancelled)
    }

    @Test
    fun closingAnAccount_cancelsItsGoogleSubscription_andTheSweepRetriesAFailure() = kotlinx.coroutines.runBlocking {
        val (accountId, session) = signedIn("close-g@example.com")
        purchase("tok-cg", accountId)
        appTest { client -> client.verify(session, "tok-cg") }
        store.closeAccount(accountId, FIXED_NOW)
        val canceller = SubscriptionCanceller(store, stripe = null, play = play) { FIXED_NOW }
        play.failCancel = true
        assertFalse(canceller.cancelFor(store.findAccountById(accountId)!!))
        assertEquals(1, canceller.sweepOnce(windowMs = DAY).failed)
        play.failCancel = false
        assertEquals(1, canceller.sweepOnce(windowMs = DAY).reconciled)
        assertEquals(listOf("tok-cg"), play.cancelled)
    }

    @Test
    fun aStripePurchaseDuringAccountHold_stillRevokesGoogle() {
        val (accountId, session) = signedIn("hold@example.com")
        purchase("tok-hold", accountId)
        appTest { client ->
            client.verify(session, "tok-hold")
            // In account hold the notifications ended the grants, but Play may still recover it.
            store.endEntitlements(accountId, EntitlementSource.IapGoogle, FIXED_NOW - 1)
            play.subscriptions["tok-hold"] = play.subscriptions.getValue("tok-hold").copy(state = "SUBSCRIPTION_STATE_ON_HOLD")
            assertEquals(HttpStatusCode.OK, client.postWebhook(invoicePaid("evt_hold", "hold@example.com", accountId)).status)
        }
        assertEquals(listOf("tok-hold"), play.revoked)
    }

    @Test
    fun aStripePurchaseOverAnExpiredGooglePlan_revokesNothing() {
        val (accountId, session) = signedIn("expired@example.com")
        purchase("tok-exp", accountId)
        appTest { client ->
            client.verify(session, "tok-exp")
            play.subscriptions["tok-exp"] = play.subscriptions.getValue("tok-exp").copy(state = "SUBSCRIPTION_STATE_EXPIRED")
            play.failRevoke = true
            assertEquals(HttpStatusCode.OK, client.postWebhook(invoicePaid("evt_exp", "expired@example.com", accountId)).status)
        }
        assertTrue(play.revoked.isEmpty())
        assertEquals(EntitlementSource.Stripe, current(accountId)?.source)
    }

    @Test
    fun aStripePurchaseForAClosedAccount_revokesNothingOnItsBehalf() {
        val (accountId, session) = signedIn("closed-s@example.com")
        purchase("tok-cs", accountId)
        appTest { client ->
            client.verify(session, "tok-cs")
            store.closeAccount(accountId, FIXED_NOW)
            assertEquals(HttpStatusCode.OK, client.postWebhook(
                invoicePaid("evt_cs", "closed-s@example.com", accountId).replace(""""amount_paid":""", """"payment_intent":"pi_cs","amount_paid":"""),
            ).status)
        }
        assertTrue(play.revoked.isEmpty(), "the grant is refused anyway; closing stops Google")
        assertFalse(
            store.listEntitlementHistory(accountId).any { it.source == EntitlementSource.Stripe },
            "a closed account is granted nothing (CE-5)",
        )
    }

    /**
     * The stop revokes a paid subscription, so it must not run for an event the grant then refuses.
     * Each of these is bound to the account by its metadata and still grants nothing.
     */
    @Test
    fun aStripeEventThatWillNotGrant_revokesNothing() {
        val (accountId, session) = signedIn("kept@example.com")
        val (other, _) = signedIn("other@example.com")
        store.attachStripeCustomer(other, "cus_of_other")
        purchase("tok-kept", accountId)
        appTest { client ->
            client.verify(session, "tok-kept")
            // Its customer is attached to a different account.
            assertEquals(
                HttpStatusCode.OK,
                client.postWebhook(invoicePaid("evt_k1", "kept@example.com", accountId, customer = "cus_of_other")).status,
            )
            // It names no product, so there is nothing to grant.
            assertEquals(
                HttpStatusCode.OK,
                client.postWebhook(invoicePaid("evt_k2", "kept@example.com", accountId, productId = null)).status,
            )
        }
        assertTrue(play.revoked.isEmpty(), "nothing was granted, so the Google plan must keep running")
        assertEquals(EntitlementSource.IapGoogle, current(accountId)?.source)
    }

    @Test
    fun billing_offersNothingTheRealmRefuses_andVerifyRefusesTheSame() {
        // Two accounts on one device (one owner): A pays on Stripe, B is signed in on a Play build.
        val (a, _) = signedIn("realm-a@example.com", ownerId = "owner-realm")
        store.appendEntitlementHistory(grant(a, ProductCatalog.BASIC, EntitlementSource.Stripe))
        val (b, sessionB) = signedIn("realm-b@example.com", ownerId = "owner-realm")
        purchase("tok-rb", b, ProductCatalog.PREMIUM)
        appTest { client ->
            val billing = client.billing(sessionB, rail = "Google")
            assertEquals(emptyList(), billing.offers, "a purchase here would leave A's Stripe plan billing")
            assertEquals("subscribed_under_another_account", billing.refusal)
            val response = client.verify(sessionB, "tok-rb")
            assertEquals(HttpStatusCode.Conflict, response.status)
            assertTrue("subscribed_under_another_account" in response.bodyAsText())
        }
    }

    @Test
    fun billing_onStripe_offersNothingOverAGooglePlanUnderAnotherAccount() {
        val (a, sessionA) = signedIn("realm-g@example.com", ownerId = "owner-realm-g")
        purchase("tok-rg", a)
        val (_, sessionB) = signedIn("realm-s@example.com", ownerId = "owner-realm-g")
        appTest { client ->
            client.verify(sessionA, "tok-rg")
            val billing = client.billing(sessionB, rail = "Stripe")
            assertEquals(emptyList(), billing.offers)
            assertEquals("subscribed_under_another_account", billing.refusal)
        }
    }

    /** ⚠⚠ Whoever deletes a paid account and signs up again: its paid month runs on in the books, and bills nobody. */
    @Test
    fun thePlanOfADeletedAccount_doesNotKeepTheNextOneFromBuying_unlessItIsApples() {
        val (old, _) = signedIn("deleted@example.com", ownerId = "owner-back")
        store.appendEntitlementHistory(grant(old, ProductCatalog.PREMIUM, EntitlementSource.Stripe))
        store.closeAccount(old, FIXED_NOW)
        val (new, session) = signedIn("back@example.com", ownerId = "owner-back")
        purchase("tok-back", new)
        appTest { client ->
            assertTrue(ProductCatalog.BASIC in client.billing(session, rail = "Google").offers)
            assertEquals(HttpStatusCode.OK, client.verify(session, "tok-back").status)

            val (apple, _) = signedIn("deleted-apple@example.com", ownerId = "owner-apple")
            store.appendEntitlementHistory(grant(apple, ProductCatalog.BASIC, EntitlementSource.IapApple))
            store.closeAccount(apple, FIXED_NOW)
            val (_, next) = signedIn("back-apple@example.com", ownerId = "owner-apple")
            assertEquals(emptyList(), client.billing(next, rail = "Google").offers, "we cannot stop an Apple subscription")
        }
    }

    private fun grant(accountId: String, productId: String, source: EntitlementSource) = EntitlementHistory(

        accountId = accountId, productId = productId, validFrom = FIXED_NOW - 1, validUntil = FIXED_NOW + MONTH,
        source = source, issuedAt = FIXED_NOW,
    )

    private suspend fun HttpClient.postWebhook(payload: String): HttpResponse {
        val ts = FIXED_NOW / 1000
        return post("/commerce/webhook/stripe") {
            contentType(ContentType.Application.Json)
            header("Stripe-Signature", "t=$ts,v1=${hmacSha256Hex(WEBHOOK_SECRET, "$ts.$payload")}")
            setBody(payload)
        }
    }

    /** A Checkout Session event; names its account both ways the webhook may bind a purchase by. */
    private fun checkoutSession(eventId: String, email: String, accountId: String, paymentStatus: String, customer: String = "cus_$eventId") = """
        {"id":"$eventId","type":"checkout.session.completed","data":{"object":{
          "id":"cs_$eventId","customer":"$customer","customer_email":"$email","payment_status":"$paymentStatus",
          "amount_total":1999,"currency":"eur",
          "metadata":{"product_id":"${ProductCatalog.PREMIUM}","account_id":"$accountId"}
        }}}
    """.trimIndent()

    /**
     * An `invoice.paid` as a checkout by [accountId] produces it: the account id rides on the
     * subscription's metadata snapshot. Null [accountId] is an event tied to no account here.
     */
    private fun invoicePaid(
        eventId: String,
        email: String,
        accountId: String?,
        customer: String = "cus_$eventId",
        productId: String? = ProductCatalog.PREMIUM,
        reason: String = "subscription_create",
    ) = """
        {"id":"$eventId","type":"invoice.paid","data":{"object":{
          "id":"in_$eventId","customer":"$customer","customer_email":"$email",
          "billing_reason":"$reason","amount_paid":999,"currency":"eur","tax":160,
          "metadata":{${productId?.let { "\"product_id\":\"$it\"" }.orEmpty()}},
          "parent":{"subscription_details":{"metadata":{${accountId?.let { "\"account_id\":\"$it\"" }.orEmpty()}}}},
          "lines":{"data":[{"period":{"start":${FIXED_NOW / 1000},"end":${(FIXED_NOW + MONTH) / 1000}}}]}
        }}}
    """.trimIndent()

    private companion object {
        const val FIXED_NOW = 1_700_000_000_000L
        const val DAY = 24L * 60 * 60 * 1000
        const val MONTH = 30 * DAY
        const val WEBHOOK_SECRET = "whsec_test"
    }
}
