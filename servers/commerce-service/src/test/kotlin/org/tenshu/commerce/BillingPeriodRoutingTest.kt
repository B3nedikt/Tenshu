package org.tenshu.commerce

import io.ktor.client.HttpClient
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import org.tenshu.commerce.apple.AppStoreClient
import org.tenshu.commerce.apple.AppleEnvironment
import org.tenshu.commerce.apple.AppleLookup
import org.tenshu.commerce.apple.AppleRenewal
import org.tenshu.commerce.apple.AppleSignedData
import org.tenshu.commerce.apple.AppleSubscription
import org.tenshu.commerce.apple.AppleTransaction
import org.tenshu.commerce.play.GooglePlayClient
import org.tenshu.commerce.play.PlayLookup
import org.tenshu.commerce.play.PlaySubscription
import org.tenshu.commerce.routing.AppStoreSupport
import org.tenshu.commerce.routing.BillingPeriodResponse
import org.tenshu.commerce.routing.GooglePlaySupport
import org.tenshu.commerce.routing.PERIOD_ASKS_PER_HOUR
import org.tenshu.commerce.routing.PERIOD_CACHE_MS
import org.tenshu.commerce.routing.RENEWAL_GRACE_MS
import org.tenshu.commerce.routing.StripeSupport
import org.tenshu.commerce.store.EntitlementHistory
import org.tenshu.commerce.store.EntitlementSource
import org.tenshu.commerce.store.InMemoryCommerceStore
import org.tenshu.commerce.store.Rail
import org.tenshu.commerce.stripe.BillingSubscription
import org.tenshu.commerce.stripe.ChargeRefund
import org.tenshu.commerce.stripe.CheckoutSession
import org.tenshu.commerce.stripe.CheckoutSessionRequest
import org.tenshu.commerce.stripe.InvoicePaymentEvidence
import org.tenshu.commerce.stripe.StripeClient
import org.tenshu.commerce.stripe.StripePeriod
import kotlin.test.Test
import kotlin.test.assertEquals

/** `/commerce/account/billing/period`: the rail that bills says when the period ends and whether it renews. */
class BillingPeriodRoutingTest {

    private val json = Json { ignoreUnknownKeys = true }
    private val store = InMemoryCommerceStore()
    private var nowMs = FIXED_NOW

    private class FakeStripe : StripeClient {
        var period: StripePeriod? = null
        var throws = false
        /** Completed by a test to let a lookup that is under way finish. */
        var gate: CompletableDeferred<Unit>? = null
        val asked = mutableListOf<String>()
        override suspend fun billingPeriod(customerId: String): StripePeriod? {
            asked += customerId
            gate?.await()
            if (throws) error("Stripe is down")
            return period
        }
        override suspend fun createCheckoutSession(request: CheckoutSessionRequest): CheckoutSession? = null
        override suspend fun createPortalSession(customerId: String, returnUrl: String): String? = null
        override suspend fun billingSubscriptions(customerId: String): List<BillingSubscription>? = emptyList()
        override suspend fun refundsForCharge(paymentRef: String): List<ChargeRefund>? = emptyList()
        override suspend fun invoicePaymentEvidence(invoiceId: String): InvoicePaymentEvidence? = null
        override suspend fun cancelActiveSubscriptions(customerId: String): Int = 0
    }

    private class FakePlay : GooglePlayClient {
        val subscriptions = mutableMapOf<String, PlaySubscription>()
        val asked = mutableListOf<String>()
        override suspend fun subscription(purchaseToken: String): PlayLookup {
            asked += purchaseToken
            return subscriptions[purchaseToken]?.let { PlayLookup.Found(it) } ?: PlayLookup.NotFound
        }
        override suspend fun acknowledge(subscriptionId: String, purchaseToken: String): Boolean = true
        override suspend fun revokeWithProratedRefund(purchaseToken: String): Boolean = true
        override suspend fun cancelRenewals(purchaseToken: String): Boolean = true
    }

