package org.tenshu.commerce.stripe

import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.delete
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.isSuccess
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.math.BigInteger

/**
 * The outbound-Stripe seam (`commerce-accounts-and-sessions.md` §6). We are the **seller of
 * record**; Stripe is only the processor, so this is a thin client over Stripe's REST API — no
 * `stripe-java` SDK (it would pull a large dependency + its own HTTP client, against this module's
 * hand-rolled grain, mirroring how the device-side commerce clients hand-roll their HTTP). Card
 * data never touches us: Checkout is hosted, so PCI scope stays with Stripe.
 *
 * The interface is the injection point the routing layer depends on; [RealStripeClient] is the live
 * impl and tests substitute a fake (or drive [RealStripeClient] over a `MockEngine`). Live Stripe is
 * not exercised in CI — a real test-mode round-trip is deploy-time verification (like the other
 * commerce phases' on-device passes).
 */
interface StripeClient {

    /**
     * Create a hosted Checkout session (subscription mode, Stripe Tax on) and return its id and redirect
     * URL. `client_reference_id` carries our `ownerId` and `metadata[product_id]` our tier, so the
     * webhook can bind the owner + grant the right entitlement (§6). Stripe collects the email.
     */
    suspend fun createCheckoutSession(request: CheckoutSessionRequest): CheckoutSession?

    /**
     * Make sure nothing more can be bought on [sessionId]: expire it while it is open, else say how it ended. `null` if
     * Stripe could not be asked.
     *
     * ⚠⚠ A hosted page stays payable for a day. Two open pages are two subscriptions, and one left open by a closed
     * account is a subscription nobody has.
     */
    suspend fun endCheckoutSession(sessionId: String): CheckoutEnd? =
        throw UnsupportedOperationException("endCheckoutSession is not implemented by ${this::class.simpleName}")

    /**
     * The customer behind [chargeId], or `null` if the call failed. ⚠ A Dispute names its charge and never a customer,
     * so this is the only way to the account when no invoice carries the payment's reference.
     */
    suspend fun chargeCustomer(chargeId: String): ChargeCustomer? =
        throw UnsupportedOperationException("chargeCustomer is not implemented by ${this::class.simpleName}")

    /**
     * Create a Billing-Portal session for [customerId] (cancellation/management — no in-app
     * dark-pattern cancel, §5.2) and return its URL.
     */
    suspend fun createPortalSession(customerId: String, returnUrl: String): String?

    /** Whether Stripe says that it has no customer [customerId] (any more). `false` also when it could not be asked. */
    suspend fun isCustomerGone(customerId: String): Boolean = false

    /**
     * Cancel every still-billing subscription belonging to [customerId]. Returns how many were
     * cancelled (**0 is a success** — nothing was billing), or `null` if the call failed.
     *
     * ⚠⚠ **Closing an account must call this**, or the customer keeps being charged for a service
     * the webhook now refuses to grant (CE-5 made a closed account un-grantable; without this that
     * turns "closed" into "paying for nothing"). Surfaced by CE-5, built here.
     *
     * ⚠ Keyed by **customer**, not by a stored subscription id: we never persisted one, and a
     * customer can legitimately hold several subscriptions after re-subscribing. Cancelling by
     * customer needs no schema change and cannot miss the second one.
     *
     * ⚠ Idempotent by construction — an already-cancelled subscription is simply not in the
     * billing set, so a retry cancels nothing and reports 0. That is what lets a sweep re-run this
     * forever without state to track.
     */
    suspend fun cancelActiveSubscriptions(customerId: String): Int?

    /**
     * What an `invoice.paid` event no longer says about the payment that settled [invoiceId]: its
     * PaymentIntent (the reference a later chargeback names) and the card's issuing country (the
     * second location evidence). `null` when the lookup failed or the invoice has no payment.
     *
     * ⚠⚠ A read at webhook time, because the invoice row is append-only (§5.2): a later event
     * cannot fill these in. Measured against a live test-mode payload on API `2026-06-24.dahlia` —
     * the invoice carries neither `payment_intent`, `charge` nor an unexpanded `payments`.
     */
    suspend fun invoicePaymentEvidence(invoiceId: String): InvoicePaymentEvidence?

    /**
     * Every subscription of [customerId] that still bills or can resume billing, or `null` if the
     * call failed. Empty is an answer: nothing is billing.
     *
     * ⚠⚠ Checkout asks this before selling, because a hosted Checkout always starts a NEW
     * subscription. Buying a tier twice, or "upgrading" through it, left two subscriptions billing
     * side by side (first live pass: Basic bought three times, all three charging).
     */
    suspend fun billingSubscriptions(customerId: String): List<BillingSubscription>?

    /**
     * When the paid period of [customerId]'s subscription ends and whether Stripe bills again then; `null` when the
     * call failed or nothing is billing. Asked live, for the plan page: nothing of it is stored.
     */
    suspend fun billingPeriod(customerId: String): StripePeriod? = null

