package org.tenshu.commerce

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import org.tenshu.commerce.routing.RENEWAL_GRACE_MS
import org.tenshu.commerce.routing.StripeSupport
import org.tenshu.commerce.store.EntitlementSource
import org.tenshu.commerce.store.InMemoryCommerceStore
import org.tenshu.commerce.store.Rail
import org.tenshu.commerce.stripe.BillingSubscription
import org.tenshu.commerce.stripe.ChargeRefund
import org.tenshu.commerce.stripe.CheckoutSession
import org.tenshu.commerce.stripe.CheckoutSessionRequest
import org.tenshu.commerce.stripe.InvoicePaymentEvidence
import org.tenshu.commerce.stripe.StripeClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * HTTP coverage for `/commerce/webhook/stripe` (§6): a signature-verified `invoice.paid` creates the
 * account from email, binds the owner, grants the paid entitlement, and writes the statutory invoice;
 * a forged signature is rejected before any write; duplicate event ids are idempotent.
 */
class StripeWebhookRoutingTest {

    private val store = InMemoryCommerceStore()
    private val webhookSecret = "whsec_test"

    private object NoopStripeClient : StripeClient {
        override suspend fun createCheckoutSession(request: CheckoutSessionRequest): CheckoutSession? = null
        override suspend fun createPortalSession(customerId: String, returnUrl: String): String? = null
        override suspend fun billingSubscriptions(customerId: String): List<BillingSubscription>? = emptyList()
        override suspend fun refundsForCharge(paymentRef: String): List<ChargeRefund>? = emptyList()
        override suspend fun invoicePaymentEvidence(invoiceId: String): InvoicePaymentEvidence? = null
        override suspend fun cancelActiveSubscriptions(customerId: String): Int = 0
    }

    private val support = StripeSupport(
        client = NoopStripeClient,
        priceIds = emptyMap(),
        webhookSecret = webhookSecret,
        successUrl = "tenshu://ok",
        cancelUrl = "tenshu://no",
        portalReturnUrl = "tenshu://back",
    )

    private fun appTest(block: suspend (HttpClient) -> Unit) = testApplication {
        application { module(store = store, stripe = support, now = { FIXED_NOW }) }
        block(client)
    }

    private fun signature(payload: String): String {
        val ts = FIXED_NOW / 1000
        return "t=$ts,v1=${hmacSha256Hex(webhookSecret, "$ts.$payload")}"
    }

    private suspend fun HttpClient.postWebhook(payload: String, sig: String = signature(payload)) =
        post("/commerce/webhook/stripe") {
            contentType(ContentType.Application.Json)
            header("Stripe-Signature", sig)
            setBody(payload)
        }

    private fun invoicePaid(
        eventId: String = "evt_1",
        email: String = "buyer@x.com",
        productId: String = ProductCatalog.PREMIUM,
    ): String = """
        {"id":"$eventId","type":"invoice.paid","data":{"object":{
          "id":"in_1","customer":"cus_1","customer_email":"$email","client_reference_id":"owner-9",
          "amount_paid":1190,"currency":"eur","tax":190,
          "metadata":{"product_id":"$productId","owner_id":"owner-9"},
          "current_period_end":1701000000}}}
    """.trimIndent()

    @Test
    fun invoicePaid_createsAccountEntitlementInvoiceAndBinds() = appTest { client ->
        val response = client.postWebhook(invoicePaid())
        assertEquals(HttpStatusCode.OK, response.status)

        val account = store.findAccountByEmail("buyer@x.com")
        assertNotNull(account)
        assertEquals(Rail.Stripe, account.rail)
        assertEquals("cus_1", account.stripeCustomerId)
        assertEquals(account.id, store.accountIdForOwner("owner-9"))

        val current = store.currentEntitlement(account.id, FIXED_NOW)
        assertNotNull(current)
        assertEquals(ProductCatalog.PREMIUM, current.productId)
        assertEquals(EntitlementSource.Stripe, current.source)
        assertEquals(1_701_000_000_000L + RENEWAL_GRACE_MS, current.validUntil)

        val invoices = store.allInvoices()
        assertEquals(1, invoices.size)
        assertEquals(1190, invoices[0].amountMinor)
        assertEquals(190, invoices[0].vatAmountMinor)
        assertEquals(1900, invoices[0].vatRateBasisPoints) // 190 / (1190-190) = 19.00%
        assertEquals("in_1", invoices[0].stripeInvoiceId)
    }

