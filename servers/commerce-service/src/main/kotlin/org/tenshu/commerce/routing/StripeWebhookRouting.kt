package org.tenshu.commerce.routing

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import org.tenshu.commerce.shortId
import org.tenshu.commerce.store.Acceptance
import org.tenshu.commerce.store.AcceptanceKind
import org.tenshu.commerce.store.Account
import org.tenshu.commerce.store.AccountStatus
import org.tenshu.commerce.store.CommerceStore
import org.tenshu.commerce.store.CreditNoteDraft
import org.tenshu.commerce.store.CreditNoteKind
import org.tenshu.commerce.store.EntitlementHistory
import org.tenshu.commerce.store.EntitlementSource
import org.tenshu.commerce.store.Invoice
import org.tenshu.commerce.store.InvoiceDraft
import org.tenshu.commerce.store.Rail
import org.tenshu.commerce.stripe.ACCOUNT_ID_METADATA_KEY
import org.tenshu.commerce.stripe.ChargeRefund
import org.tenshu.commerce.stripe.InvoicePaymentEvidence
import org.tenshu.commerce.stripe.StripeSignature

private val log = LoggerFactory.getLogger("StripeWebhook")
private val webhookJson = Json { ignoreUnknownKeys = true }

/**
 * `POST /commerce/webhook/stripe` — the money path in (`commerce-accounts-and-sessions.md` §6). On a
 * signature-verified `invoice.paid` / `checkout.session.completed`, find the account the purchase
 * is **bound** to ([resolveGrantAccount]), (re-)bind the owner if the checkout carried one, extend
 * the entitlement ledger, and write the statutory invoice row.
 *
 * **Signature verification is load-bearing** (§5.3, T-CB-07): a forged event could mint entitlements
 * or fabricate paid accounts, so an unsigned/invalid body is rejected before any write. The raw body
 * bytes are read verbatim ([ApplicationCall.receiveText] before ContentNegotiation) because the HMAC
 * is over the exact payload.
 *
 * ⚠⚠ **A completed Checkout Session is not a paid one** (threat model T-CB-17). With a delayed
 * method (SEPA Direct Debit) Stripe completes the session at once and moves the money days later,
 * or never. A session event therefore grants only when its `payment_status` is `paid`
 * ([isSettledPurchase]); `invoice.paid` is Stripe's statement that an invoice was settled and
 * grants as before.
 *
 * **Money out is recorded too** (WC-1, §4.7): `charge.refunded`, the `refund.updated` of a refund that was pending then, and
 * a **lost** `charge.dispute.closed` append credit notes. ⚠⚠ Not a courtesy feature — VAT already remitted on a reversed sale must be
 * **corrected** in a later OSS return, so a money-in-only ledger over-states VAT owed and causes
 * over-remittance. Chargebacks arrive whether or not the product offers refunds at all.
 *
 * ⚠ The field mapping is modelled leniently because the shape is decided by the API version pinned
 * on the webhook endpoint. It was checked against a live test-mode `invoice.paid`
 * (`2026-06-24.dahlia`), which is where `customer_address`, `total_taxes` and the payment lookup come
 * from; live Stripe is still not exercised in CI.
 *
 * Idempotency is by event id — ⚠⚠ **necessary but not sufficient for reversals**: a second partial
 * refund on one charge is a genuinely new event carrying a *cumulative* total, so credit notes are
 * additionally keyed on the Stripe refund/dispute id (`CreditNote.stripeReferenceId`). A
 * mid-processing crash won't reprocess on Stripe's retry (a known limit — events are replayable from the
 * Stripe dashboard).
 */
