package org.tenshu.mail.edge

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import org.tenshu.core.common.security.createDefaultSyncCryptoManager

/**
 * The mail edge (`docs/proposals/mail-private-email-service.md` §3.10 *M1b: the plan*): the SMTP
 * server behind Postfix's `smtpd_proxy_filter`, on the edge box.
 *
 * Environment: `EDGE_CREDENTIAL` and `MAIL_SERVER_URL` (required on a real box), `RSPAMD_URL`,
 * `MAIL_DOMAIN`, `BIND_HOST`, `PORT`, `EDGE_HOSTNAME`, `MAX_RECIPIENTS`, `DELIVERY_DEADLINE_MS`,
 * `IDLE_TIMEOUT_MS`, `MAX_SESSIONS`, `MAX_CONCURRENT_DELIVERIES`, `FLOOD_CAP_PER_HOUR`,
 * `FLOOD_CAP_MIB_PER_HOUR`, and `DEV_MODE` for tests only
 * ([EdgeConfig.fromEnv]).
 *
 * ⚠⚠ Run it with `-XX:-CreateCoredumpOnCrash` and no heap dump on out-of-memory: its heap holds
 * plaintext mail (§3.10 *The shape*). The container test's launcher does.
 */
fun main() {
    val config = EdgeConfig.fromEnv()
    val http = HttpClient(CIO) {
        install(HttpTimeout) {
            connectTimeoutMillis = 10_000
            // One call may not use more than the whole delivery's deadline; that deadline bounds the sum.
            requestTimeoutMillis = config.deliveryDeadlineMs
            socketTimeoutMillis = 60_000
        }
        expectSuccess = false
    }
    val mailServer = RestMailServer(config.mailServerUrl, http, config.edgeCredential)
    val floodCap = FloodCap(config.floodCapPerHour, config.floodCapBytesPerHour)
    val delivery = Delivery(
        config = config,
        crypto = createDefaultSyncCryptoManager(),
        spamFilter = RspamdClient(config.rspamdUrl),
        committer = mailServer,
    )
    val server = MailEdgeServer(config, mailServer, delivery, floodCap).start()
    Runtime.getRuntime().addShutdownHook(Thread { server.close() })
    Thread.currentThread().join()
}
