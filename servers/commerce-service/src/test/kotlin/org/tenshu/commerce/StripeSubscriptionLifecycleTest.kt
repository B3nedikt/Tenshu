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
import org.tenshu.commerce.store.AcceptanceKind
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
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The Stripe subscription lifecycle across **both** events the deployment subscribes to
 * (`deploy-commerce.md` step 2) — WC-1b.
 *
 * Two field-mapping defects lived here and were **entangled**, which is why they are fixed and
 * tested together:
 *
 *  1. **Renewals granted nothing.** `StripeClient` sets `subscription_data[metadata][product_id]`
 *     so the tier survives past checkout, but Stripe exposes a subscription's metadata on the
 *     invoice as `parent.subscription_details.metadata` (an immutable snapshot at finalization) —
 *     *not* as the invoice's own `metadata`, which was all this code read. Every `invoice.paid`
 *     therefore looked tier-less and was skipped, and a renewal arrives **only** as `invoice.paid`.
 *  2. **The paid window was the TTL, not the billing period.** `current_period_end` is a
 *     *Subscription* field and appears on neither object, so `validUntil` always fell back to
 *     7 days while the customer was billed monthly.
 *
 * Net before the fix: a paying customer got ~7 days of the paid tier and then silently dropped to
 * Free, because the client renewal tick re-mints from `currentEntitlement`, which by then resolves
 * to the ~permanent Free row.
 *
 * ⚠⚠ Fixing (1) alone would have **created** a double-write — with a readable tier on both events,
 * both would book a statutory invoice for one payment. Hence `invoice.paid` is now the sole invoice
 * writer, pinned by [newSubscriptionCheckout_writesExactlyOneStatutoryInvoice].
 *
 * Field shapes verified against `docs.stripe.com/api/invoices/object` +
 * `docs.stripe.com/api/checkout/sessions/object` (2026-08-09). A live test-mode round-trip is still
 * owed (§6) — these fixtures are the documented shapes, not captured payloads.
 */
class StripeSubscriptionLifecycleTest {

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

    private suspend fun HttpClient.postWebhook(payload: String) =
        post("/commerce/webhook/stripe") {
            contentType(ContentType.Application.Json)
            header("Stripe-Signature", signature(payload))
            setBody(payload)
        }

    // --- fixtures ---------------------------------------------------------------------------

    /**
     * The Checkout Session: carries the tier + the withdrawal ack, but no period of any kind.
     * [paymentStatus] null leaves the field out altogether; [type] is any of the three session
     * events, which all carry the same object.
     */
    private fun checkoutSessionCompleted(
        paymentStatus: String? = "paid",
        type: String = "checkout.session.completed",
        eventId: String = "evt_cs",
        createdSeconds: Long? = FIXED_NOW / 1000,
    ): String {
        val status = (paymentStatus?.let { """"payment_status":"$it",""" } ?: "") +
            (createdSeconds?.let { """"created":$it,""" } ?: "")
        return """
            {"id":"$eventId","type":"$type","data":{"object":{
              "id":"cs_1","customer":"cus_1","customer_email":"buyer@x.com","client_reference_id":"owner-9",
              "customer_details":{"email":"buyer@x.com","address":{"country":"DE"}},
              "amount_total":1190,"currency":"eur","tax":190,$status
              "metadata":{"product_id":"${ProductCatalog.PREMIUM}","owner_id":"owner-9",
                          "withdrawal_ack_tos":"2026-08-06"}}}}
        """.trimIndent()
    }