fun Route.configureStripeWebhookRouting(
    stripe: StripeSupport?,
    store: CommerceStore,
    entitlementTtlMs: Long,
    now: () -> Long = System::currentTimeMillis,
    play: GooglePlaySupport? = null,
) {
    post("/commerce/webhook/stripe") {
        if (stripe == null) {
            call.respond(HttpStatusCode.ServiceUnavailable, mapOf("error" to "stripe_unavailable"))
            return@post
        }
        val payload = call.receiveText()
        val nowMs = now()
        val signature = call.request.headers["Stripe-Signature"]
        if (!StripeSignature.verify(payload, signature, stripe.webhookSecret, nowMs)) {
            // Forged / stale / unsigned → reject before any state change (T-CB-07).
            call.respond(HttpStatusCode.BadRequest, mapOf("error" to "bad_signature"))
            return@post
        }

        val event = runCatching { webhookJson.decodeFromString<StripeEvent>(payload) }.getOrNull()
        if (event == null || event.id.isBlank()) {
            call.respond(HttpStatusCode.BadRequest, mapOf("error" to "bad_request"))
            return@post
        }
        if (store.stripeEventSeen(event.id)) {
            call.respond(HttpStatusCode.OK, mapOf("status" to "duplicate"))
            return@post
        }

        val obj = event.data.`object`
        when (settleClosedAccountPurchase(stripe, store, event, nowMs)) {
            ClosedAccountPurchase.NotOne -> Unit
            ClosedAccountPurchase.Settled -> {
                store.recordStripeEvent(event.id, nowMs)
                call.respond(HttpStatusCode.OK, mapOf("status" to "ok"))
                return@post
            }
            ClosedAccountPurchase.Retry -> {
                call.respond(HttpStatusCode.ServiceUnavailable, mapOf("error" to "stripe_error"))
                return@post
            }
        }
        val productByPrice = stripe.priceIds.entries.associate { (product, price) -> price to product }
        // Which account a purchase event belongs to, and whether it grants at all, is decided ONCE,
        // here, before anything acts on it: the Google stop below revokes a subscription and the
        // grant re-binds an owner, so neither may run for an event the other would refuse.
        //
        // ⚠⚠ And only for a purchase the money has arrived for (T-CB-17). An unpaid Checkout Session
        // resolves no account at all: it cannot stop a Google plan, cannot be granted, and is not
        // `unbound` either, since there is no payment yet for an operator to attach. It is recorded
        // as seen; the event that later reports the payment has its own id and is resolved then.
        val settled = event.isSettledPurchase()
        val grantAccount = if (settled) resolveGrantAccount(store, obj) else GrantAccount.Refused
        val productId = (obj.billedProduct(productByPrice) ?: obj.subscriptionAwareMetadata("product_id"))
            ?.takeIf { it.isNotBlank() }
        if (grantAccount is GrantAccount.Unbound) {
            // ⚠⚠ Acknowledged but NOT recorded as seen. This is a real payment nobody was granted,
            // and the remedy is an operator attaching the customer to the right account and
            // resending the event from Stripe: a recorded event would answer that resend
            // `duplicate` and the payment could never be booked. Nothing was written, so a
            // redelivery that is still unbound is refused again at no cost.
            call.respond(HttpStatusCode.OK, mapOf("status" to "unbound"))
            return@post
        }
        // ⚠⚠ A Stripe purchase over a Google plan stops the Google subscription (D6) — BEFORE
        // anything is booked, because the invoice write below is not idempotent: a failure here
        // asks for redelivery with nothing written yet. Only for an event that WILL grant.
        //
        // ⚠⚠ And only for one that STARTS a Stripe plan. The invoice of an earlier one can still be paid, months
        // after the person moved to Google: taking that for a new purchase revoked the plan they were on.
        // ⚠⚠ Nor one that grants nothing, or that granted already and is here again only to be booked: the person can have
        // moved to Google in between.
        val alreadyGranted = event.type == "invoice.paid" && store.stripeEventSeen(event.grantedKey())
        val paidUntil = resolvePaidUntil(obj, nowMs, entitlementTtlMs)
        val startsAPlan = grantAccount is GrantAccount.Bound && productId != null && event.startsAPlan() && paidUntil != null && !alreadyGranted
        // ⚠⚠ Nor one that nothing bills for any more: after a database was restored every event is sent again, also the
        // purchase of somebody who moved on to Google since, and who was paid back for it.
        val isOver = startsAPlan && (grantAccount as GrantAccount.Bound).account.hasGooglePlan() && obj.customer != null &&
            (stripe.client.billingSubscriptions(obj.customer) ?: run {
                log.warn("Stripe purchase over a Google plan: could not ask Stripe whether it still bills; asking for redelivery")
                call.respond(HttpStatusCode.ServiceUnavailable, mapOf("error" to "stripe_error"))
                return@post
            }).isEmpty()
        if (isOver) log.warn("Stripe object {} bought a plan that no longer bills, and the account is on Google Play: nothing granted", obj.id)
        if (startsAPlan && !isOver && !stopGoogleForStripePurchase(play, store, (grantAccount as GrantAccount.Bound).account, nowMs)) {
            log.warn("Stripe purchase over a Google plan: could not stop the Google subscription; asking for redelivery")
            call.respond(HttpStatusCode.ServiceUnavailable, mapOf("error" to "google_error"))
            return@post
        }
        when (event.type) {
            // ⚠⚠ Both events grant, but only ONE writes the statutory invoice (WC-1b). A new
            // subscription checkout emits both, so a shared writer books one payment twice. The
            // invoice belongs to `invoice.paid` because that event *is* the invoice — a Checkout
            // Session is an intent to buy, has no invoice number, no period and no tax breakdown of
            // its own. Granting from both is harmless by contrast: entitlement rows are additive and
            // `currentEntitlement` picks the highest quota, so the checkout's short TTL grant is
            // simply superseded by the invoice's real billing period seconds later — and the
            // customer is never left unentitled if one event is delayed.
            //
            // ⚠⚠ The session events grant only once PAID (T-CB-17). The async success is the same
            // session reporting that a delayed payment arrived; it is granted like the completed
            // one because it is the only event of such a purchase that carries the session's own
            // metadata (the withdrawal waiver). Anything else is acknowledged and granted nothing:
            // the money, if it comes, announces itself here or on `invoice.paid`.
            // ⚠ The gate is `settled` above, where no account is resolved for an unpaid session;
            // the `else` here only says why nothing happened.
            "checkout.session.completed", "checkout.session.async_payment_succeeded" ->
                if (settled) {
                    if (!isOver) grantFromEvent(store, obj, grantAccount, productId, paidUntil, nowMs, writesStatutoryInvoice = false)
                } else {
                    log.info(
                        "Checkout session {} arrived as '{}' with payment_status '{}'; nothing granted until it is paid",
                        obj.id, event.type, obj.paymentStatus,
                    )
                }
            // Nothing was granted for this session, so there is nothing to take back. ⚠ Deliberately
            // no revocation: the account may hold an earlier, paid period this attempt never touched.
            "checkout.session.async_payment_failed" ->
                log.warn("Checkout session {}: the delayed payment failed; nothing was granted for it", obj.id)
            "invoice.paid" -> {
                val evidence = lookUpPaymentEvidence(stripe, obj)
                // ⚠⚠ An invoice row is permanent, and one without its payment is found by no later refund or chargeback. So
                // while Stripe cannot be asked, the plan is granted and the booking waits for the redelivery.
                // ⚠ Not for ever: Stripe gives up after three days, and a sale with a gap is better than none in the books.
                val booksNow = evidence != null || obj.payloadPaymentReference() != null || !event.willBeRedelivered(nowMs)
                if (!alreadyGranted && !isOver) {
                    grantFromEvent(
                        store, obj, grantAccount, productId, paidUntil, nowMs,
                        writesStatutoryInvoice = true, evidence, startsAPlan = event.startsAPlan(), booksInvoice = booksNow,
                        grantedKey = event.grantedKey(),
                    )
                } else if (booksNow && grantAccount is GrantAccount.Bound) {
                    bookInvoice(store, obj, grantAccount.account.id, evidence, nowMs)
                }
                if (!booksNow && (obj.amountPaid ?: 0) > 0 && grantAccount !is GrantAccount.Refused && productId != null) {
                    log.error("Invoice {} was paid and its payment could not be read from Stripe: granted, not booked yet; asking for redelivery", obj.id)
                    call.respond(HttpStatusCode.ServiceUnavailable, mapOf("error" to "stripe_error"))
                    return@post
                }
            }
            // Cancellation/lapse: "stop reissuing" is the revocation model — the short-lived paid
            // window simply expires and currentEntitlement falls back to Free (§6).
            "customer.subscription.deleted" -> endRenewalGrace(stripe, store, obj, nowMs)
            // Money out (WC-1, §4.7). Recorded so the OSS return can CORRECT the VAT we already
            // remitted on the reversed sale — a money-in-only ledger over-states VAT owed.
            "charge.refunded" -> {
                // Current API versions no longer list the refunds on the charge; ask for them.
                val refunds = obj.refunds?.data.orEmpty()
                    .mapNotNull { it.asChargeRefund() }
                    .ifEmpty { obj.id?.let { stripe.client.refundsForCharge(it) } }
                if (refunds == null) {
                    // ⚠⚠ Refused, NOT acknowledged: an acknowledged event is never redelivered, and
                    // an uncredited refund leaves VAT remitted on money we gave back. Nothing is
                    // granted on this path, so making Stripe retry costs the customer nothing.
                    log.warn("charge.refunded: could not read the refunds from Stripe; asking for redelivery")
                    call.respond(HttpStatusCode.ServiceUnavailable, mapOf("error" to "stripe_error"))
                    return@post
                }
                creditRefundsFromEvent(store, obj, refunds, nowMs)
            }
            // ⚠⚠ A refund can be pending when `charge.refunded` reports it: a bank debit always is, and so is a card refund
            // our balance does not cover yet. Nothing is credited then, and this is the only event that says it is done.
            "refund.updated", "refund.failed" -> when (obj.status) {
                "succeeded" -> {
                    val customer = if (obj.namesNoOneWeKnow(store)) {
                        stripe.client.chargeCustomer(obj.charge.orEmpty()) ?: run {
                            log.warn("refund.updated: could not read the charge from Stripe; asking for redelivery")
                            call.respond(HttpStatusCode.ServiceUnavailable, mapOf("error" to "stripe_error"))
                            return@post
                        }
                    } else {
                        null
                    }
                    val refund = StripeRefund(obj.id, obj.amount, obj.currency).asChargeRefund()
                    creditRefundsFromEvent(store, obj.copy(id = obj.charge, customer = customer?.customerId), listOfNotNull(refund), nowMs)
                }
                // ⚠⚠ Also weeks after it succeeded, when the customer's bank sends it back, and Stripe has no second way to
                // the same card. A credit note is right as soon as they are paid, whichever way that is.
                "failed", "canceled" -> log.error(
                    "Refund {} of payment {} came to nothing ({}, reason {}). ⚠ The customer does not have the money: pay it back by " +
                        "hand in another way, unless the reason is a dispute, which pays it back itself. {}",
                    obj.id, obj.paymentIntent ?: obj.charge, obj.status, obj.failureReason,
                    store.listCreditNotes(0, Long.MAX_VALUE).firstOrNull { it.stripeReferenceId == obj.id }
                        ?.let { "Credit note ${it.number} stands for it: right once they are paid; correct it in the VAT return if they " +
                            "never are, or if a new Stripe refund or the dispute writes another." }
                        ?: "It has no credit note: record one by hand if you pay them outside Stripe.",
                )
                else -> log.info("Refund {} is '{}'; credited once it has succeeded", obj.id, obj.status)
            }
            "charge.dispute.closed" -> {
                // A dispute names no customer. Without one, a payment whose reference we failed to look up when it was
                // invoiced is nobody's, and the chargeback would change nothing.
                val customer = if (obj.status == "lost" && obj.namesNoOneWeKnow(store)) {
                    stripe.client.chargeCustomer(obj.charge.orEmpty()) ?: run {
                        log.warn("charge.dispute.closed: could not read the charge from Stripe; asking for redelivery")
                        call.respond(HttpStatusCode.ServiceUnavailable, mapOf("error" to "stripe_error"))
                        return@post
                    }
                } else {
                    null
                }
                val accountId = creditLostDisputeFromEvent(store, obj.copy(customer = obj.customer ?: customer?.customerId), nowMs)
                if (accountId != null && !revokeAfterLostDispute(store, stripe, accountId, nowMs)) {
                    // ⚠⚠ Refused, NOT acknowledged, for the reason the refund path gives: an
                    // acknowledged event is never redelivered, and a subscription left billing
                    // after its payment was charged back charges the same card again next month.
                    // The credit note and the revocation above are idempotent on redelivery.
                    call.respond(HttpStatusCode.ServiceUnavailable, mapOf("error" to "stripe_error"))
                    return@post
                }
            }
            else -> log.info("Ignoring unhandled Stripe event type '{}'", event.type)
        }

        store.recordStripeEvent(event.id, nowMs)
        call.respond(HttpStatusCode.OK, mapOf("status" to "ok"))
    }
}

