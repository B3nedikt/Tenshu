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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.tenshu.commerce.store.EntitlementHistory
import org.tenshu.commerce.store.EntitlementSource
import org.tenshu.commerce.store.InMemoryCommerceStore
import org.tenshu.commerce.store.Rail
import org.tenshu.commerce.store.RealmAllowanceResult
import org.tenshu.core.common.entitlement.RealmAllowanceProof
import org.tenshu.core.common.entitlement.StorageTiers
import org.tenshu.core.common.security.BouncyCastleEd25519Backend
import org.tenshu.core.common.security.ownerIdForMasterPublicKey
import org.tenshu.identity.EntitlementSignature
import java.util.Base64
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** `POST /commerce/entitlement/realm` and the one-pool rule (`commerce-billing-plane.md` §10). */
class RealmEntitlementRoutingTest {

    private val ed = BouncyCastleEd25519Backend()
    private val json = Json { ignoreUnknownKeys = true }
    private val store = InMemoryCommerceStore()
    private val sender = RecordingEmailSender()
    private val config = CommerceConfig.fromEnv { null }
    private val gib = 1024L * 1024 * 1024

    private class Realm(val seed: ByteArray, val publicKey: ByteArray, val id: String)

    private fun newRealm(): Realm {
        val seed = Random.nextBytes(32)
        val publicKey = ed.derivePublicKey(seed)
        return Realm(seed, publicKey, ownerIdForMasterPublicKey(publicKey))
    }

    private fun appTest(block: suspend (HttpClient) -> Unit) = testApplication {
        application {
            module(
                minter = EntitlementMinter(config, IssuerKeypair(config.issuerSeed, ed)),
                tokenMinter = EntitlementTokenMinter(config, IssuerKeypair(config.issuerSeed, ed)),
                store = store,
                emailSender = sender,
            )
        }
        block(client)
    }

    private suspend fun HttpClient.requestAllowance(
        session: String,
        realm: Realm,
        bytes: Long,
        signingSession: String = session,
        signingSeed: ByteArray = realm.seed,
        issuedAtMs: Long = System.currentTimeMillis(),
        realmId: String = realm.id,
        publicKey: ByteArray = realm.publicKey,
    ): HttpResponse {
        val signature = ed.sign(signingSeed, RealmAllowanceProof.message(realmId, signingSession, bytes, issuedAtMs))
        val encoder = Base64.getEncoder()
        return post("/commerce/entitlement/realm") {
            contentType(ContentType.Application.Json)
            setBody(
                """{"sessionToken":"$session","realmId":"$realmId",""" +
                    """"masterPublicKey":"${encoder.encodeToString(publicKey)}",""" +
                    """"signature":"${encoder.encodeToString(signature)}",""" +
                    """"requestedBytes":$bytes,"issuedAtMs":$issuedAtMs}""",
            )
        }
    }

    private suspend fun HttpClient.tokenQuota(session: String): Long =
        json.parseToJsonElement(
            post("/commerce/entitlement/token") {
                contentType(ContentType.Application.Json)
                setBody("""{"sessionToken":"$session"}""")
            }.bodyAsText(),
        ).jsonObject["quotaBytes"]!!.jsonPrimitive.long

    private suspend fun HttpClient.mintedProduct(session: String): String =
        json.parseToJsonElement(
            post("/commerce/entitlement/mint") {
                contentType(ContentType.Application.Json)
                setBody("""{"sessionToken":"$session"}""")
            }.bodyAsText(),
        ).jsonObject["productId"]!!.jsonPrimitive.content

    /**
     * SL-7 (`shared-realm-lifecycle.md` §7.2): the proof a grant was made on is kept, with the session as its hash, and
     * it verifies exactly as the relay will check it on a closure: against the realm's own key.
     */
    @Test
    fun theProofAGrantWasMadeOn_isKept_andVerifiesAgainstTheRealmsKey() = appTest { client ->
        val session = client.registerAndVerify(sender, "keeper@example.com", ownerId = "personal-k")
        val realm = newRealm()
        assertEquals(HttpStatusCode.OK, client.requestAllowance(session, realm, gib).status)

        val accountId = store.getSession(SessionTokens.hash(session))!!.accountId
        store.closeAccount(accountId, closedAt = System.currentTimeMillis())
        val kept = store.sharedRealmClosures().single { it.realmId == realm.id }.proof

        assertEquals(RealmAllowanceProof.sessionHash(session), kept.sessionHash)
        assertTrue(session !in kept.toString() && kept.sessionHash != session, "the token itself is not kept")
        assertTrue(kept.verifies(realm.id, realm.publicKey, ed::verify))
        assertTrue(!kept.verifies(realm.id, newRealm().publicKey, ed::verify), "and only against that key")
    }

