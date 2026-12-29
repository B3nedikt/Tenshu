package org.tenshu.commerce.apple

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import java.security.Signature
import java.security.cert.CertPathValidator
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.cert.PKIXCertPathChecker
import java.security.cert.PKIXParameters
import java.security.cert.TrustAnchor
import java.security.cert.X509Certificate
import java.security.interfaces.ECPublicKey
import java.util.Base64
import java.util.Date

/** Which App Store signed it. A sandbox purchase costs nothing, so the two are never interchangeable. */
enum class AppleEnvironment(val wire: String) {
    Production("Production"),
    Sandbox("Sandbox"),
    ;

    companion object {
        fun of(wire: String?): AppleEnvironment? = entries.firstOrNull { it.wire == wire }
    }
}

/** One App Store transaction (`JWSTransactionDecodedPayload`): only the fields commerce acts on. */
data class AppleTransaction(
    /** The subscription's id for its whole life: renewals and plan changes inside the group keep it. */
    val originalTransactionId: String,
    val productId: String?,
    val bundleId: String?,
    val environment: AppleEnvironment?,
    /** What the app set at purchase: our account id. ⚠ Absent on a purchase made outside the app. */
    val appAccountToken: String?,
    /** End of the paid period (epoch ms). */
    val expiresMs: Long?,
    /** Set when Apple refunded it or took it back. */
    val revokedMs: Long?,
    val type: String?,
) {
    val isSubscription: Boolean get() = type == SUBSCRIPTION_TYPE

    companion object {
        const val SUBSCRIPTION_TYPE = "Auto-Renewable Subscription"
    }
}

/** The renewal half of a subscription's state (`JWSRenewalInfoDecodedPayload`). */
data class AppleRenewal(
    val autoRenews: Boolean,
    /** End of the billing grace period (epoch ms), while Apple still tries to collect. */
    val gracePeriodExpiresMs: Long?,
    /** The account the next renewal is for; names the buyer when the transaction does not. */
    val appAccountToken: String?,
    /** What the next period costs, in thousandths of a unit of [currency] (`renewalPrice`); an offer's discount is in it. */
    val renewalPriceMilli: Long? = null,
    /** ISO 4217 code of [renewalPriceMilli]. */
    val currency: String? = null,
)

/**
 * Checks what the App Store signed (StoreKit 2 transactions, renewal info, server notifications): a compact JWS whose
 * `x5c` header carries the signing chain.
 *
 * The checks are those of Apple's own server library: exactly three certificates, the leaf and the intermediate carry
 * Apple's marker extensions, the chain validates to a trusted root, and the signature is ES256 by the leaf.
 *
 * ⚠⚠ Trust comes from [trustedRoots] alone. The root a JWS carries in `x5c[2]` is never trusted: anyone can append one.
 *
 * ⚠ No revocation check (Apple's library makes it optional): it needs an OCSP call per verification. The chain is
 * checked as of the payload's `signedDate`, as that library does without one, so a stored transaction outlives its leaf.
 */
class AppleSignedData(trustedRoots: Collection<X509Certificate> = listOf(APPLE_ROOT_CA_G3), private val now: () -> Long = System::currentTimeMillis) {

    private val anchors = trustedRoots.map { TrustAnchor(it, null) }.toSet()
    private val json = Json { ignoreUnknownKeys = true }