    private class FakeAppStore : AppStoreClient {
        val subscriptions = mutableMapOf<String, AppleSubscription>()
        val asked = mutableListOf<Pair<String, AppleEnvironment>>()
        override suspend fun subscription(originalTransactionId: String, environment: AppleEnvironment): AppleLookup {
            asked += originalTransactionId to environment
            return subscriptions[originalTransactionId]?.takeIf { it.transaction.environment == environment }
                ?.let { AppleLookup.Found(it) } ?: AppleLookup.NotFound
        }
    }

    private val stripeClient = FakeStripe()
    private val play = FakePlay()
    private val appStore = FakeAppStore()
    private val reviewers = mutableSetOf<String>()

    private fun appTest(block: suspend (HttpClient) -> Unit) = testApplication {
        application {
            module(
                store = store,
                stripe = StripeSupport(stripeClient, mapOf(ProductCatalog.BASIC to "price_basic"), "whsec", "tenshu://ok", "tenshu://no", "tenshu://back"),
                googlePlay = GooglePlaySupport(play, GooglePlayConfig.DEFAULT_PRODUCTS, rtdnToken = "rtdn"),
                appStore = AppStoreSupport(
                    client = appStore, signedData = AppleSignedData(emptyList()), bundleId = BUNDLE,
                    products = AppleIapConfig.DEFAULT_PRODUCTS, sandboxFor = { it.emailNormalised in reviewers },
                ),
                now = { nowMs },
            )
        }
        block(client)
    }

    /** A signed-in account holding Basic from [source] until [validUntil]. Returns (account id, session). */
    private fun holder(email: String, rail: Rail, source: EntitlementSource, validUntil: Long = FIXED_NOW + MONTH): Pair<String, String> {
        val account = store.createAccount(email, rail, FIXED_NOW)
        store.appendEntitlementHistory(
            EntitlementHistory(account.id, ProductCatalog.BASIC, FIXED_NOW - 1, validUntil, source, FIXED_NOW),
        )
        val token = "session-$email"
        store.createSession(SessionTokens.hash(token), account.id, FIXED_NOW, FIXED_NOW + 10 * MONTH)
        return account.id to token
    }

    private suspend fun HttpClient.periodResponse(token: String): HttpResponse =
        post("/commerce/account/billing/period") {
            contentType(ContentType.Application.Json)
            setBody("""{"sessionToken":"$token"}""")
        }

    private suspend fun HttpClient.period(token: String): BillingPeriodResponse =
        json.decodeFromString(periodResponse(token).also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText())

    @Test
    fun aStripePlan_saysWhenStripeBillsAgain_notWhenOurGrantEnds() = appTest { client ->
        val (id, session) = holder("s@example.com", Rail.Stripe, EntitlementSource.Stripe, FIXED_NOW + MONTH + RENEWAL_GRACE_MS)
        store.attachStripeCustomer(id, "cus_1")
        stripeClient.period = StripePeriod(FIXED_NOW + MONTH, renews = true)

        assertEquals(BillingPeriodResponse(BilledBy.Stripe, FIXED_NOW + MONTH, true, ProductCatalog.BASIC), client.period(session))
        assertEquals(listOf("cus_1"), stripeClient.asked)
    }

    @Test
    fun aCancelledStripePlan_ends() = appTest { client ->
        val (id, session) = holder("s@example.com", Rail.Stripe, EntitlementSource.Stripe)
        store.attachStripeCustomer(id, "cus_1")
        stripeClient.period = StripePeriod(FIXED_NOW + MONTH, renews = false)

        assertEquals(false, client.period(session).renews)
    }

    @Test
    fun stripeOutOfReach_fallsBackToTheGrantWithoutItsGrace_andDoesNotSayWhetherItRenews() = appTest { client ->
        val (id, session) = holder("s@example.com", Rail.Stripe, EntitlementSource.Stripe, FIXED_NOW + MONTH + RENEWAL_GRACE_MS)
        store.attachStripeCustomer(id, "cus_1")
        stripeClient.throws = true

        assertEquals(BillingPeriodResponse(BilledBy.Stripe, FIXED_NOW + MONTH, null, ProductCatalog.BASIC), client.period(session))
    }

