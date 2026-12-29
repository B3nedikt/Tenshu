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
import org.tenshu.commerce.apple.AppStoreClient
import org.tenshu.commerce.apple.AppleEnvironment
import org.tenshu.commerce.apple.AppleLookup
import org.tenshu.commerce.apple.AppleRenewal
import org.tenshu.commerce.apple.AppleSignedData
import org.tenshu.commerce.apple.AppleSubscription
import org.tenshu.commerce.apple.AppleTestChain
import org.tenshu.commerce.apple.AppleTransaction
import org.tenshu.commerce.play.GooglePlayClient
import org.tenshu.commerce.play.PlayLookup
import org.tenshu.commerce.play.PlaySubscription
import org.tenshu.commerce.routing.APPLE_CHECKS_PER_HOUR
import org.tenshu.commerce.routing.AppStoreSupport
import org.tenshu.commerce.routing.BillingResponse
import org.tenshu.commerce.routing.GooglePlaySupport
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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Apple rail (`commerce-store-link-out.md` P4): verify, notifications, and what an Apple purchase does to a plan
 * on another rail (D6), given that Apple's money cannot be sent back.
 */
class AppStoreRoutingTest {

    private val store = InMemoryCommerceStore()
    private val chain = AppleTestChain()

    /** The App Store's own record: what a lookup answers, whatever a device or a notification carries. */
    private class FakeAppStore : AppStoreClient {
        val subscriptions = mutableMapOf<String, AppleSubscription>()
        var down = false
        val asked = mutableListOf<Pair<String, AppleEnvironment>>()

        override suspend fun subscription(originalTransactionId: String, environment: AppleEnvironment): AppleLookup {
            asked += originalTransactionId to environment
            if (down) return AppleLookup.Failed
            return subscriptions[originalTransactionId]?.takeIf { it.transaction.environment == environment }
                ?.let { AppleLookup.Found(it) } ?: AppleLookup.NotFound
        }
    }

    private class FakePlay : GooglePlayClient {
        val subscriptions = mutableMapOf<String, PlaySubscription>()
        val revoked = mutableListOf<String>()
        override suspend fun subscription(purchaseToken: String): PlayLookup =
            subscriptions[purchaseToken]?.let { PlayLookup.Found(it) } ?: PlayLookup.NotFound
        override suspend fun acknowledge(subscriptionId: String, purchaseToken: String): Boolean = true
        override suspend fun revokeWithProratedRefund(purchaseToken: String): Boolean {
            revoked += purchaseToken
            subscriptions.computeIfPresent(purchaseToken) { _, s -> s.copy(state = "SUBSCRIPTION_STATE_REVOKED") }
            return true
        }
        override suspend fun cancelRenewals(purchaseToken: String): Boolean = true
    }

    private class RecordingStripe : StripeClient {
        var billing: List<BillingSubscription> = emptyList()
        var down = false
        val railSwitches = mutableListOf<String>()
        override suspend fun createCheckoutSession(request: CheckoutSessionRequest): CheckoutSession? = null
        override suspend fun createPortalSession(customerId: String, returnUrl: String): String? = null
        override suspend fun billingSubscriptions(customerId: String): List<BillingSubscription>? = billing.takeUnless { down }
        override suspend fun refundsForCharge(paymentRef: String): List<ChargeRefund>? = emptyList()
        override suspend fun invoicePaymentEvidence(invoiceId: String): InvoicePaymentEvidence? = null
        override suspend fun cancelActiveSubscriptions(customerId: String): Int = 0
        override suspend fun refundUnusedAndCancel(customerId: String, nowMs: Long): Long {
            railSwitches += customerId
            billing = emptyList()
            return 150
        }
    }

    private val appStore = FakeAppStore()
    private val play = FakePlay()
    private val stripeClient = RecordingStripe()
    private val reviewers = mutableSetOf<String>()
    private val support = AppStoreSupport(
        client = appStore,
        signedData = AppleSignedData(listOf(chain.root)),
        bundleId = BUNDLE,
        products = AppleIapConfig.DEFAULT_PRODUCTS,
        sandboxFor = { it.emailNormalised in reviewers },
    )
    private val stripe = StripeSupport(
        client = stripeClient,
        priceIds = mapOf(ProductCatalog.BASIC to "price_basic", ProductCatalog.PREMIUM to "price_premium"),
        webhookSecret = "whsec_test",
        successUrl = "tenshu://ok",
        cancelUrl = "tenshu://no",
        portalReturnUrl = "tenshu://back",
    )