    @Test
    fun theOwnerGetsASignedRecordNamingOnlyTheRealm() = appTest { client ->
        val session = client.registerAndVerify(sender, "owner@example.com", ownerId = "personal-1")
        val realm = newRealm()

        val response = client.requestAllowance(session, realm, gib)

        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.bodyAsText()
        assertTrue("personal-1" !in body, "the record must not name the owner's personal realm")
        val fields = json.parseToJsonElement(body).jsonObject
        val record = EntitlementSignature.SignedEntitlement(
            ownerId = fields["ownerId"]!!.jsonPrimitive.content,
            publisherId = fields["publisherId"]!!.jsonPrimitive.content,
            productId = fields["productId"]!!.jsonPrimitive.content,
            validFrom = fields["validFrom"]!!.jsonPrimitive.long,
            validUntil = fields["validUntil"]!!.jsonPrimitive.long,
            signature = Base64.getDecoder().decode(fields["publisherSignature"]!!.jsonPrimitive.content),
        )
        assertEquals(realm.id, record.ownerId)
        assertEquals(gib, StorageTiers.quotaBytes(record.productId, fallback = 0))
        assertTrue(StorageTiers.isSharedRealmAllowance(record.productId))
        assertTrue(ed.verify(EntitlementSignature.COMMERCE_PUBLIC_KEY, record.message(), record.signature))
    }

    @Test
    fun anAccountWithNoShareKeepsItsPlainRecordAndFullQuota() = appTest { client ->
        val session = client.registerAndVerify(sender, "plain@example.com", ownerId = "personal-1")

        assertEquals(ProductCatalog.FREE, client.mintedProduct(session))
        assertEquals(StorageTiers.FREE_BYTES, client.tokenQuota(session))
    }

    @Test
    fun aShareLeavesThePersonalPlanUntouchedOnBothCredentials() = appTest { client ->
        val session = client.registerAndVerify(sender, "pool@example.com", ownerId = "personal-1")

        assertEquals(HttpStatusCode.OK, client.requestAllowance(session, newRealm(), 5 * gib).status)

        assertEquals(StorageTiers.FREE_BYTES, client.tokenQuota(session))
        assertEquals(ProductCatalog.FREE, client.mintedProduct(session))
    }

    @Test
    fun sharesCannotExceedTheHiddenLimitTogether() = appTest { client ->
        val session = client.registerAndVerify(sender, "full@example.com", ownerId = "personal-1")

        assertEquals(HttpStatusCode.OK, client.requestAllowance(session, newRealm(), 4 * gib).status)
        assertEquals(HttpStatusCode.Conflict, client.requestAllowance(session, newRealm(), 2 * gib).status)
    }

    @Test
    fun aRenewalAtTheSameSizeDoesNotChargeTwice() = appTest { client ->
        val session = client.registerAndVerify(sender, "renew@example.com", ownerId = "personal-1")
        val realm = newRealm()

        repeat(3) { assertEquals(HttpStatusCode.OK, client.requestAllowance(session, realm, 2 * gib).status) }

        assertEquals(HttpStatusCode.OK, client.requestAllowance(session, newRealm(), 3 * gib).status)
    }

    @Test
    fun aKeyThatDoesNotControlTheRealmIsRefused() = appTest { client ->
        val session = client.registerAndVerify(sender, "forge@example.com", ownerId = "personal-1")
        val victim = newRealm()
        val attacker = newRealm()

        val wrongSigner = client.requestAllowance(session, victim, gib, signingSeed = attacker.seed)
        val wrongKey = client.requestAllowance(
            session,
            victim,
            gib,
            signingSeed = attacker.seed,
            publicKey = attacker.publicKey,
        )

        assertEquals(HttpStatusCode.Forbidden, wrongSigner.status)
        assertEquals(HttpStatusCode.Forbidden, wrongKey.status)
    }

