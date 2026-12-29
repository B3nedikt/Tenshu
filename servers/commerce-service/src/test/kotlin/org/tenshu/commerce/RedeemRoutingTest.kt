package org.tenshu.commerce

import io.ktor.client.HttpClient
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import org.tenshu.commerce.routing.MintedEntitlement
import org.tenshu.commerce.store.CommerceStore
import org.tenshu.commerce.store.InMemoryCommerceStore
import org.tenshu.commerce.store.EntitlementHistory
import org.tenshu.commerce.store.EntitlementSource
import org.tenshu.commerce.store.Rail
import org.tenshu.commerce.SessionTokens
import org.tenshu.commerce.store.RedemptionCode
import org.tenshu.core.common.security.BouncyCastleEd25519Backend
import org.tenshu.identity.EntitlementSignature
import java.util.Base64
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * HTTP coverage for `POST /commerce/entitlement/redeem` (§2.3): a valid seeded code mints a record
 * that verifies under the pinned commerce key; an exhausted or expired code → 403; the path is
 * identity-light (no email, no session).
 */
class RedeemRoutingTest {

    private val ed = BouncyCastleEd25519Backend()
    private val json = Json { ignoreUnknownKeys = true }
    private val store = InMemoryCommerceStore()
    private val config = CommerceConfig.fromEnv { null }

    private fun appTest(
        redeemFailedPerIpPerHour: Int = CommerceConfig.DEFAULT_REDEEM_FAILED_PER_IP_PER_HOUR,
        served: CommerceStore = store,
        block: suspend (HttpClient) -> Unit,
    ) = testApplication {
        application {
            module(
                minter = EntitlementMinter(config, IssuerKeypair(config.issuerSeed, ed)),
                store = served,
                now = { FIXED_NOW },
                redeemFailedPerIpPerHour = redeemFailedPerIpPerHour,
            )
        }
        block(client)
    }

