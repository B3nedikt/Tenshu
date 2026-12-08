package org.tenshu.mail.server

import java.util.Base64
import org.tenshu.core.common.security.BouncyCastleEd25519Backend
import org.tenshu.core.common.security.EntitlementTokenClaims
import org.tenshu.core.common.security.encodeEntitlementToken

/** A real Ed25519 issuer for tests: tokens are signed and verified with the production backend. */
class TestIssuer(seedText: String = "mail-server-test-issuer") {
    private val ed25519 = BouncyCastleEd25519Backend()
    private val seed = seedText.encodeToByteArray().copyOf(32)

    val publicKeyB64: String = Base64.getEncoder().encodeToString(ed25519.derivePublicKey(seed))

    fun token(
        ownerId: String? = "owner-alice",
        accountWitness: String? = "witness-alice",
        issuedAtSec: Long = NOW_SEC - 10,
        expiresAtSec: Long = NOW_SEC + 600,
    ): String = encodeEntitlementToken(
        EntitlementTokenClaims(
            ownerId = ownerId,
            tier = "tenshu.drive.free",
            quotaBytes = 1,
            issuedAtSec = issuedAtSec,
            expiresAtSec = expiresAtSec,
            accountWitness = accountWitness,
        ),
    ) { message -> ed25519.sign(seed, message) }

    companion object {
        const val NOW_MS: Long = 1_800_000_000_000L
        const val NOW_SEC: Long = NOW_MS / 1000
    }
}

fun devConfig(
    maxOpenMailPerSender: Int = MailServerConfig.DEFAULT_MAX_OPEN_MAIL_PER_SENDER,
    maxMailPerAddress: Int = MailServerConfig.DEFAULT_MAX_MAIL_PER_ADDRESS,
) = MailServerConfig(
    devMode = true,
    bindHost = "127.0.0.1",
    maxOpenMailPerSender = maxOpenMailPerSender,
    maxMailPerAddress = maxMailPerAddress,
)
