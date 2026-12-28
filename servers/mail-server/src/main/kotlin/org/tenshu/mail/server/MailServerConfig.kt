package org.tenshu.mail.server

import org.tenshu.mail.server.inbox.AddressRegistry
import org.tenshu.mail.server.inbox.MailInboxLimits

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
 * | `MAX_INBOX_MESSAGES` | 1000 | Unacked messages one inbox may hold (§3.10); the edge's commit gets 429 past it. |
 * | `MAX_INBOX_MIB` | 1024 | MiB of unacked messages one inbox may hold; past it the edge gets 429 and tells the sender to retry. ⚠ At least 27, or the largest message never arrives. |
 * | `EDGE_CREDENTIAL_SHA256` | _(unset)_ | Hex SHA-256 of the mail edge's service credential (§3.10). Unset: no caller is the edge, except `dev-edge` in `DEV_MODE`. |
 * | `READ_RATE_LIMIT_PER_MINUTE` | 600 | Anonymous reads (a mailbox or inbox listing, a chunk) per client address (IPv6: per /64) per minute. `0` = off. |
 * | `ACK_RATE_LIMIT_PER_MINUTE` | 120 | Anonymous acks per client address per minute. `0` = off. |
 * | `MIN_FREE_DISK_MIB` | 512 | Free MiB to keep on the volume holding `mail.db`; under it new mail gets `507` and `/health` fails. `0` = no floor. |
 * | `MAIL_DOMAIN` | `tenshu.me`; `tenshu.example` in `DEV_MODE` | The one domain an account may claim an address on (§3.10 *The registry, bound to accounts*). |
 * | `MAX_NEW_ADDRESSES_PER_YEAR` | 3 | New addresses one account may register in 365 days; taking its own back within 30 days is not a new one. `0` = no limit. |
 * | `RESERVED_ADDRESS_NAMES` | _(empty)_ | Comma-separated names refused on top of `MailAddressRules.RESERVED`, compared in canonical form. |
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
    val edgeCredentialSha256Hex: String? = null,
    val maxMessagesPerInbox: Int = DEFAULT_MAX_MESSAGES_PER_INBOX,
    val maxInboxMib: Int = DEFAULT_MAX_INBOX_MIB,
    val readRateLimitPerMinute: Int = DEFAULT_READ_RATE_LIMIT_PER_MINUTE,
    val ackRateLimitPerMinute: Int = DEFAULT_ACK_RATE_LIMIT_PER_MINUTE,
    /** See [org.tenshu.mail.server.storage.DiskFloor]. No effect without [databaseUrl]. */
    val minFreeDiskMib: Int = DEFAULT_MIN_FREE_DISK_MIB,
    /** `null`: [DEFAULT_MAIL_DOMAIN], or [DEV_MAIL_DOMAIN] in dev mode. Read it through [claimableDomain]. */
    val mailDomain: String? = null,
    /** Canonical local parts refused on top of the built-in list ([reservedNamesOf]). */
    val reservedAddressNames: Set<String> = emptySet(),
    /** See [AddressRegistry.RegisterResult.YearlyLimit]. */
    val maxNewAddressesPerYear: Int = AddressRegistry.DEFAULT_MAX_NEW_PER_YEAR,
) {
    /**
     * The domain addresses are claimed on. ⚠ The local stack and the test edge keep
     * [DEV_MAIL_DOMAIN], so no test ever claims a name on the real domain.
     */
    val claimableDomain: String
        get() = mailDomain?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: if (devMode) DEV_MAIL_DOMAIN else DEFAULT_MAIL_DOMAIN

    internal val inboxLimits: MailInboxLimits
        get() = MailInboxLimits(maxMessagesPerInbox = maxMessagesPerInbox, maxBytesPerInbox = maxInboxMib.toLong() shl 20)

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
        require(maxOpenMailPerSender > 0 && maxMailPerAddress > 0 && maxMessagesPerInbox > 0) { "Mailbox caps must be positive." }
        require(maxInboxMib >= MIN_INBOX_MIB) { "MAX_INBOX_MIB must be a whole number of MiB, at least $MIN_INBOX_MIB: the largest message." }
        require(maxNewAddressesPerYear >= 0) { "MAX_NEW_ADDRESSES_PER_YEAR must be a whole number, 0 for no limit." }
        require(minFreeDiskMib >= 0) { "MIN_FREE_DISK_MIB must be a whole number of MiB, 0 for none." }
    }

    companion object {
        /** 256 × 64 KiB bounds one sender at 16 MiB of queued mail. */
        const val DEFAULT_MAX_OPEN_MAIL_PER_SENDER: Int = 256
        const val DEFAULT_MAX_MAIL_PER_ADDRESS: Int = 128

        /** Unacked internet mail one inbox may hold: a month of a busy inbox nobody drains. */
        const val DEFAULT_MAX_MESSAGES_PER_INBOX: Int = 1_000

        const val DEFAULT_MAX_INBOX_MIB: Int = 1_024

        /** The largest message, sealed, rounded up. */
        const val MIN_INBOX_MIB: Int = 27

        /**
         * Anonymous reads per client per minute. A drain of one ordinary message is a listing and a
         * chunk; a full inbox (1 GiB, or 1,000 messages) drains over several polls, since a
         * throttled drain keeps what it wrote and resumes on the next one. Several devices behind one
         * NAT share the budget.
         */
        const val DEFAULT_READ_RATE_LIMIT_PER_MINUTE: Int = 600

        /** Anonymous acks per client per minute. A drain acks once per inbox. */
        const val DEFAULT_ACK_RATE_LIMIT_PER_MINUTE: Int = 120

        const val DEFAULT_MIN_FREE_DISK_MIB: Int = 512

        /** Cadence of the TTL sweep. Ack deletes eagerly; this collects mail nobody fetched. */
        const val GC_SWEEP_INTERVAL_MS: Long = 60L * 60L * 1_000L

        const val DEFAULT_MAIL_DOMAIN: String = org.tenshu.mail.common.MailAddressRules.DEFAULT_DOMAIN
        const val DEV_MAIL_DOMAIN: String = "tenshu.example"

        /** `RESERVED_ADDRESS_NAMES` as canonical local parts: `ad.min` names `admin`. */
        fun reservedNamesOf(text: String?): Set<String> =
            text.orEmpty().split(',').map { name -> name.trim().lowercase().substringBefore('@').filterNot { it in org.tenshu.mail.common.MailAddressRules.SEPARATORS } }
                .filter { it.isNotEmpty() }.toSet()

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
                edgeCredentialSha256Hex = text("EDGE_CREDENTIAL_SHA256"),
                maxMessagesPerInbox = getenv("MAX_INBOX_MESSAGES")?.toIntOrNull()
                    ?: DEFAULT_MAX_MESSAGES_PER_INBOX,
                // ⚠ A typing error is refused ([validate]), as `MIN_FREE_DISK_MIB`'s is.
                maxInboxMib = text("MAX_INBOX_MIB")?.let { it.trim().toIntOrNull() ?: -1 } ?: DEFAULT_MAX_INBOX_MIB,
                readRateLimitPerMinute = getenv("READ_RATE_LIMIT_PER_MINUTE")?.toIntOrNull()
                    ?: DEFAULT_READ_RATE_LIMIT_PER_MINUTE,
                ackRateLimitPerMinute = getenv("ACK_RATE_LIMIT_PER_MINUTE")?.toIntOrNull()
                    ?: DEFAULT_ACK_RATE_LIMIT_PER_MINUTE,
                // ⚠ A typing error is refused ([validate]): as the default it would be a floor nobody chose, unseen.
                minFreeDiskMib = text("MIN_FREE_DISK_MIB")?.let { it.trim().toIntOrNull() ?: -1 } ?: DEFAULT_MIN_FREE_DISK_MIB,
                maxNewAddressesPerYear = text("MAX_NEW_ADDRESSES_PER_YEAR")?.let { it.trim().toIntOrNull() ?: -1 }
                    ?: AddressRegistry.DEFAULT_MAX_NEW_PER_YEAR,
                mailDomain = text("MAIL_DOMAIN"),
                reservedAddressNames = reservedNamesOf(getenv("RESERVED_ADDRESS_NAMES")),
            )
        }
    }
}