    private suspend fun HttpClient.redeem(code: String, ownerId: String, sessionToken: String? = null) =
        post("/commerce/entitlement/redeem") {
            contentType(ContentType.Application.Json)
            val session = sessionToken?.let { ""","sessionToken":"$it"""" } ?: ""
            setBody("""{"code":"$code","ownerId":"$ownerId"$session}""")
        }

    @Test
    fun validCode_mintsVerifiableEntitlement() = appTest { client ->
        store.putRedemptionCode(RedemptionCode(OtpCodes.hash("FOUNDER-1"), ProductCatalog.PREMIUM, maxUses = 1, usedCount = 0))

        val response = client.redeem("FOUNDER-1", ownerId = "owner-1")
        assertEquals(HttpStatusCode.OK, response.status)

        val minted = json.decodeFromString<MintedEntitlement>(response.bodyAsText())
        assertEquals("owner-1", minted.ownerId)
        assertEquals(ProductCatalog.PREMIUM, minted.productId)
        val signed = EntitlementSignature.SignedEntitlement(
            ownerId = minted.ownerId,
            publisherId = minted.publisherId,
            productId = minted.productId,
            validFrom = minted.validFrom,
            validUntil = minted.validUntil,
            signature = Base64.getDecoder().decode(minted.publisherSignature),
        )
        val publicKeys = EntitlementSignature.publicKeysFor(minted.publisherId)
        assertTrue(publicKeys.isNotEmpty())
        assertTrue(publicKeys.any { ed.verify(it, signed.message(), signed.signature) })
    }

    @Test
    fun unknownCode_isForbidden() = appTest { client ->
        val response = client.redeem("NOPE", ownerId = "owner-1")
        assertEquals(HttpStatusCode.Forbidden, response.status)
        assertTrue("publisherSignature" !in response.bodyAsText())
    }

    @Test
    fun wrongCodesSpendTheClientsBudget_thenEvenARealCodeIsRefusedUntilTheWindowRolls() = appTest(redeemFailedPerIpPerHour = 3) { client ->
        store.putRedemptionCode(RedemptionCode(OtpCodes.hash("REAL-CODE"), ProductCatalog.PREMIUM, maxUses = 1, usedCount = 0))

        repeat(3) { assertEquals(HttpStatusCode.Forbidden, client.redeem("GUESS-$it", "owner-1").status) }

        assertEquals(HttpStatusCode.TooManyRequests, client.redeem("GUESS-4", "owner-1").status)
        assertEquals(HttpStatusCode.TooManyRequests, client.redeem("REAL-CODE", "owner-1").status, "no lookup past the budget")
        assertEquals(0, store.getRedemptionCode(OtpCodes.hash("REAL-CODE"))?.usedCount, "nothing spent while refused")
    }

    /**
     * ⚠⚠ The budget is charged atomically before the lookup. Checked first and charged after, every
     * one of a burst of parallel guesses passed the check before any was charged.
     */
    @Test
    fun parallelGuessesCannotOutrunTheBudget() {
        val guessers = 6
        val inner = InMemoryCommerceStore()
        val lookups = AtomicInteger()
        val allArrived = java.util.concurrent.CountDownLatch(guessers)
        // Holds each lookup until every guesser could have reached it (or a second has passed), so a
        // check-then-charge route lets all of them through before any is charged.
        val slow = object : CommerceStore by inner {
            override fun getRedemptionCode(codeHash: String): RedemptionCode? {
                lookups.incrementAndGet()
                allArrived.countDown()
                allArrived.await(1, java.util.concurrent.TimeUnit.SECONDS)
                return inner.getRedemptionCode(codeHash)
            }
        }
        testApplication {
            application {
                module(
                    minter = EntitlementMinter(config, IssuerKeypair(config.issuerSeed, ed)),
                    store = slow,
                    now = { FIXED_NOW },
                    redeemFailedPerIpPerHour = 2,
                )
            }
            val c = client
            val statuses = coroutineScope {
                (0 until guessers).map { i -> async(Dispatchers.IO) { c.redeem("GUESS-$i", "owner-1").status } }.awaitAll()
            }
            assertEquals(2, lookups.get(), "only the budget's worth of guesses may reach the code table")
            assertEquals(guessers - 2, statuses.count { it == HttpStatusCode.TooManyRequests })
        }
    }

    @Test
    fun aRealCodeIsNeverCharged() = appTest(redeemFailedPerIpPerHour = 1) { client ->
        store.putRedemptionCode(RedemptionCode(OtpCodes.hash("MULTI-USE"), ProductCatalog.PREMIUM, maxUses = 5, usedCount = 0))

        repeat(3) { assertEquals(HttpStatusCode.OK, client.redeem("MULTI-USE", "owner-$it").status) }
    }

    @Test
    fun exhaustedCode_isForbidden() = appTest { client ->
        store.putRedemptionCode(RedemptionCode(OtpCodes.hash("ONCE"), ProductCatalog.BASIC, maxUses = 1, usedCount = 0))
        assertEquals(HttpStatusCode.OK, client.redeem("ONCE", "owner-1").status)
        // Second redemption exceeds max_uses.
        assertEquals(HttpStatusCode.Forbidden, client.redeem("ONCE", "owner-2").status)
    }

    @Test
    fun expiredCode_isForbidden() = appTest { client ->
        store.putRedemptionCode(
            RedemptionCode(OtpCodes.hash("OLD"), ProductCatalog.BASIC, maxUses = 5, usedCount = 0, expiresAt = FIXED_NOW - 1),
        )
        assertEquals(HttpStatusCode.Forbidden, client.redeem("OLD", "owner-1").status)
    }

    /**
     * A store whose every [getRedemptionCode] waits until [parties] callers have all read the row,
     * so each of them holds the same "unused" snapshot before any of them spends. That is the
     * interleaving a check-then-increment loses to, made certain instead of left to the scheduler.
     */
    private class AllReadBeforeAnySpends(
        private val inner: InMemoryCommerceStore,
        parties: Int,
    ) : CommerceStore by inner {
        private val allHaveRead = CyclicBarrier(parties)

        /** How many readers were released together. Fewer than [parties] means there was no race. */
        val releasedTogether = AtomicInteger()

        override fun getRedemptionCode(codeHash: String): RedemptionCode? {
            val snapshot = inner.getRedemptionCode(codeHash)
            runCatching { allHaveRead.await(10, TimeUnit.SECONDS) }.onSuccess { releasedTogether.incrementAndGet() }
            return snapshot
        }
    }

    /**
     * ⚠⚠ Single use means single use under concurrency (threat model T-CB-18). The route read the
     * code, checked it, and only then counted the use, so parallel requests all passed the check
     * on the same unused row and each walked away with a signed record for its own `ownerId`.
     */
    @Test
    fun aSingleUseCode_redeemedInParallel_mintsExactlyOnce() {
        val inner = InMemoryCommerceStore()
        val racing = AllReadBeforeAnySpends(inner, RACERS)
        inner.putRedemptionCode(RedemptionCode(OtpCodes.hash("RACE-1"), ProductCatalog.PREMIUM, maxUses = 1, usedCount = 0))

        testApplication {
            application {
                module(
                    minter = EntitlementMinter(config, IssuerKeypair(config.issuerSeed, ed)),
                    store = racing,
                    now = { FIXED_NOW },
                )
            }
            val racers = client
            val responses = coroutineScope {
                (0 until RACERS).map { racer ->
                    async(Dispatchers.IO) { racers.redeem("RACE-1", ownerId = "owner-$racer") }
                }.awaitAll()
            }

            assertEquals(RACERS, racing.releasedTogether.get(), "every request must have read before any spent")
            assertEquals(1, responses.count { it.status == HttpStatusCode.OK }, "one use, one signed record")
            assertEquals(RACERS - 1, responses.count { it.status == HttpStatusCode.Forbidden })
            assertEquals(
                1,
                responses.count { "publisherSignature" in it.bodyAsText() },
                "a refused racer must carry no signature",
            )
            assertEquals(1, inner.getRedemptionCode(OtpCodes.hash("RACE-1"))?.usedCount)
        }
    }

    /** The same race on a code with uses to spare: exactly `maxUses` win, never one more. */
    @Test
    fun aCodeWithSeveralUses_isNeverOverspentInParallel() {
        val inner = InMemoryCommerceStore()
        val racing = AllReadBeforeAnySpends(inner, RACERS)
        inner.putRedemptionCode(RedemptionCode(OtpCodes.hash("RACE-3"), ProductCatalog.BASIC, maxUses = 3, usedCount = 0))

        testApplication {
            application {
                module(
                    minter = EntitlementMinter(config, IssuerKeypair(config.issuerSeed, ed)),
                    store = racing,
                    now = { FIXED_NOW },
                )
            }
            val racers = client
            val statuses = coroutineScope {
                (0 until RACERS).map { racer ->
                    async(Dispatchers.IO) { racers.redeem("RACE-3", ownerId = "owner-$racer").status }
                }.awaitAll()
            }

            assertEquals(RACERS, racing.releasedTogether.get())
            assertEquals(3, statuses.count { it == HttpStatusCode.OK })
            assertEquals(3, inner.getRedemptionCode(OtpCodes.hash("RACE-3"))?.usedCount)
        }
    }

    private companion object {
        const val FIXED_NOW = 1_000_000L

        /** Parallel redeemers of one code. Small enough to be released together on any test host. */
        const val RACERS = 8
    }

    /**
     * ⚠⚠ The binding this route was missing. `EntitlementSource.Redeem` has existed unused since
     * the ledger was written, and without a row there the redeemed tier is invisible to the money
     * path: `/token` mints from the ACCOUNT's entitlement, the relay treats that token as final,
     * and the user is shown — and metered at — their old tier while holding a valid signed record.
     * Observed live 2026-08-08: a Premium redemption that left the device on 5 GiB.
     *
     * ⚠ `currentEntitlement` picks the highest-quota valid row, so Premium simply outranks the Free
     * row a signup leaves behind — there is no precedence rule to invent here, and the tier falls
     * back on its own when the redemption's window ends.
     */
    @Test
    fun withASession_bindsTheTierToTheAccountLedger() = appTest { client ->
        val account = store.createAccount(
            emailNormalised = "redeemer@example.com",
            createdAt = FIXED_NOW,
            rail = Rail.Free,
        )
        val session = "session-token-under-test"
        store.createSession(
            tokenHash = SessionTokens.hash(session),
            accountId = account.id,
            createdAt = FIXED_NOW,
            expiresAt = FIXED_NOW + 1_000_000,
        )
        store.appendEntitlementHistory(
            EntitlementHistory(
                accountId = account.id,
                productId = ProductCatalog.FREE,
                validFrom = FIXED_NOW,
                validUntil = FIXED_NOW + 1_000_000,
                source = EntitlementSource.Free,
                issuedAt = FIXED_NOW,
            ),
        )
        store.putRedemptionCode(
            RedemptionCode(OtpCodes.hash("PREMIUM-1"), ProductCatalog.PREMIUM, maxUses = 1, usedCount = 0),
        )

        val response = client.redeem("PREMIUM-1", ownerId = "owner-1", sessionToken = session)
        assertEquals(HttpStatusCode.OK, response.status)

        val current = store.currentEntitlement(account.id, FIXED_NOW)
        assertEquals(
            ProductCatalog.PREMIUM,
            current?.productId,
            "the account's own tier must reflect the redemption, or /token keeps reporting the old one",
        )
        assertEquals(EntitlementSource.Redeem, current?.source)
    }

    /** Absent session = the historical identity-light path: a code with no account, still honoured. */
    @Test
    fun withoutASession_staysIdentityLight() = appTest { client ->
        store.putRedemptionCode(
            RedemptionCode(OtpCodes.hash("ANON-1"), ProductCatalog.PREMIUM, maxUses = 1, usedCount = 0),
        )

        val response = client.redeem("ANON-1", ownerId = "owner-anon")

        assertEquals(HttpStatusCode.OK, response.status)
        val minted = json.decodeFromString<MintedEntitlement>(response.bodyAsText())
        assertEquals(ProductCatalog.PREMIUM, minted.productId)
    }

    /**
     * ⚠⚠ Ordering rule: a supplied-but-invalid session must NOT spend the code. Otherwise the caller
     * gets a record the account ledger never learns about and the redemption is gone — precisely the
     * failure this binding exists to prevent, reachable by presenting a stale session.
     */
    @Test
    fun anInvalidSession_isRefusedAndDoesNotConsumeTheCode() = appTest { client ->
        store.putRedemptionCode(
            RedemptionCode(OtpCodes.hash("GUARD-1"), ProductCatalog.PREMIUM, maxUses = 1, usedCount = 0),
        )

        val response = client.redeem("GUARD-1", ownerId = "owner-x", sessionToken = "not-a-real-session")

        assertEquals(HttpStatusCode.Unauthorized, response.status)
        assertEquals(
            0,
            store.getRedemptionCode(OtpCodes.hash("GUARD-1"))?.usedCount,
            "the code must survive a refused redeem",
        )
    }

    private fun sessionOf(email: String, entitled: Boolean): Pair<String, String> {
        val account = store.createAccount(emailNormalised = email, createdAt = FIXED_NOW, rail = Rail.Free)
        val session = "session-of-$email"
        store.createSession(SessionTokens.hash(session), account.id, createdAt = FIXED_NOW, expiresAt = FIXED_NOW + 1_000)
        store.bindOwner(account.id, "owner-of-$email", FIXED_NOW)
        if (entitled) {
            store.appendEntitlementHistory(
                EntitlementHistory(
                    accountId = account.id, productId = ProductCatalog.FREE, validFrom = FIXED_NOW,
                    validUntil = FIXED_NOW + 1_000_000, source = EntitlementSource.Free, issuedAt = FIXED_NOW,
                ),
            )
        }
        return account.id to session
    }

    @Test
    fun redeemingRenewsTheSignIn_ofAnAccountWithAPlan() = appTest { client ->
        for (entitled in listOf(true, false)) {
            store.putRedemptionCode(RedemptionCode(OtpCodes.hash("CODE-$entitled"), ProductCatalog.BASIC, maxUses = 1, usedCount = 0))
            val (accountId, session) = sessionOf("$entitled@example.com", entitled)

            assertEquals(HttpStatusCode.OK, client.redeem("CODE-$entitled", "owner-of-$entitled@example.com", session).status)

            val expiresAt = store.getSession(SessionTokens.hash(session))!!.expiresAt
            assertEquals(entitled, expiresAt > FIXED_NOW + 1_000, "entitled=$entitled")
            assertEquals(ProductCatalog.BASIC, store.currentEntitlement(accountId, FIXED_NOW)?.productId, "bound either way")
        }
    }

    /** Signed out between the check and the spend: the code must not be spent for nobody. */
    @Test
    fun aSessionThatGoesDuringTheRedeem_doesNotConsumeTheCode() {
        val racing = object : CommerceStore by store {
            private var reads = 0
            override fun getSession(tokenHash: String) = if (reads++ == 0) store.getSession(tokenHash) else null
        }
        appTest(served = racing) { client ->
            store.putRedemptionCode(RedemptionCode(OtpCodes.hash("RACE-1"), ProductCatalog.BASIC, maxUses = 1, usedCount = 0))
            val (_, session) = sessionOf("race@example.com", entitled = false)

            assertEquals(HttpStatusCode.Unauthorized, client.redeem("RACE-1", "owner-r", session).status)
            assertEquals(0, store.getRedemptionCode(OtpCodes.hash("RACE-1"))?.usedCount)
        }
    }
}
