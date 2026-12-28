package org.tenshu.commerce

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import org.tenshu.commerce.routing.StripeSupport
import org.tenshu.commerce.store.EntitlementHistory
import org.tenshu.commerce.store.EntitlementSource
import org.tenshu.commerce.store.InMemoryCommerceStore
import org.tenshu.commerce.store.InvoiceDraft
import org.tenshu.commerce.store.Invoice
import org.tenshu.commerce.store.CommerceStore
import org.tenshu.commerce.store.Rail
import org.tenshu.commerce.stripe.ACCOUNT_ID_METADATA_KEY
import org.tenshu.commerce.stripe.BillingSubscription
import org.tenshu.commerce.stripe.ChargeRefund
import org.tenshu.commerce.stripe.CheckoutSession
import org.tenshu.commerce.stripe.CheckoutSessionRequest
import org.tenshu.commerce.stripe.InvoicePaymentEvidence
import org.tenshu.commerce.stripe.StripeClient
import kotlin.test.Test
import kotlin.test.assertEquals

/** What a Stripe plan does around the end of a paid period, and what the books get of an invoice Stripe cannot explain yet. */
class StripeRenewalTest {

    private val store = InMemoryCommerceStore()
    private var now = START
    private var evidence: InvoicePaymentEvidence? = InvoicePaymentEvidence("pi_1", "DE")

    private var booksFail = false

    private val served = object : CommerceStore by store {
        override fun appendInvoice(draft: InvoiceDraft): Invoice {
            if (booksFail) throw java.sql.SQLException("no connection")
            return store.appendInvoice(draft)
        }
    }

    private var billing = emptyList<BillingSubscription>()

    private val stripe = object : StripeClient {
        override suspend fun createCheckoutSession(request: CheckoutSessionRequest): CheckoutSession? = null
        override suspend fun createPortalSession(customerId: String, returnUrl: String): String? = null
        override suspend fun cancelActiveSubscriptions(customerId: String): Int = 0
        override suspend fun billingSubscriptions(customerId: String): List<BillingSubscription> = billing
        override suspend fun refundsForCharge(paymentRef: String): List<ChargeRefund> = emptyList()
        override suspend fun invoicePaymentEvidence(invoiceId: String): InvoicePaymentEvidence? = evidence
    }

    private val account = store.createAccount("buyer@example.com", Rail.Free, START).also {
        store.appendEntitlementHistory(
            EntitlementHistory(it.id, ProductCatalog.FREE, START, START + 3_650 * DAY, EntitlementSource.Free, START),
        )
    }

    private fun appTest(block: suspend (HttpClient) -> Unit) = testApplication {
        val support = StripeSupport(stripe, emptyMap(), SECRET, "tenshu://ok", "tenshu://no", "tenshu://back")
        application { module(store = served, stripe = support, now = { now }) }
        block(client)
    }

    private suspend fun HttpClient.event(id: String, type: String, body: String, createdMs: Long? = now): HttpStatusCode {
        val created = createdMs?.let { """"created":${it / 1_000},""" }.orEmpty()
        val payload = """{"id":"$id","type":"$type",$created"data":{"object":{"customer":"cus_1",$body}}}"""
        val ts = now / 1_000
        return post("/commerce/webhook/stripe") {
            contentType(ContentType.Application.Json)
            header("Stripe-Signature", "t=$ts,v1=${hmacSha256Hex(SECRET, "$ts.$payload")}")
            setBody(payload)
        }.status
    }

    private suspend fun HttpClient.paid(
        id: String,
        from: Long = now,
        until: Long = now + MONTH,
        amounts: String = """"amount_paid":1190,"total":1190,"tax":190""",
        createdMs: Long? = now,
    ) = event(
        id, "invoice.paid",
        """"id":"in_$id",$amounts,"currency":"eur","customer_address":{"country":"DE"},
           "parent":{"subscription_details":{"metadata":{"product_id":"${ProductCatalog.PREMIUM}","$ACCOUNT_ID_METADATA_KEY":"${account.id}"}}},
           "lines":{"data":[{"amount":1190,"period":{"start":${from / 1_000},"end":${until / 1_000}}}]}""",
        createdMs,
    )

    private suspend fun HttpClient.deleted(periodEnd: Long) = event(
        "evt_gone", "customer.subscription.deleted",
        """"id":"sub_1","ended_at":${now / 1_000},"items":{"data":[{"current_period_end":${periodEnd / 1_000}}]}""",
    )

    private fun plan(atMs: Long = now) = store.currentEntitlement(account.id, atMs)?.productId

    private fun stripeGrants() = store.listEntitlementHistory(account.id).filter { it.source == EntitlementSource.Stripe }

    @Test
    fun aRenewalFindsThePlanStillRunning_andAMissedOneEndsItAfterADay() = appTest { client ->
        client.paid("evt_1")
        val end = START + MONTH
        assertEquals(ProductCatalog.PREMIUM, plan(end + HOUR), "Stripe charges the renewal about an hour after the period")
        assertEquals(ProductCatalog.PREMIUM, plan(end + DAY))
        assertEquals(ProductCatalog.FREE, plan(end + DAY + 1))

        now = end + HOUR
        client.paid("evt_2")
        assertEquals(ProductCatalog.PREMIUM, plan(end + MONTH))
    }

    /** Someone pays an old open invoice: that is money in the books, and no plan for today. */
    @Test
    fun anInvoiceForAPeriodThatIsOver_isBookedAndGrantsNothing() = appTest { client ->
        client.paid("evt_old", from = START - 3 * MONTH, until = START - 2 * MONTH)

        assertEquals(ProductCatalog.FREE, plan())
        assertEquals(emptyList(), stripeGrants())
        assertEquals(1_190, store.allInvoices().single().amountMinor)
    }

