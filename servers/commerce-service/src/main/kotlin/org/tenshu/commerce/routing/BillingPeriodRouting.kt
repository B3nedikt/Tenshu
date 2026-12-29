package org.tenshu.commerce.routing

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import kotlinx.serialization.Serializable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import org.tenshu.commerce.BilledBy
import org.tenshu.commerce.BillingRules
import org.tenshu.commerce.RateLimiter
import org.tenshu.commerce.SessionTokens
import org.tenshu.commerce.apple.AppleEnvironment
import org.tenshu.commerce.apple.AppleLookup
import org.tenshu.commerce.apple.AppleSubscription
import org.tenshu.commerce.play.PlayLookup
import org.tenshu.commerce.play.PlaySubscription
import org.tenshu.commerce.store.Account
import org.tenshu.commerce.store.CommerceStore
import org.tenshu.commerce.store.EntitlementHistory
import org.tenshu.commerce.store.EntitlementSource
import org.tenshu.commerce.store.Rail
import java.util.concurrent.ConcurrentHashMap

/**
 * `POST /commerce/account/billing/period`: when the signed-in account's paid period ends, and whether it renews
 * then, for the plan page ("Renews on" / "Ends on").
 *
 * ⚠⚠ Asked of the rail that bills, live, and nothing of it is stored. Only the rail knows whether the user has
 * cancelled, and our own `validUntil` is when the grant ends: for Stripe that is a day after the period
 * ([RENEWAL_GRACE_MS]), never a billing day. When the rail cannot be asked the answer falls back to the grant's
 * end without [BillingPeriodResponse.renews], which the page words as "Paid until".
 *
 * ⚠ Its own route and not a field of `/billing`: that one is on the path of every purchase and must not wait for,
 * or fail with, a call to Stripe, Google or Apple.
 *
 * ⚠ Session-gated like `/billing`, and it answers about that session's account alone.
 *
 * ⚠⚠ Every rail call here spends an API limit all customers share, and the purchase routes need the same limit. So
 * one account's asks run one at a time, an answer is reused for [PERIOD_CACHE_MS], and [asksPerAccount] caps what
 * an account may cause per hour. Past the cap the answer is the last one given, or else the grant's end: never an
 * error, because the page only loses its wording.
 */
fun Route.configureBillingPeriodRouting(
    store: CommerceStore,
    stripe: StripeSupport?,
    googlePlay: GooglePlaySupport?,
    appStore: AppStoreSupport?,
    now: () -> Long = System::currentTimeMillis,
    asksPerAccount: RateLimiter = RateLimiter(limit = PERIOD_ASKS_PER_HOUR, windowMs = AccountRateLimits.HOUR_MS),
) {
    val recent = ConcurrentHashMap<String, Pair<Long, BillingPeriodResponse>>()
    // Striped: two accounts may share a lock, which only makes one wait for the other's lookup.
    val locks = Array(PERIOD_LOCK_STRIPES) { Mutex() }

    post("/commerce/account/billing/period") {
        val request = runCatching { call.receive<BillingPeriodRequest>() }.getOrNull()
        if (request == null || request.sessionToken.isBlank()) {
            call.respond(HttpStatusCode.BadRequest, mapOf("error" to "bad_request"))
            return@post
        }
        val session = store.getSession(SessionTokens.hash(request.sessionToken))
        val account = session?.takeIf { it.isValid(now()) }?.let { store.findAccountById(it.accountId) }
        if (account == null) {
            call.respond(HttpStatusCode.Unauthorized, mapOf("error" to "unauthorized"))
            return@post
        }
        val answer = locks[Math.floorMod(account.id.hashCode(), PERIOD_LOCK_STRIPES)].withLock {
            val nowMs = now()
            val current = store.currentEntitlement(account.id, nowMs)
            // The plan is part of the key: a purchase or a lapse must not be answered with the old plan's date.
            val key = account.id + "|" + current?.source + "|" + current?.productId
            val kept = recent[key]
            when {
                kept != null && nowMs - kept.first in 0 until PERIOD_CACHE_MS -> kept.second
                !asksPerAccount.tryAcquire(account.id, nowMs) ->
                    kept?.second?.takeIf { (it.periodEnd ?: 0) > nowMs } ?: billingPeriod(account, current, null, null, null, nowMs)
                else -> billingPeriod(account, current, stripe, googlePlay, appStore, nowMs).also {
                    if (recent.size >= PERIOD_CACHE_ENTRIES) recent.clear()
                    recent[key] = nowMs to it
                }
            }
        }
        call.respond(HttpStatusCode.OK, answer)
    }
}