    @Test
    fun forgedSignature_isRejectedWithNoWrites() = appTest { client ->
        val payload = invoicePaid()
        val response = client.postWebhook(payload, sig = "t=${FIXED_NOW / 1000},v1=deadbeef")
        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertNull(store.findAccountByEmail("buyer@x.com"))
        assertTrue(store.allInvoices().isEmpty())
    }

    @Test
    fun duplicateEvent_isIdempotent() = appTest { client ->
        assertEquals(HttpStatusCode.OK, client.postWebhook(invoicePaid(eventId = "evt_dup")).status)
        val second = client.postWebhook(invoicePaid(eventId = "evt_dup"))
        assertEquals(HttpStatusCode.OK, second.status)
        assertTrue("duplicate" in second.bodyAsText())
        // The paid entitlement + invoice were written exactly once.
        assertEquals(1, store.allInvoices().size)
    }

    @Test
    fun missingProductId_isAcknowledgedButGrantsNothing() = appTest { client ->
        val payload = """
            {"id":"evt_2","type":"invoice.paid","data":{"object":{
              "id":"in_2","customer":"cus_2","customer_email":"noproduct@x.com","amount_paid":500}}}
        """.trimIndent()
        val response = client.postWebhook(payload)
        assertEquals(HttpStatusCode.OK, response.status)
        assertNull(store.findAccountByEmail("noproduct@x.com"))
        assertTrue(store.allInvoices().isEmpty())
    }

    // -- which account an event belongs to (threat model T-CB-16) ---------------------------------

    /**
     * An `invoice.paid` with every tie to an account spelled out, so each test names the one it is
     * about. [accountId] rides where a renewal carries it: the subscription's metadata snapshot.
     */
    private fun boundInvoicePaid(
        eventId: String,
        email: String,
        customer: String,
        accountId: String? = null,
        ownerId: String = "payer-owner",
    ): String = """
        {"id":"$eventId","type":"invoice.paid","data":{"object":{
          "id":"in_$eventId","customer":"$customer","customer_email":"$email",
          "amount_paid":1190,"currency":"eur","tax":190,"metadata":{},
          "parent":{"subscription_details":{"metadata":{
            "product_id":"${ProductCatalog.PREMIUM}","owner_id":"$ownerId"${accountId?.let { ",\"account_id\":\"$it\"" }.orEmpty()}}}},
          "current_period_end":1701000000}}}
    """.trimIndent()

    private fun existingAccount(email: String, ownerId: String, customer: String? = null): String {
        val account = store.createAccount(email, Rail.Free, FIXED_NOW)
        store.bindOwner(account.id, ownerId, FIXED_NOW)
        customer?.let { store.attachStripeCustomer(account.id, it) }
        return account.id
    }

    private fun assertUntouched(accountId: String, ownerId: String, customer: String? = null) {
        assertEquals(ownerId, store.liveOwner(accountId), "the owner binding must not move")
        assertEquals(customer, store.findAccountById(accountId)?.stripeCustomerId, "the Stripe customer must not change")
        assertNull(store.currentEntitlement(accountId, FIXED_NOW), "nothing may be granted")
        assertTrue(store.allInvoices().none { it.accountId == accountId }, "no invoice may be booked against it")
    }

    /**
     * The attack: pay with a customer whose email is someone else's account address. The event is
     * genuine and signed, and reaches the victim's account by address alone, so it touches nothing.
     */
    @Test
    fun anEventReachingAnExistingAccountByEmailOnly_touchesNothing() = appTest { client ->
        val victim = existingAccount("victim@x.com", ownerId = "victim-owner")

        val response = client.postWebhook(boundInvoicePaid("evt_atk", email = "victim@x.com", customer = "cus_attacker"))

        // Acknowledged, so Stripe does not retry for ever; the refusal is the log line.
        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue("unbound" in response.bodyAsText())
        assertUntouched(victim, ownerId = "victim-owner")
        assertNull(store.findAccountByStripeCustomerId("cus_attacker"))
    }

