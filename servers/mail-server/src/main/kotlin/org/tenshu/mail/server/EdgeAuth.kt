package org.tenshu.mail.server

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import java.security.MessageDigest

/**
 * Whether a caller is **the mail edge** (`docs/proposals/mail-private-email-service.md` §3.10).
 *
 * ⚠⚠ Only the edge may append to an inbox or look an address up in the registry. It proves that
 * with a service credential of its own, in [EDGE_HEADER], which this server holds only as a
 * SHA-256 hash (`EDGE_CREDENTIAL_SHA256`). Nothing a device holds opens these routes: an inbox
 * header nobody here can open must stay mail for a key that has not synced yet, never junk
 * anyone could have written (threat model T-ML-13).
 *
 * @param credentialSha256 the hash of the edge's credential, or `null`: then no caller is the edge,
 *   and the edge routes answer 401 to everyone.
 */
class EdgeAuth(private val credentialSha256: ByteArray?) {

    /** True when the call carries the edge's credential; otherwise answers 401 and returns false. */
    suspend fun requireEdge(call: ApplicationCall): Boolean {
        val presented = call.request.headers[EDGE_HEADER]?.takeIf { it.isNotBlank() }
        if (presented != null && credentialSha256 != null &&
            MessageDigest.isEqual(sha256(presented.encodeToByteArray()), credentialSha256)
        ) {
            return true
        }
        call.respond(HttpStatusCode.Unauthorized, mapOf("error" to "edge_credential_required"))
        return false
    }

    companion object {
        const val EDGE_HEADER = "X-Edge-Credential"

        /** Dev mode only, when no hash is configured: the credential `./gradlew :mail-test-edge:run` sends. */
        const val DEV_EDGE_CREDENTIAL = "dev-edge"

        fun fromConfig(config: MailServerConfig): EdgeAuth {
            val hash = config.edgeCredentialSha256Hex?.let(::hexToBytes)
                ?: if (config.devMode) sha256(DEV_EDGE_CREDENTIAL.encodeToByteArray()) else null
            return EdgeAuth(hash)
        }

        fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

        private fun hexToBytes(hex: String): ByteArray {
            val clean = hex.trim().lowercase()
            require(clean.length == 64 && clean.all { it in '0'..'9' || it in 'a'..'f' }) {
                "EDGE_CREDENTIAL_SHA256 must be 64 hex characters."
            }
            return ByteArray(32) { clean.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        }
    }
}
