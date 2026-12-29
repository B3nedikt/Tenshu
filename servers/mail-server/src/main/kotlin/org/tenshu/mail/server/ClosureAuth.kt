package org.tenshu.mail.server

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import org.tenshu.core.common.security.AccountClosureScope
import org.tenshu.core.common.security.Ed25519Backend
import org.tenshu.core.common.security.decodeAccountClosureToken

/**
 * Reads an **account-closure record** (`retention-quota-model.md` Face A / D4) of the mail scope: the
 * record commerce signs for every closed account, contested ones included, and re-posts here every
 * sweep (`docs/proposals/mail-private-email-service.md` §3.10 *M1b-3 as built*).
 *
 * It is commerce's credential for closure: only commerce's issuer key signs one, and only for a
 * closed account. The record's witness is the account's `MailAccountKey`, which is what the registry
 * keys its address by ([SenderAuth.requireAccount]), so no new secret and no account id reach this
 * server.
 *
 * ⚠⚠ Verified strictly, as the relay does (`decodeAccountClosureToken`: no `iat` leeway): commerce
 * backdates `iat` instead. ⚠ Only a [AccountClosureScope.MAIL_ADDRESS] record counts: the relay's
 * own records (personal or shared-realm) are refused, so no record minted for one server acts on
 * the other.
 */
class ClosureAuth(
    private val publicKeysByKeyId: Map<String?, ByteArray>,
    private val ed25519: Ed25519Backend,
    private val nowSec: () -> Long,
) {
    sealed interface Result {
        /** A valid personal record; [accountKey] is the registry's key for the closed account. */
        data class Closed(val accountKey: String) : Result

        /** Unsigned, wrongly signed, expired or malformed: 401. */
        data object Invalid : Result

        /** Valid, but not a record this route acts on (another scope, or no witness): 422. */
        data object NotAnAccount : Result
    }

    fun read(token: String): Result {
        if (publicKeysByKeyId.isEmpty()) return Result.Invalid
        val claims = try {
            decodeAccountClosureToken(token.trim(), nowSec()) { keyId, message, signature ->
                val key = publicKeysByKeyId[keyId] ?: return@decodeAccountClosureToken false
                ed25519.verify(key, message, signature)
            }
        } catch (e: Exception) {
            return Result.Invalid
        }
        if (claims.scope != AccountClosureScope.MAIL_ADDRESS) return Result.NotAnAccount
        val witness = claims.accountWitness?.takeIf { it.isNotBlank() } ?: return Result.NotAnAccount
        return Result.Closed(SenderAuth.accountKey(witness))
    }

    companion object {
        @OptIn(ExperimentalEncodingApi::class)
        fun fromConfig(config: MailServerConfig, ed25519: Ed25519Backend, nowSec: () -> Long): ClosureAuth =
            ClosureAuth(
                publicKeysByKeyId = config.entitlementIssuerPublicKeyB64
                    ?.let { mapOf(config.entitlementIssuerKeyId to Base64.Default.decode(it.trim())) }
                    ?: emptyMap(),
                ed25519 = ed25519,
                nowSec = nowSec,
            )
    }
}
