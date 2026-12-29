package org.tenshu.commerce

import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull

class CommerceConfigAppleIapTest {

    private val der = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair().private.encoded
    private val body = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(der)
    private val pem = "-----BEGIN PRIVATE KEY-----\n$body\n-----END PRIVATE KEY-----\n"
    private val ids = arrayOf("APPLE_IAP_KEY_ID" to "KEY123", "APPLE_IAP_ISSUER_ID" to "issuer-1")

    private fun config(vararg env: Pair<String, String>) = CommerceConfig.fromEnv { name -> env.toMap()[name] }

    @Test
    fun unsetKey_meansTheRailIsOff() {
        assertNull(config(*ids).appleIap)
    }

    @Test
    fun theKeyIsAcceptedRawOrAsBase64_withTheShippedDefaults() {
        val b64 = Base64.getEncoder().encodeToString(pem.toByteArray())
        assertEquals(pem.trim(), config("APPLE_IAP_PRIVATE_KEY" to pem, *ids).appleIap?.privateKeyPem)
        val apple = config("APPLE_IAP_PRIVATE_KEY" to b64, *ids).also { it.validate() }.appleIap
        assertEquals(pem, apple?.privateKeyPem)
        assertEquals(AppleIapConfig.DEFAULT_BUNDLE_ID, apple?.bundleId)
        assertEquals(AppleIapConfig.DEFAULT_PRODUCTS, apple?.products)
    }

    @Test
    fun sandboxPurchasesAreForReviewAccountsOnly_unlessTheDeploymentSaysAll() {
        assertEquals(false, config("APPLE_IAP_PRIVATE_KEY" to pem, *ids).appleIap?.sandboxForAll)
        assertEquals(false, config("APPLE_IAP_PRIVATE_KEY" to pem, "APPLE_IAP_SANDBOX" to "review", *ids).appleIap?.sandboxForAll)
        assertEquals(true, config("APPLE_IAP_PRIVATE_KEY" to pem, "APPLE_IAP_SANDBOX" to "all", *ids).appleIap?.sandboxForAll)
    }

    @Test
    fun aKeyWithoutItsIds_orThatIsNoKey_refusesToStart() {
        assertFailsWith<InvalidCommerceConfigException> { config("APPLE_IAP_PRIVATE_KEY" to pem).validate() }
        assertFailsWith<InvalidCommerceConfigException> { config("APPLE_IAP_PRIVATE_KEY" to pem, ids[0]).validate() }
        assertFailsWith<InvalidCommerceConfigException> {
            config("APPLE_IAP_PRIVATE_KEY" to "-----BEGIN PRIVATE KEY-----\nAAAA\n-----END PRIVATE KEY-----", *ids).validate()
        }
        assertFailsWith<InvalidCommerceConfigException> {
            config("APPLE_IAP_PRIVATE_KEY" to pem, "APPLE_IAP_PRODUCTS" to "x=tenshu.drive.nonexistent", *ids).validate()
        }
    }

    @Test
    fun toStringNeverShowsTheKey() {
        val text = config("APPLE_IAP_PRIVATE_KEY" to pem, *ids).toString()
        assertFalse(body.take(24) in text || "PRIVATE KEY" in text)
    }
}
