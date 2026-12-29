package org.tenshu.commerce.apple

import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** What [AppleSignedData] must insist on before anything Apple "signed" is believed. */
class AppleSignedDataTest {

    private val chain = AppleTestChain()
    private val verifier = AppleSignedData(listOf(chain.root))
    private val payload = """{"originalTransactionId":"1000","signedDate":1000}"""

    @Test
    fun theShippedRootIsApplesG3() {
        val digest = MessageDigest.getInstance("SHA-256").digest(AppleSignedData.APPLE_ROOT_CA_G3.encoded)
        assertEquals(
            "63343abfb89a6a03ebb57e9b3f5fa7be7c4f5c756f3017b3a8c488c3653e9179",
            digest.joinToString("") { "%02x".format(it) },
        )
    }

    @Test
    fun theRenewalInfo_carriesWhatTheNextPeriodCosts() {
        val renewal = verifier.renewal(chain.renewal(renewalPriceMilli = 3_990, currency = "EUR"))
        assertEquals(3_990L to "EUR", renewal?.renewalPriceMilli to renewal?.currency)
        assertEquals(null, verifier.renewal(chain.renewal())?.renewalPriceMilli)
    }

    @Test
    fun whatTheChainSigned_isReadBack() {
        assertEquals("1000", verifier.verify(chain.sign(payload))?.string("originalTransactionId"))
    }

    @Test
    fun aChainToAnotherRoot_isRefused_evenThoughItCarriesItsOwnRoot() {
        assertNull(verifier.verify(AppleTestChain().sign(payload)))
        // And Apple's real root trusts nothing a test chain signs.
        assertNull(AppleSignedData().verify(chain.sign(payload)))
    }

    @Test
    fun aSignatureByAnotherKey_isRefused() {
        assertNull(verifier.verify(chain.sign(payload, signer = AppleTestChain().leafKey)))
    }

    @Test
    fun aChangedPayload_isRefused() {
        val (head, _, signature) = chain.sign(payload).split('.')
        val forged = AppleTestChain.url("""{"originalTransactionId":"2000","signedDate":1000}""".toByteArray())
        assertNull(verifier.verify("$head.$forged.$signature"))
    }

    @Test
    fun aLeafOrIntermediateWithoutApplesMarker_isRefused() {
        val unmarkedLeaf = AppleTestChain(leafMarked = false)
        assertNull(AppleSignedData(listOf(unmarkedLeaf.root)).verify(unmarkedLeaf.sign(payload)))
        val unmarkedIntermediate = AppleTestChain(intermediateMarked = false)
        assertNull(AppleSignedData(listOf(unmarkedIntermediate.root)).verify(unmarkedIntermediate.sign(payload)))
    }

    @Test
    fun anotherAlgorithm_isRefused() {
        assertNull(verifier.verify(chain.sign(payload, alg = "none")))
        assertNull(verifier.verify(chain.sign(payload, alg = "HS256")))
    }

    @Test
    fun aChainThatWasNotValidWhenItSigned_isRefused() {
        // A certificate's dates are whole seconds.
        val expired = AppleTestChain(validFrom = 0, validUntil = 500_000)
        val expiredVerifier = AppleSignedData(listOf(expired.root))
        assertNull(expiredVerifier.verify(expired.sign("""{"signedDate":600000}""")))
        assertNotNull(expiredVerifier.verify(expired.sign("""{"signedDate":400000}""")))
    }

    @Test
    fun garbage_isRefused() {
        assertNull(verifier.verify(""))
        assertNull(verifier.verify("a.b.c"))
        assertNull(verifier.verify(chain.sign(payload).substringBeforeLast('.')))
    }

    @Test
    fun aTransactionIsReadWithItsAccountLowercased() {
        val read = verifier.transaction(
            chain.transaction("1000", "tenshu.drive.basic", expiresMs = 5_000, appAccountToken = "ABCDEF00-0000-0000-0000-000000000001"),
        )
        assertEquals("abcdef00-0000-0000-0000-000000000001", read?.appAccountToken)
        assertEquals(AppleEnvironment.Production, read?.environment)
        assertEquals(5_000, read?.expiresMs)
        assertEquals(true, read?.isSubscription)
    }
}
