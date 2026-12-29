package org.tenshu.commerce

import org.tenshu.commerce.stripe.BillingSubscription
import org.tenshu.commerce.stripe.ChargeCustomer
import org.tenshu.commerce.stripe.CheckoutEnd
import org.tenshu.commerce.stripe.CheckoutSession
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.forms.FormDataContent
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import org.tenshu.commerce.stripe.CheckoutSessionRequest
import org.tenshu.commerce.stripe.InvoicePaymentEvidence
import org.tenshu.commerce.stripe.RealStripeClient
import org.tenshu.commerce.stripe.StripePeriod
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [RealStripeClient] over a `MockEngine` — verifies the outbound Stripe REST request (form encoding,
 * Bearer auth, Stripe Tax + client_reference_id) and the `url` extraction, without touching live
 * Stripe. Live test-mode round-trips are deploy-time verification.
 */
class StripeClientTest {

    private val apiBase = "https://api.stripe.test"

    @Test
    fun createCheckoutSession_postsFormAndReturnsUrl() {
        var url: String? = null
        var auth: String? = null
        var form: Parameters? = null
        val engine = MockEngine { request ->
            url = request.url.toString()
            auth = request.headers[HttpHeaders.Authorization]
            form = (request.body as FormDataContent).formData
            respond(
                content = """{"id":"cs_1","url":"https://checkout.stripe.com/c/pay/cs_1"}""",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val client = RealStripeClient(HttpClient(engine), secretKey = "sk_test_123", apiBase = apiBase)

        val result = runBlocking {
            client.createCheckoutSession(
                CheckoutSessionRequest(
                    priceId = "price_basic",
                    ownerId = "owner-1",
                    productId = ProductCatalog.BASIC,
                    successUrl = "tenshu://ok",
                    cancelUrl = "tenshu://no",
                    accountId = "acct-1",
                ),
            )
        }

        assertEquals(CheckoutSession("cs_1", "https://checkout.stripe.com/c/pay/cs_1"), result)
        assertTrue(url!!.endsWith("/v1/checkout/sessions"))
        assertEquals("Bearer sk_test_123", auth)
        assertEquals("subscription", form!!["mode"])
        assertEquals("price_basic", form!!["line_items[0][price]"])
        assertEquals("owner-1", form!!["client_reference_id"])
        assertEquals("true", form!!["automatic_tax[enabled]"])
        assertEquals(ProductCatalog.BASIC, form!!["metadata[product_id]"])
        // The webhook grants by this (T-CB-16). On the subscription too: a renewal is an
        // `invoice.paid`, which carries the subscription's metadata and never the session's.
        assertEquals("acct-1", form!!["metadata[account_id]"])
        assertEquals("acct-1", form!!["subscription_data[metadata][account_id]"])
    }

    @Test
    fun createPortalSession_postsCustomerAndReturnsUrl() {
        var url: String? = null
        var form: Parameters? = null
        val engine = MockEngine { request ->
            url = request.url.toString()
            form = (request.body as FormDataContent).formData
            respond(
                content = """{"id":"bps_1","url":"https://billing.stripe.com/p/session/bps_1"}""",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val client = RealStripeClient(HttpClient(engine), secretKey = "sk_test_123", apiBase = apiBase)

        val result = runBlocking { client.createPortalSession("cus_1", "tenshu://back") }

        assertEquals("https://billing.stripe.com/p/session/bps_1", result)
        assertTrue(url!!.endsWith("/v1/billing_portal/sessions"))
        assertEquals("cus_1", form!!["customer"])
        assertEquals("tenshu://back", form!!["return_url"])
    }

    @Test
    fun nonSuccessStatus_returnsNull() {
        val engine = MockEngine {
            respond(
                content = """{"error":{"message":"nope"}}""",
                status = HttpStatusCode.BadRequest,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val client = RealStripeClient(HttpClient(engine), secretKey = "sk_bad", apiBase = apiBase)

        val result = runBlocking {
            client.createCheckoutSession(
                CheckoutSessionRequest("price_x", "owner-1", ProductCatalog.BASIC, "tenshu://ok", "tenshu://no", accountId = "acct-1"),
            )
        }
        assertNull(result)
    }

    @Test
    fun invoicePaymentEvidence_readsThePaymentIntentAndCardCountry() {
        var url: String? = null
        var version: String? = null
        val engine = MockEngine { request ->
            url = request.url.toString()
            version = request.headers["Stripe-Version"]
            // Trimmed from a live test-mode response to the same request.
            respond(
                content = """
                    {"object":"list","data":[{"id":"inpay_1","object":"invoice_payment","invoice":"in_1",
                      "payment":{"type":"payment_intent","payment_intent":{"id":"pi_1","object":"payment_intent",
                        "latest_charge":{"id":"ch_1","object":"charge",
                          "billing_details":{"address":{"country":"DE"}},
                          "payment_method_details":{"card":{"brand":"visa","country":"US"},"type":"card"}}}},
                      "status":"paid"}],"has_more":false}
                """.trimIndent(),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val client = RealStripeClient(HttpClient(engine), secretKey = "sk_test_123", apiBase = apiBase)

        val evidence = runBlocking { client.invoicePaymentEvidence("in_1") }

        assertEquals("pi_1", evidence?.paymentRef)
        assertEquals("US", evidence?.cardCountry)
        assertTrue("/v1/invoice_payments?" in url!!)
        assertTrue("invoice=in_1" in url!!)
        assertTrue("data.payment.payment_intent.latest_charge" in url!!)
        // Not the account default: `/v1/invoice_payments` does not exist on older versions.
        assertEquals(RealStripeClient.API_VERSION, version)
    }

    @Test
    fun invoicePaymentEvidence_isNullWhenStripeRefuses() {
        val engine = MockEngine { respond(content = """{"error":{}}""", status = HttpStatusCode.BadRequest) }
        val client = RealStripeClient(HttpClient(engine), secretKey = "sk_test_123", apiBase = apiBase)

        assertNull(runBlocking { client.invoicePaymentEvidence("in_1") })
    }

    /** ⚠ Not the same as not knowing: an invoice marked paid by hand has no payment, and asking again will not find one. */
    @Test
    fun invoicePaymentEvidence_saysWhenThereIsNoPayment() {
        val engine = MockEngine { respond("""{"object":"list","data":[]}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json")) }
        val client = RealStripeClient(HttpClient(engine), secretKey = "sk_test_123", apiBase = apiBase)
        assertEquals(InvoicePaymentEvidence(null, null), runBlocking { client.invoicePaymentEvidence("in_1") })
    }

    /** ⚠ There is no charge named `pi_…`: asked by the wrong name, the refund of a late payment would never be credited. */
    @Test
    fun refundsForCharge_asksByWhatItWasGiven_andListsOnlyWhatSucceeded() {
        val asked = mutableListOf<String>()
        val engine = MockEngine { request ->
            asked += request.url.parameters.let { "charge=${it["charge"]} payment_intent=${it["payment_intent"]}" }
            respond(
                """{"data":[{"id":"re_1","status":"succeeded","amount":500,"currency":"eur"},{"id":"re_2","status":"pending","amount":9}]}""",
                HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val client = RealStripeClient(HttpClient(engine), secretKey = "sk_test_123", apiBase = apiBase)
        assertEquals(listOf("re_1"), runBlocking { client.refundsForCharge("pi_1") }?.map { it.id })
        runBlocking { client.refundsForCharge("ch_1") }
        assertEquals(listOf("charge=null payment_intent=pi_1", "charge=ch_1 payment_intent=null"), asked)
    }

    /** [expire] and [read] are what Stripe answers to the two calls, as status and body. */
    private fun endOf(expire: Pair<HttpStatusCode, String>, read: Pair<HttpStatusCode, String>? = null): CheckoutEnd? {
        val engine = MockEngine { request ->
            val (status, body) = if (request.url.encodedPath.endsWith("/expire")) expire else read ?: error("not asked")
            respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        return runBlocking { RealStripeClient(HttpClient(engine), "sk_test_123", apiBase).endCheckoutSession("cs_1") }
    }

    @Test
    fun endCheckoutSession_expiresAnOpenPage_andSaysWhoBoughtOnAFinishedOne() {
        val refused = HttpStatusCode.BadRequest to "{}"
        assertEquals(CheckoutEnd.Unused, endOf(HttpStatusCode.OK to """{"id":"cs_1","status":"expired"}"""))
        assertEquals(CheckoutEnd.Unused, endOf(refused, HttpStatusCode.OK to """{"id":"cs_1","status":"expired"}"""))
        assertEquals(
            CheckoutEnd.Completed("cus_7"),
            endOf(refused, HttpStatusCode.OK to """{"id":"cs_1","status":"complete","customer":"cus_7"}"""),
        )
        // Another Stripe account's session: it must not block this buyer for ever.
        assertEquals(CheckoutEnd.Unused, endOf(refused, HttpStatusCode.NotFound to "{}"))
    }

    /** A customer deleted at Stripe bills for nothing. As a failure it would block the buyer's every later checkout. */
    @Test
    fun aCustomerStripeNoLongerHas_hasNoSubscriptions_andAnyOtherErrorIsNoAnswer() {
        fun ask(status: HttpStatusCode, body: String) = runBlocking {
            val engine = MockEngine { respond(body, status, headersOf(HttpHeaders.ContentType, "application/json")) }
            val client = RealStripeClient(HttpClient(engine), "sk_test_123", apiBase)
            client.billingSubscriptions("cus_gone") to client.cancelActiveSubscriptions("cus_gone")
        }
        val missing = """{"error":{"code":"resource_missing","param":"customer","type":"invalid_request_error"}}"""
        assertEquals(emptyList<BillingSubscription>() to 0, ask(HttpStatusCode.BadRequest, missing))
        assertEquals(null to null, ask(HttpStatusCode.BadRequest, """{"error":{"code":"parameter_invalid","param":"customer"}}"""))
        assertEquals(null to null, ask(HttpStatusCode.NotFound, "{}"))
        assertEquals(null to null, ask(HttpStatusCode.InternalServerError, missing))
    }

    /** ⚠ A deleted customer's subscriptions can still be listed, and are just none. Only the customer itself tells. */
    @Test
    fun isCustomerGone_onlyWhenStripeSaysSo() {
        fun ask(status: HttpStatusCode, body: String) = runBlocking {
            val engine = MockEngine { request ->
                if (request.url.encodedPath.endsWith("/v1/customers/cus_1")) respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))
                else respond("""{"data":[]}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            }
            RealStripeClient(HttpClient(engine), "sk_test_123", apiBase).isCustomerGone("cus_1")
        }
        assertTrue(ask(HttpStatusCode.OK, """{"id":"cus_1","object":"customer","deleted":true}"""))
        assertTrue(ask(HttpStatusCode.NotFound, """{"error":{"code":"resource_missing","param":"id"}}"""))
        assertFalse(ask(HttpStatusCode.OK, """{"id":"cus_1","object":"customer"}"""))
        assertFalse(ask(HttpStatusCode.NotFound, "{}"))
        assertFalse(ask(HttpStatusCode.InternalServerError, """{"error":{"code":"resource_missing"}}"""))
    }

    @Test
    fun createCheckoutSession_namesTheCustomerOrTheAddress_andTheAddressOnceTheCustomerIsGone() {
        val forms = mutableListOf<Parameters>()
        var deleted = false
        val engine = MockEngine { request ->
            val form = (request.body as FormDataContent).formData.also { forms += it }
            val json = headersOf(HttpHeaders.ContentType, "application/json")
            if (deleted && form["customer"] != null) {
                respond("""{"error":{"code":"resource_missing","param":"customer"}}""", HttpStatusCode.BadRequest, json)
            } else {
                respond("""{"id":"cs_1","url":"https://checkout.stripe.com/c/pay/cs_1"}""", HttpStatusCode.OK, json)
            }
        }
        val request = CheckoutSessionRequest(
            priceId = "price_basic", ownerId = "owner-1", productId = ProductCatalog.BASIC, successUrl = "tenshu://ok",
            cancelUrl = "tenshu://no", accountId = "acct-1", customerId = "cus_1", customerEmail = "buyer@b.com",
        )
        val client = RealStripeClient(HttpClient(engine), "sk_test_123", apiBase)
        runBlocking {
            client.createCheckoutSession(request)
            deleted = true
            assertEquals("cs_1", client.createCheckoutSession(request)?.id)
        }
        assertEquals(
            listOf("cus_1" to null, "cus_1" to null, null to "buyer@b.com"),
            forms.map { it["customer"] to it["customer_email"] },
        )
    }

    @Test
    fun endCheckoutSession_whenStillOpenOrUnreadable_isNotAnAnswer() {
        val refused = HttpStatusCode.TooManyRequests to "{}"
        assertEquals(null, endOf(refused, HttpStatusCode.OK to """{"id":"cs_1","status":"open"}"""))
        assertEquals(null, endOf(refused, HttpStatusCode.InternalServerError to "{}"))
    }

    @Test
    fun chargeCustomer_tellsNoCustomerFromNoAnswer() {
        fun ask(status: HttpStatusCode, body: String) = runBlocking {
            val engine = MockEngine { respond(body, status, headersOf(HttpHeaders.ContentType, "application/json")) }
            RealStripeClient(HttpClient(engine), "sk_test_123", apiBase).chargeCustomer("ch_1")
        }
        assertEquals(ChargeCustomer("cus_7"), ask(HttpStatusCode.OK, """{"id":"ch_1","customer":"cus_7"}"""))
        assertEquals(ChargeCustomer(null), ask(HttpStatusCode.OK, """{"id":"ch_1","customer":null}"""))
        assertEquals(null, ask(HttpStatusCode.InternalServerError, "{}"))
    }

    private fun periodOf(status: HttpStatusCode, body: String): StripePeriod? {
        val engine = MockEngine { request ->
            assertEquals("cus_1", request.url.parameters["customer"])
            respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        return runBlocking { RealStripeClient(HttpClient(engine), secretKey = "sk_test_123", apiBase = apiBase).billingPeriod("cus_1") }
    }

    /** The period sits on the subscription's items; a cancel at its end, or at a set date, means it does not renew. */
    @Test
    fun billingPeriod_readsThePeriodEnd_andWhetherItRenews() {
        fun subscription(extra: String, status: String = "active") =
            """{"data":[{"id":"sub_1","status":"$status",$extra"items":{"data":[{"current_period_end":1700000000}]}}]}"""

        assertEquals(StripePeriod(1_700_000_000_000, renews = true), periodOf(HttpStatusCode.OK, subscription("\"cancel_at_period_end\":false,\"cancel_at\":null,")))
        assertEquals(StripePeriod(1_700_000_000_000, renews = false), periodOf(HttpStatusCode.OK, subscription("\"cancel_at_period_end\":true,")))
        assertEquals(StripePeriod(1_700_000_000_000, renews = false), periodOf(HttpStatusCode.OK, subscription("\"cancel_at\":1700000000,")))
        // A set end date before the period is over is the end; one after it leaves this period renewing.
        assertEquals(StripePeriod(1_699_000_000_000, renews = false), periodOf(HttpStatusCode.OK, subscription("\"cancel_at\":1699000000,")))
        assertEquals(StripePeriod(1_700_000_000_000, renews = true), periodOf(HttpStatusCode.OK, subscription("\"cancel_at\":1800000000,")))
        // A failed charge being retried: open. Collection paused: nothing is charged.
        assertEquals(StripePeriod(1_700_000_000_000, renews = null), periodOf(HttpStatusCode.OK, subscription("", status = "past_due")))
        assertEquals(StripePeriod(1_700_000_000_000, renews = false), periodOf(HttpStatusCode.OK, subscription("\"pause_collection\":{\"behavior\":\"void\"},")))
        // Paused or unpaid: nothing is charged at that date.
        assertEquals(StripePeriod(1_700_000_000_000, renews = false), periodOf(HttpStatusCode.OK, subscription("", status = "paused")))
        // An older API version carries the period on the subscription itself.
        assertEquals(
            StripePeriod(1_700_000_000_000, renews = true),
            periodOf(HttpStatusCode.OK, """{"data":[{"id":"sub_1","status":"active","current_period_end":1700000000,"items":{"data":[{}]}}]}"""),
        )
    }

    /** ⚠ A started-and-unpaid upgrade or a paused leftover must not hide the plan that is being paid. */
    @Test
    fun billingPeriod_isThatOfTheSubscriptionBeingPaid() {
        fun listed(vararg subscriptions: String) = """{"data":[${subscriptions.joinToString(",")}]}"""
        fun one(status: String, end: Long) = """{"id":"sub_$end","status":"$status","items":{"data":[{"current_period_end":$end}]}}"""

        assertEquals(
            StripePeriod(1_700_000_000_000, renews = true),
            periodOf(HttpStatusCode.OK, listed(one("incomplete", 1_900_000_000), one("active", 1_700_000_000), one("paused", 1_800_000_000))),
        )
        assertEquals(null, periodOf(HttpStatusCode.OK, listed(one("incomplete", 1_900_000_000))))
    }

    @Test
    fun billingPeriod_readsWhatARenewalCosts() {
        fun withPrice(price: String, quantity: Int = 1) =
            """{"data":[{"id":"sub_1","status":"active","items":{"data":[{"current_period_end":1700000000,"quantity":$quantity,"price":$price}]}}]}"""

        assertEquals(
            StripePeriod(1_700_000_000_000, true, priceMicros = 2_990_000, currency = "EUR"),
            periodOf(HttpStatusCode.OK, withPrice("""{"id":"price_1","unit_amount":299,"currency":"eur"}""")),
        )
        // A currency without decimals, and a quantity.
        assertEquals(
            StripePeriod(1_700_000_000_000, true, priceMicros = 1_000_000_000, currency = "JPY"),
            periodOf(HttpStatusCode.OK, withPrice("""{"id":"price_1","unit_amount":500,"currency":"jpy"}""", quantity = 2)),
        )
        // A price without a fixed amount (tiered or metered): no figure at all, never a wrong one.
        assertEquals(
            StripePeriod(1_700_000_000_000, true, priceMicros = null, currency = "EUR"),
            periodOf(HttpStatusCode.OK, withPrice("""{"id":"price_1","unit_amount":null,"currency":"eur"}""")),
        )
    }

    @Test
    fun billingPeriod_saysNothing_whenNothingBills_orStripeFails() {
        assertEquals(null, periodOf(HttpStatusCode.OK, """{"data":[]}"""))
        assertEquals(null, periodOf(HttpStatusCode.OK, """{"data":[{"id":"sub_1","status":"canceled","items":{"data":[{"current_period_end":1700000000}]}}]}"""))
        assertEquals(null, periodOf(HttpStatusCode.InternalServerError, "{}"))
        assertEquals(null, periodOf(HttpStatusCode.OK, "not json"))
    }
}