    /**
     * The succeeded refunds on [paymentRef] (a PaymentIntent or charge id), or `null` if the call failed.
     *
     * ⚠⚠ `charge.refunded` stopped listing them: on the live pass (API `2026-06-24.dahlia`) the
     * event carried `amount_refunded` and no `refunds` at all, so every refund was acknowledged
     * and credited nothing.
     */
    suspend fun refundsForCharge(paymentRef: String): List<ChargeRefund>?

    /**
     * Give back everything still left on [paymentRef] (a PaymentIntent or charge id). False if Stripe did not take it on.
     *
     * ⚠⚠ True does not mean that the money has moved: a refund of a bank debit, or of a card payment our balance does not
     * cover yet, stays `pending` for days. Its credit note is written when Stripe reports it done (`refund.updated`).
     *
     * ⚠⚠ Safe to retry without remembering anything: no amount is named, so Stripe refunds what is left and answers
     * `charge_already_refunded` once nothing is, which is a success here.
     */
    suspend fun refundPayment(paymentRef: String): Boolean =
        throw UnsupportedOperationException("refundPayment is not implemented by ${this::class.simpleName}")

    /**
     * The customer moved their plan to another rail (`commerce-store-link-out.md` D6): refund the
     * unused part of every still-billing subscription's current period, pro rata, then cancel it.
     * Returns the refunded total in minor units (**0 is a success**), or `null` if any step failed.
     *
     * ⚠⚠ Safe to retry, and the caller relies on that: before refunding a payment it lists that
     * payment's refunds, and an earlier one tagged `rail_switch` for the subscription counts as
     * done — so a retry after a failed cancel refunds nothing twice. An idempotency-key error is
     * never read as "already refunded": Stripe also replays a failed first attempt under its key.

     *
     * ⚠ The refund raises `charge.refunded`, which writes the statutory credit note as for any
     * refund (WC-1); nothing here touches the ledger.
     */
    suspend fun refundUnusedAndCancel(customerId: String, nowMs: Long): Long? =
        throw UnsupportedOperationException("refundUnusedAndCancel is not implemented by ${this::class.simpleName}")
}

/** A hosted Checkout session: where to send the buyer, and the id it is ended by. */
data class CheckoutSession(val id: String, val url: String)

/** How a Checkout session ended; see [StripeClient.endCheckoutSession]. */
sealed interface CheckoutEnd {
    /** Nobody bought anything on it, and nobody can now. */
    data object Unused : CheckoutEnd

    /** It was bought on before it could be ended, by [customerId]. */
    data class Completed(val customerId: String) : CheckoutEnd
}

/** See [StripeClient.chargeCustomer]. [customerId] is null for a charge that has no customer. */
data class ChargeCustomer(val customerId: String?)

data class ChargeRefund(val id: String, val amountMinor: Long, val currency: String?)

/** One still-billing subscription and the prices on it. */
data class BillingSubscription(val id: String, val priceIds: List<String>)

/**
 * The end of a subscription's paid period (epoch ms), and whether it renews then: false once the user cancelled or
 * billing is paused, null while a failed charge is being retried.
 */
data class StripePeriod(
    val periodEndMs: Long,
    val renews: Boolean?,
    /** What a renewal costs, in millionths of a unit of [currency]: the items' prices times their quantities. */
    val priceMicros: Long? = null,
    /** ISO 4217 code of [priceMicros], upper case. */
    val currency: String? = null,
)

/**
 * See [StripeClient.invoicePaymentEvidence]. Either half may be absent on its own; both are when Stripe holds no payment for
 * the invoice, such as one marked paid by hand.
 */
data class InvoicePaymentEvidence(val paymentRef: String?, val cardCountry: String?)

/** Stripe metadata key naming the buying account; see [CheckoutSessionRequest.accountId]. */
const val ACCOUNT_ID_METADATA_KEY = "account_id"

/** What [StripeClient.createCheckoutSession] needs; assembled by the checkout route from config. */
data class CheckoutSessionRequest(
    val priceId: String,
    val ownerId: String,
    val productId: String,
    val successUrl: String,
    val cancelUrl: String,
    /**
     * The signed-in account that is buying. Carried as Stripe metadata on the session **and** the
     * subscription, so every event of this purchase, renewals included, names the account it
     * belongs to.
     *
     * ⚠⚠ This is what the webhook grants by. The email on a Stripe event is whatever the payer's
     * customer carries, which is not proof of who owns an account here (threat model T-CB-16).
     */
    val accountId: String,
    /**
     * Terms version the customer acknowledged immediate performance against (policy §5.4). Carried
     * as Stripe metadata so it comes back on the event, and the waiver is recorded only for a
     * purchase that completed.
     */
    val withdrawalAckTosVersion: String = "",
    /**
     * The buyer's existing Stripe customer, else the account email. Either one fixes the email on
     * the hosted page, so the receipt and the invoice name the account's own address. The email is for
     * when there is no customer, or Stripe has none by that id any more: it takes only one of the two.
     */
    val customerId: String? = null,
    val customerEmail: String? = null,
)