    @Test
    fun aGooglePlan_renewsUntilItIsCancelled() = appTest { client ->
        val (id, session) = holder("g@example.com", Rail.IapGoogle, EntitlementSource.IapGoogle)
        store.setStoreRail(id, Rail.IapGoogle, "token-1")
        play.subscriptions["token-1"] = playSubscription("SUBSCRIPTION_STATE_ACTIVE", FIXED_NOW + 20 * DAY)
        assertEquals(BillingPeriodResponse(BilledBy.Google, FIXED_NOW + 20 * DAY, true, ProductCatalog.BASIC), client.period(session))

        nowMs += PERIOD_CACHE_MS
        play.subscriptions["token-1"] = playSubscription("SUBSCRIPTION_STATE_CANCELED", FIXED_NOW + 20 * DAY)
        assertEquals(BillingPeriodResponse(BilledBy.Google, FIXED_NOW + 20 * DAY, false, ProductCatalog.BASIC), client.period(session))
    }

    @Test
    fun anApplePlan_isAskedOfProduction_andSaysWhetherAppleRenews() = appTest { client ->
        val (id, session) = holder("a@example.com", Rail.IapApple, EntitlementSource.IapApple)
        store.setStoreRail(id, Rail.IapApple, "1000")
        appStore.subscriptions["1000"] = appleSubscription("1000", AppleEnvironment.Production, FIXED_NOW + 9 * DAY, autoRenews = false)

        assertEquals(BillingPeriodResponse(BilledBy.Apple, FIXED_NOW + 9 * DAY, false, ProductCatalog.BASIC), client.period(session))
        // The sandbox is not asked for an account whose sandbox purchases are not booked.
        assertEquals(listOf("1000" to AppleEnvironment.Production), appStore.asked)
    }

    @Test
    fun aReviewAccountsSandboxPlan_isFoundInTheSandbox() = appTest { client ->
        val (id, session) = holder("review@example.com", Rail.IapApple, EntitlementSource.IapApple)
        reviewers += "review@example.com"
        store.setStoreRail(id, Rail.IapApple, "2000")
        appStore.subscriptions["2000"] = appleSubscription("2000", AppleEnvironment.Sandbox, FIXED_NOW + DAY, autoRenews = true)

        assertEquals(BillingPeriodResponse(BilledBy.Apple, FIXED_NOW + DAY, true, ProductCatalog.BASIC), client.period(session))
    }

    @Test
    fun aStoreThatDoesNotKnowThePurchase_fallsBackToTheGrant() = appTest { client ->
        val (id, session) = holder("a@example.com", Rail.IapApple, EntitlementSource.IapApple)
        store.setStoreRail(id, Rail.IapApple, "1000")

        assertEquals(BillingPeriodResponse(BilledBy.Apple, FIXED_NOW + MONTH, null, ProductCatalog.BASIC), client.period(session))
    }

    @Test
    fun aTokenOfTheOtherStore_isNotAskedOfThisOne() = appTest { client ->
        // The plan in force is Google's, but the account has since moved to Apple: the one reference field holds
        // Apple's id, which must not be sent to Play as a purchase token.
        val (id, session) = holder("m@example.com", Rail.IapGoogle, EntitlementSource.IapGoogle)
        store.setStoreRail(id, Rail.IapApple, "1000")

        assertEquals(BillingPeriodResponse(BilledBy.Google, FIXED_NOW + MONTH, null, ProductCatalog.BASIC), client.period(session))
        assertEquals(emptyList(), play.asked)
    }

    @Test
    fun aCode_endsWhenItsTimeIsUp_andTheFreePlanHasNoEnd() = appTest { client ->
        val (_, code) = holder("c@example.com", Rail.Stripe, EntitlementSource.Redeem, FIXED_NOW + 90 * DAY)
        assertEquals(BillingPeriodResponse(BilledBy.Code, FIXED_NOW + 90 * DAY, false, ProductCatalog.BASIC), client.period(code))

        val (_, free) = holder("f@example.com", Rail.Stripe, EntitlementSource.Free)
        assertEquals(BillingPeriodResponse(BilledBy.Free, null, null, ProductCatalog.BASIC), client.period(free))
    }

