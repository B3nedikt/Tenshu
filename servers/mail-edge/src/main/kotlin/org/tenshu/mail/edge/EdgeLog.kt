package org.tenshu.mail.edge

import org.slf4j.LoggerFactory

/**
 * Every line the edge logs (§3.10 *Logging*): the client's address and the outcome, and nothing
 * else. ⚠⚠ No address, subject, message id, inbox id or key id ever reaches a line: this object
 * takes no argument that could hold one, and a failure is logged by its exception's class name
 * alone, since an exception's message can carry a URL with an inbox id in it. `EdgeLoggingTest`
 * pins it.
 */
object EdgeLog {
    private val log = LoggerFactory.getLogger("org.tenshu.mail.edge")

    /** A transaction ended with [reply]: delivered, refused or deferred. */
    fun outcome(clientAddress: String?, reply: SmtpReply) {
        log.info("transaction client={} outcome={}", clientOf(clientAddress), reply.code)
    }

    /** A recipient was refused at `RCPT` with [reply]. */
    fun recipientRefused(clientAddress: String?, reply: SmtpReply) {
        log.info("recipient client={} outcome={}", clientOf(clientAddress), reply.code)
    }

    /** Something unforeseen went wrong; the sender got a `4xx`. */
    fun failure(clientAddress: String?, error: Throwable) {
        log.warn("failure client={} cause={}", clientOf(clientAddress), error::class.java.simpleName)
    }

    fun started(config: EdgeConfig, port: Int) {
        log.info("mail edge listening on {}:{} for {}, {} recipients at most", config.bindHost, port, config.domain, config.maxRecipients)
    }

    fun busy() {
        log.warn("session refused: too many sessions")
    }

    /** The client's address as Postfix named it, reduced to a plain IP literal or `-`. */
    private fun clientOf(address: String?): String =
        address?.takeIf { a -> a.isNotEmpty() && a.length <= 64 && a.all { it.isLetterOrDigit() || it in ".:" } } ?: "-"
}
