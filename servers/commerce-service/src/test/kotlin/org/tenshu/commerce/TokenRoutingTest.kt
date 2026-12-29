package org.tenshu.commerce

import kotlin.test.assertTrue
import org.tenshu.core.common.security.EntitlementTokenClaims
import io.ktor.client.HttpClient
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import org.tenshu.commerce.routing.TokenResponse
import org.tenshu.commerce.store.InMemoryCommerceStore
import org.tenshu.core.common.security.BouncyCastleEd25519Backend
import org.tenshu.core.common.security.EntitlementTokenVerifier
import org.tenshu.core.common.security.MailAccountKey
import org.tenshu.identity.EntitlementSignature
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * HTTP-surface coverage for `POST /commerce/entitlement/token` after the Phase-2 re-gate: a valid
 * session issues a token that verifies under the pinned commerce key, with the tier + quota taken
 * from the account's entitlement (Free → 5 GiB); no session → 401; malformed → 400.
 */
class TokenRoutingTest {

    private val ed = BouncyCastleEd25519Backend()
    private val json = Json { ignoreUnknownKeys = true }
    private val store = InMemoryCommerceStore()
    private val sender = RecordingEmailSender()
    private val config = CommerceConfig.fromEnv { null }

    private fun appTest(block: suspend (client: HttpClient) -> Unit) = testApplication {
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

    @Test
    fun validSession_issuesVerifiableToken() = appTest { client ->
        val sessionToken = client.registerAndVerify(sender, "alice@example.com", ownerId = "owner-1")

        val response = client.post("/commerce/entitlement/token") {
            contentType(ContentType.Application.Json)
            setBody("""{"sessionToken":"$sessionToken"}""")
        }
        assertEquals(HttpStatusCode.OK, response.status)
        val body = json.decodeFromString<TokenResponse>(response.bodyAsText())
        assertEquals(ProductCatalog.FREE, body.tier)
        assertEquals(ProductCatalog.quotaBytes(ProductCatalog.FREE, fallback = 0L), body.quotaBytes)

        val verifier = EntitlementTokenVerifier(
            publicKeysByKeyId = mapOf(null to EntitlementSignature.COMMERCE_PUBLIC_KEY),
            ed25519 = ed,
            nowSec = { System.currentTimeMillis() / 1000 },
        )
        val valid = assertIs<EntitlementTokenVerifier.Result.Valid>(verifier.verify(body.token))
        assertEquals("owner-1", valid.claims.ownerId)
        assertEquals(ProductCatalog.FREE, valid.claims.tier)
    }

    /**
     * ⚠⚠ The relay sees the ordinary token, and an account's realms could be linked by a value that stays the same across
     * them. So the account's mail key is in a token only when a device asks for one for the address registry.
     */
    @Test
    fun onlyATokenForTheAddressRegistryNamesTheAccount() = appTest { client ->
        val sessionToken = client.registerAndVerify(sender, "alice@example.com", ownerId = "owner-1")
        suspend fun ask(purpose: String) = client.post("/commerce/entitlement/token") {
            contentType(ContentType.Application.Json)
            setBody("""{"sessionToken":"$sessionToken"$purpose}""")
        }
        suspend fun claimsIn(purpose: String): EntitlementTokenClaims {
            val token = json.decodeFromString<TokenResponse>(ask(purpose).bodyAsText()).token
            return EntitlementTokenVerifier(mapOf(null to EntitlementSignature.COMMERCE_PUBLIC_KEY), ed, { System.currentTimeMillis() / 1000 })
                .verify(token).let { assertIs<EntitlementTokenVerifier.Result.Valid>(it) }.claims
        }

        val account = store.findAccountByEmail("alice@example.com")!!.id
        val named = claimsIn(""","purpose":"mail_address"""")
        assertEquals(MailAccountKey.of(account), named.mailAccountKey)
        // ⚠ Minutes: whoever holds it can move the account's address.
        assertEquals(EntitlementTokenMinter.MAIL_ADDRESS_TOKEN_SEC, named.expiresAtSec - named.issuedAtSec)
        val ordinary = claimsIn("")
        assertEquals(null, ordinary.mailAccountKey)
        assertTrue(ordinary.expiresAtSec - ordinary.issuedAtSec > EntitlementTokenMinter.MAIL_ADDRESS_TOKEN_SEC)
        assertEquals(HttpStatusCode.BadRequest, ask(""","purpose":"anything else"""").status)
    }

    @Test
    fun noSession_isUnauthorized() = appTest { client ->
        val response = client.post("/commerce/entitlement/token") {
            contentType(ContentType.Application.Json)
            setBody("""{"sessionToken":"bogus"}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    @Test
    fun malformedBody_isBadRequest() = appTest { client ->
        val response = client.post("/commerce/entitlement/token") {
            contentType(ContentType.Application.Json)
            setBody("""{"no":"token"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }
}