private enum class ClosedAccountPurchase { NotOne, Settled, Retry }

/**
 * A purchase by an account that has been closed: its subscription bills for something we refuse to provide, and the
 * closure's own cancellation ran before it existed. Stop it here, and give back what was paid after the closure.
 * [ClosedAccountPurchase.Retry] when Stripe could not be told, so that the event is redelivered.
 *
 * ⚠ An unpaid session counts too: the subscription behind a delayed payment bills when the money comes.
 * ⚠⚠ The customer decides, and the account id in the metadata only where no account has the customer. A customer attached
 * to another, open account is that person's, and is never cancelled on the word of the metadata.
 * ⚠⚠ Only a payment made AFTER the closure is refunded. Stripe redelivers for days, and what was paid before it is
 * forfeited (`acceptable-use-and-limits.md` §5.2), so the time is the invoice's own, never the time of the event.
 * ⚠ The invoice is booked either way, before the refund: the money was taken, and the credit note that the refund raises
 * needs a sale to correct. ⚠ Not without its payment while Stripe cannot be asked for it and will send the event again: the
 * row is permanent, and no later refund or chargeback would find it. Only `invoice.paid` does both; the session of the
 * same purchase is not the invoice.
 */
private suspend fun settleClosedAccountPurchase(
    stripe: StripeSupport,
    store: CommerceStore,
    event: StripeEvent,
    nowMs: Long,
): ClosedAccountPurchase {
    if (event.type != "invoice.paid" && event.type !in CHECKOUT_GRANT_EVENTS) return ClosedAccountPurchase.NotOne
    val obj = event.data.`object`
    val customer = obj.customer?.takeIf { it.isNotBlank() } ?: return ClosedAccountPurchase.NotOne
    val account = store.findAccountByStripeCustomerId(customer)
        ?: obj.subscriptionAwareMetadata(ACCOUNT_ID_METADATA_KEY)?.let(store::findAccountById)
    if (account?.status != AccountStatus.Closed) return ClosedAccountPurchase.NotOne
    val cancelled = stripe.client.cancelActiveSubscriptions(customer) ?: run {
        log.warn("A purchase reached closed account {} and Stripe could not be told to stop it; asking for redelivery", shortId(account.id))
        // ⚠⚠ This can be the last delivery, and the sale belongs in the books whatever else is owed. Booked once per invoice.
        if (event.type == "invoice.paid" && !event.willBeRedelivered(nowMs)) {
            bookInvoice(store, obj, account.id, lookUpPaymentEvidence(stripe, obj), nowMs)
            log.error("Invoice {} of closed account {} is booked and nothing else was done. ⚠ Stop its subscription in Stripe by " +
                "hand, and refund what was paid after the closure.", obj.id, shortId(account.id))
        }
        return ClosedAccountPurchase.Retry
    }
    if (cancelled > 0) {
        log.warn("Stripe object {} is a purchase by closed account {}: {} subscription(s) cancelled, nothing granted", obj.id, shortId(account.id), cancelled)
    }
    if (event.type != "invoice.paid" || (obj.amountPaid ?: 0) <= 0) return ClosedAccountPurchase.Settled

    val evidence = lookUpPaymentEvidence(stripe, obj)
    val paidAfterClosure = obj.paidAfter(account.closedAt)
    val paymentRef = obj.payloadPaymentReference() ?: evidence?.paymentRef?.takeIf { it.isNotBlank() }
    if (paymentRef == null && (evidence == null || paidAfterClosure == true) && event.willBeRedelivered(nowMs)) {
        log.error("Invoice {} of closed account {} was paid and its payment could not be read; asking for redelivery. " +
            "⚠ If this repeats and it was paid after the closure, refund it by hand in Stripe.", obj.id, shortId(account.id))
        return ClosedAccountPurchase.Retry
    }
    bookInvoice(store, obj, account.id, evidence, nowMs)
    when (paidAfterClosure) {
        true -> if (paymentRef == null) {
            log.error("Invoice {} was paid after account {} was closed and Stripe never named its payment: booked without it. " +
                "⚠ Refund it by hand in Stripe, and correct its VAT by hand: no credit note will find it.", obj.id, shortId(account.id))
        } else {
            if (!stripe.client.refundPayment(paymentRef)) {
                log.error("Invoice {} was paid on closed account {} and Stripe did not refund it; asking for redelivery. " +
                    "⚠ If this repeats, refund it by hand in Stripe.", obj.id, shortId(account.id))
                return ClosedAccountPurchase.Retry
            }
            log.warn("Invoice {} was paid after account {} was closed: booked, and Stripe is refunding it", obj.id, shortId(account.id))
        }
        false -> log.warn("Invoice {} was paid before account {} was closed: booked, nothing granted, not refunded", obj.id, shortId(account.id))
        null -> log.error("Invoice {} of closed account {} does not say when it was paid: booked, nothing granted. " +
            "⚠ If it was paid after the closure, refund it by hand in Stripe.", obj.id, shortId(account.id))
    }
    if (paymentRef != null) {
        // Whoever refunds it by hand first does so before there is an invoice to credit, and that event is spent.
        val refunds = stripe.client.refundsForCharge(paymentRef) ?: run {
            log.warn("The refunds of invoice {} could not be read from Stripe; asking for redelivery", obj.id)
            return ClosedAccountPurchase.Retry
        }
        creditRefunds(store, refunds, account.id, store.findInvoiceByPaymentRef(paymentRef), obj.currency, nowMs)
    }
    return ClosedAccountPurchase.Settled
}

/** Whether this invoice was paid after [closedAt]; null if it does not say. Whole seconds, so a tie goes to the customer. */
private fun StripeObject.paidAfter(closedAt: Long?): Boolean? {
    val paidAt = statusTransitions?.paidAt ?: return null
    return closedAt != null && (paidAt + 1) * 1_000 > closedAt
}

/** Asked only for what the payload did not bring: older API shapes carry both halves. */
private suspend fun lookUpPaymentEvidence(stripe: StripeSupport, obj: StripeObject): InvoicePaymentEvidence? {
    val looksUp = obj.payloadPaymentReference() == null || obj.payloadCardCountry() == null
    return if (looksUp) obj.id?.let { stripe.client.invoicePaymentEvidence(it) } else null
}

/**
 * Which account a purchase event belongs to.
 *
 * ⚠⚠ The security decision of the money path (threat model T-CB-16). A Stripe event is signed, so
 * what it says is what Stripe holds, but the **email** Stripe holds is whatever the payer typed or
 * later set on their customer: it says who is paying, never whose account this is.
 */
internal sealed interface GrantAccount {
    /** Tied to an account by something only this service could have written. */
    class Bound(val account: Account) : GrantAccount

    /** Tied to no account, and no account answers to its address: a new one is created from it. */
    class New(val email: String) : GrantAccount