/**
 * Live [StripeClient] over Stripe's REST API. Requests are `application/x-www-form-urlencoded`
 * (Stripe's wire format) with a Bearer secret key; responses are JSON, from which we read only the
 * hosted `url`. [apiBase] is injectable so a `MockEngine` test can point it at a stub.
 */
class RealStripeClient(
    private val http: HttpClient,
    private val secretKey: String,
    private val apiBase: String = DEFAULT_API_BASE,
) : StripeClient {

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * ⚠⚠ Every request names its API version. Without the header Stripe answers in the ACCOUNT's
     * default version, which need not be the one the webhook endpoint is pinned to — and the
     * lookups below read shapes (`/v1/invoice_payments`, its expansion) that older versions do not
     * have. A miss there is silent: the invoice is booked with the fields empty.
     */
    private fun HttpRequestBuilder.stripeHeaders() {
        header("Authorization", "Bearer $secretKey")
        header("Stripe-Version", API_VERSION)
    }

    override suspend fun createCheckoutSession(request: CheckoutSessionRequest): CheckoutSession? {
        val response = requestCheckout(request)
        if (request.customerId != null && response.namesNoSuchCustomer()) return createCheckoutSession(request.copy(customerId = null))
        if (!response.status.isSuccess()) return null
        val session = runCatching { json.parseToJsonElement(response.bodyAsText()).jsonObject }.getOrNull() ?: return null
        return CheckoutSession(id = session.string("id") ?: return null, url = session.string("url") ?: return null)
    }

    private suspend fun requestCheckout(request: CheckoutSessionRequest): HttpResponse =
        http.submitForm(
            url = "$apiBase/v1/checkout/sessions",
            formParameters = Parameters.build {
                append("mode", "subscription")
                append("client_reference_id", request.ownerId)
                append("success_url", request.successUrl)
                append("cancel_url", request.cancelUrl)
                append("line_items[0][price]", request.priceId)
                append("line_items[0][quantity]", "1")
                append("automatic_tax[enabled]", "true")
                // Propagate the tier onto the subscription so it rides through to invoice.paid too.
                append("metadata[product_id]", request.productId)
                append("metadata[owner_id]", request.ownerId)
                append("subscription_data[metadata][product_id]", request.productId)
                append("subscription_data[metadata][owner_id]", request.ownerId)
                // On both, like the tier: a renewal arrives only as `invoice.paid`, which carries
                // the subscription's metadata and never the session's.
                append("metadata[$ACCOUNT_ID_METADATA_KEY]", request.accountId)
                append("subscription_data[metadata][$ACCOUNT_ID_METADATA_KEY]", request.accountId)
                if (request.withdrawalAckTosVersion.isNotBlank()) {
                    append("metadata[withdrawal_ack_tos]", request.withdrawalAckTosVersion)
                }
                if (request.customerId != null) {
                    append("customer", request.customerId)
                    // Stripe Tax needs an address on an existing customer; let Checkout keep it.
                    append("customer_update[address]", "auto")
                } else if (request.customerEmail != null) {
                    append("customer_email", request.customerEmail)
                }
            },
        ) {
            stripeHeaders()
        }

    override suspend fun endCheckoutSession(sessionId: String): CheckoutEnd? {
        val expired = runCatching {
            http.post("$apiBase/v1/checkout/sessions/$sessionId/expire") { stripeHeaders() }
        }.getOrNull() ?: return null
        if (expired.status.isSuccess()) return CheckoutEnd.Unused
        // Only an open session can be expired. Read what became of it rather than guess from the error.
        val read = runCatching {
            http.get("$apiBase/v1/checkout/sessions/$sessionId") { stripeHeaders() }
        }.getOrNull() ?: return null
        // A session this Stripe account does not have (the keys were changed) sells nothing here.
        if (read.status == HttpStatusCode.NotFound) return CheckoutEnd.Unused
        if (!read.status.isSuccess()) return null
        val session = runCatching { json.parseToJsonElement(read.bodyAsText()).jsonObject }.getOrNull() ?: return null
        return when (session.string("status")) {
            "expired" -> CheckoutEnd.Unused
            // Without a customer (deleted since) there is no subscription either: deleting one ends them.
            "complete" -> session.string("customer")?.let { CheckoutEnd.Completed(it) } ?: CheckoutEnd.Unused
            else -> null
        }
    }

    override suspend fun chargeCustomer(chargeId: String): ChargeCustomer? {
        val response = runCatching {
            http.get("$apiBase/v1/charges/$chargeId") { stripeHeaders() }
        }.getOrNull() ?: return null
        if (!response.status.isSuccess()) return null
        return runCatching {
            ChargeCustomer(json.parseToJsonElement(response.bodyAsText()).jsonObject.string("customer"))
        }.getOrNull()
    }

    override suspend fun createPortalSession(customerId: String, returnUrl: String): String? {
        val response = http.submitForm(
            url = "$apiBase/v1/billing_portal/sessions",
            formParameters = Parameters.build {
                append("customer", customerId)
                append("return_url", returnUrl)
            },
        ) {
            stripeHeaders()
        }
        return response.readUrlOrNull()
    }

    override suspend fun cancelActiveSubscriptions(customerId: String): Int? {
        // `status=all` on purpose. Filtering server-side on `active` would miss `trialing`,
        // `past_due`, `unpaid` and `paused` — every one of which still bills or converts to
        // billing, so a trial left running on a closed account would charge them later.
        val listed = runCatching {
            http.get("$apiBase/v1/subscriptions") {
                stripeHeaders()
                parameter("customer", customerId)
                parameter("status", "all")
                parameter("limit", SUBSCRIPTION_PAGE_SIZE)
            }
        }.getOrNull() ?: return null
        if (listed.namesNoSuchCustomer()) return 0
        if (!listed.status.isSuccess()) return null

        val ids = runCatching {
            json.parseToJsonElement(listed.bodyAsText()).jsonObject["data"]?.jsonArray.orEmpty()
                .mapNotNull { element ->
                    val obj = element.jsonObject
                    val status = obj["status"]?.jsonPrimitive?.content
                    // Terminal states cost nothing and cannot resume; anything else is cancelled.
                    if (status in TERMINAL_SUBSCRIPTION_STATES) null
                    else obj["id"]?.jsonPrimitive?.content
                }
        }.getOrNull() ?: return null

        var cancelled = 0
        for (id in ids) {
            val response = runCatching {
                http.delete("$apiBase/v1/subscriptions/$id") {
                    stripeHeaders()
                }
            }.getOrNull()
            // ⚠ A partial failure reports `null`, not the partial count: the caller's contract is
            // "did everything stop billing?", and answering "3" when a fourth is still live would
            // read as success and stop the retry that is meant to finish the job.
            if (response == null || !response.status.isSuccess()) return null
            cancelled++
        }
        return cancelled
    }

    /**
     * Stripe has no such customer (any more): deleting one ends its subscriptions, so nothing bills. ⚠ Taken for a failure,
     * it would refuse that buyer every later checkout. Only this one code; any other error is no answer.
     */
    private suspend fun HttpResponse.namesNoSuchCustomer(): Boolean =
        (status == HttpStatusCode.BadRequest || status == HttpStatusCode.NotFound) && runCatching {
            val error = json.parseToJsonElement(bodyAsText()).jsonObject["error"] as? JsonObject
            error?.string("code") == "resource_missing" && error.string("param") == "customer"
        }.getOrDefault(false)

    override suspend fun isCustomerGone(customerId: String): Boolean = runCatching {
        val found = http.get("$apiBase/v1/customers/$customerId") { stripeHeaders() }
        // ⚠ A deleted customer is still answered, and says so. One of the other mode is not found.
        val body = json.parseToJsonElement(found.bodyAsText()).jsonObject
        if (found.status.isSuccess()) body.string("deleted") == "true"
        else found.status == HttpStatusCode.NotFound && (body["error"] as? JsonObject)?.string("code") == "resource_missing"
    }.getOrDefault(false)

    override suspend fun billingSubscriptions(customerId: String): List<BillingSubscription>? {
        val listed = runCatching {
            http.get("$apiBase/v1/subscriptions") {
                stripeHeaders()
                parameter("customer", customerId)
                // `status=all` for the reason [cancelActiveSubscriptions] gives: `trialing`,
                // `past_due` and `paused` all still bill or convert to billing.
                parameter("status", "all")
                parameter("limit", SUBSCRIPTION_PAGE_SIZE)
            }
        }.getOrNull() ?: return null
        if (listed.namesNoSuchCustomer()) return emptyList()
        if (!listed.status.isSuccess()) return null
        return runCatching {
            json.parseToJsonElement(listed.bodyAsText()).jsonObject["data"]?.jsonArray.orEmpty()
                .mapNotNull { element ->
                    val subscription = element.jsonObject
                    if (subscription.string("status") in TERMINAL_SUBSCRIPTION_STATES) return@mapNotNull null
                    val id = subscription.string("id") ?: return@mapNotNull null
                    val prices = ((subscription["items"] as? JsonObject)?.get("data") as? JsonArray).orEmpty()
                        .mapNotNull { ((it as? JsonObject)?.get("price") as? JsonObject)?.string("id") }
                    BillingSubscription(id, prices)
                }
        }.getOrNull()
    }

    override suspend fun billingPeriod(customerId: String): StripePeriod? {
        val listed = runCatching {
            http.get("$apiBase/v1/subscriptions") {
                stripeHeaders()
                parameter("customer", customerId)
                parameter("status", "all")
                parameter("limit", SUBSCRIPTION_PAGE_SIZE)
            }
        }.getOrNull() ?: return null
        if (!listed.status.isSuccess()) return null
        return runCatching {
            val periods = json.parseToJsonElement(listed.bodyAsText()).jsonObject["data"]?.jsonArray.orEmpty()
                .mapNotNull { element -> periodOf(element.jsonObject) }
            // A subscription that is being paid is the plan; one that is paused or unpaid speaks only when it is alone.
            // Several is a state checkout prevents: then the one that runs longest.
            (periods.filter { it.first }.ifEmpty { periods }).maxByOrNull { it.second.periodEndMs }?.second
        }.getOrNull()
    }

    /** One listed subscription as (is being paid, its period); null for one that is over or never started. */
    private fun periodOf(subscription: JsonObject): Pair<Boolean, StripePeriod>? {
        val status = subscription.string("status")
        if (status in TERMINAL_SUBSCRIPTION_STATES || status == "incomplete") return null
        // The period moved from the subscription to its items; an older API version still has it on top.
        val itemEnds = ((subscription["items"] as? JsonObject)?.get("data") as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonObject)?.long("current_period_end") }
        val end = itemEnds.maxOrNull() ?: subscription.long("current_period_end") ?: return null
        val paid = status in RENEWING_SUBSCRIPTION_STATES
        val prices = ((subscription["items"] as? JsonObject)?.get("data") as? JsonArray).orEmpty().map { item ->
            val price = (item as? JsonObject)?.get("price") as? JsonObject
            Triple(price?.long("unit_amount"), price?.string("currency")?.uppercase(), item.jsonObject.long("quantity") ?: 1)
        }
        // One figure only when every item has a price in one currency; a discount is not in it.
        val currency = prices.mapNotNull { it.second }.distinct().singleOrNull()
        val priceMicros = currency?.takeIf { prices.all { it.first != null } }
            ?.let { code -> prices.sumOf { it.first!! * it.third } * microsPerMinorUnit(code) }
        // A set end date: before the period is over it is the end; after it, this period still renews.
        val cancelAt = subscription.long("cancel_at")
        if (cancelAt != null && cancelAt <= end) return paid to StripePeriod(cancelAt * 1_000, renews = false, priceMicros, currency)
        val endsWithPeriod = (subscription["cancel_at_period_end"] as? JsonPrimitive)?.contentOrNull == "true"
        val collectionPaused = subscription["pause_collection"] is JsonObject
        val renews: Boolean? = when {
            endsWithPeriod || collectionPaused || !paid -> false
            // The last charge failed and Stripe is retrying: whether it bills again is open.
            status == "past_due" -> null
            else -> true
        }
        return paid to StripePeriod(end * 1_000, renews, priceMicros, currency)
    }

    override suspend fun refundsForCharge(paymentRef: String): List<ChargeRefund>? {
        val listed = runCatching {
            http.get("$apiBase/v1/refunds") {
                stripeHeaders()
                parameter(if (paymentRef.startsWith("pi_")) "payment_intent" else "charge", paymentRef)
                parameter("limit", SUBSCRIPTION_PAGE_SIZE)
            }
        }.getOrNull() ?: return null
        if (!listed.status.isSuccess()) return null
        return runCatching {
            json.parseToJsonElement(listed.bodyAsText()).jsonObject["data"]?.jsonArray.orEmpty()
                .mapNotNull { element ->
                    val refund = element.jsonObject
                    // A pending or failed refund has moved no money (yet); it arrives again.
                    if (refund.string("status") != "succeeded") return@mapNotNull null
                    val id = refund.string("id") ?: return@mapNotNull null
                    val amount = (refund["amount"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
                        ?: return@mapNotNull null
                    ChargeRefund(id, amount, refund.string("currency"))
                }
        }.getOrNull()
    }

    override suspend fun invoicePaymentEvidence(invoiceId: String): InvoicePaymentEvidence? {
        val response = runCatching {
            http.get("$apiBase/v1/invoice_payments") {
                stripeHeaders()
                parameter("invoice", invoiceId)
                parameter("status", "paid")
                // One call for both halves: the charge hangs four levels down, Stripe's expand limit.
                parameter("expand[]", "data.payment.payment_intent.latest_charge")
            }
        }.getOrNull() ?: return null
        if (!response.status.isSuccess()) return null
        return runCatching {
            val payments = json.parseToJsonElement(response.bodyAsText()).jsonObject["data"]?.jsonArray ?: return null
            if (payments.isEmpty()) return InvoicePaymentEvidence(paymentRef = null, cardCountry = null)
            val payment = payments.first().jsonObject["payment"] as? JsonObject ?: return null
            val intent = payment["payment_intent"] as? JsonObject
            // A non-card payment has no PaymentIntent to expand; its charge id is then a bare string.
            val charge = intent?.get("latest_charge") as? JsonObject
            InvoicePaymentEvidence(
                paymentRef = intent?.string("id") ?: (payment["charge"] as? JsonPrimitive)?.contentOrNull,
                cardCountry = ((charge?.get("payment_method_details") as? JsonObject)
                    ?.get("card") as? JsonObject)?.string("country"),
            )
        }.getOrNull()
    }

    override suspend fun refundUnusedAndCancel(customerId: String, nowMs: Long): Long? {
        val listed = runCatching {
            http.get("$apiBase/v1/subscriptions") {
                stripeHeaders()
                parameter("customer", customerId)
                parameter("status", "all")
                parameter("limit", SUBSCRIPTION_PAGE_SIZE)
            }
        }.getOrNull() ?: return null
        if (!listed.status.isSuccess()) return null
        val subscriptionIds = runCatching {
            json.parseToJsonElement(listed.bodyAsText()).jsonObject["data"]?.jsonArray.orEmpty()
                .map { it.jsonObject }
                .filter { it.string("status") !in TERMINAL_SUBSCRIPTION_STATES }
                .mapNotNull { it.string("id") }
        }.getOrNull() ?: return null

        var refunded = 0L
        for (subscriptionId in subscriptionIds) {
            refunded += refundUnusedTime(subscriptionId, nowMs) ?: return null
            val cancelled = runCatching {
                http.delete("$apiBase/v1/subscriptions/$subscriptionId") { stripeHeaders() }
            }.getOrNull()
            if (cancelled == null || !cancelled.status.isSuccess()) return null
        }
        return refunded
    }

    /**
     * Refund what [subscriptionId] was paid for the time after [nowMs]; the amount, or null on any
     * failure (retry later).
     *
     * **The source is the subscription's paid invoices, line by line** — not its latest invoice's
     * first line. After a plan change in the portal the latest invoice can be a proration invoice
     * (a credit line for the unused old plan plus a charge for the new one, over the rest of the
     * period), and the period's own invoice is the one before it. Each paid invoice's unused part is
     * its `amount_paid` × the share of its line amounts that pays for time after now
     * ([unusedShareOfInvoice]): a line counts by how much of its own period is still to come, so a
     * past period counts nothing and both halves of a proration net out. Scaling by `amount_paid`
     * carries tax, discounts and an applied customer balance proportionally, and never refunds more
     * than the invoice took. Only the newest [RECENT_INVOICES] are read: only the current period's
     * can have time left.
     */
    private suspend fun refundUnusedTime(subscriptionId: String, nowMs: Long): Long? {
        val response = runCatching {
            http.get("$apiBase/v1/invoices") {
                stripeHeaders()
                parameter("subscription", subscriptionId)
                parameter("status", "paid")
                parameter("limit", RECENT_INVOICES)
            }
        }.getOrNull() ?: return null
        if (!response.status.isSuccess()) return null
        val invoices = runCatching {
            json.parseToJsonElement(response.bodyAsText()).jsonObject["data"]?.jsonArray.orEmpty().map { it.jsonObject }
        }.getOrNull() ?: return null
        var refunded = 0L
        for (invoice in invoices) {
            val invoiceId = invoice.string("id") ?: return null
            val lines = ((invoice["lines"] as? JsonObject)?.get("data") as? JsonArray).orEmpty().mapNotNull { line ->
                val obj = line as? JsonObject ?: return@mapNotNull null
                val period = obj["period"] as? JsonObject ?: return@mapNotNull null
                InvoiceLineShare(
                    amount = obj.long("amount") ?: return@mapNotNull null,
                    periodStartMs = (period.long("start") ?: return@mapNotNull null) * 1000,
                    periodEndMs = (period.long("end") ?: return@mapNotNull null) * 1000,
                )
            }
            // Paid outside Stripe: nothing Stripe can refund.
            if ((invoice["paid_out_of_band"] as? JsonPrimitive)?.contentOrNull == "true") continue
            val amountPaid = invoice.long("amount_paid") ?: 0

            val unused = unusedShareOfInvoice(amountPaid, lines, nowMs)
            if (unused <= 0) continue
            refunded += refundInvoice(subscriptionId, invoiceId, amountPaid, unused) ?: return null
        }
        return refunded
    }

    /**
     * Refund [unused] of [invoiceId]'s payment, once. The amount refunded (or already refunded for
     * this switch), or null to retry later.
     *
     * ⚠⚠ "Once" is decided by Stripe's refund list, not by the idempotency key. Stripe stores the
     * first response under a key — a 500 included — and prunes keys after 24 h, and the amount
     * moves with the clock. So an earlier switch refund (metadata `reason=rail_switch`, this
     * subscription) on the payment is the proof of done, and its amount is what counts. The key
     * (subscription, invoice, amount) only collapses two attempts racing in the same moment; an
     * idempotency error is "try again later", never "already refunded".
     */
    private suspend fun refundInvoice(subscriptionId: String, invoiceId: String, amountPaid: Long, unused: Long): Long? {
        // ⚠ "Nothing to refund" is an answer, not a failure: an invoice paid out of band (or by
        // credit alone) has no payment to refund, and failing on it would fail the switch forever —
        // Google verify answering 502 for good on a purchase it already acknowledged.
        val paymentRef = when (val payment = invoicePayment(invoiceId)) {
            InvoicePaymentLookup.Failed -> return null
            InvoicePaymentLookup.None -> return 0
            is InvoicePaymentLookup.Ref -> payment.ref
        }
        val paymentParam = if (paymentRef.startsWith("pi_")) "payment_intent" else "charge"
        val listed = runCatching {
            http.get("$apiBase/v1/refunds") {
                stripeHeaders()
                parameter(paymentParam, paymentRef)
                parameter("limit", SUBSCRIPTION_PAGE_SIZE)
            }
        }.getOrNull() ?: return null
        if (!listed.status.isSuccess()) return null
        val refunds = runCatching {
            json.parseToJsonElement(listed.bodyAsText()).jsonObject["data"]?.jsonArray.orEmpty()
                .map { it.jsonObject }
                .filter { it.string("status") !in DEAD_REFUND_STATES }
        }.getOrNull() ?: return null
        // ⚠ A `pending` switch refund counts as done, deliberately. Stripe has accepted it and the
        // money is in flight (non-card methods settle later); refunding again would refund twice if
        // both settle, and waiting would hold the cancel below — leaving the Stripe subscription
        // billing beside the new one. A switch refund that ends `failed` or `canceled` stops
        // counting (DEAD_REFUND_STATES), so a later attempt refunds again; one that fails after the
        // subscription was cancelled is not retried by anything here — Stripe reports it as
        // `refund.failed`, handled by hand like any other failed refund.
        refunds.firstOrNull { refund ->
            val metadata = refund["metadata"] as? JsonObject
            metadata?.string("reason") == RAIL_SWITCH && metadata.string("subscription") == subscriptionId
        }?.let { return it.long("amount") ?: 0 }
        // Never more than is left on the payment: a refund made by hand counts against it.
        val amount = unused.coerceAtMost(amountPaid - refunds.sumOf { it.long("amount") ?: 0 })
        if (amount <= 0) return 0
        val response = runCatching {
            http.submitForm(
                url = "$apiBase/v1/refunds",
                formParameters = Parameters.build {
                    append(paymentParam, paymentRef)
                    append("amount", amount.toString())
                    append("metadata[reason]", RAIL_SWITCH)
                    append("metadata[subscription]", subscriptionId)
                    append("metadata[invoice]", invoiceId)
                },
            ) {
                stripeHeaders()
                header("Idempotency-Key", "rail-switch-refund-$subscriptionId-$invoiceId-$amount")
            }
        }.getOrNull() ?: return null
        return if (response.status.isSuccess()) amount else null
    }

    override suspend fun refundPayment(paymentRef: String): Boolean {
        // ⚠ No idempotency key: Stripe replays a failed first attempt under its key, and a second full refund cannot happen.
        val response = runCatching {
            http.submitForm(
                url = "$apiBase/v1/refunds",
                formParameters = Parameters.build {
                    append(if (paymentRef.startsWith("pi_")) "payment_intent" else "charge", paymentRef)
                    append("metadata[reason]", CLOSED_ACCOUNT)
                },
            ) { stripeHeaders() }
        }.getOrNull() ?: return false
        if (response.status.isSuccess()) {
            // A refund that failed on the spot leaves the payment refundable, so asking again is right.
            return runCatching { json.parseToJsonElement(response.bodyAsText()).jsonObject.string("status") }.getOrNull() !in DEAD_REFUND_STATES
        }
        return runCatching {
            (json.parseToJsonElement(response.bodyAsText()).jsonObject["error"] as? JsonObject)?.string("code")
        }.getOrNull() == "charge_already_refunded"
    }

    private sealed interface InvoicePaymentLookup {
        data object Failed : InvoicePaymentLookup
        data object None : InvoicePaymentLookup
        data class Ref(val ref: String) : InvoicePaymentLookup
    }

    /** The PaymentIntent (or charge) that paid [invoiceId]; [InvoicePaymentLookup.None] when nothing did. */
    private suspend fun invoicePayment(invoiceId: String): InvoicePaymentLookup {
        val response = runCatching {
            http.get("$apiBase/v1/invoice_payments") {
                stripeHeaders()
                parameter("invoice", invoiceId)
                parameter("status", "paid")
            }
        }.getOrNull() ?: return InvoicePaymentLookup.Failed
        if (!response.status.isSuccess()) return InvoicePaymentLookup.Failed
        return runCatching {
            val payment = json.parseToJsonElement(response.bodyAsText()).jsonObject["data"]?.jsonArray
                ?.firstOrNull()?.jsonObject?.get("payment") as? JsonObject
                ?: return InvoicePaymentLookup.None
            val intent = payment["payment_intent"]
            val ref = (intent as? JsonObject)?.string("id")
                ?: (intent as? JsonPrimitive)?.contentOrNull
                ?: (payment["charge"] as? JsonObject)?.string("id")
                ?: (payment["charge"] as? JsonPrimitive)?.contentOrNull
            ref?.takeIf { it.isNotBlank() }?.let { InvoicePaymentLookup.Ref(it) } ?: InvoicePaymentLookup.None
        }.getOrDefault(InvoicePaymentLookup.Failed)
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()

    private suspend fun io.ktor.client.statement.HttpResponse.readUrlOrNull(): String? {
        if (!status.isSuccess()) return null
        val url = runCatching {
            json.parseToJsonElement(bodyAsText()).jsonObject["url"]?.jsonPrimitive?.content
        }.getOrNull()
        return url?.takeIf { it.isNotBlank() }
    }

    companion object {
        const val DEFAULT_API_BASE = "https://api.stripe.com"

        /** The version every shape here was checked against on the live test-mode pass. */
        const val API_VERSION = "2026-06-24.dahlia"

        /** One page is plenty: a customer with >100 subscriptions is a data problem, not a case. */
        const val SUBSCRIPTION_PAGE_SIZE = 100

        /** Only the current period's invoices can have time left; a few cover a plan change in it. */
        const val RECENT_INVOICES = 10
        const val RAIL_SWITCH = "rail_switch"
        const val CLOSED_ACCOUNT = "closed_account"

        /** Refunds that moved no money and never will. */
        val DEAD_REFUND_STATES = setOf("failed", "canceled")


        /**
         * Stripe statuses that neither bill nor can resume. Everything else — including `trialing`
         * and `past_due` — is cancelled on closure.
         */
        val TERMINAL_SUBSCRIPTION_STATES = setOf("canceled", "incomplete_expired")

        /** Stripe's amounts are in a currency's smallest unit, which for these has no decimals, and for those three. */
        private val ZERO_DECIMAL = setOf(
            "BIF", "CLP", "DJF", "GNF", "JPY", "KMF", "KRW", "MGA", "PYG", "RWF", "UGX", "VND", "VUV", "XAF", "XOF", "XPF",
        )
        private val THREE_DECIMAL = setOf("BHD", "JOD", "KWD", "OMR", "TND")

        internal fun microsPerMinorUnit(currency: String): Long = when (currency) {
            in ZERO_DECIMAL -> 1_000_000
            in THREE_DECIMAL -> 1_000
            else -> 10_000
        }

        /** The states of a subscription that is being paid for. */
        val RENEWING_SUBSCRIPTION_STATES = setOf("active", "trialing", "past_due")
    }
}

/** One invoice line as [unusedShareOfInvoice] reads it: its amount (minor units, may be negative) and period. */
internal data class InvoiceLineShare(val amount: Long, val periodStartMs: Long, val periodEndMs: Long)

/**
 * The part of an invoice's [amountPaid] that pays for time after [nowMs]: each line counts by the
 * share of its own period still to come, and the result is that share of the lines' total, applied
 * to what was actually paid (so tax, discounts and an applied balance scale with it). Rounded down,
 * clamped to `[0, amountPaid]`. A proration pair (credit for the old plan's rest, charge for the
 * new one's) nets out to exactly the difference paid for the time left.
 */
internal fun unusedShareOfInvoice(amountPaid: Long, lines: List<InvoiceLineShare>, nowMs: Long): Long {
    val total = lines.sumOf { it.amount }
    if (amountPaid <= 0 || total <= 0) return 0
    // Exact rational arithmetic over a common denominator (the product of the line lengths), so
    // rounding happens once, at the end, and always down.
    val timed = lines.filter { it.periodEndMs > it.periodStartMs }
    val denominator = timed.fold(BigInteger.ONE) { d, line -> d * (line.periodEndMs - line.periodStartMs).toBigInteger() }
    val numerator = timed.fold(BigInteger.ZERO) { n, line ->
        val length = line.periodEndMs - line.periodStartMs
        val remaining = (line.periodEndMs - maxOf(nowMs, line.periodStartMs)).coerceIn(0, length)
        n + line.amount.toBigInteger() * remaining.toBigInteger() * (denominator / length.toBigInteger())
    }
    if (numerator.signum() <= 0) return 0
    val unused = amountPaid.toBigInteger() * numerator / (denominator * total.toBigInteger())
    return unused.toLong().coerceIn(0, amountPaid)
}
