package org.tenshu.commerce.apple

import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.DERNull
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.Date

/**
 * A stand-in for Apple's signing chain: a root, an intermediate and a leaf shaped like Apple's (P-256, the two marker
 * extensions), so a test signs what the App Store would. Each flag removes one property the verifier must insist on.
 */
class AppleTestChain(
    leafMarked: Boolean = true,
    intermediateMarked: Boolean = true,
    validFrom: Long = 0,
    validUntil: Long = Long.MAX_VALUE / 4,
) {
    private val rootKey = keyPair()
    private val intermediateKey = keyPair()
    val leafKey: KeyPair = keyPair()

    val root: X509Certificate = certificate("Test Root", "Test Root", rootKey, rootKey, ca = true, marker = null, validFrom, validUntil)
    private val intermediate = certificate(
        "Test Intermediate", "Test Root", intermediateKey, rootKey, ca = true,
        marker = AppleSignedData.INTERMEDIATE_OID.takeIf { intermediateMarked }, validFrom, validUntil,
    )
    private val leaf = certificate(
        "Test Leaf", "Test Intermediate", leafKey, intermediateKey, ca = false,
        marker = AppleSignedData.LEAF_OID.takeIf { leafMarked }, validFrom, validUntil,
    )

    /** [payload] as the compact JWS Apple sends, signed by [signer] and carrying [chain] in `x5c`. */
    fun sign(
        payload: String,
        alg: String = "ES256",
        signer: KeyPair = leafKey,
        chain: List<X509Certificate> = listOf(leaf, intermediate, root),
    ): String {
        val x5c = chain.joinToString(",") { "\"${Base64.getEncoder().encodeToString(it.encoded)}\"" }
        val head = url("""{"alg":"$alg","x5c":[$x5c]}""".toByteArray())
        val body = url(payload.toByteArray())
        val signature = Signature.getInstance("SHA256withECDSAinP1363Format").run {
            initSign(signer.private)
            update("$head.$body".toByteArray())
            sign()
        }
        return "$head.$body.${url(signature)}"
    }

    fun transaction(
        originalTransactionId: String,
        productId: String,
        expiresMs: Long,
        appAccountToken: String? = null,
        environment: String = "Production",
        bundleId: String = "app.tenshu.control.ios",
        revokedMs: Long? = null,
        type: String = AppleTransaction.SUBSCRIPTION_TYPE,
        signedMs: Long = 1_000,
    ): String = sign(
        buildString {
            append("""{"originalTransactionId":"$originalTransactionId","transactionId":"t-$expiresMs","productId":"$productId",""")
            append(""""bundleId":"$bundleId","environment":"$environment","expiresDate":$expiresMs,"type":"$type","signedDate":$signedMs""")
            appAccountToken?.let { append(""","appAccountToken":"$it"""") }
            revokedMs?.let { append(""","revocationDate":$it""") }
            append("}")
        },
    )

    fun renewal(
        autoRenews: Boolean = true, graceUntil: Long? = null, appAccountToken: String? = null,
        renewalPriceMilli: Long? = null, currency: String? = null,
    ): String = sign(
        buildString {
            append("""{"autoRenewStatus":${if (autoRenews) 1 else 0},"signedDate":1000""")
            graceUntil?.let { append(""","gracePeriodExpiresDate":$it""") }
            appAccountToken?.let { append(""","appAccountToken":"$it"""") }
            renewalPriceMilli?.let { append(""","renewalPrice":$it""") }
            currency?.let { append(""","currency":"$it"""") }
            append("}")
        },
    )

    companion object {
        fun url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

        private fun keyPair(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

        private var serial = 1L

        private fun certificate(
            subject: String,
            issuer: String,
            key: KeyPair,
            issuerKey: KeyPair,
            ca: Boolean,
            marker: String?,
            validFrom: Long,
            validUntil: Long,
        ): X509Certificate {
            val builder = JcaX509v3CertificateBuilder(
                X500Name("CN=$issuer"), BigInteger.valueOf(serial++), Date(validFrom), Date(validUntil), X500Name("CN=$subject"), key.public,
            )
            builder.addExtension(Extension.basicConstraints, true, BasicConstraints(ca))
            marker?.let { builder.addExtension(ASN1ObjectIdentifier(it), false, DERNull.INSTANCE) }
            val signer = JcaContentSignerBuilder("SHA256withECDSA").build(issuerKey.private)
            return JcaX509CertificateConverter().getCertificate(builder.build(signer))
        }
    }
}