    @Test
    fun anAnswerIsReused_forAShortWhile() = appTest { client ->
        val (id, session) = holder("s@example.com", Rail.Stripe, EntitlementSource.Stripe)
        store.attachStripeCustomer(id, "cus_1")
        stripeClient.period = StripePeriod(FIXED_NOW + MONTH, renews = true)

        repeat(5) { client.period(session) }
        assertEquals(1, stripeClient.asked.size)

        nowMs += PERIOD_CACHE_MS
        client.period(session)
        assertEquals(2, stripeClient.asked.size)
    }

    /** ⚠ The reuse alone bounds nothing: every request that arrives while the first lookup runs would start its own. */
    @Test
    fun requestsArrivingTogether_askTheRailOnce() = appTest { client ->
        val (id, session) = holder("s@example.com", Rail.Stripe, EntitlementSource.Stripe)
        store.attachStripeCustomer(id, "cus_1")
        stripeClient.period = StripePeriod(FIXED_NOW + MONTH, renews = true)
        val gate = CompletableDeferred<Unit>().also { stripeClient.gate = it }

        coroutineScope {
            val answers = List(20) { async { client.period(session) } }
            while (stripeClient.asked.isEmpty()) yield()
            repeat(200) { yield() }
            gate.complete(Unit)
            answers.awaitAll().forEach { assertEquals(true, it.renews) }
        }
        assertEquals(1, stripeClient.asked.size)
    }

    /** The rails' API limits are shared by every customer, and the purchase routes need them. */
    @Test
    fun anAccountsAsksAreCapped_andPastTheCapTheLastAnswerStands() = appTest { client ->
        val (id, session) = holder("s@example.com", Rail.Stripe, EntitlementSource.Stripe)
        store.attachStripeCustomer(id, "cus_1")
        stripeClient.period = StripePeriod(FIXED_NOW + 20 * DAY, renews = true)

        repeat(PERIOD_ASKS_PER_HOUR + 10) {
            assertEquals(FIXED_NOW + 20 * DAY, client.period(session).periodEnd)
            nowMs += PERIOD_CACHE_MS
        }
        assertEquals(PERIOD_ASKS_PER_HOUR, stripeClient.asked.size)
    }

    @Test
    fun aNewPlan_isNotAnsweredWithTheOldPlansDate() = appTest { client ->
        val (id, session) = holder("s@example.com", Rail.Stripe, EntitlementSource.Stripe)
        store.attachStripeCustomer(id, "cus_1")
        stripeClient.period = StripePeriod(FIXED_NOW + 5 * DAY, renews = false)
        assertEquals(FIXED_NOW + 5 * DAY, client.period(session).periodEnd)

        store.appendEntitlementHistory(
            EntitlementHistory(id, ProductCatalog.PREMIUM, FIXED_NOW, FIXED_NOW + MONTH, EntitlementSource.Stripe, FIXED_NOW),
        )
        stripeClient.period = StripePeriod(FIXED_NOW + MONTH, renews = true)
        assertEquals(
            BillingPeriodResponse(BilledBy.Stripe, FIXED_NOW + MONTH, true, ProductCatalog.PREMIUM),
            client.period(session),
        )
    }

    /** ⚠ In billing grace the date is when the plan is taken away if the charge keeps failing, not a billing day. */
    @Test
    fun inBillingGrace_neitherStoreIsSaidToRenew() = appTest { client ->
        val (apple, appleSession) = holder("a@example.com", Rail.IapApple, EntitlementSource.IapApple)
        store.setStoreRail(apple, Rail.IapApple, "1000")
        appStore.subscriptions["1000"] = appleSubscription(
            "1000", AppleEnvironment.Production, FIXED_NOW - DAY, autoRenews = true, status = AppleSubscription.GRACE, graceUntil = FIXED_NOW + 3 * DAY,
        )
        assertEquals(BillingPeriodResponse(BilledBy.Apple, FIXED_NOW + 3 * DAY, null, ProductCatalog.BASIC), client.period(appleSession))

        val (google, googleSession) = holder("g@example.com", Rail.IapGoogle, EntitlementSource.IapGoogle)
        store.setStoreRail(google, Rail.IapGoogle, "token-1")
        play.subscriptions["token-1"] = playSubscription("SUBSCRIPTION_STATE_IN_GRACE_PERIOD", FIXED_NOW + 2 * DAY)
        assertEquals(BillingPeriodResponse(BilledBy.Google, FIXED_NOW + 2 * DAY, null, ProductCatalog.BASIC), client.period(googleSession))
    }