    /**
     * The same refusal from the other side: a buyer whose checkout carries no account id (one
     * opened before the id was written) paid, and was granted nothing. The event must stay
     * resendable, or the payment can never be booked once an operator attaches the customer.
     */
    @Test
    fun anUnboundEvent_isNotRecorded_andGrantsWhenResentAfterItsCustomerIsAttached() = appTest { client ->
        val buyer = existingAccount("buyer@x.com", ownerId = "buyer-owner")
        val event = boundInvoicePaid("evt_late", email = "buyer@x.com", customer = "cus_buyer", ownerId = "buyer-owner")

        assertTrue("unbound" in client.postWebhook(event).bodyAsText())
        // A plain redelivery is refused again, and is not answered `duplicate`.
        assertTrue("unbound" in client.postWebhook(event).bodyAsText())
        assertUntouched(buyer, ownerId = "buyer-owner")

        // The operator's remedy: attach the customer to the account it belongs to, resend the event.
        store.attachStripeCustomer(buyer, "cus_buyer")
        val resent = client.postWebhook(event)

        assertEquals(HttpStatusCode.OK, resent.status)
        assertTrue("\"ok\"" in resent.bodyAsText(), "was: ${resent.bodyAsText()}")
        assertEquals(ProductCatalog.PREMIUM, store.currentEntitlement(buyer, FIXED_NOW)?.productId)
        assertEquals(buyer, store.allInvoices().single().accountId)
        // Booked once: now it is recorded, and a further resend is a duplicate.
        assertTrue("duplicate" in client.postWebhook(event).bodyAsText())
        assertEquals(1, store.allInvoices().size)
    }

    /** The account id the checkout wrote decides; the address on the event decides nothing. */
    @Test
    fun anEventNamingItsAccount_grantsThere_whateverAddressItCarries() = appTest { client ->
        val victim = existingAccount("victim@x.com", ownerId = "victim-owner")
        val payer = existingAccount("payer@x.com", ownerId = "payer-owner")

        val response = client.postWebhook(
            boundInvoicePaid("evt_bound", email = "victim@x.com", customer = "cus_payer", accountId = payer),
        )

        assertEquals(HttpStatusCode.OK, response.status)
        assertUntouched(victim, ownerId = "victim-owner")
        assertEquals(ProductCatalog.PREMIUM, store.currentEntitlement(payer, FIXED_NOW)?.productId)
        assertEquals("cus_payer", store.findAccountById(payer)?.stripeCustomerId)
        assertEquals(payer, store.allInvoices().single().accountId)
    }

    /**
     * A subscription sold before the metadata existed renews by its attached customer. Changing
     * that customer's email at Stripe (the billing portal can allow it) must not redirect it.
     */
    @Test
    fun aRenewalOfAnAttachedCustomer_staysOnItsAccount_afterTheCustomersEmailChanged() = appTest { client ->
        val victim = existingAccount("victim@x.com", ownerId = "victim-owner")
        val payer = existingAccount("payer@x.com", ownerId = "payer-owner", customer = "cus_payer")

        val response = client.postWebhook(boundInvoicePaid("evt_renew", email = "victim@x.com", customer = "cus_payer"))

        assertEquals(HttpStatusCode.OK, response.status)
        assertUntouched(victim, ownerId = "victim-owner")
        assertEquals(ProductCatalog.PREMIUM, store.currentEntitlement(payer, FIXED_NOW)?.productId)
    }

    /** A named account that does not exist is a refusal, never a reason to fall back to the address. */
    @Test
    fun anEventNamingAnAccountThatDoesNotExist_grantsNothingAndCreatesNothing() = appTest { client ->
        val victim = existingAccount("victim@x.com", ownerId = "victim-owner")

        for ((eventId, email) in listOf("evt_ghost_1" to "victim@x.com", "evt_ghost_2" to "nobody@x.com")) {
            val response = client.postWebhook(
                boundInvoicePaid(eventId, email = email, customer = "cus_ghost", accountId = "no-such-account"),
            )
            assertEquals(HttpStatusCode.OK, response.status)
        }

        assertUntouched(victim, ownerId = "victim-owner")
        assertNull(store.findAccountByEmail("nobody@x.com"))
        assertTrue(store.allInvoices().isEmpty())
    }

    /** A customer belongs to one account: an event cannot carry it to another. */
    @Test
    fun anEventWhoseCustomerBelongsToAnotherAccount_movesNothing() = appTest { client ->
        val holder = existingAccount("holder@x.com", ownerId = "holder-owner", customer = "cus_held")
        val other = existingAccount("other@x.com", ownerId = "other-owner")

        val response = client.postWebhook(
            boundInvoicePaid("evt_move", email = "other@x.com", customer = "cus_held", accountId = other),
        )

        assertEquals(HttpStatusCode.OK, response.status)
        assertUntouched(other, ownerId = "other-owner")
        assertUntouched(holder, ownerId = "holder-owner", customer = "cus_held")
    }

    @Test
    fun stripeDisabled_isServiceUnavailable() = testApplication {
        application { module(store = store, stripe = null, now = { FIXED_NOW }) }
        val response = client.postWebhook(invoicePaid())
        assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
    }

    private companion object {
        const val FIXED_NOW = 1_700_000_000_000L
    }
}