/** What [account]'s rail says about the period of [current], or the grant's own end when it cannot be asked. */
internal suspend fun billingPeriod(
    account: Account,
    current: EntitlementHistory?,
    stripe: StripeSupport?,
    googlePlay: GooglePlaySupport?,
    appStore: AppStoreSupport?,
    nowMs: Long,
): BillingPeriodResponse {
    val billedBy = BillingRules.billedBy(current)
    val productId = current?.productId
    val live: LivePeriod? = when (current?.source) {
        EntitlementSource.Stripe -> account.stripeCustomerId?.takeIf { it.isNotBlank() }?.let { customer ->
            asked("Stripe") { stripe?.client?.billingPeriod(customer) }
                ?.let { LivePeriod(it.periodEndMs, it.renews, it.priceMicros, it.currency) }
        }
        EntitlementSource.IapGoogle -> account.storeReference(Rail.IapGoogle)?.let { token ->
            (asked("Google") { googlePlay?.client?.subscription(token) } as? PlayLookup.Found)?.subscription
                // The token may by now name another plan than the one in force: its date is not this plan's.
                ?.takeIf { googlePlay?.products?.get(it.productId) == productId }
                ?.let { play ->
                    play.expiryMs?.takeIf { play.entitlesAt(nowMs) }
                        ?.let { LivePeriod(it, play.renews(), play.recurringPriceMicros, play.currency) }
                }
        }
        EntitlementSource.IapApple -> account.storeReference(Rail.IapApple)?.let { ref -> appStore?.subscriptionOf(account, ref) }
            ?.takeIf { appStore?.products?.get(it.transaction.productId) == productId }
            ?.let { apple ->
                apple.validUntil(nowMs)?.let {
                    LivePeriod(it, apple.renews(), apple.renewal?.renewalPriceMilli?.times(1_000), apple.renewal?.currency)
                }
            }
        // A code or the free plan has no rail to ask.
        EntitlementSource.Redeem, EntitlementSource.Free, null -> null
    }
    if (live != null && live.endMs > nowMs) {
        // ⚠ A price only beside "renews": a plan that ends, or one whose charge is failing, has no next payment to name.
        val priced = live.takeIf { it.renews == true && it.priceMicros != null && it.priceMicros > 0 && it.currency != null }
        return BillingPeriodResponse(billedBy, live.endMs, live.renews, productId, priced?.priceMicros, priced?.currency)
    }
    return when (current?.source) {
        // A code's time is bought once: it ends, and says so.
        EntitlementSource.Redeem -> BillingPeriodResponse(billedBy, current.validUntil, renews = false, productId)
        EntitlementSource.Stripe ->
            BillingPeriodResponse(billedBy, (current.validUntil - RENEWAL_GRACE_MS).takeIf { it > nowMs }, renews = null, productId)
        EntitlementSource.IapGoogle, EntitlementSource.IapApple ->
            BillingPeriodResponse(billedBy, current.validUntil, renews = null, productId)
        // Free does not end: its record is only re-issued.
        EntitlementSource.Free, null -> BillingPeriodResponse(billedBy, null, null, productId)
    }
}

private data class LivePeriod(val endMs: Long, val renews: Boolean?, val priceMicros: Long? = null, val currency: String? = null)

/**
 * Whether Play bills again at the expiry. ⚠ Only a plainly active one says yes: in billing grace the expiry is when
 * the plan is taken away if the charge keeps failing, not a billing day.
 */
private fun PlaySubscription.renews(): Boolean? = when (state) {
    "SUBSCRIPTION_STATE_ACTIVE" -> true
    "SUBSCRIPTION_STATE_CANCELED" -> false
    else -> null
}

/** Whether Apple bills again at the expiry; unknown in billing grace, for the reason [PlaySubscription.renews] gives. */
private fun AppleSubscription.renews(): Boolean? =
    if (status == AppleSubscription.ACTIVE) renewal?.autoRenews else null

/** [ask] of [rail]; a rail that fails is logged and answers null, so the page falls back to the grant. */
private suspend fun <T> asked(rail: String, ask: suspend () -> T?): T? = try {
    ask()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    log.warn("The {} rail could not be asked for a billing period: {}", rail, failure.javaClass.simpleName)
    null
}

/**
 * The account's purchase token (Google) or original transaction id (Apple). ⚠ One field holds either, so it is read
 * only while the account is on [rail]: a token of the other store asked of this one names nothing, or somebody else.
 */
private fun Account.storeReference(rail: Rail): String? =
    iapOriginalTxnId?.takeIf { it.isNotBlank() && this.rail == rail }

/**
 * The account's Apple subscription. ⚠ Which App Store holds it is not stored: production is asked first, and the
 * sandbox only for an account whose sandbox purchases are booked at all ([AppStoreSupport.books]).
 */
private suspend fun AppStoreSupport.subscriptionOf(account: Account, originalTransactionId: String): AppleSubscription? {
    for (environment in listOf(AppleEnvironment.Production, AppleEnvironment.Sandbox)) {
        if (!books(environment, account)) continue
        val found = asked("Apple") { client.subscription(originalTransactionId, environment) }
        if (found is AppleLookup.Found) return found.subscription
    }
    return null
}

/**
 * How long an answer is reused for the same account and plan. Short: a user who cancels in the store and comes
 * straight back must see it, and [PERIOD_ASKS_PER_HOUR] is what bounds the rail calls.
 */
internal const val PERIOD_CACHE_MS = 5_000L

/** Above what one person's devices cause in an hour: each opening of the plan page asks once. */
internal const val PERIOD_ASKS_PER_HOUR = 30

private const val PERIOD_LOCK_STRIPES = 64

private val log = LoggerFactory.getLogger("org.tenshu.commerce.routing.BillingPeriodRouting")

private const val PERIOD_CACHE_ENTRIES = 10_000

@Serializable
data class BillingPeriodRequest(val sessionToken: String)

@Serializable
data class BillingPeriodResponse(
    /** Who bills the current plan; null without one. */
    val billedBy: BilledBy?,
    /** When what is paid for ends (epoch ms); null for a plan that does not end (Free) or none. */
    val periodEnd: Long?,
    /** True: billed again then. False: it ends then. Null: the rail could not be asked, or has no say. */
    val renews: Boolean?,
    /** The plan the period belongs to, so a page showing another plan does not put this date under it. */
    val productId: String? = null,
    /**
     * What the next period costs, in millionths of a unit of [renewalCurrency]; set only when [renews] is true. As the
     * rail gives it: Stripe's and Play's without a discount, Play's without tax where prices are shown before tax.
     */
    val renewalPriceMicros: Long? = null,
    /** ISO 4217 code of [renewalPriceMicros]. */
    val renewalCurrency: String? = null,
)
