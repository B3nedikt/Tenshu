package org.tenshu.core.common.security

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * The commerce→relay **account-closure** credential (`retention-quota-model.md` Face A / D4).
 *
 * The unit under test is the *framing* — segments, alg pinning, claim extraction, expiry — not the
 * signature primitive, so the signer here is a deterministic fake. Real Ed25519 lives where the
 * backend does; mixing them in would test BouncyCastle, not this codec.
 */
class AccountClosureTokenTest {

    private val signature = byteArrayOf(7, 7, 7, 7)
    private val sign: (ByteArray) -> ByteArray = { signature }
    private val accept: (String?, ByteArray, ByteArray) -> Boolean = { _, _, sig ->
        sig.contentEquals(signature)
    }
    private val reject: (String?, ByteArray, ByteArray) -> Boolean = { _, _, _ -> false }

    private fun claims(
        ownerId: String = "owner-1",
        closedAtSec: Long = 1_000,
        issuedAtSec: Long = 1_000,
        expiresAtSec: Long = 2_000,
        keyId: String? = null,
    ) = AccountClosureClaims(ownerId, closedAtSec, issuedAtSec, expiresAtSec, keyId)

    @Test
    fun round_trips_every_claim() {
        val original = claims(keyId = "k-2026")
        val decoded = decodeAccountClosureToken(
            token = encodeAccountClosureToken(original, sign),
            currentTimeSec = 1_500,
            verifier = accept,
        )
        assertEquals(original, decoded)
    }

    @Test
    fun rejects_a_bad_signature() {
        val token = encodeAccountClosureToken(claims(), sign)
        assertFailsWith<EntitlementTokenFailure.SignatureMismatch> {
            decodeAccountClosureToken(token, currentTimeSec = 1_500, verifier = reject)
        }
    }

    @Test
    fun rejects_an_expired_record() {
        // ⚠ This is what makes account *reopening* work: commerce stops re-issuing, and the last
        // record stops authorising anything. Without expiry a leaked record would be a permanent
        // delete-this-owner capability that fires against a reopened account.
        val token = encodeAccountClosureToken(claims(expiresAtSec = 2_000), sign)
        assertFailsWith<EntitlementTokenFailure.Expired> {
            decodeAccountClosureToken(token, currentTimeSec = 2_000, verifier = accept)
        }
    }

    @Test
    fun rejects_a_record_from_the_future() {
        val token = encodeAccountClosureToken(claims(issuedAtSec = 5_000, expiresAtSec = 6_000), sign)
        assertFailsWith<EntitlementTokenFailure.NotYetValid> {
            decodeAccountClosureToken(token, currentTimeSec = 4_999, verifier = accept)
        }
    }

    @Test
    fun refuses_to_mint_a_record_without_an_owner() {
        // ⚠ A closure record with no owner is not a weaker credential, it is an unusable one — and
        // a blank owner reaching `reclaimOwner` is exactly the input that primitive refuses.
        assertFailsWith<IllegalArgumentException> {
            encodeAccountClosureToken(claims(ownerId = ""), sign)
        }
        assertFailsWith<IllegalArgumentException> {
            encodeAccountClosureToken(claims(ownerId = "  "), sign)
        }
    }

    @Test
    fun rejects_a_signed_record_whose_owner_claim_is_missing_or_blank() {
        // The encoder guards the mint side; the decoder must not trust that a record it receives
        // was minted by our encoder. A *validly signed* payload with no `sub` still fails.
        val header = """{"alg":"EdDSA","typ":"JWT"}"""
        listOf("""{"closed":1000,"iat":1000,"exp":2000}""", """{"sub":"","closed":1000,"iat":1000,"exp":2000}""")
            .forEach { payload ->
                val token = fakeToken(header, payload)
                assertFailsWith<EntitlementTokenFailure.ClaimMissing> {
                    decodeAccountClosureToken(token, currentTimeSec = 1_500, verifier = accept)
                }
            }
    }

    @Test
    fun rejects_a_non_EdDSA_algorithm_including_none() {
        // Alg-pinning: the classic JWT `alg: none` downgrade must not reach the signature check.
        listOf("none", "HS256").forEach { alg ->
            val token = fakeToken("""{"alg":"$alg","typ":"JWT"}""", """{"sub":"o","closed":1,"iat":1,"exp":9}""")
            assertFailsWith<EntitlementTokenFailure.WrongAlgorithm> {
                decodeAccountClosureToken(token, currentTimeSec = 5, verifier = accept)
            }
        }
    }

    @Test
    fun rejects_a_malformed_token() {
        assertFailsWith<EntitlementTokenFailure.Malformed> {
            decodeAccountClosureToken("not.a", currentTimeSec = 1, verifier = accept)
        }
    }

