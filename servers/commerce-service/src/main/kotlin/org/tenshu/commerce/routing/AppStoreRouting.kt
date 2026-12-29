package org.tenshu.commerce.routing

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.slf4j.LoggerFactory
import org.tenshu.commerce.BillingRules
import org.tenshu.commerce.PurchaseRail
import org.tenshu.commerce.RateLimiter
import org.tenshu.commerce.SessionTokens
import org.tenshu.commerce.apple.AppStoreClient
import org.tenshu.commerce.apple.AppleEnvironment
import org.tenshu.commerce.apple.AppleLookup
import org.tenshu.commerce.apple.AppleSignedData
import org.tenshu.commerce.apple.AppleSubscription
import org.tenshu.commerce.apple.string
import org.tenshu.commerce.store.Account
import org.tenshu.commerce.store.AccountStatus
import org.tenshu.commerce.store.CommerceStore
import org.tenshu.commerce.store.EntitlementHistory
import org.tenshu.commerce.store.EntitlementSource
import org.tenshu.commerce.store.Rail

private val log = LoggerFactory.getLogger("org.tenshu.commerce.routing.AppStoreRouting")
private val appleJson = Json { ignoreUnknownKeys = true }

/**
 * The Apple rail (`commerce-store-link-out.md` D1, P4), bundled like [GooglePlaySupport]. Null (unconfigured) → both
 * routes answer `503` and the Apple rail sells nothing.
 */
class AppStoreSupport(
    val client: AppStoreClient,
    val signedData: AppleSignedData,
    /** The app that sells. Anything Apple signed for another app is not ours to book. */
    val bundleId: String,
    /** App Store product id → our product id. */
    val products: Map<String, String>,
    /**
     * Whose sandbox purchases are booked. ⚠⚠ A sandbox purchase is free: a TestFlight build makes them for anybody, so
     * booking them for everyone gives the plans away. Production books them for the store-review accounts only, whose
     * reviewer buys in the sandbox with the released app.
     */
    val sandboxFor: (Account) -> Boolean,
) {
    fun books(environment: AppleEnvironment?, account: Account): Boolean = when (environment) {
        AppleEnvironment.Production -> true
        AppleEnvironment.Sandbox -> sandboxFor(account)
        null -> false
    }
}

/**
 * `POST /commerce/iap/apple/verify` — a device bought a subscription through StoreKit and hands over the transaction
 * Apple signed; commerce checks the signature, asks the App Store for the subscription's state and books it to the
 * signed-in account.
 *
 * `POST /commerce/iap/apple/notifications` — App Store Server Notifications V2 (renewal, cancel, refund, expiry).
 * Apple signs them, so the route needs no secret of its own.
 *
 * ⚠⚠ Unlike Play there is nothing to withhold: Apple has the money once the sheet closes, and nobody but the user can
 * stop the subscription or have it refunded. So a paid purchase is **booked even where the rules (D6) would have
 * refused it**, because not booking it only leaves the user paying for nothing: [bookApplePurchase].
 */
