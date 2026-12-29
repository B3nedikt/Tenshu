package org.tenshu.commerce.apple

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** [RealAppStoreClient] over a `MockEngine`: the request token, the environment's host, and the status shape. */
class AppStoreClientTest {

    private val chain = AppleTestChain()
    private val keys = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private val pem = "-----BEGIN PRIVATE KEY-----\n" +
        Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(keys.private.encoded) +
        "\n-----END PRIVATE KEY-----\n"
    private val json = headersOf(HttpHeaders.ContentType, "application/json")

    private fun client(engine: MockEngine) = RealAppStoreClient(
        http = HttpClient(engine), privateKeyPem = pem, keyId = "KEY123", issuerId = "issuer-1", bundleId = BUNDLE,
        signedData = AppleSignedData(listOf(chain.root)), now = { 1_700_000_000_000 },
    )

    private fun status(status: Int, transaction: String, renewal: String = chain.renewal(), bundleId: String = BUNDLE, id: String = "1000") =
        """{"environment":"Production","bundleId":"$bundleId","appAppleId":1,"data":[{"subscriptionGroupIdentifier":"g",
           "lastTransactions":[{"originalTransactionId":"$id","status":$status,"signedTransactionInfo":"$transaction","signedRenewalInfo":"$renewal"}]}]}"""

    @Test
    fun asksTheEnvironmentsHost_withATokenAppleCanVerify_andReadsTheState() = runBlocking {
        val urls = mutableListOf<String>()
        val engine = MockEngine { request ->
            urls += request.url.toString()
            val (h, c, s) = request.headers[HttpHeaders.Authorization]!!.removePrefix("Bearer ").split(".")
            val valid = Signature.getInstance("SHA256withECDSAinP1363Format").run {
                initVerify(keys.public); update("$h.$c".toByteArray()); verify(Base64.getUrlDecoder().decode(s))
            }
            assertTrue(valid, "the token is signed with the In-App Purchase key")
            assertEquals("""{"alg":"ES256","kid":"KEY123","typ":"JWT"}""", String(Base64.getUrlDecoder().decode(h)))
            assertEquals(
                """{"iss":"issuer-1","iat":1700000000,"exp":1700000300,"aud":"appstoreconnect-v1","bid":"$BUNDLE"}""",
                String(Base64.getUrlDecoder().decode(c)),
            )
            respond(
                status(4, chain.transaction("1000", "tenshu.drive.basic", 5_000, "acc-1"), chain.renewal(autoRenews = false, graceUntil = 9_000)),
                HttpStatusCode.OK, json,
            )
        }
        val found = assertIs<AppleLookup.Found>(client(engine).subscription("1000", AppleEnvironment.Production)).subscription
        assertEquals(listOf("https://api.storekit.apple.com/inApps/v1/subscriptions/1000"), urls)
        assertEquals(4, found.status)
        assertEquals("acc-1", found.appAccountToken)
        assertEquals(false, found.renewal?.autoRenews)
        assertEquals(9_000, found.validUntil(nowMs = 6_000), "in grace the plan runs to the end of the grace period")
        assertEquals(null, found.validUntil(nowMs = 9_000))

        client(engine).subscription("1000", AppleEnvironment.Sandbox)
        assertTrue(urls.last().startsWith("https://api.storekit-sandbox.apple.com/"))
    }

    @Test
    fun onlyApplesNoSuchTransaction_isNotFound_everyOtherRefusalIsTriedAgain() = runBlocking {
        fun answering(status: HttpStatusCode, body: String) = client(MockEngine { respond(body, status, json) })
        assertEquals(AppleLookup.NotFound, answering(HttpStatusCode.NotFound, """{"errorCode":4040010}""").subscription("1", AppleEnvironment.Production))
        assertEquals(AppleLookup.NotFound, answering(HttpStatusCode.BadRequest, """{"errorCode":4000006}""").subscription("1", AppleEnvironment.Production))
        // "Account not found, retry" and the like: about us, not about the transaction.
        assertEquals(AppleLookup.Failed, answering(HttpStatusCode.NotFound, """{"errorCode":4040002}""").subscription("1", AppleEnvironment.Production))
        assertEquals(AppleLookup.Failed, answering(HttpStatusCode.Unauthorized, "").subscription("1", AppleEnvironment.Production))
        assertEquals(AppleLookup.Failed, answering(HttpStatusCode.TooManyRequests, """{"errorCode":4290000}""").subscription("1", AppleEnvironment.Production))
        assertEquals(AppleLookup.Failed, answering(HttpStatusCode.InternalServerError, "oops").subscription("1", AppleEnvironment.Production))
    }

    @Test
    fun anAnswerAppleDidNotSign_orAboutAnotherApp_isNotBelieved() = runBlocking {
        val forged = AppleTestChain().transaction("1000", "tenshu.drive.premium", 5_000, "acc-1")
        fun answering(body: String) = client(MockEngine { respond(body, HttpStatusCode.OK, json) })
        assertEquals(AppleLookup.Failed, answering(status(1, forged)).subscription("1000", AppleEnvironment.Production))
        val ours = chain.transaction("1000", "tenshu.drive.basic", 5_000, "acc-1")
        assertEquals(AppleLookup.Failed, answering(status(1, ours, bundleId = "com.example.other")).subscription("1000", AppleEnvironment.Production))
        // A sandbox transaction in a production answer.
        val sandbox = chain.transaction("1000", "tenshu.drive.basic", 5_000, "acc-1", environment = "Sandbox")
        assertEquals(AppleLookup.Failed, answering(status(1, sandbox)).subscription("1000", AppleEnvironment.Production))
        // The answer is about another subscription than the one asked for.
        assertEquals(AppleLookup.NotFound, answering(status(1, ours, id = "2000")).subscription("1000", AppleEnvironment.Production))
    }

    @Test
    fun aRefundedSubscription_paysForNothing_whateverItsStatus() {
        val refunded = AppleSubscription(
            status = AppleSubscription.ACTIVE,
            transaction = AppleTransaction("1", "p", BUNDLE, AppleEnvironment.Production, null, expiresMs = 9_000, revokedMs = 10, type = null),
            renewal = null,
        )
        assertEquals(null, refunded.validUntil(nowMs = 100))
    }

    private companion object {
        const val BUNDLE = "app.tenshu.control.ios"
    }
}