    /**
     * Reaches an existing account by its address alone. Nothing is granted, re-bound or stopped,
     * and the event is left unrecorded so that it can be resent once an operator has attached its
     * customer to the account it belongs to.
     */
    data object Unbound : GrantAccount

    /** Cannot be granted to anyone, now or on a resend. Nothing is granted, re-bound or stopped. */
    data object Refused : GrantAccount
}

/**
 * Resolve the account for a `checkout.session.completed` / `invoice.paid`, strongest tie first:
 *
 * 1. **The account id in the metadata.** `/commerce/checkout` writes it from the buyer's session, on
 *    the session and on the subscription, so a renewal carries it too. An id naming no account is
 *    refused rather than passed on to a weaker rule.
 * 2. **A Stripe customer already attached to an account.** Covers a subscription whose metadata
 *    names no account, and an erased account, which no longer answers to its address (§9.7).
 * 3. **Neither, and the address is unknown here:** a new account. This harms nobody: whoever later
 *    proves the inbox signs in to a paid plan.
 *
 * ⚠⚠ What is deliberately absent is "the account that has this email". Under that rule anyone can
 * pay under another person's address and have this route re-bind that account's owner, overwrite
 * its Stripe customer and revoke its Google subscription. Such an event is [GrantAccount.Unbound].
 *
 * ⚠⚠ Every refusal is decided HERE, before the caller stops a Google plan on the account's behalf:
 * - **The customer belongs to a closed account.** A renewal that slips past the cancellation, or an
 *   event redelivered after a deletion, must not grant, and must not create a brand-new account
 *   from the address the person asked us to erase. The customer id survives erasure for this.
 * - **The customer belongs to a different account than the metadata names.** A customer belongs to
 *   one account. Checkout opens a session on the buyer's own customer or on a new one, so a
 *   disagreement is not a purchase this service started; attaching would move the customer, and
 *   with it the portal and the cancel-on-closure, to another account.
 *
 * ⚠ Rule 2 trusts every attachment already in the store, including one made before rule 1 existed.
 */
internal fun resolveGrantAccount(store: CommerceStore, obj: StripeObject): GrantAccount {
    val customerAccount = obj.customer?.takeIf { it.isNotBlank() }?.let(store::findAccountByStripeCustomerId)
    if (customerAccount?.status == AccountStatus.Closed) {
        log.warn("Stripe object {} is for a closed account's customer; refusing to grant (see CE-5, §9.7)", obj.id)
        return GrantAccount.Refused
    }
    obj.subscriptionAwareMetadata(ACCOUNT_ID_METADATA_KEY)?.let { accountId ->
        val account = store.findAccountById(accountId)
        if (account == null) {
            log.warn("Stripe object {} names an account that does not exist; NOT granted (manual reconciliation needed)", obj.id)
            return GrantAccount.Refused
        }
        if (customerAccount != null && customerAccount.id != account.id) {
            log.warn(
                "Stripe object {} names account {} but its customer is attached to account {}; NOT granted " +
                    "(manual reconciliation needed)",
                obj.id, shortId(account.id), shortId(customerAccount.id),
            )
            return GrantAccount.Refused
        }
        return GrantAccount.Bound(account)
    }
    customerAccount?.let { return GrantAccount.Bound(it) }
    val email = (obj.customerEmail ?: obj.customerDetails?.email)?.trim()?.lowercase()
    if (email.isNullOrBlank() || !email.contains('@')) {
        log.warn("Stripe object {} names no account and carries no email; skipping grant", obj.id)
        return GrantAccount.Refused
    }
    val addressed = store.findAccountByEmail(email)
    if (addressed != null) {
        log.warn(
            "Stripe object {} reaches account {} by address only, tied to it by neither a checkout session nor " +
                "its customer; NOT granted and left resendable (manual reconciliation needed, see T-CB-16)",
            obj.id, shortId(addressed.id),
        )
        return GrantAccount.Unbound
    }
    return GrantAccount.New(email)
}

/**
 * Grant the paid entitlement [productId] to [grantAccount]: attach the Stripe customer, (re-)bind
 * the owner if present, extend the ledger, and — when money actually moved — write the statutory
 * invoice. A refused account or a missing tier ⇒ a logged no-op (a webhook we can't act on
 * shouldn't 500 and trigger endless Stripe retries).
 */
private fun grantFromEvent(
    store: CommerceStore,
    obj: StripeObject,
    grantAccount: GrantAccount,
    productId: String?,
    validUntil: Long?,
    nowMs: Long,
    writesStatutoryInvoice: Boolean,
    evidence: InvoicePaymentEvidence? = null,
    startsAPlan: Boolean = true,
    booksInvoice: Boolean = writesStatutoryInvoice,
    grantedKey: String? = null,
) {
    // The session events are the ones that write no invoice (WC-1b); `invoice.paid` is the only other grant.
    val fromCheckout = !writesStatutoryInvoice
    if (productId == null) {
        log.warn("Stripe event missing product_id; skipping grant")
        return
    }
    val account = when (grantAccount) {
        is GrantAccount.Bound -> grantAccount.account
        is GrantAccount.New -> store.createAccount(grantAccount.email, Rail.Stripe, nowMs)
        GrantAccount.Unbound, GrantAccount.Refused -> return
    }

    // ⚠⚠ Never re-entitle a CLOSED account (CE-5). Deliberately a refusal and NOT an automatic
    // reopen: closing does not cancel the customer's Stripe subscription, so recurring
    // `invoice.paid` events keep arriving afterwards — reopening on payment would silently
    // resurrect an account that may have been closed for erasure, on a schedule nobody chose.
    //
    // The "paid but got nothing" corner this would otherwise leave is closed upstream:
    // `SubscriptionCanceller` cancels the account's subscriptions when it is closed, and a sweep
    // retries if that call failed. So by the time an event like this arrives, the subscription
    // should already be gone — and if one slips through, refusing the grant is still right.
    if (account.status == AccountStatus.Closed) {
        log.warn("Stripe event for a closed account; refusing to grant (see CE-5)")
        return
    }

    // ⚠⚠ Checked: the unverified-account sweep may have deleted an old, never-verified Free account
    // between the lookup above and here. Throw before anything else is written against the
    // id — the event is not recorded, Stripe redelivers, and the retry creates a fresh account.
    //
    // ⚠ Attaching also makes Stripe the account's rail, so an invoice of a plan the person has since left must not do it
    // again: their Google plan would stop being the one a later purchase replaces.
    obj.customer?.takeIf { startsAPlan || it != account.stripeCustomerId }?.let {
        check(store.attachStripeCustomer(account.id, it)) { "account ${account.id.take(8)}… vanished mid-grant; Stripe will retry" }
    }

    // The purchase-time acknowledgement, written where it can finally be keyed: the account now
    // exists. Only on events that carry it — a *renewal* is not a fresh contract and needs no new
    // acknowledgement, so its absence here is correct rather than a gap.
    //
    // ⚠⚠ Deliberately reads the object's OWN metadata, never [subscriptionAwareMetadata]. The ack is
    // set on the Checkout Session only (`StripeClient` does not put it in `subscription_data`), so
    // reading it subscription-aware would let a renewal manufacture a waiver for a contract nobody
    // re-accepted. Keeping the narrow read makes that structurally impossible rather than merely
    // untrue today.
    obj.metadata?.get("withdrawal_ack_tos")?.takeIf { it.isNotBlank() }?.let { tosVersion ->
        val recorded = store.recordAcceptance(
            Acceptance(
                accountId = account.id,
                tosVersion = tosVersion,
                privacyVersion = null,
                acceptedAt = nowMs,
                kind = AcceptanceKind.PurchaseWithdrawalWaiver,
            ),
        )
        check(recorded) { "account ${account.id.take(8)}… vanished mid-grant; Stripe will retry" }
    }
    // ⚠⚠ Only the checkout the buyer just completed may MOVE an account to another realm. An invoice names the realm of
    // the original checkout for the life of the subscription, so following it would undo, at every renewal, the re-bind
    // of someone who has since recovered into a new realm (§3.4) — and leave the realm they use now with no open account
    // bound to it, which is what makes an old closure of that realm mintable again (T-CB-15). An invoice binds only an
    // account with no realm at all. ⚠ An unchanged owner is never re-bound: each bind appends to the A30 history.
    // ⚠⚠ And only a checkout STARTED after the account came to its present realm: a delayed payment reports days later, and Stripe
    // redelivers for days, by when the buyer may have moved on. `created` is in whole seconds, so a tie counts as later.
    val liveOwner = store.liveOwner(account.id)
    val startedSinceBound = fromCheckout && obj.created != null &&
        (obj.created + 1) * 1_000 > (store.liveOwnerSince(account.id) ?: 0)
    (obj.clientReferenceId ?: obj.subscriptionAwareMetadata("owner_id"))?.takeIf { it.isNotBlank() }
        ?.takeIf { liveOwner == null || (startedSinceBound && it != liveOwner) }
        ?.let { store.bindOwner(account.id, it, nowMs) }

    if (validUntil == null) {
        log.info("Stripe object {} pays for a period that is over; booked, nothing granted", obj.id)
    } else {
        store.appendEntitlementHistory(
            EntitlementHistory(
                accountId = account.id,
                productId = productId,
                validFrom = nowMs,
                validUntil = validUntil,
                source = EntitlementSource.Stripe,
                issuedAt = nowMs,
            ),
        )
    }

    // ⚠⚠ Before the booking: if that fails, the event comes again, and must not grant a second time.
    grantedKey?.let { store.recordStripeEvent(it, nowMs) }

    if (booksInvoice) bookInvoice(store, obj, account.id, evidence, nowMs)
}