    @Test
    fun aStoreSubscriptionThatGrantsNothingNow_fallsBackToTheGrant() = appTest { client ->
        val (apple, appleSession) = holder("a@example.com", Rail.IapApple, EntitlementSource.IapApple)
        store.setStoreRail(apple, Rail.IapApple, "1000")
        appStore.subscriptions["1000"] = appleSubscription("1000", AppleEnvironment.Production, FIXED_NOW + DAY, autoRenews = true, revokedMs = FIXED_NOW - 1)
        assertEquals(BillingPeriodResponse(BilledBy.Apple, FIXED_NOW + MONTH, null, ProductCatalog.BASIC), client.period(appleSession))

        val (google, googleSession) = holder("g@example.com", Rail.IapGoogle, EntitlementSource.IapGoogle)
        store.setStoreRail(google, Rail.IapGoogle, "token-1")
        play.subscriptions["token-1"] = playSubscription("SUBSCRIPTION_STATE_ON_HOLD", FIXED_NOW + 2 * DAY)
        assertEquals(BillingPeriodResponse(BilledBy.Google, FIXED_NOW + MONTH, null, ProductCatalog.BASIC), client.period(googleSession))
    }

    /** The one reference an account holds may by now name another subscription than the plan in force. */
    @Test
    fun aStoreSubscriptionForAnotherPlan_doesNotDateThisOne() = appTest { client ->
        val (apple, appleSession) = holder("a@example.com", Rail.IapApple, EntitlementSource.IapApple)
        store.setStoreRail(apple, Rail.IapApple, "1000")
        appStore.subscriptions["1000"] = appleSubscription("1000", AppleEnvironment.Production, FIXED_NOW + DAY, autoRenews = true, product = ProductCatalog.PREMIUM)
        assertEquals(BillingPeriodResponse(BilledBy.Apple, FIXED_NOW + MONTH, null, ProductCatalog.BASIC), client.period(appleSession))

        val (google, googleSession) = holder("g@example.com", Rail.IapGoogle, EntitlementSource.IapGoogle)
        store.setStoreRail(google, Rail.IapGoogle, "token-1")
        play.subscriptions["token-1"] = playSubscription("SUBSCRIPTION_STATE_ACTIVE", FIXED_NOW + 2 * DAY, productId = ProductCatalog.PREMIUM)
        assertEquals(BillingPeriodResponse(BilledBy.Google, FIXED_NOW + MONTH, null, ProductCatalog.BASIC), client.period(googleSession))
    }

    @Test
    fun anApplePlanOnAnAccountThatMovedToGoogle_isNotAskedOfApple() = appTest { client ->
        val (id, session) = holder("m@example.com", Rail.IapApple, EntitlementSource.IapApple)
        store.setStoreRail(id, Rail.IapGoogle, "token-1")

        assertEquals(BillingPeriodResponse(BilledBy.Apple, FIXED_NOW + MONTH, null, ProductCatalog.BASIC), client.period(session))
        assertEquals(emptyList(), appStore.asked)
    }