    private fun appTest(apple: AppStoreSupport? = support, block: suspend (HttpClient) -> Unit) = testApplication {
        application {
            module(
                store = store, stripe = stripe, appStore = apple, now = { FIXED_NOW },
                googlePlay = GooglePlaySupport(play, GooglePlayConfig.DEFAULT_PRODUCTS, rtdnToken = "rtdn-secret"),
            )
        }
        block(client)
    }

    /** A signed-in account bound to its own realm; returns (accountId, session token). */
    private fun signedIn(email: String, ownerId: String = "owner-$email"): Pair<String, String> {
        val account = store.createAccount(email, Rail.Free, FIXED_NOW)
        store.bindOwner(account.id, ownerId, FIXED_NOW)
        val token = "session-$email"
        store.createSession(SessionTokens.hash(token), account.id, FIXED_NOW, FIXED_NOW + DAY)
        return account.id to token
    }

    /** Put a subscription on the App Store's record and return the signed transaction a device would hand over. */
    private fun purchase(
        id: String,
        accountId: String?,
        plan: String = ProductCatalog.BASIC,
        expires: Long = FIXED_NOW + MONTH,
        status: Int = AppleSubscription.ACTIVE,
        environment: AppleEnvironment = AppleEnvironment.Production,
        revokedMs: Long? = null,
        graceUntil: Long? = null,
        autoRenews: Boolean = true,
    ): String {
        val productId = "$plan.monthly" // Apple's id for the plan, which commerce maps to ours
        appStore.subscriptions[id] = AppleSubscription(
            status = status,
            transaction = AppleTransaction(id, productId, BUNDLE, environment, accountId, expires, revokedMs, AppleTransaction.SUBSCRIPTION_TYPE),
            renewal = AppleRenewal(autoRenews, graceUntil, accountId),
        )
        return chain.transaction(id, productId, expires, accountId, environment.wire)
    }

    private suspend fun HttpClient.verify(session: String, signedTransaction: String): HttpResponse =
        post("/commerce/iap/apple/verify") {
            contentType(ContentType.Application.Json)
            setBody("""{"sessionToken":"$session","signedTransaction":"$signedTransaction"}""")
        }

    /** A notification about [signedTransaction], signed by [by]. Its type is never read, so none is modelled. */
    private suspend fun HttpClient.notify(signedTransaction: String?, by: AppleTestChain = chain, bundleId: String = BUNDLE): HttpResponse {
        val data = signedTransaction?.let { ""","data":{"bundleId":"$bundleId","environment":"Production","signedTransactionInfo":"$it"}""" }.orEmpty()
        val payload = by.sign("""{"notificationType":"DID_RENEW","notificationUUID":"u","signedDate":1000$data}""")
        return post("/commerce/iap/apple/notifications") {
            contentType(ContentType.Application.Json)
            setBody("""{"signedPayload":"$payload"}""")
        }
    }

    private suspend fun HttpClient.billing(session: String): BillingResponse =
        kotlinx.serialization.json.Json { ignoreUnknownKeys = true }.decodeFromString(
            post("/commerce/account/billing") {
                contentType(ContentType.Application.Json)
                setBody("""{"sessionToken":"$session","rail":"Apple"}""")
            }.bodyAsText(),
        )

    private fun current(accountId: String) = store.currentEntitlement(accountId, FIXED_NOW + 1)

    private fun appleGrants(accountId: String) =
        store.listEntitlementHistory(accountId).filter { it.source == EntitlementSource.IapApple && it.validUntil > FIXED_NOW }

    private fun grant(accountId: String, productId: String, source: EntitlementSource) = EntitlementHistory(
        accountId = accountId, productId = productId, validFrom = FIXED_NOW - 1, validUntil = FIXED_NOW + MONTH,
        source = source, issuedAt = FIXED_NOW,
    )

    // --- verify -------------------------------------------------------------------------------------------------