/**
 * A subscription that ended with its paid period: no renewal is on its way, so end the [RENEWAL_GRACE_MS] too. ⚠ Left
 * alone it would refuse the same plan on Google for a day (`BillingRules.refusal`).
 *
 * ⚠ Only where the event says that the period is over, nothing else of the customer's bills, and no grant reaches further:
 * a plan cancelled inside its period runs to the end of what was paid.
 */
private suspend fun endRenewalGrace(stripe: StripeSupport, store: CommerceStore, obj: StripeObject, nowMs: Long) {
    val customer = obj.customer?.takeIf { it.isNotBlank() }
    val account = customer?.let(store::findAccountByStripeCustomerId)
    val periodEnd = (obj.items?.data.orEmpty().mapNotNull { it.currentPeriodEnd } + listOfNotNull(obj.currentPeriodEnd)).maxOrNull()
    val endsWithIt = account != null && periodEnd != null && (obj.endedAt ?: 0) >= periodEnd &&
        store.listEntitlementHistory(account.id).none {
            it.source == EntitlementSource.Stripe && it.validUntil > periodEnd * 1_000 + RENEWAL_GRACE_MS
        } && stripe.client.billingSubscriptions(customer)?.isEmpty() == true
    if (endsWithIt) store.revokePaidEntitlements(account.id, nowMs)
    log.info("Stripe subscription deleted; {}", if (endsWithIt) "its period is over, entitlement ended" else "letting entitlement lapse")
}

/** Write the statutory invoice for [obj], when money actually moved. */
private fun bookInvoice(
    store: CommerceStore,
    obj: StripeObject,
    accountId: String,
    evidence: InvoicePaymentEvidence?,
    nowMs: Long,
) {
    val amountMinor = obj.amountPaid ?: obj.amountTotal ?: 0
    if (amountMinor <= 0) return
    val taxMinor = obj.taxOn(amountMinor)
    val netMinor = amountMinor - taxMinor
    store.appendInvoice(
        InvoiceDraft(
            accountId = accountId,
            stripeInvoiceId = obj.id,
            amountMinor = amountMinor,
            currency = obj.currency ?: "eur",
            vatAmountMinor = taxMinor,
            // Effective rate in basis points (Stripe Tax computes the amount; derive the rate).
            vatRateBasisPoints = if (netMinor > 0) ((taxMinor * 10_000) / netMinor).toInt() else 0,
            billingCountry = obj.billingCountry(),
            ipCountry = secondLocationEvidence(obj, evidence),
            issuedAt = nowMs,
            paymentRef = paymentReference(obj, evidence),
        ),
    )
}

/**
 * The Stripe payment that settled this invoice — a PaymentIntent id where there is one, else a
 * charge id (WC-6). Null when the payload carries neither.
 *
 * ⚠⚠ This is the key a **chargeback** is resolved by, and it is read from four places because the
 * Invoice object has **no `charge` field at all** in the current API: the payment hangs off
 * `payments.data[].payment`, whose `charge` is documented as populated *only* when the charge has no
 * PaymentIntent — so for ordinary card payments the PaymentIntent is the one that exists. Older API
 * versions put `payment_intent` / `charge` at the top level instead, and which arrives is decided by
 * the version pinned on the **webhook endpoint**, not by us. Reading all four costs nullable hops and
 * removes a silent dependency on a dashboard setting — the same reasoning as WC-1b's metadata read.
 *
 * ⚠ `payments` is an *expandable* field and the live pass showed Stripe does not include it
 * unexpanded, so the event alone names no payment on current API versions. [evidence] is the lookup
 * that fills the gap; a miss on both is logged rather than guessed at.
 */
private fun paymentReference(obj: StripeObject, evidence: InvoicePaymentEvidence?): String? {
    val reference = obj.payloadPaymentReference() ?: evidence?.paymentRef?.takeIf { it.isNotBlank() }
    if (reference == null) {
        log.error(
            "Invoice {} is booked without its payment: the event names none and the Stripe lookup {}. ⚠ A later refund or " +
                "chargeback on it will not find it and has to be linked by hand.",
            obj.id, if (evidence == null) "failed" else "found none",
        )
    }
    return reference
}

/** The reference as the event itself spells it, in any of the three shapes Stripe has used. */
private fun StripeObject.payloadPaymentReference(): String? {
    val fromPayments = payments?.data.orEmpty().firstNotNullOfOrNull { entry ->
        entry.payment?.paymentIntent?.takeIf { it.isNotBlank() }
            ?: entry.payment?.charge?.takeIf { it.isNotBlank() }
    }
    return paymentIntent?.takeIf { it.isNotBlank() }
        ?: fromPayments
        ?: charge?.takeIf { it.isNotBlank() }
}

private fun StripeObject.payloadCardCountry(): String? =
    paymentMethodDetails?.card?.country?.takeIf { it.isNotBlank() }

/**
 * ⚠ A Checkout Session spells it `customer_details.address`, an Invoice `customer_address` — reading
 * only the first left every real invoice without a billing country (found on the live test pass).
 */
private fun StripeObject.billingCountry(): String? =
    (customerDetails?.address?.country ?: customerAddress?.country)?.takeIf { it.isNotBlank() }

/**
 * ⚠ The top-level `tax` field is gone from current Invoice shapes; the amount is the sum of
 * `total_taxes[]`. Without the fallback a taxed sale is recorded at 0 % VAT.
 */
private fun StripeObject.taxAmount(): Long = tax ?: totalTaxes?.sumOf { it.amount ?: 0 } ?: 0

/**
 * The tax contained in [paidMinor]. ⚠ Stripe states the tax on the invoice's whole total, and credit on the customer's
 * balance can pay a part of that (a plan change leaves such credit). That part is no money received, and the invoice that
 * left the credit was never booked as a correction, so its tax is not in what was paid here. The other way round too: an
 * amount too small to charge is added to the next invoice, and was booked by nobody.
 */
private fun StripeObject.taxOn(paidMinor: Long): Long {
    val invoiced = total?.takeIf { it > 0 && it != paidMinor } ?: return taxAmount().coerceAtLeast(0)
    return Math.round(taxAmount().toDouble() * paidMinor / invoiced)
}

