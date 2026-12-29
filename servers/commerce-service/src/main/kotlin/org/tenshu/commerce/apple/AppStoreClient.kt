package org.tenshu.commerce.apple

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodeURLPathPart
import io.ktor.http.isSuccess
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64

/**
 * One Apple subscription as the App Store reports it now (Get All Subscription Statuses): its latest transaction, its
 * renewal state, and Apple's verdict in [status].
 */
data class AppleSubscription(
    /** 1 active, 2 expired, 3 in billing retry, 4 in billing grace, 5 revoked. */
    val status: Int,
    val transaction: AppleTransaction,
    val renewal: AppleRenewal?,
) {
    /** The account the app named, from the latest transaction or else from the renewal it is followed by. */
    val appAccountToken: String? get() = transaction.appAccountToken ?: renewal?.appAccountToken

    /**
     * When what was paid for ends, or null when nothing is paid for now. In billing grace Apple has not been paid yet
     * but asks that the plan stays, until the grace period is over.
     */
    fun validUntil(nowMs: Long): Long? = when {
        transaction.revokedMs != null -> null
        status == ACTIVE -> transaction.expiresMs
        status == GRACE -> renewal?.gracePeriodExpiresMs
        else -> null
    }?.takeIf { it > nowMs }

    companion object {
        const val ACTIVE = 1
        const val GRACE = 4
    }
}

/** The answer to a lookup: found, a transaction Apple does not know, or a failed call (retry). */
sealed interface AppleLookup {
    data class Found(val subscription: AppleSubscription) : AppleLookup
    data object NotFound : AppleLookup
    data object Failed : AppleLookup
}

/**
 * The outbound App Store Server API seam, like [org.tenshu.commerce.play.GooglePlayClient]. It only reads: nothing but
 * the user can stop or refund an Apple subscription.
 */
interface AppStoreClient {
    /** The state of the subscription [originalTransactionId] belongs to, asked of the App Store of [environment]. */
    suspend fun subscription(originalTransactionId: String, environment: AppleEnvironment): AppleLookup
}

/**
 * Live [AppStoreClient]. Each request carries a short-lived ES256 token signed with the In-App Purchase key from App
 * Store Connect. What comes back is signed by Apple again and is checked like anything else Apple signs.
 */
class RealAppStoreClient(
    private val http: HttpClient,
    privateKeyPem: String,
    private val keyId: String,
    private val issuerId: String,
    private val bundleId: String,
    private val signedData: AppleSignedData = AppleSignedData(),
    private val bases: Map<AppleEnvironment, String> = DEFAULT_BASES,
    private val now: () -> Long = System::currentTimeMillis,
) : AppStoreClient {

    private val json = Json { ignoreUnknownKeys = true }
    private val privateKey: PrivateKey = parsePrivateKey(privateKeyPem)

    override suspend fun subscription(originalTransactionId: String, environment: AppleEnvironment): AppleLookup {
        val response = runCatching {
            http.get("${bases.getValue(environment)}/inApps/v1/subscriptions/${originalTransactionId.encodeURLPathPart()}") {
                header("Authorization", "Bearer ${bearer()}")
            }
        }.getOrNull() ?: return AppleLookup.Failed
        val body = runCatching { json.parseToJsonElement(response.bodyAsText()).jsonObject }.getOrNull()
        if (!response.status.isSuccess()) {
            // ⚠ Only the two codes that say "no such transaction". Apple's other 404s are about our account or app and
            // some ask to be tried again, so everything else is a failure, which is tried again.
            val code = (body?.get("errorCode") as? JsonPrimitive)?.intOrNull
            val unknown = response.status == HttpStatusCode.NotFound && code == TRANSACTION_ID_NOT_FOUND ||
                response.status == HttpStatusCode.BadRequest && code == INVALID_TRANSACTION_ID
            return if (unknown) AppleLookup.NotFound else AppleLookup.Failed
        }
        if (body == null || body.string("bundleId") != bundleId) return AppleLookup.Failed
        val last = (body["data"] as? JsonArray).orEmpty()
            .flatMap { (it as? JsonObject)?.get("lastTransactions") as? JsonArray ?: emptyList() }
            .filterIsInstance<JsonObject>()
            .firstOrNull { it.string("originalTransactionId") == originalTransactionId }
            ?: return AppleLookup.NotFound
        val transaction = last.string("signedTransactionInfo")?.let(signedData::transaction)
            ?.takeIf { it.bundleId == bundleId && it.environment == environment }
            ?: return AppleLookup.Failed
        return AppleLookup.Found(
            AppleSubscription(
                status = (last["status"] as? JsonPrimitive)?.intOrNull ?: return AppleLookup.Failed,
                transaction = transaction,
                renewal = last.string("signedRenewalInfo")?.let(signedData::renewal),
            ),
        )
    }

    /** Apple accepts a token for at most an hour and asks for a fresh one per request; signing costs no call. */
    private fun bearer(): String {
        val nowS = now() / 1000
        val header = b64("""{"alg":"ES256","kid":"$keyId","typ":"JWT"}""".toByteArray())
        val claims = b64(
            """{"iss":"$issuerId","iat":$nowS,"exp":${nowS + TOKEN_LIFETIME_S},"aud":"appstoreconnect-v1","bid":"$bundleId"}""".toByteArray(),
        )
        val signature = Signature.getInstance("SHA256withECDSAinP1363Format").run {
            initSign(privateKey)
            update("$header.$claims".toByteArray())
            sign()
        }
        return "$header.$claims.${b64(signature)}"
    }

    private fun b64(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    companion object {
        val DEFAULT_BASES = mapOf(
            AppleEnvironment.Production to "https://api.storekit.apple.com",
            AppleEnvironment.Sandbox to "https://api.storekit-sandbox.apple.com",
        )
        private const val TOKEN_LIFETIME_S = 300

        /** Apple's `TransactionIdNotFoundError` and `InvalidTransactionIdError`. */
        private const val TRANSACTION_ID_NOT_FOUND = 4040010
        private const val INVALID_TRANSACTION_ID = 4000006

        /** The `.p8` App Store Connect hands out: a PKCS#8 P-256 key in PEM. Throws on anything else. */
        fun parsePrivateKey(pem: String): PrivateKey {
            val der = Base64.getMimeDecoder().decode(
                pem.replace("-----BEGIN PRIVATE KEY-----", "").replace("-----END PRIVATE KEY-----", ""),
            )
            return KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(der))
        }
    }
}