    @Test
    fun withoutTheRail_bothRoutesAnswer503_andAppleSellsNothing() {
        val (_, session) = signedIn("off@example.com")
        appTest(apple = null) { client ->
            assertEquals(HttpStatusCode.ServiceUnavailable, client.verify(session, "x").status)
            assertEquals(HttpStatusCode.ServiceUnavailable, client.notify(null).status)
            assertEquals(emptyList(), client.billing(session).offers)
        }
    }

    @Test
    fun verify_booksThePlan_andBillingThenNamesApple() {
        val (accountId, session) = signedIn("buy@example.com")
        val signed = purchase("1000", accountId)
        appTest { client ->
            assertEquals(listOf(ProductCatalog.BASIC, ProductCatalog.PREMIUM), client.billing(session).offers)
            val response = client.verify(session, signed)
            assertEquals(HttpStatusCode.OK, response.status)
            assertTrue(""""validUntil":${FIXED_NOW + MONTH}""" in response.bodyAsText())
            val billing = client.billing(session)
            assertEquals(BilledBy.Apple, billing.billedBy)
            assertEquals(listOf(ProductCatalog.PREMIUM), billing.offers)
        }
        assertEquals(ProductCatalog.BASIC to EntitlementSource.IapApple, current(accountId)?.let { it.productId to it.source })
        assertEquals(Rail.IapApple to "1000", store.findAccountById(accountId)?.let { it.rail to it.iapOriginalTxnId })
    }

    @Test
    fun verify_twice_booksThePeriodOnce() {
        val (accountId, session) = signedIn("twice@example.com")
        val signed = purchase("1000", accountId)
        appTest { client ->
            repeat(2) { assertEquals(HttpStatusCode.OK, client.verify(session, signed).status) }
        }
        assertEquals(1, appleGrants(accountId).size)
    }

    @Test
    fun verify_refusesWhatAppleDidNotSign_orSignedForAnotherApp() {
        val (accountId, session) = signedIn("forged@example.com")
        purchase("1000", accountId)
        val forged = AppleTestChain().transaction("1000", "${ProductCatalog.BASIC}.monthly", FIXED_NOW + MONTH, accountId)
        val otherApp = chain.transaction("1000", "${ProductCatalog.BASIC}.monthly", FIXED_NOW + MONTH, accountId, bundleId = "com.example.other")
        appTest { client ->
            assertEquals(HttpStatusCode.BadRequest, client.verify(session, forged).status)
            assertEquals(HttpStatusCode.BadRequest, client.verify(session, otherApp).status)
        }
        assertNull(current(accountId))
        assertTrue(appStore.asked.isEmpty(), "an unsigned request must not cost a call on Apple's limit")
    }

    @Test
    fun verify_refusesAnotherAccountsPurchase() {
        val (buyer, _) = signedIn("buyer@example.com")
        val (thief, thiefSession) = signedIn("thief@example.com")
        val signed = purchase("1000", buyer)
        appTest { client ->
            val response = client.verify(thiefSession, signed)
            assertEquals(HttpStatusCode.Forbidden, response.status)
            assertTrue("account_mismatch" in response.bodyAsText())
        }
        assertNull(current(thief))
    }

    @Test
    fun verify_aPurchaseThatNamesNobody_goesToWhoeverPresentsItFirst_andToNobodyElse() {
        val (first, firstSession) = signedIn("first@example.com")
        val (second, secondSession) = signedIn("second@example.com")
        val signed = purchase("1000", accountId = null)
        appTest { client ->
            assertEquals(HttpStatusCode.OK, client.verify(firstSession, signed).status)
            assertEquals(HttpStatusCode.Forbidden, client.verify(secondSession, signed).status)
        }
        assertEquals(EntitlementSource.IapApple, current(first)?.source)
        assertNull(current(second))
    }

    @Test
    fun verify_aSandboxPurchase_isBookedForAReviewAccountOnly() {
        val (anyone, anyoneSession) = signedIn("anyone@example.com")
        val (reviewer, reviewerSession) = signedIn("reviewer@example.com")
        reviewers += "reviewer@example.com"
        val free = purchase("2000", anyone, environment = AppleEnvironment.Sandbox)
        val review = purchase("2001", reviewer, environment = AppleEnvironment.Sandbox)
        appTest { client ->
            val refused = client.verify(anyoneSession, free)
            assertEquals(HttpStatusCode.Forbidden, refused.status)
            assertTrue("sandbox_not_accepted" in refused.bodyAsText())
            assertEquals(HttpStatusCode.OK, client.verify(reviewerSession, review).status)
            // Nor through a notification, which carries no session at all.
            assertEquals(HttpStatusCode.OK, client.notify(free).status)
        }
        assertNull(current(anyone))
        assertEquals(EntitlementSource.IapApple, current(reviewer)?.source)
        assertEquals(listOf("2001" to AppleEnvironment.Sandbox), appStore.asked.filter { it.first == "2001" }.distinct())
    }