fun Route.configureAppStoreRouting(
    apple: AppStoreSupport?,
    googlePlay: GooglePlaySupport?,
    stripe: StripeSupport?,
    store: CommerceStore,
    now: () -> Long = System::currentTimeMillis,
    /** What one account may have checked per hour: each check is a call on the App Store API limit all customers share. */
    checksPerAccount: RateLimiter = RateLimiter(limit = APPLE_CHECKS_PER_HOUR, windowMs = AccountRateLimits.HOUR_MS),
) {
    post("/commerce/iap/apple/verify") {
        if (apple == null) {
            call.respond(HttpStatusCode.ServiceUnavailable, mapOf("error" to "apple_unavailable"))
            return@post
        }
        val request = runCatching { call.receive<AppleVerifyRequest>() }.getOrNull()
        if (request == null || request.sessionToken.isBlank() || request.signedTransaction.isBlank()) {
            call.respond(HttpStatusCode.BadRequest, mapOf("error" to "bad_request"))
            return@post
        }
        val nowMs = now()
        val account = store.getSession(SessionTokens.hash(request.sessionToken))
            ?.takeIf { it.isValid(nowMs) }
            ?.let { store.findAccountById(it.accountId) }
        if (account == null) {
            call.respond(HttpStatusCode.Unauthorized, mapOf("error" to "unauthorized"))
            return@post
        }
        if (account.status == AccountStatus.Closed) {
            call.respond(HttpStatusCode.Forbidden, mapOf("error" to "account_closed"))
            return@post
        }
        // ⚠ Never a 4xx: the app takes one as commerce's last word on a purchase that is already paid.
        if (!checksPerAccount.tryAcquire("apple:${account.id}", nowMs)) {
            call.respond(HttpStatusCode.ServiceUnavailable, mapOf("error" to "rate_limited"))
            return@post
        }
        val presented = apple.signedData.transaction(request.signedTransaction)?.takeIf { it.bundleId == apple.bundleId }
        if (presented == null) {
            call.respond(HttpStatusCode.BadRequest, mapOf("error" to "invalid_transaction"))
            return@post
        }
        val environment = presented.environment
        if (environment == null || !apple.books(environment, account)) {
            call.respond(HttpStatusCode.Forbidden, mapOf("error" to "sandbox_not_accepted"))
            return@post
        }
        // ⚠⚠ What was handed over only names the subscription. Its state is asked of Apple: a transaction stays
        // validly signed after its purchase was refunded.
        val subscription = when (val lookup = apple.client.subscription(presented.originalTransactionId, environment)) {
            AppleLookup.Failed -> {
                call.respond(HttpStatusCode.BadGateway, mapOf("error" to "apple_error"))
                return@post
            }
            AppleLookup.NotFound -> {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "unknown_purchase"))
                return@post
            }
            is AppleLookup.Found -> lookup.subscription
        }
        // ⚠⚠ The purchase must belong to THIS account, or one account's transaction buys every account the plan.
        // ⚠ One that names nobody and that nobody holds was bought outside the app (an offer code, the App Store's own
        // page). It goes to whoever presents it first: only the buyer's device holds the signed transaction.
        val owner = store.accountOf(subscription)
        val unclaimed = owner == null && subscription.appAccountToken == null
        if (owner?.id != account.id && !unclaimed) {
            call.respond(HttpStatusCode.Forbidden, mapOf("error" to "account_mismatch"))
            return@post
        }
        val productId = subscription.transaction.takeIf { it.isSubscription }?.productId?.let(apple.products::get)
        if (productId == null) {
            call.respond(HttpStatusCode.BadRequest, mapOf("error" to "unknown_product"))
            return@post
        }
        val validUntil = subscription.validUntil(nowMs)
        if (validUntil == null) {
            call.respond(HttpStatusCode.Conflict, mapOf("error" to "not_active"))
            return@post
        }
        when (val booking = bookApplePurchase(googlePlay, stripe, store, account.id, subscription, productId, validUntil, nowMs)) {
            AppleBooking.Done -> call.respond(HttpStatusCode.OK, AppleVerifyResponse(productId = productId, validUntil = validUntil))
            is AppleBooking.Refused -> call.respond(HttpStatusCode.Conflict, mapOf("error" to booking.reason))
            is AppleBooking.Retry -> call.respond(HttpStatusCode.BadGateway, mapOf("error" to booking.error))
        }
    }

    post("/commerce/iap/apple/notifications") {
        if (apple == null) {
            call.respond(HttpStatusCode.ServiceUnavailable, mapOf("error" to "apple_unavailable"))
            return@post
        }
        val signedPayload = runCatching { appleJson.parseToJsonElement(call.receiveText()).jsonObject.string("signedPayload") }.getOrNull()
        val notification = signedPayload?.let(apple.signedData::verify)
        if (notification == null) {
            // The signature is the only thing that says Apple sent it.
            call.respond(HttpStatusCode.Unauthorized, mapOf("error" to "unauthorized"))
            return@post
        }
        // Everything below reads no more of the notification than which subscription it is about. A test
        // notification, and one about anything but a subscription, names none.
        val data = notification["data"] as? JsonObject
        val named = data?.takeIf { it.string("bundleId") == apple.bundleId }
            ?.string("signedTransactionInfo")?.let(apple.signedData::transaction)
            ?.takeIf { it.bundleId == apple.bundleId }
        val environment = named?.environment
        if (named == null || environment == null) {
            call.respond(HttpStatusCode.OK, mapOf("status" to "ignored"))
            return@post
        }
        val nowMs = now()
        val subscription = when (val lookup = apple.client.subscription(named.originalTransactionId, environment)) {
            // ⚠ A non-2xx makes Apple send it again (five times over a week), which is the retry we want.
            AppleLookup.Failed -> {
                call.respond(HttpStatusCode.ServiceUnavailable, mapOf("error" to "apple_error"))
                return@post
            }
            AppleLookup.NotFound -> null
            is AppleLookup.Found -> lookup.subscription
        }
        val account = subscription?.let { store.accountOf(it) }?.takeIf { apple.books(environment, it) }
        if (subscription == null || account == null) {
            call.respond(HttpStatusCode.OK, mapOf("status" to "ignored"))
            return@post
        }
        val ref = subscription.transaction.originalTransactionId
        if (account.status == AccountStatus.Closed) {
            // A closed account is never granted (CE-5). ⚠ Nor can we stop Apple billing it: only the user can.
            if (subscription.renewal?.autoRenews == true) {
                log.error("Apple still renews a subscription of a closed account; only its user can cancel it")
            }
            call.respond(HttpStatusCode.OK, mapOf("status" to "closed"))
            return@post
        }
        val productId = subscription.transaction.takeIf { it.isSubscription }?.productId?.let(apple.products::get)
        val validUntil = subscription.validUntil(nowMs)
        if (validUntil == null || productId == null) {
            // ⚠ Only the subscription the account holds may end its grants: a second Apple ID that named the same
            // account and lapsed says nothing about the first.
            val held = account.iapOriginalTxnId?.takeIf { account.rail == Rail.IapApple }
            if (validUntil == null && (held == null || held == ref)) {
                store.endEntitlements(account.id, EntitlementSource.IapApple, nowMs)
            }
            call.respond(HttpStatusCode.OK, mapOf("status" to "ok"))
            return@post
        }
        // A renewal, and equally a purchase the app never handed over: it was closed while Apple charged, or the user
        // resubscribed in the App Store. Held to the same rules as one that comes through verify.
        when (val booking = bookApplePurchase(googlePlay, stripe, store, account.id, subscription, productId, validUntil, nowMs)) {
            AppleBooking.Done -> call.respond(HttpStatusCode.OK, mapOf("status" to "ok"))
            is AppleBooking.Refused -> call.respond(HttpStatusCode.OK, mapOf("status" to "ignored"))
            is AppleBooking.Retry -> call.respond(HttpStatusCode.ServiceUnavailable, mapOf("error" to booking.error))
        }
    }
}