    /** The payload of [jws], or null unless Apple signed it. */
    fun verify(jws: String): JsonObject? = runCatching {
        val parts = jws.split('.')
        if (parts.size != 3) return null
        val header = json.parseToJsonElement(String(URL.decode(parts[0]))).jsonObject
        if (header.string("alg") != "ES256") return null
        val chain = (header["x5c"] as? JsonArray)?.map { parse(Base64.getDecoder().decode((it as JsonPrimitive).content)) }
        if (chain == null || chain.size != CHAIN_LENGTH) return null
        val (leaf, intermediate) = chain
        if (leaf.getExtensionValue(LEAF_OID) == null || intermediate.getExtensionValue(INTERMEDIATE_OID) == null) return null

        val payload = json.parseToJsonElement(String(URL.decode(parts[1]))).jsonObject
        val parameters = PKIXParameters(anchors).apply {
            isRevocationEnabled = false
            date = Date(payload.long("signedDate") ?: now())
            addCertPathChecker(AppleExtensions)
        }
        CertPathValidator.getInstance("PKIX").validate(X509.generateCertPath(listOf(leaf, intermediate)), parameters)

        val key = leaf.publicKey as? ECPublicKey ?: return null
        // A JWS carries the signature as R||S, which is what the P1363 form reads.
        val valid = Signature.getInstance("SHA256withECDSAinP1363Format").run {
            initVerify(key)
            update("${parts[0]}.${parts[1]}".toByteArray(Charsets.US_ASCII))
            verify(URL.decode(parts[2]))
        }
        payload.takeIf { valid }
    }.getOrNull()

    fun transaction(jws: String): AppleTransaction? = verify(jws)?.let { payload ->
        AppleTransaction(
            originalTransactionId = payload.string("originalTransactionId") ?: return null,
            productId = payload.string("productId"),
            bundleId = payload.string("bundleId"),
            environment = AppleEnvironment.of(payload.string("environment")),
            appAccountToken = payload.string("appAccountToken")?.lowercase(),
            expiresMs = payload.long("expiresDate"),
            revokedMs = payload.long("revocationDate"),
            type = payload.string("type"),
        )
    }

    fun renewal(jws: String): AppleRenewal? = verify(jws)?.let { payload ->
        AppleRenewal(
            autoRenews = (payload["autoRenewStatus"] as? JsonPrimitive)?.intOrNull == 1,
            gracePeriodExpiresMs = payload.long("gracePeriodExpiresDate"),
            appAccountToken = payload.string("appAccountToken")?.lowercase(),
            renewalPriceMilli = payload.long("renewalPrice"),
            currency = payload.string("currency"),
        )
    }

    /** Apple's two extensions are private to Apple; were one marked critical, PKIX would refuse a chain it cannot read. */
    private object AppleExtensions : PKIXCertPathChecker() {
        override fun init(forward: Boolean) = Unit
        override fun isForwardCheckingSupported(): Boolean = true
        override fun getSupportedExtensions(): Set<String> = setOf(LEAF_OID, INTERMEDIATE_OID)
        override fun check(cert: Certificate, unresolvedCritExts: MutableCollection<String>) {
            unresolvedCritExts.removeAll(setOf(LEAF_OID, INTERMEDIATE_OID))
        }
    }

    companion object {
        private const val CHAIN_LENGTH = 3

        /** Marks a certificate that signs App Store receipts. */
        const val LEAF_OID = "1.2.840.113635.100.6.11.1"

        /** Marks Apple's Worldwide Developer Relations intermediate. */
        const val INTERMEDIATE_OID = "1.2.840.113635.100.6.2.1"

        private val URL = Base64.getUrlDecoder()
        private val X509 = CertificateFactory.getInstance("X.509")

        private fun parse(der: ByteArray) = X509.generateCertificate(der.inputStream()) as X509Certificate

        /**
         * Apple Root CA - G3, the root of everything the App Store signs. Taken from macOS's system roots;
         * SHA-256 `63343ABF B89A6A03 EBB57E9B 3F5FA7BE 7C4F5C75 6F3017B3 A8C488C3 653E9179`, pinned by `AppleSignedDataTest`.
         */
        val APPLE_ROOT_CA_G3: X509Certificate by lazy {
            AppleSignedData::class.java.getResourceAsStream("/apple/AppleRootCA-G3.pem")!!.use {
                X509.generateCertificate(it) as X509Certificate
            }
        }
    }
}

internal fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

internal fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