    @Test
    fun verify_aTransactionRefundedSince_isNotActive_thoughItsSignatureStillHolds() {
        val (accountId, session) = signedIn("refunded@example.com")
        val signed = purchase("1000", accountId)
        purchase("1000", accountId, status = 5, revokedMs = FIXED_NOW - 1)
        appTest { client ->
            assertEquals(HttpStatusCode.Conflict, client.verify(session, signed).status)
        }
        assertNull(current(accountId))
    }

    @Test
    fun verify_whenAppleDoesNotAnswer_asksToBeTriedAgain() {
        val (accountId, session) = signedIn("down@example.com")
        val signed = purchase("1000", accountId)
        appStore.down = true
        appTest { client ->
            assertEquals(HttpStatusCode.BadGateway, client.verify(session, signed).status)
        }
        assertNull(current(accountId))
    }

    @Test
    fun verify_pastTheHourlyBudget_asksToBeTriedAgain_never4xx() {
        val (accountId, session) = signedIn("busy@example.com")
        val signed = purchase("1000", accountId)
        appTest { client ->
            repeat(APPLE_CHECKS_PER_HOUR) { assertEquals(HttpStatusCode.OK, client.verify(session, signed).status) }
            assertEquals(HttpStatusCode.ServiceUnavailable, client.verify(session, signed).status)
        }
    }

    @Test
    fun verify_aClosedAccount_isRefused() {
        val (accountId, session) = signedIn("closed@example.com")
        val signed = purchase("1000", accountId)
        store.closeAccount(accountId, FIXED_NOW)
        appTest { client ->
            assertTrue(client.verify(session, signed).status in setOf(HttpStatusCode.Forbidden, HttpStatusCode.Unauthorized))
        }
        assertTrue(appleGrants(accountId).isEmpty())
    }

    @Test
    fun verify_inBillingGrace_keepsThePlanUntilTheGraceEnds() {
        val (accountId, session) = signedIn("grace@example.com")
        val signed = purchase("1000", accountId, expires = FIXED_NOW - DAY, status = AppleSubscription.GRACE, graceUntil = FIXED_NOW + 3 * DAY)
        appTest { client ->
            assertEquals(HttpStatusCode.OK, client.verify(session, signed).status)
        }
        assertEquals(FIXED_NOW + 3 * DAY, current(accountId)?.validUntil)
    }

    // --- the plan it replaces (D6) ------------------------------------------------------------------------------

    @Test
    fun anUpgradeOverStripe_refundsAndCancelsStripe() {
        val (accountId, session) = signedIn("switch@example.com")
        store.attachStripeCustomer(accountId, "cus_s")
        store.appendEntitlementHistory(grant(accountId, ProductCatalog.BASIC, EntitlementSource.Stripe))
        stripeClient.billing = listOf(BillingSubscription("sub_1", listOf("price_basic")))
        val signed = purchase("1000", accountId, ProductCatalog.PREMIUM)
        appTest { client ->
            assertEquals(HttpStatusCode.OK, client.verify(session, signed).status)
        }
        assertEquals(listOf("cus_s"), stripeClient.railSwitches)
        assertEquals(ProductCatalog.PREMIUM to EntitlementSource.IapApple, current(accountId)?.let { it.productId to it.source })
        assertTrue(store.listEntitlementHistory(accountId).none { it.source == EntitlementSource.Stripe && it.validUntil > FIXED_NOW })
    }