    @Test
    fun aPlanThatRenews_saysWhatTheNextPeriodCosts_onEveryRail() = appTest { client ->
        val (stripe, stripeSession) = holder("s@example.com", Rail.Stripe, EntitlementSource.Stripe)
        store.attachStripeCustomer(stripe, "cus_1")
        stripeClient.period = StripePeriod(FIXED_NOW + MONTH, renews = true, priceMicros = 2_990_000, currency = "EUR")
        client.period(stripeSession).let { assertEquals(2_990_000L to "EUR", it.renewalPriceMicros to it.renewalCurrency) }

        val (google, googleSession) = holder("g@example.com", Rail.IapGoogle, EntitlementSource.IapGoogle)
        store.setStoreRail(google, Rail.IapGoogle, "token-1")
        play.subscriptions["token-1"] = playSubscription("SUBSCRIPTION_STATE_ACTIVE", FIXED_NOW + 20 * DAY)
            .copy(recurringPriceMicros = 3_490_000, currency = "EUR")
        client.period(googleSession).let { assertEquals(3_490_000L to "EUR", it.renewalPriceMicros to it.renewalCurrency) }

        val (apple, appleSession) = holder("a@example.com", Rail.IapApple, EntitlementSource.IapApple)
        store.setStoreRail(apple, Rail.IapApple, "1000")
        appStore.subscriptions["1000"] = appleSubscription("1000", AppleEnvironment.Production, FIXED_NOW + 9 * DAY, autoRenews = true)
            .let { it.copy(renewal = it.renewal?.copy(renewalPriceMilli = 3_990, currency = "EUR")) }
        client.period(appleSession).let { assertEquals(3_990_000L to "EUR", it.renewalPriceMicros to it.renewalCurrency) }
    }

    /** A plan that ends has no next payment, and one whose charge is failing may not get one. */
    @Test
    fun aPlanThatEnds_orMayNotRenew_namesNoPrice() = appTest { client ->
        val (id, session) = holder("s@example.com", Rail.Stripe, EntitlementSource.Stripe)
        store.attachStripeCustomer(id, "cus_1")
        for (renews in listOf(false, null)) {
            stripeClient.period = StripePeriod(FIXED_NOW + MONTH, renews = renews, priceMicros = 2_990_000, currency = "EUR")
            val answer = client.period(session)
            assertEquals(renews, answer.renews)
            assertEquals(null, answer.renewalPriceMicros)
            assertEquals(null, answer.renewalCurrency)
            nowMs += PERIOD_CACHE_MS
        }
    }

    @Test
    fun aRailsDateInThePast_isNotGiven() = appTest { client ->
        val (id, session) = holder("s@example.com", Rail.Stripe, EntitlementSource.Stripe, FIXED_NOW + MONTH + RENEWAL_GRACE_MS)
        store.attachStripeCustomer(id, "cus_1")
        stripeClient.period = StripePeriod(FIXED_NOW - 1, renews = true)

        assertEquals(BillingPeriodResponse(BilledBy.Stripe, FIXED_NOW + MONTH, null, ProductCatalog.BASIC), client.period(session))
    }

    @Test
    fun withoutAValidSession_nothingIsSaid_andNoRailIsAsked() = appTest { client ->
        val (id, _) = holder("s@example.com", Rail.Stripe, EntitlementSource.Stripe)
        store.attachStripeCustomer(id, "cus_1")

        assertEquals(HttpStatusCode.Unauthorized, client.periodResponse("not-a-session").status)
        assertEquals(HttpStatusCode.BadRequest, client.periodResponse("").status)
        assertEquals(emptyList(), stripeClient.asked)
    }

    private fun playSubscription(state: String, expiry: Long, productId: String = ProductCatalog.BASIC) = PlaySubscription(
        state = state, productId = productId, expiryMs = expiry, obfuscatedAccountId = null, acknowledged = true,
    )

    private fun appleSubscription(
        id: String, environment: AppleEnvironment, expires: Long, autoRenews: Boolean,
        status: Int = AppleSubscription.ACTIVE, graceUntil: Long? = null, product: String = ProductCatalog.BASIC, revokedMs: Long? = null,
    ) = AppleSubscription(
        status = status,
        transaction = AppleTransaction(id, "$product.monthly", BUNDLE, environment, null, expires, revokedMs, AppleTransaction.SUBSCRIPTION_TYPE),
        renewal = AppleRenewal(autoRenews, graceUntil, null),
    )

    private companion object {
        const val FIXED_NOW = 1_700_000_000_000L
        const val DAY = 24 * 60 * 60 * 1_000L
        const val MONTH = 30 * DAY
        const val BUNDLE = "app.tenshu.control.ios"
    }
}