    @Test
    fun an_absent_keyId_decodes_as_the_default_key() {
        val decoded = decodeAccountClosureToken(
            token = encodeAccountClosureToken(claims(keyId = null), sign),
            currentTimeSec = 1_500,
            verifier = accept,
        )
        assertNull(decoded.keyId, "null selects the issuer's default key, matching the entitlement token")
    }

    @Test
    fun a_shared_realm_record_round_trips_its_scope_and_master_proof() {
        val proof = org.tenshu.core.common.entitlement.RealmMasterProof(
            masterPublicKey = ByteArray(32) { it.toByte() },
            signature = ByteArray(64) { (it * 3).toByte() },
            sessionHash = "ab".repeat(32),
            requestedBytes = 268_435_456,
            issuedAtMs = 1_700_000_000_123,
        )
        val original = claims().copy(scope = AccountClosureScope.SHARED_REALM, masterProof = proof)
        val decoded = decodeAccountClosureToken(encodeAccountClosureToken(original, sign), 1_500, accept)
        assertEquals(original, decoded)
        assertNull(decoded.accountWitness, "a shared-realm record carries no witness, so an older relay keeps the realm")
        assertEquals(false, decoded.contested)
    }

    @Test
    fun a_contested_record_round_trips_its_hold() {
        val original = claims().copy(heldUntilSec = 9_000)
        val decoded = decodeAccountClosureToken(encodeAccountClosureToken(original, sign), 1_500, accept)
        assertEquals(9_000, decoded.heldUntilSec)
        assertEquals(true, decoded.contested)
    }

    @Test
    fun a_proof_missing_any_of_its_claims_reads_as_no_proof() {
        val full = """"sub":"r","closed":1,"iat":1,"exp":9,"scope":"shared_realm","mpk":"AAAA","psig":"AAAA","psh":"ab","pbytes":1,"piat":2"""
        for (dropped in listOf("mpk", "psig", "psh", "pbytes", "piat")) {
            val payload = "{" + full.split(",").filterNot { it.startsWith("\"$dropped\"") }.joinToString(",") + "}"
            val decoded = decodeAccountClosureToken(fakeToken("""{"alg":"EdDSA","typ":"JWT"}""", payload), 5, accept)
            assertNull(decoded.masterProof, "without $dropped")
            assertEquals(AccountClosureScope.SHARED_REALM, decoded.scope)
        }
    }

    /**
     * ⚠⚠ Claims are read by key: `held`, `scope` and `mpk` decide whether data is erased, so a claim NAME appearing as
     * another claim's VALUE must not be read as that claim (a substring search took `"sub":"held"` for a hold).
     */
    @Test
    fun a_claim_name_inside_a_value_is_not_that_claim() {
        for (name in listOf("held", "scope", "mpk", "closed")) {
            val decoded = decodeAccountClosureToken(encodeAccountClosureToken(claims(ownerId = name), sign), 1_500, accept)
            assertEquals(name, decoded.ownerId)
            assertNull(decoded.heldUntilSec, "sub=$name")
            assertNull(decoded.scope, "sub=$name")
            assertNull(decoded.masterProof, "sub=$name")
            assertEquals(1_000, decoded.closedAtSec, "sub=$name")
        }
        val tricky = """{"sub":"r","note":"\"held\":99,\"scope\":\"shared_realm\"","closed":1,"iat":1,"exp":9}"""
        val decoded = decodeAccountClosureToken(fakeToken("""{"alg":"EdDSA","typ":"JWT"}""", tricky), 5, accept)
        assertNull(decoded.heldUntilSec)
        assertNull(decoded.scope)
    }

    @Test
    fun a_duplicated_claim_is_no_record() {
        val payload = """{"sub":"r","closed":1,"iat":1,"exp":9,"scope":"x","scope":"shared_realm"}"""
        assertFailsWith<EntitlementTokenFailure> {
            decodeAccountClosureToken(fakeToken("""{"alg":"EdDSA","typ":"JWT"}""", payload), 5, accept)
        }
    }

    /** Builds a token from raw header/payload JSON so malformed-input cases are expressible. */
    private fun fakeToken(headerJson: String, payloadJson: String): String {
        val h = b64(headerJson.encodeToByteArray())
        val p = b64(payloadJson.encodeToByteArray())
        return "$h.$p.${b64(signature)}"
    }

    @OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
    private fun b64(bytes: ByteArray): String =
        kotlin.io.encoding.Base64.UrlSafe
            .withPadding(kotlin.io.encoding.Base64.PaddingOption.ABSENT)
            .encode(bytes)
}