    @Test
    fun whenStripeCannotBeStopped_thePlanIsBooked_andTheAppIsAskedToComeBack() {
        val (accountId, session) = signedIn("stuck@example.com")
        store.attachStripeCustomer(accountId, "cus_s")
        store.appendEntitlementHistory(grant(accountId, ProductCatalog.BASIC, EntitlementSource.Stripe))
        stripeClient.down = true
        val signed = purchase("1000", accountId, ProductCatalog.PREMIUM)
        appTest { client ->
            assertEquals(HttpStatusCode.BadGateway, client.verify(session, signed).status)
            stripeClient.down = false
            stripeClient.billing = listOf(BillingSubscription("sub_1", listOf("price_basic")))
            assertEquals(HttpStatusCode.OK, client.verify(session, signed).status)
        }
        assertEquals(listOf("cus_s"), stripeClient.railSwitches)
        assertEquals(1, appleGrants(accountId).size)
    }

    @Test
    fun aPaidPlanBelowTheStripeOne_isBookedBesideIt_andStripeIsLeftAlone() {
        val (accountId, session) = signedIn("below@example.com")
        store.attachStripeCustomer(accountId, "cus_p")
        store.appendEntitlementHistory(grant(accountId, ProductCatalog.PREMIUM, EntitlementSource.Stripe))
        stripeClient.billing = listOf(BillingSubscription("sub_1", listOf("price_premium")))
        val signed = purchase("1000", accountId, ProductCatalog.BASIC)
        appTest { client ->
            assertEquals(emptyList(), client.billing(session).offers.filter { it == ProductCatalog.BASIC }, "the app offers no such purchase")
            assertEquals(HttpStatusCode.OK, client.verify(session, signed).status, "Apple has the money: withholding the plan helps nobody")
        }
        assertEquals(emptyList(), stripeClient.railSwitches)
        assertEquals(ProductCatalog.PREMIUM to EntitlementSource.Stripe, current(accountId)?.let { it.productId to it.source })
        assertEquals(1, appleGrants(accountId).size)
    }

    @Test
    fun anUpgradeOverGoogle_revokesGoogleWithItsRefund_andTakesOverTheReference() {
        val (accountId, session) = signedIn("google@example.com")
        store.appendEntitlementHistory(grant(accountId, ProductCatalog.BASIC, EntitlementSource.IapGoogle))
        store.setStoreRail(accountId, Rail.IapGoogle, "tok-g")
        play.subscriptions["tok-g"] = PlaySubscription(
            state = "SUBSCRIPTION_STATE_ACTIVE", productId = ProductCatalog.BASIC, expiryMs = FIXED_NOW + MONTH,
            obfuscatedAccountId = accountId, acknowledged = true,
        )
        val signed = purchase("1000", accountId, ProductCatalog.PREMIUM)
        appTest { client ->
            assertEquals(HttpStatusCode.OK, client.verify(session, signed).status)
        }
        assertEquals(listOf("tok-g"), play.revoked)
        assertEquals(Rail.IapApple to "1000", store.findAccountById(accountId)?.let { it.rail to it.iapOriginalTxnId })
        assertEquals(EntitlementSource.IapApple, current(accountId)?.source)
    }

    @Test
    fun aPaidPlanBelowTheGoogleOne_leavesGoogleItsToken_soAClosureStillFindsIt() {
        val (accountId, session) = signedIn("keeps@example.com")
        store.appendEntitlementHistory(grant(accountId, ProductCatalog.PREMIUM, EntitlementSource.IapGoogle))
        store.setStoreRail(accountId, Rail.IapGoogle, "tok-g")
        val signed = purchase("1000", accountId, ProductCatalog.BASIC)
        appTest { client ->
            assertEquals(HttpStatusCode.OK, client.verify(session, signed).status)
        }
        assertEquals(emptyList(), play.revoked)
        assertEquals(Rail.IapGoogle to "tok-g", store.findAccountById(accountId)?.let { it.rail to it.iapOriginalTxnId })
        assertEquals(1, appleGrants(accountId).size)
    }

    @Test
    fun aPurchaseThatNamesAnotherAccount_takesTheSubscriptionFromItsPreviousHolder() {
        val (old, oldSession) = signedIn("old@example.com")
        val (new, newSession) = signedIn("new@example.com")
        appTest { client ->
            assertEquals(HttpStatusCode.OK, client.verify(oldSession, purchase("1000", old)).status)
            // The same Apple ID upgrades while signed in to another account of ours.
            assertEquals(HttpStatusCode.OK, client.verify(newSession, purchase("1000", new, ProductCatalog.PREMIUM)).status)
        }
        assertTrue(appleGrants(old).isEmpty())
        assertEquals(ProductCatalog.PREMIUM, current(new)?.productId)
    }