    @Test
    fun aProofCapturedFromOneSessionCannotChargeAnother() = appTest { client ->
        val victimSession = client.registerAndVerify(sender, "victim@example.com", ownerId = "personal-1")
        val otherSession = client.registerAndVerify(sender, "other@example.com", ownerId = "personal-2")

        val replay = client.requestAllowance(otherSession, newRealm(), gib, signingSession = victimSession)

        assertEquals(HttpStatusCode.Forbidden, replay.status)
    }

    @Test
    fun aStaleProofIsRefused() = appTest { client ->
        val session = client.registerAndVerify(sender, "stale@example.com", ownerId = "personal-1")
        val issuedAt = System.currentTimeMillis() - RealmAllowanceProof.MAX_CLOCK_SKEW_MS - 60_000

        assertEquals(
            HttpStatusCode.Forbidden,
            client.requestAllowance(session, newRealm(), gib, issuedAtMs = issuedAt).status,
        )
    }

    @Test
    fun aRealmPaidForByOneAccountCannotBeTakenByAnother() = appTest { client ->
        val first = client.registerAndVerify(sender, "first@example.com", ownerId = "personal-1")
        val second = client.registerAndVerify(sender, "second@example.com", ownerId = "personal-2")
        val realm = newRealm()

        assertEquals(HttpStatusCode.OK, client.requestAllowance(first, realm, gib).status)
        assertEquals(HttpStatusCode.Conflict, client.requestAllowance(second, realm, gib).status)
    }

    @Test
    fun aPersonalRealmCannotBeRegisteredAsAShare() = appTest { client ->
        val realm = newRealm()
        val session = client.registerAndVerify(sender, "self@example.com", ownerId = realm.id)

        assertEquals(HttpStatusCode.Forbidden, client.requestAllowance(session, realm, gib).status)
    }

    /**
     * ⚠⚠ A phrase thief who signs up a fresh account cannot obtain a shared-folder record for the victim's personal
     * realm: the relay takes that record as the evidence that lets a stop erase a realm (`shared-realm-lifecycle.md`
     * §6.2, independent review 2026-11-25).
     */
    @Test
    fun anotherAccountsPersonalRealmCannotBeRegisteredAsAShare() = appTest { client ->
        val victimsRealm = newRealm()
        client.registerAndVerify(sender, "victim@example.com", ownerId = victimsRealm.id)
        val thief = client.registerAndVerify(sender, "thief@example.com", ownerId = "personal-of-thief")

        assertEquals(HttpStatusCode.Forbidden, client.requestAllowance(thief, victimsRealm, gib).status)
    }

    /**
     * ⚠⚠ Finding 1 of the share lifecycle's final review (`shared-realm-lifecycle.md` §10.1): anyone who learns a shared
     * realm's id can sign up naming it as their `ownerId`. That binding must not freeze the share: the real owner's
     * renewal still gets its record, or the record lapses and the live folder stops at the relay's `402`.
     */
    @Test
    fun aStrangerBindingAnAccountToAShare_cannotFreezeItsRenewals() = appTest { client ->
        val owner = client.registerAndVerify(sender, "sharer@example.com", ownerId = "personal-sharer")
        val realm = newRealm()
        assertEquals(HttpStatusCode.OK, client.requestAllowance(owner, realm, gib).status)

        client.registerAndVerify(sender, "stranger@example.com", ownerId = realm.id)

        assertEquals(HttpStatusCode.OK, client.requestAllowance(owner, realm, gib).status, "the owner's renewal")
        assertEquals(HttpStatusCode.OK, client.requestAllowance(owner, realm, 2 * gib).status, "and its growth")
    }