/**
 * The tier an invoice actually charges for, read off the **price** on its lines.
 *
 * ⚠⚠ Preferred over the `product_id` metadata because that is written once, at checkout, and a
 * plan change made on the subscription (the billing portal) does not rewrite it: a customer who
 * moved to Premium would keep being granted Basic on every renewal while paying for Premium.
 *
 * ⚠ A plan-change invoice carries TWO lines — a credit for the unused part of the old tier and a
 * charge for the new one — so only charged lines count, the latest service period first. Null (no
 * lines, or a price this deployment does not map) falls back to the metadata.
 */
private fun StripeObject.billedProduct(productByPrice: Map<String, String>): String? =
    lines?.data.orEmpty()
        .filter { (it.amount ?: 0) > 0 }
        .sortedByDescending { it.period?.end ?: 0 }
        .firstNotNullOfOrNull { line -> line.priceId()?.let(productByPrice::get) }

/**
 * Read [key] from the object's own `metadata`, falling back to the **subscription's** metadata as
 * carried on an invoice (WC-1b).
 *
 * ⚠⚠ The fallback is the whole fix for renewals. `StripeClient` sets
 * `subscription_data[metadata][product_id]` so the tier survives past checkout, but Stripe does not
 * copy a subscription's metadata onto the invoice's own `metadata` — it exposes it as
 * `parent.subscription_details.metadata`, an immutable snapshot taken at invoice finalization.
 * Reading only the top level meant every `invoice.paid` looked like it had no tier, so it was
 * skipped — and since a renewal arrives *only* as `invoice.paid`, nothing ever extended a paid
 * subscription past its first grant.
 *
 * ⚠ Both spellings are accepted because the shape moved under `parent` in recent API versions, and
 * which one arrives is decided by the API version pinned on the *webhook endpoint*, not by us.
 * Checking both costs one nullable hop and removes a silent dependency on a dashboard setting.
 */
private fun StripeObject.subscriptionAwareMetadata(key: String): String? =
    metadata?.get(key)?.takeIf { it.isNotBlank() }
        ?: parent?.subscriptionDetails?.metadata?.get(key)?.takeIf { it.isNotBlank() }
        ?: subscriptionDetails?.metadata?.get(key)?.takeIf { it.isNotBlank() }

/**
 * How long a plan outlasts its paid period. Stripe opens the renewal's invoice when the period ends and charges it about
 * an hour later. Without this, every renewal has a gap in which the account is Free, and a token minted in it says Free
 * for three days. One day, as short as Google's shortest. A payment that fails for longer leaves the account on Free.
 */
internal const val RENEWAL_GRACE_MS = 24 * 60 * 60 * 1_000L

/**
 * Stripe redelivers for three days, about every twelve hours at the end. An event older than this may be the last attempt.
 * One that does not say when it was created is treated as old. (A test-mode event is sent three times within hours and
 * never gets this old.)
 */
private const val LAST_DELIVERIES_AFTER_MS = 48 * 60 * 60 * 1_000L

/** Recorded like an event id once an `invoice.paid` has granted: should it come again, only its booking is left to do. */
private fun StripeEvent.grantedKey(): String = "$id:granted"

private fun StripeEvent.willBeRedelivered(nowMs: Long): Boolean =
    created != null && nowMs - created * 1_000 < LAST_DELIVERIES_AFTER_MS

/**
 * How long the paid tier is granted for: the **billing period the payment covers** and [RENEWAL_GRACE_MS], falling back
 * to the configured TTL (WC-1b). Null for a period that is over: an old invoice can be paid long afterwards.
 *
 * ⚠⚠ `current_period_end` is a *Subscription* field and appears on neither a Checkout Session nor an
 * Invoice, so the old read was always null and every purchase silently got the 7-day TTL while the
 * customer was billed monthly. An invoice carries the period on its **line items** (the service
 * period) and, less precisely, at the top level.
 *
 * ⚠ The top-level period counts only when it is **in the future**. An invoice's top-level
 * `period_start`/`period_end` are legitimately *equal* when nothing accrued over a span — Stripe's
 * own reference example shows both set to the creation timestamp — and a zero-length grant would be
 * worse than the fallback it replaced. The line items are asked first for the same reason: theirs
 * is the actual service window rather than a usage-accrual window that may collapse.
 */
private fun resolvePaidUntil(obj: StripeObject, nowMs: Long, entitlementTtlMs: Long): Long? {
    val servedUntil = (obj.lines?.data.orEmpty().mapNotNull { it.period?.servedUntil() } + listOfNotNull(obj.currentPeriodEnd)).maxOrNull()
    if (servedUntil != null) return (servedUntil * 1_000 + RENEWAL_GRACE_MS).takeIf { it > nowMs }
    return obj.periodEnd?.let { it * 1_000 }?.takeIf { it > nowMs }?.plus(RENEWAL_GRACE_MS)
        ?: (nowMs + entitlementTtlMs)
}

/**
 * The **second** of the two non-contradictory location evidences an OSS filing needs (§5) — today
 * the card's issuing (BIN) country, which is what Stripe actually exposes on the payment method.
 *
 * ⚠⚠ Returns null rather than falling back to the billing country, and that is the whole point:
 * two *identical* evidences are not two evidences. Copying `billingCountry` across would
 * manufacture corroboration that does not exist, which is strictly worse than an honest absence —
 * the export (WC-4) can flag a null, but it cannot detect a fabricated match.
 *
 * ⚠ Neither `checkout.session.completed` nor `invoice.paid` carries the payment method, so on the
 * invoice path the country comes from [evidence] — the charge behind the invoice's payment.
 */
private fun secondLocationEvidence(obj: StripeObject, evidence: InvoicePaymentEvidence?): String? {
    val country = obj.payloadCardCountry() ?: evidence?.cardCountry?.takeIf { it.isNotBlank() }
    if (country == null) {
        log.warn(
            "No second location evidence on this Stripe object; invoice will carry billing country only " +
                "(OSS filings need two — see §5 / WC-1)",
        )
    }
    return country
}

/**
 * `charge.refunded` → one [CreditNote] per Stripe **refund**, skipping any already credited.
 *
 * ⚠⚠ Per-refund, never per-charge: `amount_refunded` on the charge is **cumulative**, so a second
 * partial refund arrives as a fresh event whose total already includes the first. Crediting the
 * charge total would double-count; crediting each `refunds.data[]` entry, keyed by its own id,
 * makes both re-delivery and successive partial refunds fall out with no arithmetic at all.
 */
private fun StripeRefund.asChargeRefund(): ChargeRefund? {
    val refundId = id?.takeIf { it.isNotBlank() } ?: return null
    val amountMinor = amount?.takeIf { it > 0 } ?: return null
    return ChargeRefund(refundId, amountMinor, currency)
}

private fun creditRefundsFromEvent(
    store: CommerceStore,
    obj: StripeObject,
    chargeRefunds: List<ChargeRefund>,
    nowMs: Long,
) {
    if (chargeRefunds.none { it.amountMinor > 0 }) {
        log.warn("No refund on this event has succeeded; nothing credited yet")
        return
    }
    // The charge names its invoice for subscription payments; that link is what lets us apportion
    // VAT at the ORIGINAL rate instead of guessing one.
    // The charge names its invoice directly for subscription payments; the payment reference is the
    // WC-6 fallback, so a refund on a charge whose `invoice` is absent still apportions.
    val invoice = obj.invoice?.takeIf { it.isNotBlank() }?.let { store.findInvoiceByStripeId(it) }
        ?: listOfNotNull(
            obj.paymentIntent?.takeIf { it.isNotBlank() },
            obj.id?.takeIf { it.isNotBlank() }, // on a charge event the object id IS the charge id
        ).firstNotNullOfOrNull { store.findInvoiceByPaymentRef(it) }
    val accountId = invoice?.accountId
        ?: obj.customer?.takeIf { it.isNotBlank() }?.let { store.findAccountByStripeCustomerId(it)?.id }
    if (accountId == null) {
        // ⚠ Skipped, never guessed: a credit we cannot attribute has no country either, so it
        // would be noise in the one total the OSS return is filled from. Loud, because this is a
        // real financial event going unrecorded.
        log.warn("Refund for an unattributable Stripe customer; NOT credited (manual reconciliation needed)")
        return
    }
    creditRefunds(store, chargeRefunds, accountId, invoice, obj.currency, nowMs)
}

