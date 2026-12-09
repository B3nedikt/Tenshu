package org.tenshu.mail.server

import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.util.Base64
import org.tenshu.mail.server.mailbox.MailStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/**
 * Sending is gated on a commerce-signed entitlement token, verified with real Ed25519
 * (`mail-private-email-service.md` §3.5). Reading and acking need nothing — `MailRoutingTest`.
 */
class SenderAuthTest {

    private val issuer = TestIssuer()
    private val addressA = "00112233445566778899aabbccddeeff"
    private val addressB = "ffeeddccbbaa99887766554433221100"

    private fun prodConfig(maxOpenMailPerSender: Int = 10) = MailServerConfig(
        devMode = false,
        entitlementIssuerPublicKeyB64 = issuer.publicKeyB64,
        maxOpenMailPerSender = maxOpenMailPerSender,
    )

    private fun ApplicationTestBuilder.start(config: MailServerConfig = prodConfig(), store: MailStore = MailStore()) {
        application { module(config, mailStore = store, nowEpochMillis = { TestIssuer.NOW_MS }) }
    }

    private suspend fun ApplicationTestBuilder.send(token: String?, to: String = addressA): HttpResponse =
        client.post("/mail/$to") {
            token?.let { header("X-Entitlement", it) }
            contentType(ContentType.Application.Json)
            setBody("""{"sealedMessage":"${Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3))}"}""")
        }

    @Test
    fun aValidToken_sends() = testApplication {
        val store = MailStore()
        start(store = store)
        assertEquals(HttpStatusCode.OK, send(issuer.token()).status)
        assertEquals(1, store.recordCount())
    }

    @Test
    fun noToken_anExpiredOne_aForgedOne_andGarbage_areAll401_andStoreNothing() = testApplication {
        val store = MailStore()
        start(store = store)

        val expired = issuer.token(issuedAtSec = TestIssuer.NOW_SEC - 700, expiresAtSec = TestIssuer.NOW_SEC - 1)
        val forged = TestIssuer(seedText = "some-other-issuer").token()
        val tampered = issuer.token().let { it.dropLast(4) + "AAAA" }

        for ((name, token) in listOf("none" to null, "expired" to expired, "forged" to forged, "tampered" to tampered, "garbage" to "x.y.z")) {
            val response = send(token)
            assertEquals(HttpStatusCode.Unauthorized, response.status, name)
            // The reason a token failed can name a key id; it must not reach the caller.
            assertFalse(response.bodyAsText().contains("key", ignoreCase = true), name)
        }
        assertEquals(0, store.recordCount())
    }

    @Test
    fun theCapFollowsTheAccount_notTheTokenInstance() = testApplication {
        start(prodConfig(maxOpenMailPerSender = 1))

        assertEquals(HttpStatusCode.OK, send(issuer.token()).status)
        // A freshly minted token for the same account does not reset the count.
        val refreshed = issuer.token(issuedAtSec = TestIssuer.NOW_SEC - 1, expiresAtSec = TestIssuer.NOW_SEC + 900)
        assertEquals(HttpStatusCode.TooManyRequests, send(refreshed, to = addressB).status)
        // Another account is counted separately.
        val bob = issuer.token(ownerId = "owner-bob", accountWitness = "witness-bob")
        assertEquals(HttpStatusCode.OK, send(bob, to = addressB).status)
    }

    @Test
    fun aTokenNamingNoSender_is403() = testApplication {
        start()
        assertEquals(HttpStatusCode.Forbidden, send(issuer.token(ownerId = null, accountWitness = null)).status)
    }

    @Test
    fun theStoredSenderKeyIsTheWitness_andTheOwnerIdOnlyWhenThereIsNone() {
        fun key(ownerId: String?, witness: String?) = SenderAuth.senderKeyOf(
            org.tenshu.core.common.security.EntitlementTokenClaims(
                ownerId = ownerId, tier = "t", quotaBytes = 0, issuedAtSec = 0, expiresAtSec = 1, accountWitness = witness,
            ),
        )
        assertEquals("w:witness", key("owner", "witness"))
        assertEquals("o:owner", key("owner", null))
        assertEquals(null, key(null, null))
        assertEquals(null, key("", " "))
    }

    @Test
    fun devMode_acceptsTheDevHeader_andStillAcceptsATokenWhenAKeyIsConfigured() = testApplication {
        start(MailServerConfig(devMode = true, bindHost = "127.0.0.1", entitlementIssuerPublicKeyB64 = issuer.publicKeyB64))
        val viaHeader = client.post("/mail/$addressA") {
            header("X-Dev-Sender", "alice")
            contentType(ContentType.Application.Json)
            setBody("""{"sealedMessage":"AQID"}""")
        }
        assertEquals(HttpStatusCode.OK, viaHeader.status)
        assertEquals(HttpStatusCode.OK, send(issuer.token()).status)
        assertEquals(HttpStatusCode.Unauthorized, send(null).status)
    }

    @Test
    fun config_failsClosed() {
        val unset = MailServerConfig.fromEnv { null }
        assertFalse(unset.devMode)
        // No issuer key and no dev mode: nobody could send, so it must not start.
        assertFailsWith<IllegalArgumentException> { unset.validate() }

        // Only the literal `true` turns dev mode on.
        for (value in listOf("1", "yes", "TRUE ", "")) {
            assertFalse(MailServerConfig.fromEnv { if (it == "DEV_MODE") value else null }.devMode, "DEV_MODE='$value'")
        }
        MailServerConfig.fromEnv { if (it == "DEV_MODE") "true" else null }.validate()
        MailServerConfig.fromEnv { if (it == "ENTITLEMENT_ISSUER_PUBKEY") issuer.publicKeyB64 else null }.validate()

        assertEquals(true, MailServerConfig(devMode = true, bindHost = "0.0.0.0").isDevModePubliclyExposed())
        assertEquals(false, MailServerConfig(devMode = true, bindHost = "127.0.0.1").isDevModePubliclyExposed())
        assertEquals(false, MailServerConfig(devMode = false, bindHost = "0.0.0.0").isDevModePubliclyExposed())
    }
}
