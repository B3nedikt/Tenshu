package org.tenshu.mail.server

/**
 * Runtime configuration of the mail server (`docs/proposals/mail-private-email-service.md` §3.5).
 *
 * | Variable | Default | Meaning |
 * |---|---|---|
 * | `DEV_MODE` | `false` | `true` accepts the `X-Dev-Sender` header in place of a token. ⚠⚠ Unset fails closed. |
 * | `BIND_HOST` | `0.0.0.0` | |
 * | `PORT` | `8080` | |
 * | `DATABASE_URL` | _(unset)_ | `jdbc:sqlite:/data/mail.db` → durable queue. ⚠⚠ Unset is in-memory: every queued message is lost on restart. |
 * | `ENTITLEMENT_ISSUER_PUBKEY` | _(unset)_ | Base64 Ed25519 public key of the commerce issuer. Required unless `DEV_MODE=true`. |
 * | `ENTITLEMENT_ISSUER_KEY_ID` | _(unset)_ | The `keyId` that key signs under; unset = the issuer's default key. |
 * | `MAX_OPEN_MAIL_PER_SENDER` | 256 | Undelivered messages one sender may have queued. |
 * | `MAX_MAIL_PER_ADDRESS` | 128 | Undelivered messages one address may hold. |
 */
data class MailServerConfig(
    val devMode: Boolean = false,
    val bindHost: String = "0.0.0.0",
    val port: Int = 8080,
    val databaseUrl: String? = null,
    val entitlementIssuerPublicKeyB64: String? = null,
    val entitlementIssuerKeyId: String? = null,
    val maxOpenMailPerSender: Int = DEFAULT_MAX_OPEN_MAIL_PER_SENDER,
    val maxMailPerAddress: Int = DEFAULT_MAX_MAIL_PER_ADDRESS,
) {
    /** Dev mode on a bind other hosts can reach: anyone on the network can send as any sender. */
    fun isDevModePubliclyExposed(): Boolean = devMode && bindHost !in LOOPBACK

    /**
     * ⚠⚠ Without an issuer key and outside dev mode nobody could ever send, and the only way to
     * notice would be a 401 on every append. Refuse to start instead.
     */
    fun validate() {
        require(devMode || entitlementIssuerPublicKeyB64 != null) {
            "ENTITLEMENT_ISSUER_PUBKEY is unset and DEV_MODE is not true: this mail server could " +
                "authenticate no sender. Set the commerce issuer's public key."
        }
        require(maxOpenMailPerSender > 0 && maxMailPerAddress > 0) { "Mailbox caps must be positive." }
    }

    companion object {
        /** 256 × 64 KiB bounds one sender at 16 MiB of queued mail. */
        const val DEFAULT_MAX_OPEN_MAIL_PER_SENDER: Int = 256
        const val DEFAULT_MAX_MAIL_PER_ADDRESS: Int = 128

        /** Cadence of the TTL sweep. Ack deletes eagerly; this collects mail nobody fetched. */
        const val GC_SWEEP_INTERVAL_MS: Long = 60L * 60L * 1_000L

        private val LOOPBACK = setOf("127.0.0.1", "::1", "localhost", "0:0:0:0:0:0:0:1")

        fun fromEnv(getenv: (String) -> String? = System::getenv): MailServerConfig {
            fun text(name: String) = getenv(name)?.takeIf { it.isNotBlank() }
            return MailServerConfig(
                // ⚠⚠ Fail CLOSED: unset or unparseable ⇒ false.
                devMode = getenv("DEV_MODE")?.toBooleanStrictOrNull() ?: false,
                bindHost = text("BIND_HOST") ?: "0.0.0.0",
                port = getenv("PORT")?.toIntOrNull() ?: 8080,
                databaseUrl = text("DATABASE_URL"),
                entitlementIssuerPublicKeyB64 = text("ENTITLEMENT_ISSUER_PUBKEY"),
                entitlementIssuerKeyId = text("ENTITLEMENT_ISSUER_KEY_ID"),
                maxOpenMailPerSender = getenv("MAX_OPEN_MAIL_PER_SENDER")?.toIntOrNull()
                    ?: DEFAULT_MAX_OPEN_MAIL_PER_SENDER,
                maxMailPerAddress = getenv("MAX_MAIL_PER_ADDRESS")?.toIntOrNull()
                    ?: DEFAULT_MAX_MAIL_PER_ADDRESS,
            )
        }
    }
}