/** Above what one person causes in an hour; the app also sends the plan it holds each time its Services screen comes up. */
internal const val APPLE_CHECKS_PER_HOUR = 30

/**
 * Whose subscription this is: the account the app named when it launched the purchase, else whoever held the
 * subscription before. ⚠ A named account that does not exist is nobody, never the previous holder: the name is the
 * later word.
 */
private fun CommerceStore.accountOf(subscription: AppleSubscription): Account? {
    subscription.appAccountToken?.let { return findAccountById(it) }
    return findAccountByStoreRef(subscription.transaction.originalTransactionId)
}

private sealed interface AppleBooking {
    data object Done : AppleBooking

    /** Nothing was booked. ⚠ Apple keeps the money: only for an account that may hold no plan at all. */
    class Refused(val reason: String) : AppleBooking

    /** What was done stays done, and doing it again is harmless. */
    class Retry(val error: String) : AppleBooking
}

/** ⚠ The app and Apple report one purchase within the same second. One account at a time, or both book it. */
private val appleBookings = List(64) { Mutex() }

/**
 * Book a paid Apple [subscription] to [accountId] and stop the plan it replaces.
 *
 * ⚠⚠ The never-pay-twice rules (D6) decide here what happens to the **other** plan, never whether this one is booked:
 * - it is an upgrade over a Stripe or Google plan of this account → that plan is stopped and its unused time refunded,
 *   as for a move to Google;
 * - the rules would have refused it (the other plan is the higher one, or another account of the realm pays) → both
 *   stay, the account holds the higher, and the log says so. The app offers no such purchase; it is reached from the
 *   App Store's own subscription page, or by two devices at once.
 */
