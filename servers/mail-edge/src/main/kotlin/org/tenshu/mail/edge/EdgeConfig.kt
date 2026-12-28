package org.tenshu.mail.edge

import org.tenshu.mail.common.MAX_INBOX_MESSAGE_BYTES
import org.tenshu.mail.common.MailAddressRules

/**
 * The edge's configuration, from the environment ([fromEnv]).
 *
 * @property bindHost where Postfix's `smtpd_proxy_filter` connects: loopback, on the edge box.
 * @property port that port (`smtpd_proxy_filter = 127.0.0.1:10025`).
 * @property mailServerUrl the mail server's front (`https://mail.tenshu.me`). ⚠⚠ `https`, or a loopback address: the
 *   edge credential goes with every request.
 * @property devMode allows plain `http` to another host (the container test). Never set on the edge box.
 * @property edgeCredential the edge's service credential for the mail server's edge routes.
 * @property rspamdUrl rspamd's normal worker, over loopback.
 * @property domain the domain this edge receives for; any other is refused as relaying.
 * @property hostname the name in the greeting and the EHLO reply.
 * @property maxRecipients recipients per message (RFC 5321 asks for at least 100).
 * @property maxMessageBytes the size limit (D11), the same as `sealInboxDelivery`'s.
 * @property deliveryDeadlineMs from the end of `DATA` to the reply. ⚠ Below Postfix's
 *   `smtpd_proxy_timeout` (300 s): a commit that finished after Postfix gave up would become a
 *   `451` to the sender and then a duplicate.
 * @property idleTimeoutMs how long a session may send nothing. Above `smtpd_proxy_timeout`, so
 *   Postfix, which watches its own client, gives up first.
 * @property maxSessions sessions at once; one past it gets `421` and is closed.
 * @property maxConcurrentDeliveries messages sealed and committed at once; the rest wait, within
 *   their deadline. Each holds about two sealed copies of its message besides the message itself.
 * @property messageMemoryBytes the message bytes every session together may hold while reading
 *   `DATA` and waiting for a delivery ([MessageMemory]); past it a message is deferred with
 *   [Replies.EDGE_BUSY]. ⚠⚠ Size the heap from it: `-Xmx` at least `2 × messageMemoryBytes +
 *   3 × maxConcurrentDeliveries × maxMessageBytes + 8 × maxMessageBytes + 256 KiB × maxSessions` (a message
 *   is copied once when its last line arrives; the third term is the one message [AttachmentCheck] may be looking
 *   at, the last the buffers each session reads through), about 1.4 GiB at the defaults.
 * @property floodCapPerHour messages one client network may queue in one inbox per hour (threat
 *   model, inbox flooding); `0` turns it off.
 * @property floodCapBytesPerHour the bytes of those messages, a quarter of what an inbox holds by default;
 *   `0` turns it off.
 */