/** One [CreditNote] per refund, and none for a refund that has one. */
private fun creditRefunds(
    store: CommerceStore,
    refunds: List<ChargeRefund>,
    accountId: String,
    invoice: Invoice?,
    saleCurrency: String?,
    nowMs: Long,
) {
    refunds.filter { it.amountMinor > 0 }.forEach { refund ->
        val credited = store.appendCreditNote(
            creditNoteDraft(
                accountId = accountId,
                kind = CreditNoteKind.Refund,
                referenceId = refund.id,
                amountMinor = refund.amountMinor,
                currency = refund.currency ?: saleCurrency ?: "eur",
                invoice = invoice,
                nowMs = nowMs,
            ),
        )
        if (credited == null) {
            log.info("Refund already credited; skipping")
        } else if (credited.vatAmountMinor == null) {
            log.warn("Credit note {} is unlinked — VAT could not be apportioned", credited.number)
        }
    }
}

/** A dispute or refund that leads to no account by itself: no customer on it, and no invoice with its payment. */
private fun StripeObject.namesNoOneWeKnow(store: CommerceStore): Boolean =
    customer.isNullOrBlank() && !charge.isNullOrBlank() &&
        listOfNotNull(paymentIntent?.takeIf { it.isNotBlank() }, charge).none { store.findInvoiceByPaymentRef(it) != null }

/**
 * `charge.dispute.closed` → a [CreditNote] **only when the dispute was lost**. A dispute we won
 * reverses no revenue (the fee is a cost, not a sales reversal), so writing a credit note for it
 * would understate what we owe.
 *
 * ⚠ A dispute names a *charge*, while invoices here are keyed by session/invoice id, so these are
 * normally **unlinked** — VAT unapportionable, flagged for manual reconciliation rather than
 * silently zeroed.
 */
private fun creditLostDisputeFromEvent(store: CommerceStore, obj: StripeObject, nowMs: Long): String? {
    if (obj.status != "lost") {
        log.info("Dispute closed as '{}'; no revenue reversed, nothing credited", obj.status)
        return null
    }
    val disputeId = obj.id?.takeIf { it.isNotBlank() }
    val amount = obj.amount ?: 0
    if (disputeId == null || amount <= 0) {
        log.warn("Lost dispute carried no id/amount; nothing credited")
        return null
    }
    // ⚠⚠ WC-6: resolve the invoice through the **payment** the dispute names. Before this a
    // chargeback was always unlinked, so a fully-reversed sale kept its country total while an equal
    // figure sat in the export's `(unreconciled)` bucket — an operator filing without reconciling
    // would remit VAT on a sale that never stood. The PaymentIntent is tried first because that is
    // what a card payment has; the charge id is the fallback for payments that have no intent.
    val invoice = listOfNotNull(
        obj.paymentIntent?.takeIf { it.isNotBlank() },
        obj.charge?.takeIf { it.isNotBlank() },
    ).firstNotNullOfOrNull { store.findInvoiceByPaymentRef(it) }
    if (invoice == null) {
        // ⚠ Expected for any sale invoiced before WC-6 — there is no reference stored to match.
        log.warn("Lost dispute could not be linked to an invoice; VAT will need manual reconciliation")
    }
    val accountId = invoice?.accountId
        ?: obj.customer?.takeIf { it.isNotBlank() }?.let { store.findAccountByStripeCustomerId(it)?.id }
    if (accountId == null) {
        log.warn("Lost dispute for an unattributable Stripe customer; NOT credited (manual reconciliation needed)")
        return null
    }
    val credited = store.appendCreditNote(
        creditNoteDraft(
            accountId = accountId,
            kind = CreditNoteKind.Chargeback,
            referenceId = disputeId,
            amountMinor = amount,
            currency = obj.currency ?: "eur",
            invoice = invoice,
            nowMs = nowMs,
        ),
    )
    if (credited == null) log.info("Dispute already credited; skipping")
    return accountId
}

/**
 * A lost chargeback takes the payment back, so it takes the plan back too: the account's paid
 * grants end now, and its subscriptions stop billing. Returns false when Stripe could not be told
 * to stop — the caller refuses the event so it is redelivered.
 *
 * ⚠⚠ Without this the customer kept the storage to the end of a period they had been refunded
 * for, and — because the subscription was still live — was charged again at the next renewal,
 * which simply re-granted it.
 *
 * ⚠ ALL of the customer's subscriptions, not only the disputed one: a card that charged one
 * payment back is not one to keep billing, and we hold no subscription id to be more precise with.
 *
 * ⚠ The device keeps the record it already holds until that record expires or it next asks for
 * its plan; the relay stops honouring a fresh bearer token at once, since `/token` reads the ledger.
 */
private suspend fun revokeAfterLostDispute(
    store: CommerceStore,
    stripe: StripeSupport,
    accountId: String,
    nowMs: Long,
): Boolean {
    val ended = store.revokePaidEntitlements(accountId, nowMs)
    log.warn("Lost chargeback: ended {} paid grant(s) for the account", ended)
    val customerId = store.findAccountById(accountId)?.stripeCustomerId?.takeIf { it.isNotBlank() }
        ?: return true // nothing can be billing without a customer
    return stripe.client.cancelActiveSubscriptions(customerId) != null
}

/**
 * Build a credit-note draft, apportioning VAT **proportionally to the original invoice's gross**
 * when the invoice is known.
 *
 * Proportional to gross rather than re-derived from the stored basis points: it is exact for a full
 * reversal (the credited VAT equals the invoiced VAT) and consistent for a partial one, with no
 * second rounding step introduced on top of the rate we already rounded once when deriving it.
 *
 * ⚠ No invoice ⇒ `vatAmountMinor`/`vatRateBasisPoints` stay **null**, not `0` — see [CreditNote].
 */
private fun creditNoteDraft(
    accountId: String,
    kind: CreditNoteKind,
    referenceId: String,
    amountMinor: Long,
    currency: String,
    invoice: Invoice?,
    nowMs: Long,
): CreditNoteDraft = CreditNoteDraft(
    accountId = accountId,
    kind = kind,
    stripeReferenceId = referenceId,
    referencesInvoiceNumber = invoice?.number,
    amountMinor = amountMinor,
    currency = currency,
    vatAmountMinor = invoice
        ?.takeIf { it.amountMinor > 0 }
        ?.let { (amountMinor * it.vatAmountMinor) / it.amountMinor },
    vatRateBasisPoints = invoice?.vatRateBasisPoints,
    billingCountry = invoice?.billingCountry,
    issuedAt = nowMs,
)

// --- Lenient Stripe event shape (only the fields we read; ignoreUnknownKeys covers the rest) ------

@Serializable
data class StripeEvent(
    val id: String,
    val type: String,
    val data: StripeEventData,
    /** When Stripe created the event, seconds; the same on every redelivery. */
    val created: Long? = null,
)

@Serializable
data class StripeEventData(val `object`: StripeObject)