    /**
     * The invoice for that purchase, and monthly thereafter. The tier rides on
     * `parent.subscription_details.metadata`; the invoice's own metadata is empty, as Stripe sends it.
     * [legacyShape] uses the older top-level `subscription_details` spelling.
     */
    private fun invoicePaid(
        eventId: String,
        periodEndSeconds: Long,
        legacyShape: Boolean = false,
        lineItemPeriod: Boolean = true,
    ): String {
        val subscriptionMetadata = """{"metadata":{"product_id":"${ProductCatalog.PREMIUM}","owner_id":"owner-9"}}"""
        val details = if (legacyShape) {
            """"subscription_details":$subscriptionMetadata,"""
        } else {
            """"parent":{"subscription_details":$subscriptionMetadata},"""
        }
        val lines = if (lineItemPeriod) {
            """"lines":{"data":[{"period":{"end":$periodEndSeconds}}]},"""
        } else {
            ""
        }
        return """
            {"id":"$eventId","type":"invoice.paid","data":{"object":{
              "id":"in_$eventId","customer":"cus_1","customer_email":"buyer@x.com",
              "customer_details":{"email":"buyer@x.com","address":{"country":"DE"}},
              "amount_paid":1190,"currency":"eur","tax":190,"metadata":{},
              $details$lines
              "period_start":${FIXED_NOW / 1000},"period_end":$periodEndSeconds,
              "subscription":"sub_1"}}}
        """.trimIndent()
    }

    // --- the double-write, now prevented -----------------------------------------------------

    @Test
    fun newSubscriptionCheckout_writesExactlyOneStatutoryInvoice() = appTest { client ->
        client.postWebhook(checkoutSessionCompleted())
        client.postWebhook(invoicePaid("evt_in", periodEndSeconds = ONE_MONTH_OUT_SECONDS))

        // ⚠⚠ Both events describe ONE payment. The invoice belongs to `invoice.paid`, which IS the
        // invoice; a Checkout Session has no number, no period and no tax breakdown of its own.
        val invoices = store.allInvoices()
        assertEquals(1, invoices.size)
        assertEquals(1190, invoices.single().amountMinor)
        assertEquals(190, invoices.single().vatAmountMinor)
        assertEquals("in_evt_in", invoices.single().stripeInvoiceId, "the invoice event owns the row")
    }

    @Test
    fun theCheckoutEventStillGrantsImmediately_soAPaidCustomerIsNeverLeftWaiting() = appTest { client ->
        client.postWebhook(checkoutSessionCompleted())

        val account = assertNotNull(store.findAccountByEmail("buyer@x.com"))
        assertEquals(ProductCatalog.PREMIUM, store.currentEntitlement(account.id, FIXED_NOW)?.productId)
        assertTrue(store.allInvoices().isEmpty(), "…but it does not book the invoice")
    }

    // --- a completed checkout is not a paid one (T-CB-17) ---------------------------------------

    /** Whether the buyer holds the paid tier, and whether the purchase-time waiver was written. */
    private fun paidTier(): String? =
        store.findAccountByEmail("buyer@x.com")?.let { store.currentEntitlement(it.id, FIXED_NOW)?.productId }

    private fun waivers(): Int = store.acceptances().count { it.kind == AcceptanceKind.PurchaseWithdrawalWaiver }

    /**
     * ⚠⚠ A delayed method (SEPA Direct Debit) completes the session days before the money moves:
     * Stripe sends `checkout.session.completed` with `payment_status: unpaid`. Granting on it gave
     * a week of the paid tier to anyone who started a debit that then bounced.
     */
    @Test
    fun anUnpaidCheckoutGrantsNothing_andIsStillAcknowledged() = appTest { client ->
        val response = client.postWebhook(checkoutSessionCompleted(paymentStatus = "unpaid"))

        assertEquals(HttpStatusCode.OK, response.status, "refusing the event would only make Stripe retry it")
        assertEquals(null, paidTier(), "nothing is granted for money that has not moved")
        assertEquals(0, waivers(), "and no waiver is recorded for a purchase that has not completed")
    }