    /**
     * ⚠⚠ The SL-7 half of finding 1: after the owner deleted their account the share is due for erasure, and a stranger
     * binding the realm id must not stop the returning owner from taking it back (a granted reservation clears the due
     * row).
     */
    @Test
    fun aStrangerBindingADueSharesId_cannotStopTheOwnerTakingItBack() = appTest { client ->
        val first = client.registerAndVerify(sender, "leaving@example.com", ownerId = "personal-leaving")
        val realm = newRealm()
        assertEquals(HttpStatusCode.OK, client.requestAllowance(first, realm, gib).status)
        store.eraseAccount(store.getSession(SessionTokens.hash(first))!!.accountId, erasedAt = System.currentTimeMillis())
        assertTrue(store.sharedRealmClosures().any { it.realmId == realm.id }, "due for erasure")

        client.registerAndVerify(sender, "squatter@example.com", ownerId = realm.id)
        val back = client.registerAndVerify(sender, "back@example.com", ownerId = "personal-back")

        assertEquals(HttpStatusCode.OK, client.requestAllowance(back, realm, gib).status)
        assertTrue(store.sharedRealmClosures().none { it.realmId == realm.id }, "the owner took it back")
    }

    @Test
    fun noSessionIsUnauthorized() = appTest { client ->
        assertEquals(HttpStatusCode.Unauthorized, client.requestAllowance("bogus", newRealm(), gib).status)
    }

    @Test
    fun aRequestLargeEnoughToOverflowIsRefused() = appTest { client ->
        val session = client.registerAndVerify(sender, "overflow@example.com", ownerId = "personal-1")

        assertEquals(HttpStatusCode.OK, client.requestAllowance(session, newRealm(), gib).status)
        assertEquals(HttpStatusCode.Conflict, client.requestAllowance(session, newRealm(), Long.MAX_VALUE).status)
        assertEquals(HttpStatusCode.OK, client.requestAllowance(session, newRealm(), 4 * gib).status)
    }

    @Test
    fun premiumSharesStopAt500GiB() = appTest { client ->
        val session = client.registerAndVerify(sender, "premium@example.com", ownerId = "personal-1")
        val account = store.findAccountByEmail("premium@example.com")!!.id
        val now = System.currentTimeMillis()
        store.appendEntitlementHistory(
            EntitlementHistory(
                accountId = account,
                productId = ProductCatalog.PREMIUM,
                validFrom = now - 1_000,
                validUntil = now + 3_600_000,
                source = EntitlementSource.Redeem,
                issuedAt = now,
            ),
        )

        assertEquals(HttpStatusCode.Conflict, client.requestAllowance(session, newRealm(), 501 * gib).status)
        assertEquals(HttpStatusCode.OK, client.requestAllowance(session, newRealm(), 500 * gib).status)
        assertEquals(StorageTiers.PREMIUM_BYTES, client.tokenQuota(session))
    }

    @Test
    fun aDowngradeCannotRenewWhatTheOldPlanPaidFor() {
        val account = store.createAccount("down@example.com", Rail.Free, createdAt = 1, displayName = null).id
        val realm = "realm-1"
        assertIs<RealmAllowanceResult.Granted>(store.reserveRealmAllowance(account, realm, 40 * gib, 50 * gib, 2))

        assertEquals(RealmAllowanceResult.LimitReached, store.reserveRealmAllowance(account, realm, 40 * gib, 5 * gib, 3))
    }

    @Test
    fun aRealmHeldByAClosedAccountPassesToTheNextProvenOwner() {
        val closed = store.createAccount("closed@example.com", Rail.Free, createdAt = 1, displayName = null).id
        val next = store.createAccount("next@example.com", Rail.Free, createdAt = 1, displayName = null).id
        store.reserveRealmAllowance(closed, "realm-1", gib, 5 * gib, 2)
        assertEquals(RealmAllowanceResult.HeldByAnotherAccount, store.reserveRealmAllowance(next, "realm-1", gib, 5 * gib, 3))

        store.closeAccount(closed, 4)

        assertEquals(RealmAllowanceResult.Granted(gib), store.reserveRealmAllowance(next, "realm-1", gib, 5 * gib, 5))
        assertEquals(0, store.totalRealmAllowanceBytes(closed))
    }

    @Test
    fun askingForAnAllowanceRenewsTheSignIn() = appTest { client ->
        val session = client.registerAndVerify(sender, "renew@example.com", ownerId = "personal-r")
        val hash = SessionTokens.hash(session)
        val almostOver = System.currentTimeMillis() + 60 * 60 * 1000L
        store.extendSession(hash, almostOver)

        assertEquals(HttpStatusCode.OK, client.requestAllowance(session, newRealm(), gib).status)

        assertTrue(store.getSession(hash)!!.expiresAt > almostOver)
    }
}