@Serializable
data class StripeObject(
    val id: String? = null,
    val customer: String? = null,
    @SerialName("customer_email") val customerEmail: String? = null,
    @SerialName("customer_details") val customerDetails: StripeCustomerDetails? = null,
    /** The Invoice's spelling of the billing address; a Checkout Session uses `customer_details`. */
    @SerialName("customer_address") val customerAddress: StripeAddress? = null,
    @SerialName("client_reference_id") val clientReferenceId: String? = null,
    /** When Stripe created this object, seconds. On a Checkout Session: when the buyer started it. */
    val created: Long? = null,
    /** Checkout Session only: `paid`, `unpaid` or `no_payment_required`. See [isSettledPurchase]. */
    @SerialName("payment_status") val paymentStatus: String? = null,
    /** Invoice only: why it was written, e.g. `subscription_create`, `subscription_cycle`. */
    @SerialName("billing_reason") val billingReason: String? = null,
    @SerialName("amount_total") val amountTotal: Long? = null,
    @SerialName("amount_paid") val amountPaid: Long? = null,
    val currency: String? = null,
    val tax: Long? = null,
    /** Invoice only: what was invoiced. More than [amountPaid] when credit on the customer's balance paid a part. */
    val total: Long? = null,
    /** Current Invoice shape for the tax amount, one entry per rate. */
    @SerialName("total_taxes") val totalTaxes: List<StripeTaxAmount>? = null,
    val metadata: Map<String, String>? = null,
    @SerialName("current_period_end") val currentPeriodEnd: Long? = null,
    /** Subscription only: when it ended. It ended with its period if that is not before [currentPeriodEnd]. */
    @SerialName("ended_at") val endedAt: Long? = null,
    /** Subscription only, current shape: the period hangs off each item. */
    val items: StripeSubscriptionItems? = null,
    // --- money out (WC-1) ---
    /** Charge → invoice link; present on subscription charges. Lets a refund apportion VAT. */
    val invoice: String? = null,
    /** Charge refunds. ⚠ Per-refund amounts — the charge's `amount_refunded` is cumulative. */
    val refunds: StripeRefundList? = null,
    /** Dispute amount (the dispute object's own field; charges use `amount_total`/`amount_paid`). */
    val amount: Long? = null,
    /** Dispute outcome — only `"lost"` reverses revenue. On a Refund: how far it got. */
    val status: String? = null,
    /** On a Refund that failed: why. */
    @SerialName("failure_reason") val failureReason: String? = null,
    /** Carries the card's issuing (BIN) country — the second location evidence (§5). */
    @SerialName("payment_method_details") val paymentMethodDetails: StripePaymentMethodDetails? = null,
    // --- subscription period + metadata (WC-1b) ---
    /** Invoice-level usage period end, seconds. ⚠ Can equal `period_start`; see [resolvePaidUntil]. */
    @SerialName("period_end") val periodEnd: Long? = null,
    /** Invoice line items — the service period actually paid for. */
    val lines: StripeLineList? = null,
    /** Current API shape: the subscription's metadata snapshot hangs off `parent`. */
    val parent: StripeInvoiceParent? = null,
    /** Older API shape: the same snapshot, top level. Both are read — the endpoint's version picks. */
    @SerialName("subscription_details") val subscriptionDetails: StripeSubscriptionDetails? = null,
    /** Invoice only: when it was paid. */
    @SerialName("status_transitions") val statusTransitions: StripeStatusTransitions? = null,
    // --- the payment a chargeback names (WC-6) ---
    /** On a Dispute: the disputed PaymentIntent. On older Invoice shapes: the settling one. */
    @SerialName("payment_intent") val paymentIntent: String? = null,
    /** On a Dispute: the disputed charge (always present). On the oldest Invoice shapes: the settling one. */
    val charge: String? = null,
    /** Current Invoice shape: the payment hangs off here, since Invoice has no `charge` field. */
    val payments: StripeInvoicePayments? = null,
)

@Serializable
data class StripeStatusTransitions(@SerialName("paid_at") val paidAt: Long? = null)

@Serializable
data class StripeInvoicePayments(val data: List<StripeInvoicePayment> = emptyList())

@Serializable
data class StripeInvoicePayment(val payment: StripeInvoicePaymentTarget? = null)

@Serializable
data class StripeInvoicePaymentTarget(
    @SerialName("payment_intent") val paymentIntent: String? = null,
    val charge: String? = null,
)

@Serializable
data class StripeInvoiceParent(
    @SerialName("subscription_details") val subscriptionDetails: StripeSubscriptionDetails? = null,
)

@Serializable
data class StripeSubscriptionDetails(val metadata: Map<String, String>? = null)

@Serializable
data class StripeSubscriptionItems(val data: List<StripeSubscriptionItem> = emptyList())

@Serializable
data class StripeSubscriptionItem(@SerialName("current_period_end") val currentPeriodEnd: Long? = null)

@Serializable
data class StripeLineList(val data: List<StripeLine> = emptyList())

@Serializable
data class StripeLine(
    val period: StripePeriod? = null,
    /** Negative on the credit line of a plan change. */
    val amount: Long? = null,
    /** Current shape: `pricing.price_details.price`. */
    val pricing: StripeLinePricing? = null,
    /** Older shape: an inline `price` object. */
    val price: StripePriceRef? = null,
) {
    fun priceId(): String? = (pricing?.priceDetails?.price ?: price?.id)?.takeIf { it.isNotBlank() }
}

@Serializable
data class StripeLinePricing(@SerialName("price_details") val priceDetails: StripePriceDetails? = null)

@Serializable
data class StripePriceDetails(val price: String? = null)

@Serializable
data class StripePriceRef(val id: String? = null)

@Serializable
data class StripePeriod(val end: Long? = null, val start: Long? = null) {
    /** [end], unless the period has no length and so says nothing about a service. */
    fun servedUntil(): Long? = end?.takeIf { start == null || it > start }
}

@Serializable
data class StripeCustomerDetails(
    val email: String? = null,
    val address: StripeAddress? = null,
)

@Serializable
data class StripeAddress(val country: String? = null)

@Serializable
data class StripeTaxAmount(val amount: Long? = null)

@Serializable
data class StripeRefundList(val data: List<StripeRefund> = emptyList())

@Serializable
data class StripeRefund(
    val id: String? = null,
    val amount: Long? = null,
    val currency: String? = null,
)

@Serializable
data class StripePaymentMethodDetails(val card: StripeCard? = null)

@Serializable
data class StripeCard(val country: String? = null)

/** The Checkout Session events that may grant; both carry the session, so both carry its status. */
private val CHECKOUT_GRANT_EVENTS = setOf("checkout.session.completed", "checkout.session.async_payment_succeeded")

/** The `billing_reason` of a subscription's first invoice. */
private const val FIRST_INVOICE = "subscription_create"

/** Whether this event is the purchase of a plan, as opposed to a later invoice of one already bought. */
private fun StripeEvent.startsAPlan(): Boolean =
    type in CHECKOUT_GRANT_EVENTS || data.`object`.billingReason == FIRST_INVOICE

/** The one `payment_status` a session grants on. */
private const val CHECKOUT_PAID = "paid"

/**
 * Whether this event is a purchase the money has arrived for: one that grants a paid plan, and so
 * may replace a plan on another rail.
 *
 * - `invoice.paid`: always. The event *is* Stripe settling the invoice.
 * - A session event: only when the session says `payment_status: paid`. ⚠⚠ Fails closed on every
 *   other value and on a missing one:
 *   - `unpaid` is a delayed method still in flight (or, on the async success, a shape Stripe does
 *     not send; the event's name is not taken as the proof).
 *   - `no_payment_required` means nothing was charged at checkout: a trial, or a coupon covering
 *     the first invoice. Checkout here configures neither, so a session of ours never says it. If
 *     one is ever configured in the dashboard, Stripe settles the first invoice at zero and sends
 *     `invoice.paid`, which grants; the session does not grant on its own word for it.
 */
internal fun StripeEvent.isSettledPurchase(): Boolean = when (type) {
    "invoice.paid" -> true
    in CHECKOUT_GRANT_EVENTS -> data.`object`.paymentStatus == CHECKOUT_PAID
    else -> false
}
