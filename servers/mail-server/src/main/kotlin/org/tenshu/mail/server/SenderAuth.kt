package org.tenshu.mail.server

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import org.tenshu.core.common.security.Ed25519Backend
import org.tenshu.core.common.security.EntitlementTokenClaims
import org.tenshu.core.common.security.EntitlementTokenVerifier

/**
 * Who is sending (`docs/proposals/mail-private-email-service.md` §3.5).
 *
 * The only credential this server accepts is the **commerce-signed entitlement token**
 * (`commerce-billing-plane.md` D2), in the same `X-Entitlement` header the relay reads. It is
 * verified offline against the issuer's public key: no call to commerce, no device registry, no
 * realm. That is what lets mail live on a host that knows nothing about sync.
 *
 * ⚠⚠ **The token is a bearer credential.** Nothing here proves the caller is the account it was
 * minted for; the relay gets that from the device JWT, and this server has none. What a stolen
 * token buys is sending mail under that account's cap until it expires, to a mailbox address the
 * thief would also need (threat model T-ML-05).
 *
 * ⚠ A device with no commerce session cannot fetch a token (a paired second device inherits the
 * realm, not the session), so today it can read mail but not send. The relay closes that gap with
 * `X-Entitlement-Proof`; this server does not accept it yet.
 */
class SenderAuth(
    private val devMode: Boolean,
    private val verifier: EntitlementTokenVerifier?,
) {
    /**
     * The key a sender's queued mail is counted under, or null after answering 401/403.
     * Never logged, and never returned to a client.
     */
    suspend fun requireSender(call: ApplicationCall): String? = require(call, "entitlement_names_no_sender", ::senderKeyOf)

    /**
     * The key the address registry holds the caller's account under, or null after answering 401/403.
     * ⚠⚠ From [EntitlementTokenClaims.mailAccountKey] alone, never the sender key: that one changes when the
     * account starts fresh on a new owner, which would give it a second address and a new yearly number of them.
     * ⚠ A token of its own, asked for with `MailAccountKey.TOKEN_PURPOSE` and living minutes, in the same header as a
     * sender's. What a stolen one buys is in threat model T-ML-12.
     */
    suspend fun requireAccount(call: ApplicationCall): String? = require(call, "entitlement_names_no_account", ::accountKeyOf)

    private suspend fun require(call: ApplicationCall, noKey: String, keyOf: (EntitlementTokenClaims) -> String?): String? {
        if (devMode) {
            call.request.headers[DEV_SENDER_HEADER]?.takeIf { it.isNotBlank() }?.let { return "dev:$it" }
        }
        val token = call.request.headers[ENTITLEMENT_HEADER]?.takeIf { it.isNotBlank() }
        if (token == null || verifier == null) {
            call.respond(HttpStatusCode.Unauthorized, mapOf("error" to "entitlement_required"))
            return null
        }
        return when (val result = verifier.verify(token)) {
            // The typed failure can name a key id or a rotation gap: never echoed.
            is EntitlementTokenVerifier.Result.Invalid -> {
                call.respond(HttpStatusCode.Unauthorized, mapOf("error" to "entitlement_invalid"))
                null
            }

            is EntitlementTokenVerifier.Result.Valid -> keyOf(result.claims) ?: run {
                call.respond(HttpStatusCode.Forbidden, mapOf("error" to noKey))
                null
            }
        }
    }

    companion object {
        /** The header the relay reads the same token from. */
        const val ENTITLEMENT_HEADER = "X-Entitlement"

        /** Dev mode only: a free-text sender name. */
        const val DEV_SENDER_HEADER = "X-Dev-Sender"

        /** The key an account is registered under, from its [MailAccountKey][org.tenshu.core.common.security.MailAccountKey]. */
        internal fun accountKey(mailAccountKey: String): String = "a:$mailAccountKey"

        internal fun accountKeyOf(claims: EntitlementTokenClaims): String? =
            claims.mailAccountKey?.takeIf { it.isNotBlank() }?.let(::accountKey)

        /**
         * ⚠⚠ **The account witness, in preference to the `ownerId`.** The witness is a hash over a
         * random account id this server never sees, so the stored key cannot be turned back into
         * the sync identity; an `ownerId` is the sync identity. The token in the request still
         * carries the `ownerId`, but it is not written anywhere.
         *
         * A token naming neither (the blinded variant, not issued today) has nothing to count a cap
         * under and is refused, rather than letting it send without one.
         */
        internal fun senderKeyOf(claims: EntitlementTokenClaims): String? =
            claims.accountWitness?.takeIf { it.isNotBlank() }?.let { "w:$it" }
                ?: claims.ownerId?.takeIf { it.isNotBlank() }?.let { "o:$it" }

        @OptIn(ExperimentalEncodingApi::class)
        fun fromConfig(
            config: MailServerConfig,
            ed25519: Ed25519Backend,
            nowSec: () -> Long = { System.currentTimeMillis() / 1000 },
        ): SenderAuth {
            val verifier = config.entitlementIssuerPublicKeyB64?.let { b64 ->
                EntitlementTokenVerifier(
                    publicKeysByKeyId = mapOf(config.entitlementIssuerKeyId to Base64.Default.decode(b64.trim())),
                    ed25519 = ed25519,
                    nowSec = nowSec,
                )
            }
            return SenderAuth(devMode = config.devMode, verifier = verifier)
        }
    }
}