    /** The session's own word that the delayed payment arrived: the grant and the waiver, then. */
    @Test
    fun aDelayedPaymentThatClears_grantsThen_withTheWaiverTheSessionCarried() = appTest { client ->
        client.postWebhook(checkoutSessionCompleted(paymentStatus = "unpaid"))
        assertEquals(null, paidTier())

        val response = client.postWebhook(
            checkoutSessionCompleted("paid", "checkout.session.async_payment_succeeded", "evt_cs_ok"),
        )

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(ProductCatalog.PREMIUM, paidTier())
        assertEquals(1, waivers(), "the session is the only event of this purchase that carries the waiver")
        assertTrue(store.allInvoices().isEmpty(), "the statutory invoice still belongs to invoice.paid alone")
    }

    @Test
    fun aDelayedPaymentThatFails_grantsNothing_andEndsNothing() = appTest { client ->
        // An earlier, paid period on the same account: a failed attempt must not take it away.
        client.postWebhook(invoicePaid("evt_earlier", periodEndSeconds = ONE_MONTH_OUT_SECONDS))
        val before = store.listEntitlementHistory(assertNotNull(store.findAccountByEmail("buyer@x.com")).id)

        client.postWebhook(checkoutSessionCompleted(paymentStatus = "unpaid"))
        val response = client.postWebhook(
            checkoutSessionCompleted("unpaid", "checkout.session.async_payment_failed", "evt_cs_failed"),
        )

        assertEquals(HttpStatusCode.OK, response.status)
        val account = assertNotNull(store.findAccountByEmail("buyer@x.com"))
        assertEquals(before, store.listEntitlementHistory(account.id), "no row added, none ended")
        assertEquals(0, waivers())
    }

    /**
     * The gate comes before the account is resolved, so an unpaid session is settled business:
     * recorded, never `unbound`. Leaving it resendable would be for a payment that does not exist.
     * The event that reports the money is the one resolved, and the one an operator may resend.
     */
    @Test
    fun anUnpaidSessionIsRecorded_andOnlyThePaidOneCanBeLeftUnbound() = appTest { client ->
        // An account the session reaches by address alone (no account id, no attached customer).
        store.createAccount("buyer@x.com", Rail.Free, FIXED_NOW)

        val unpaid = client.postWebhook(checkoutSessionCompleted(paymentStatus = "unpaid"))
        assertTrue("\"ok\"" in unpaid.bodyAsText(), "an unpaid session is acknowledged as handled")
        assertTrue(store.stripeEventSeen("evt_cs"))

        val paid = client.postWebhook(
            checkoutSessionCompleted("paid", "checkout.session.async_payment_succeeded", "evt_cs_ok"),
        )
        assertTrue("unbound" in paid.bodyAsText(), "the payment is real, so this one waits for an operator")
        assertFalse(store.stripeEventSeen("evt_cs_ok"))
        assertEquals(null, paidTier())
    }

    /** The event's name is not the proof: the gate reads the status on every session event. */
    @Test
    fun anAsyncSuccessThatDoesNotSayPaid_grantsNothing() = appTest { client ->
        client.postWebhook(checkoutSessionCompleted("unpaid", "checkout.session.async_payment_succeeded"))

        assertEquals(null, paidTier())
    }

    /** Fails closed: a session that does not say it was paid was not, for the purposes of a grant. */
    @Test
    fun aCheckoutThatNamesNoPaymentStatus_grantsNothing() = appTest { client ->
        client.postWebhook(checkoutSessionCompleted(paymentStatus = null))

        assertEquals(null, paidTier())
    }

    /**
     * `no_payment_required` is Stripe saying nothing was charged at checkout (a trial, a coupon
     * that covers the first invoice). This service configures neither, so the session never grants
     * on it; if one is ever set up, Stripe settles the first invoice and `invoice.paid` grants.
     */
    @Test
    fun noPaymentRequired_waitsForTheInvoice() = appTest { client ->
        client.postWebhook(checkoutSessionCompleted(paymentStatus = "no_payment_required"))
        assertEquals(null, paidTier())

        client.postWebhook(invoicePaid("evt_in", periodEndSeconds = ONE_MONTH_OUT_SECONDS))
        assertEquals(ProductCatalog.PREMIUM, paidTier())
    }