    @Test
    fun aCancelledPlan_endsWithItsSubscription_notADayLater() = appTest { client ->
        client.paid("evt_1")
        now = START + MONTH
        client.deleted(periodEnd = START + MONTH)

        assertEquals(ProductCatalog.FREE, plan())
    }

    /** The other one's renewal may be an hour away, which is what the extra day is for. */
    @Test
    fun aPlanWithAnotherSubscriptionBilling_keepsItsExtraDay() = appTest { client ->
        client.paid("evt_1")
        now = START + MONTH
        billing = listOf(BillingSubscription("sub_2", listOf("price")))
        client.deleted(periodEnd = START + MONTH)

        assertEquals(ProductCatalog.PREMIUM, plan())
    }

    /** Cancelled at once by an operator or the portal: what was paid is used to its end. */
    @Test
    fun aPlanCancelledInsideItsPeriod_runsToTheEndOfWhatWasPaid() = appTest { client ->
        client.paid("evt_1")
        now = START + 10 * DAY
        client.deleted(periodEnd = START + MONTH)

        assertEquals(ProductCatalog.PREMIUM, plan(START + MONTH))
    }

    /** An earlier subscription's period ends while a later payment still runs. */
    @Test
    fun aPlanPaidFurtherThanTheEndedSubscription_runsOn() = appTest { client ->
        client.paid("evt_1", until = START + 2 * MONTH)
        now = START + MONTH
        client.deleted(periodEnd = START + MONTH)

        assertEquals(ProductCatalog.PREMIUM, plan(START + 2 * MONTH))
    }

    /** ⚠⚠ The row is permanent: without its payment, no later refund or chargeback finds it. */
    @Test
    fun anInvoiceWhosePaymentCannotBeReadYet_isGrantedNow_andBookedWhenStripeAnswers() = appTest { client ->
        evidence = null
        assertEquals(HttpStatusCode.ServiceUnavailable, client.paid("evt_1", createdMs = START))
        assertEquals(ProductCatalog.PREMIUM, plan())
        assertEquals(emptyList(), store.allInvoices())

        now += 30 * 60 * 1_000
        evidence = InvoicePaymentEvidence("pi_1", "DE")
        assertEquals(HttpStatusCode.OK, client.paid("evt_1", from = START, until = START + MONTH, createdMs = START))

        assertEquals("pi_1", store.allInvoices().single().paymentRef)
        assertEquals(1, stripeGrants().size, "the redelivery grants nothing twice")
    }

    /** ⚠⚠ A lost dispute or a switch to Google ended the plan before the redelivery came: it may book, and not bring it back. */
    @Test
    fun theRedeliveryThatOnlyBooks_doesNotBringBackAPlanThatWasEnded() = appTest { client ->
        evidence = null
        client.paid("evt_1", createdMs = START)
        now += 30 * 60 * 1_000
        store.revokePaidEntitlements(account.id, now)
        evidence = InvoicePaymentEvidence("pi_1", "DE")
        assertEquals(HttpStatusCode.OK, client.paid("evt_1", from = START, until = START + MONTH, createdMs = START))

        assertEquals(ProductCatalog.FREE, plan(now + 1))
        assertEquals(1, store.allInvoices().size)
    }

    /** Stripe gives up after three days, and a sale that is in no book at all is worse than one with a gap. */
    @Test
    fun anInvoiceWhosePaymentIsNeverRead_isBookedWithTheGapBeforeStripeGivesUp() = appTest { client ->
        evidence = null
        client.paid("evt_1", createdMs = START)
        now = START + 2 * DAY
        assertEquals(HttpStatusCode.OK, client.paid("evt_1", from = START, until = START + MONTH, createdMs = START))

        assertEquals(null, store.allInvoices().single().paymentRef)
    }

    /** ⚠ Stripe states the tax on the whole invoice; only the part that was paid is money received. */
    @Test
    fun creditOnTheCustomersBalance_takesItsShareOfTheTaxWithIt() = appTest { client ->
        client.paid("evt_1", amounts = """"amount_paid":595,"total":1190,"total_taxes":[{"amount":190}]""")

        val invoice = store.allInvoices().single()
        assertEquals(listOf<Any?>(595L, 95L, 1_900), listOf(invoice.amountMinor, invoice.vatAmountMinor, invoice.vatRateBasisPoints))
    }

    /** ⚠⚠ The same when the database failed between the grant and the booking. */
    @Test
    fun aBookingThatFailed_isMadeUp_withoutASecondGrant() = appTest { client ->
        booksFail = true
        assertEquals(HttpStatusCode.InternalServerError, client.paid("evt_1", createdMs = START))
        assertEquals(1, stripeGrants().size)
        now += 30 * 60 * 1_000
        store.revokePaidEntitlements(account.id, now)
        booksFail = false
        assertEquals(HttpStatusCode.OK, client.paid("evt_1", from = START, until = START + MONTH, createdMs = START))

        assertEquals(ProductCatalog.FREE, plan(now + 1))
        assertEquals(1, stripeGrants().size)
        assertEquals(1, store.allInvoices().size)
    }

    /** An amount too small to charge is added to the next invoice. */
    @Test
    fun aDebtOnTheCustomersBalance_bringsItsShareOfTheTax() = appTest { client ->
        client.paid("evt_1", amounts = """"amount_paid":2380,"total":1190,"total_taxes":[{"amount":190}]""")

        assertEquals(380L to 1_900, store.allInvoices().single().let { it.vatAmountMinor to it.vatRateBasisPoints })
    }

    private companion object {
        const val SECRET = "whsec_test"
        const val START = 1_700_000_000_000L
        const val HOUR = 60 * 60 * 1_000L
        const val DAY = 24 * HOUR
        const val MONTH = 30 * DAY
    }
}