data class EdgeConfig(
    val bindHost: String = "127.0.0.1",
    val port: Int = 10025,
    val mailServerUrl: String = "http://127.0.0.1:8083",
    val edgeCredential: String = "dev-edge",
    val rspamdUrl: String = "http://127.0.0.1:11333",
    val domain: String = MailAddressRules.DEFAULT_DOMAIN,
    val hostname: String = "mx.tenshu.me",
    val maxRecipients: Int = 100,
    val maxMessageBytes: Long = MAX_INBOX_MESSAGE_BYTES,
    val deliveryDeadlineMs: Long = 240_000,
    val idleTimeoutMs: Long = 330_000,
    val maxSessions: Int = 200,
    val maxConcurrentDeliveries: Int = 8,
    val messageMemoryBytes: Long = 256L * 1024 * 1024,
    val floodCapPerHour: Int = 200,
    val floodCapBytesPerHour: Long = 256L * 1024 * 1024,
    val devMode: Boolean = false,
) {
    init {
        require(devMode || keepsCredentialPrivate(mailServerUrl)) { "MAIL_SERVER_URL must be https, or http on a loopback address" }
        require(maxRecipients in 1..MAX_RECIPIENTS_CAP) { "MAX_RECIPIENTS must be 1 to $MAX_RECIPIENTS_CAP" }
        require(maxMessageBytes in 1..MAX_INBOX_MESSAGE_BYTES) { "the size limit is at most what a device reads" }
        require(deliveryDeadlineMs in 1..290_000) { "the delivery deadline must sit below smtpd_proxy_timeout (300 s)" }
        require(maxSessions >= 1 && maxConcurrentDeliveries >= 1 && floodCapPerHour >= 0)
        require(floodCapBytesPerHour == 0L || floodCapBytesPerHour >= maxMessageBytes) {
            "FLOOD_CAP_MIB_PER_HOUR must hold at least one message, or be 0"
        }
        require(messageMemoryBytes >= maxMessageBytes) { "MESSAGE_MEMORY_BYTES must hold at least one message" }
        require(edgeCredential.isNotBlank()) { "EDGE_CREDENTIAL is required" }
    }

    companion object {
        /** The mail server's batch holds at most 100 items. */
        const val MAX_RECIPIENTS_CAP: Int = 100

        private const val MIB: Long = 1024 * 1024

        private fun keepsCredentialPrivate(url: String): Boolean {
            val uri = runCatching { java.net.URI(url.trim()) }.getOrNull() ?: return false
            return when (uri.scheme?.lowercase()) {
                "https" -> uri.host != null
                "http" -> uri.host?.lowercase() in setOf("127.0.0.1", "[::1]", "localhost")
                else -> false
            }
        }

        fun fromEnv(env: (String) -> String? = System::getenv): EdgeConfig {
            val defaults = EdgeConfig()
            fun int(name: String, default: Int) = env(name)?.trim()?.takeIf { it.isNotEmpty() }?.toInt() ?: default
            fun long(name: String, default: Long) = env(name)?.trim()?.takeIf { it.isNotEmpty() }?.toLong() ?: default
            fun str(name: String, default: String) = env(name)?.trim()?.takeIf { it.isNotEmpty() } ?: default
            return EdgeConfig(
                bindHost = str("BIND_HOST", defaults.bindHost),
                port = int("PORT", defaults.port),
                mailServerUrl = str("MAIL_SERVER_URL", defaults.mailServerUrl),
                // ⚠ No silent default outside development: the mail server refuses `dev-edge` unless it
                // runs in DEV_MODE, so a box that forgot the secret fails every RCPT with 451, loudly.
                edgeCredential = str("EDGE_CREDENTIAL", defaults.edgeCredential),
                rspamdUrl = str("RSPAMD_URL", defaults.rspamdUrl),
                domain = str("MAIL_DOMAIN", defaults.domain).lowercase(),
                hostname = str("EDGE_HOSTNAME", defaults.hostname),
                maxRecipients = int("MAX_RECIPIENTS", defaults.maxRecipients),
                deliveryDeadlineMs = long("DELIVERY_DEADLINE_MS", defaults.deliveryDeadlineMs),
                idleTimeoutMs = long("IDLE_TIMEOUT_MS", defaults.idleTimeoutMs),
                maxSessions = int("MAX_SESSIONS", defaults.maxSessions),
                maxConcurrentDeliveries = int("MAX_CONCURRENT_DELIVERIES", defaults.maxConcurrentDeliveries),
                messageMemoryBytes = long("MESSAGE_MEMORY_BYTES", defaults.messageMemoryBytes),
                floodCapPerHour = int("FLOOD_CAP_PER_HOUR", defaults.floodCapPerHour),
                floodCapBytesPerHour = Math.multiplyExact(
                    long("FLOOD_CAP_MIB_PER_HOUR", defaults.floodCapBytesPerHour / MIB),
                    MIB,
                ),
                devMode = str("DEV_MODE", "false").toBoolean(),
            )
        }
    }
}