    // --- the dead renewal, now alive ---------------------------------------------------------

    @Test
    fun renewalExtendsThePaidWindow_readingTheTierFromTheSubscriptionSnapshot() = appTest { client ->
        client.postWebhook(checkoutSessionCompleted())
        val account = assertNotNull(store.findAccountByEmail("buyer@x.com"))
        val afterCheckout = assertNotNull(store.currentEntitlement(account.id, FIXED_NOW)).validUntil

        client.postWebhook(invoicePaid("evt_renewal", periodEndSeconds = ONE_MONTH_OUT_SECONDS))

        val extended = assertNotNull(store.currentEntitlement(account.id, FIXED_NOW))
        assertEquals(ProductCatalog.PREMIUM, extended.productId)
        assertTrue(extended.validUntil > afterCheckout, "the renewal must push the window out")
        assertEquals(ONE_MONTH_OUT_SECONDS * 1000 + RENEWAL_GRACE_MS, extended.validUntil)
    }

    /** The pre-`parent` API spelling must work too — the endpoint's API version decides which arrives. */
    @Test
    fun legacyTopLevelSubscriptionDetails_isAlsoRead() = appTest { client ->
        client.postWebhook(invoicePaid("evt_legacy", ONE_MONTH_OUT_SECONDS, legacyShape = true))

        val account = assertNotNull(store.findAccountByEmail("buyer@x.com"))
        assertEquals(ProductCatalog.PREMIUM, store.currentEntitlement(account.id, FIXED_NOW)?.productId)
    }

    // --- the window follows the billing period ------------------------------------------------

    @Test
    fun paidWindowFollowsTheInvoicePeriod_notTheSevenDayTtl() = appTest { client ->
        client.postWebhook(invoicePaid("evt_in", periodEndSeconds = ONE_MONTH_OUT_SECONDS))

        val account = assertNotNull(store.findAccountByEmail("buyer@x.com"))
        val sevenDaysMs = CommerceConfig.DEFAULT_ENTITLEMENT_TTL_HOURS * 60 * 60 * 1000
        val validUntil = assertNotNull(store.currentEntitlement(account.id, FIXED_NOW)).validUntil
        assertEquals(ONE_MONTH_OUT_SECONDS * 1000 + RENEWAL_GRACE_MS, validUntil)
        assertTrue(validUntil > FIXED_NOW + sevenDaysMs, "a monthly subscription must outlast the TTL")
    }

    /**
     * ⚠ An invoice's top-level `period_start`/`period_end` are legitimately equal when nothing
     * accrued over the span — Stripe's own reference example shows both at the creation timestamp.
     * Using such a period would grant a **zero-length** entitlement, strictly worse than the fallback
     * it replaced, so a non-future candidate is refused.
     */
    @Test
    fun aDegeneratePeriodFallsBackToTheTtl_ratherThanGrantingNothing() = appTest { client ->
        val degenerate = FIXED_NOW / 1000 // period_end == period_start == now
        client.postWebhook(invoicePaid("evt_in", periodEndSeconds = degenerate, lineItemPeriod = false))

        val account = assertNotNull(store.findAccountByEmail("buyer@x.com"))
        val sevenDaysMs = CommerceConfig.DEFAULT_ENTITLEMENT_TTL_HOURS * 60 * 60 * 1000
        assertEquals(
            FIXED_NOW + sevenDaysMs,
            assertNotNull(store.currentEntitlement(account.id, FIXED_NOW)).validUntil,
        )
    }

    // --- things a renewal must NOT do ---------------------------------------------------------