    // --- notifications ------------------------------------------------------------------------------------------

    @Test
    fun aNotificationNobodySigned_isRefused_andChangesNothing() {
        val (accountId, _) = signedIn("unsigned@example.com")
        val signed = purchase("1000", accountId)
        appTest { client ->
            assertEquals(HttpStatusCode.Unauthorized, client.notify(signed, by = AppleTestChain()).status)
            assertEquals(
                HttpStatusCode.Unauthorized,
                client.post("/commerce/iap/apple/notifications") { setBody("""{"signedPayload":"a.b.c"}""") }.status,
            )
        }
        assertNull(current(accountId))
    }

    @Test
    fun aTestNotification_orOneForAnotherApp_isAcknowledgedAndIgnored() {
        val (accountId, _) = signedIn("test@example.com")
        val signed = purchase("1000", accountId)
        appTest { client ->
            assertEquals(HttpStatusCode.OK, client.notify(null).status)
            assertEquals(HttpStatusCode.OK, client.notify(signed, bundleId = "com.example.other").status)
        }
        assertNull(current(accountId))
    }

    @Test
    fun aRenewal_extendsThePlan_andAPurchaseTheAppNeverHandedOver_isBookedToo() {
        val (accountId, _) = signedIn("renew@example.com")
        appTest { client ->
            assertEquals(HttpStatusCode.OK, client.notify(purchase("1000", accountId)).status)
            assertEquals(FIXED_NOW + MONTH, current(accountId)?.validUntil)
            assertEquals(HttpStatusCode.OK, client.notify(purchase("1000", accountId, expires = FIXED_NOW + 2 * MONTH)).status)
        }
        assertEquals(FIXED_NOW + 2 * MONTH, current(accountId)?.validUntil)
        assertEquals("1000", store.findAccountById(accountId)?.iapOriginalTxnId)
    }

    @Test
    fun whatAppleSaysNow_decides_notWhatTheNotificationCarries() {
        val (accountId, session) = signedIn("stale@example.com")
        val active = purchase("1000", accountId)
        appTest { client ->
            assertEquals(HttpStatusCode.OK, client.verify(session, active).status)
            // Refunded since. An old notification that still shows the paid transaction arrives late.
            purchase("1000", accountId, status = 5, revokedMs = FIXED_NOW - 1)
            assertEquals(HttpStatusCode.OK, client.notify(active).status)
        }
        assertNull(current(accountId))
    }

    @Test
    fun anExpiry_endsThePlan_butALapseOfAnotherAppleIdsSubscription_doesNot() {
        val (accountId, session) = signedIn("expire@example.com")
        appTest { client ->
            assertEquals(HttpStatusCode.OK, client.verify(session, purchase("1000", accountId)).status)
            // A second Apple ID that named the same account, long expired.
            assertEquals(HttpStatusCode.OK, client.notify(purchase("9999", accountId, expires = FIXED_NOW - DAY, status = 2)).status)
            assertEquals(1, appleGrants(accountId).size)
            assertEquals(HttpStatusCode.OK, client.notify(purchase("1000", accountId, expires = FIXED_NOW - 1, status = 2)).status)
        }
        assertNull(current(accountId))
    }

    @Test
    fun whenAppleDoesNotAnswer_theNotificationIsNotAcknowledged_soAppleSendsItAgain() {
        val (accountId, _) = signedIn("retry@example.com")
        val signed = purchase("1000", accountId)
        appStore.down = true
        appTest { client ->
            assertEquals(HttpStatusCode.ServiceUnavailable, client.notify(signed).status)
        }
    }

    @Test
    fun aRenewalOfAClosedAccount_grantsNothing() {
        val (accountId, _) = signedIn("gone@example.com")
        val signed = purchase("1000", accountId)
        store.closeAccount(accountId, FIXED_NOW)
        appTest { client ->
            val response = client.notify(signed)
            assertEquals(HttpStatusCode.OK, response.status)
            assertTrue("closed" in response.bodyAsText())
        }
        assertTrue(appleGrants(accountId).isEmpty())
    }

    private companion object {
        const val BUNDLE = "app.tenshu.control.ios"
        const val FIXED_NOW = 1_700_000_000_000L
        const val DAY = 24L * 60 * 60 * 1000
        const val MONTH = 30 * DAY
    }
}