private suspend fun bookApplePurchase(
    play: GooglePlaySupport?,
    stripe: StripeSupport?,
    store: CommerceStore,
    accountId: String,
    subscription: AppleSubscription,
    productId: String,
    validUntil: Long,
    nowMs: Long,
): AppleBooking = appleBookings[accountId.hashCode().mod(appleBookings.size)].withLock {
    val account = store.findAccountById(accountId) ?: return AppleBooking.Refused("unknown_account")
    if (account.status == AccountStatus.Closed) return AppleBooking.Refused("account_closed")
    val ref = subscription.transaction.originalTransactionId

    val realm = store.realmPlans(store.realmAccountIds(account.id), nowMs)
    val own = realm.firstOrNull { it.accountId == account.id }?.current
    val replacesOwn = BillingRules.refusal(own, BillingRules.billedBy(own), productId, PurchaseRail.Apple) == null
    BillingRules.realmRefusal(realm, account.id, productId, PurchaseRail.Apple)?.let {
        log.warn("An Apple purchase the rules refuse ({}) is booked beside the plan it should not have joined", it)
    }

    // ⚠ Google first, while the account still names its purchase token: the Apple reference below takes its place.
    val hadGooglePlan = account.hasGooglePlan()
    if (replacesOwn && hadGooglePlan && !stopGoogleForStripePurchase(play, store, account, nowMs)) {
        return AppleBooking.Retry("previous_plan_not_stopped")
    }
    // One subscription, one account: a purchase that names this account takes it from whoever held it before.
    store.findAccountByStoreRef(ref)?.takeIf { it.id != account.id }?.let {
        store.endEntitlements(it.id, EntitlementSource.IapApple, nowMs)
    }
    recordAppleGrant(store, account.id, productId, validUntil, nowMs)
    // ⚠ A Google plan that stays keeps its token on the account: closing the account must still find it to stop it.
    if (replacesOwn || !hadGooglePlan) store.setStoreRail(account.id, Rail.IapApple, ref)
    if (replacesOwn && stripe != null && !stopStripeForGooglePlan(stripe.client, store, account, nowMs)) {
        return AppleBooking.Retry("previous_plan_not_stopped")
    }
    AppleBooking.Done
}

/**
 * Book the paid period as an Apple grant, once: a renewal moves [validUntil] and so appends a row, while a re-delivered
 * verify or notification for the same period adds nothing.
 */
private fun recordAppleGrant(store: CommerceStore, accountId: String, productId: String, validUntil: Long, nowMs: Long) {
    // ⚠⚠ Never a grant for a closed account (CE-5), whichever route asks.
    if (store.findAccountById(accountId)?.status == AccountStatus.Closed) return
    val booked = store.listEntitlementHistory(accountId).any {
        it.source == EntitlementSource.IapApple && it.productId == productId && it.validUntil == validUntil
    }
    if (booked) return
    store.appendEntitlementHistory(
        EntitlementHistory(
            accountId = accountId,
            productId = productId,
            validFrom = nowMs,
            validUntil = validUntil,
            source = EntitlementSource.IapApple,
            issuedAt = nowMs,
        ),
    )
}

@Serializable
data class AppleVerifyRequest(
    val sessionToken: String,
    /** StoreKit 2's `jwsRepresentation` of the transaction. */
    val signedTransaction: String,
)

@Serializable
data class AppleVerifyResponse(val productId: String, val validUntil: Long)