    @Test
    fun aRenewalNeverManufacturesAWithdrawalAcknowledgement() = appTest { client ->
        client.postWebhook(checkoutSessionCompleted())
        client.postWebhook(invoicePaid("evt_renewal", ONE_MONTH_OUT_SECONDS))

        // Exactly one waiver — from the purchase. A renewal is not a fresh contract, and the ack is
        // read from the object's OWN metadata precisely so this cannot drift.
        assertEquals(
            1,
            store.acceptances().count { it.kind == AcceptanceKind.PurchaseWithdrawalWaiver },
        )
    }

    @Test
    fun aRenewalDoesNotReBindTheSameOwner() = appTest { client ->
        client.postWebhook(checkoutSessionCompleted())
        client.postWebhook(invoicePaid("evt_r1", ONE_MONTH_OUT_SECONDS))
        client.postWebhook(invoicePaid("evt_r2", ONE_MONTH_OUT_SECONDS + 100))

        val account = assertNotNull(store.findAccountByEmail("buyer@x.com"))
        assertEquals("owner-9", store.liveOwner(account.id))
        // Churning an `account_owner` row per renewal would pollute the A30 history for no change.
        assertEquals(account.id, store.accountIdForOwner("owner-9"))
    }

    /**
     * ⚠⚠ The invoice names the realm of the original checkout for the life of the subscription. Someone who lost that
     * realm and signed in on a new one (§3.4) would be moved back to the dead one at every renewal.
     */
    @Test
    fun aRenewalDoesNotMoveTheAccountBackToTheRealmItWasBoughtOn() = appTest { client ->
        client.postWebhook(checkoutSessionCompleted())
        val account = assertNotNull(store.findAccountByEmail("buyer@x.com"))
        store.bindOwner(account.id, "owner-recovered", FIXED_NOW)

        client.postWebhook(invoicePaid("evt_renewal", ONE_MONTH_OUT_SECONDS))

        assertEquals("owner-recovered", store.liveOwner(account.id))
        assertEquals(ProductCatalog.PREMIUM, store.currentEntitlement(account.id, FIXED_NOW)?.productId, "still renewed")
    }

    /**
     * ⚠⚠ A delayed payment reports days after the checkout was started, and Stripe redelivers for days. Someone who
     * recovered into a new realm in between must not be taken back to the one they bought from.
     */
    @Test
    fun aCheckoutStartedBeforeTheAccountMovedOn_doesNotMoveItBack() = appTest { client ->
        val account = store.createAccount("buyer@x.com", Rail.Free, FIXED_NOW)
        store.attachStripeCustomer(account.id, "cus_1")
        store.bindOwner(account.id, "owner-recovered", FIXED_NOW)

        client.postWebhook(checkoutSessionCompleted(eventId = "evt_late", createdSeconds = FIXED_NOW / 1000 - 1))
        assertEquals("owner-recovered", store.liveOwner(account.id))
        assertEquals(ProductCatalog.PREMIUM, store.currentEntitlement(account.id, FIXED_NOW)?.productId, "still granted")

        client.postWebhook(checkoutSessionCompleted(eventId = "evt_undated", createdSeconds = null))
        assertEquals("owner-recovered", store.liveOwner(account.id), "an undated session moves nothing")

        client.postWebhook(checkoutSessionCompleted(eventId = "evt_new", createdSeconds = FIXED_NOW / 1000 + 60))
        assertEquals("owner-9", store.liveOwner(account.id), "a checkout started since does move it")
    }

    /** Stripe does not order events: the invoice of a first purchase can arrive before its checkout session. */
    @Test
    fun anInvoiceThatArrivesFirst_stillBindsAnAccountThatHasNoRealm() = appTest { client ->
        client.postWebhook(invoicePaid("evt_in", ONE_MONTH_OUT_SECONDS))

        val account = assertNotNull(store.findAccountByEmail("buyer@x.com"))
        assertEquals("owner-9", store.liveOwner(account.id))
    }

    private companion object {
        const val FIXED_NOW = 1_700_000_000_000L
        const val ONE_MONTH_OUT_SECONDS = (FIXED_NOW / 1000) + 30L * 24 * 60 * 60
    }
}
