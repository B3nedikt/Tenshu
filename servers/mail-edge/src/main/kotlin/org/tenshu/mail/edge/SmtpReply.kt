package org.tenshu.mail.edge

/** One SMTP reply: a code, an RFC 3463 enhanced status (or none) and a fixed text. */
data class SmtpReply(val code: Int, val enhanced: String?, val text: String) {

    val isPermanent: Boolean get() = code in 500..599
    val isTemporary: Boolean get() = code in 400..499

    /** The reply line, without its CRLF. */
    fun line(): String = if (enhanced == null) "$code $text" else "$code $enhanced $text"
}

/**
 * Every reply the edge gives (§3.10 *How a message passes the edge*, and *M1b-2 as built*). Each is
 * pinned by `SmtpReplyMappingTest` over a real socket, and the ones Postfix passes on are pinned
 * again through Postfix by `PostfixContainerTest`.
 *
 * ⚠⚠ The texts are fixed: none carries an address, a message id or an inbox id, so nothing Postfix
 * logs from a reply can either.
 *
 * ⚠⚠ The `5xx` answers that refuse mail are exactly [UNKNOWN_RECIPIENT], [RELAY_DENIED],
 * [TOO_BIG], [SPAM], [MULTIPLE_FROM] and [TOO_MANY_ATTACHMENTS], each given in the session. Every failure before the
 * commit is a `4xx`, so the sender keeps the message and retries. The other `5xx` here refuse a
 * command, never a message.
 */
object Replies {
    fun greeting(hostname: String) = SmtpReply(220, null, "$hostname ESMTP")
    fun ehlo(hostname: String) = SmtpReply(250, null, hostname)

    val OK = SmtpReply(250, "2.0.0", "Ok")
    val SENDER_OK = SmtpReply(250, "2.1.0", "Ok")
    val RECIPIENT_OK = SmtpReply(250, "2.1.5", "Ok")
    val START_DATA = SmtpReply(354, null, "End data with <CR><LF>.<CR><LF>")

    /** ⚠⚠ Only after the batch commit returned: every recipient's header and chunks are committed. */
    val DELIVERED = SmtpReply(250, "2.0.0", "Ok: delivered")
    val BYE = SmtpReply(221, "2.0.0", "Bye")

    // Refused in the session, for good.
    /** Not registered, released or closed (a tombstone), or a local part that is no address here. */
    val UNKNOWN_RECIPIENT = SmtpReply(550, "5.1.1", "Recipient address rejected: user unknown")

    /** An address on another domain: this edge relays nothing. */
    val RELAY_DENIED = SmtpReply(550, "5.7.1", "Relay access denied")

    /** Over the size limit (D11), declared in `MAIL FROM`'s `SIZE` or found in `DATA`. */
    val TOO_BIG = SmtpReply(552, "5.3.4", "Message size exceeds fixed limit")

    /** rspamd's action is `reject`: above the reject score. */
    val SPAM = SmtpReply(550, "5.7.1", "Message refused as spam")

    /** More than one `From` header, or more than one mailbox in it (RFC 7489 §6.6.1). */
    val MULTIPLE_FROM = SmtpReply(550, "5.7.1", "Message refused: it must have exactly one From address")

    /** More attachments than a device takes in ([AttachmentCheck]). */
    val TOO_MANY_ATTACHMENTS = SmtpReply(552, "5.3.4", "Message refused: too many attachments")

    // Temporary: the sender keeps the message and retries.
    /** The mail server could not be reached, or answered something unexpected; also a missed deadline. */
    val MAIL_SERVER_UNAVAILABLE = SmtpReply(451, "4.3.0", "Temporary failure, try again later")

    /** The registry could not be reached at `RCPT`. Never "unknown": that would bounce good mail. */
    val REGISTRY_UNAVAILABLE = SmtpReply(451, "4.3.0", "Temporary failure, try again later")

    /** The registry changed between `RCPT` and `DATA` (released, rotated): nothing was committed. */
    val REGISTRY_CHANGED = SmtpReply(451, "4.3.0", "Temporary failure, try again later")

    /** rspamd could not be reached, or answered nothing usable. */
    val SPAM_CHECK_UNAVAILABLE = SmtpReply(451, "4.3.0", "Temporary failure, try again later")

    /** rspamd's action is `soft reject` (its rate limits). */
    val SOFT_REJECT = SmtpReply(451, "4.7.1", "Try again later")

    /** The mail server answered `429`: an inbox holds its cap of queued mail, or of staged bytes. */
    val MAILBOX_FULL = SmtpReply(452, "4.2.2", "Mailbox full, try again later")

    /** Every session together already holds [EdgeConfig.messageMemoryBytes] of message: defer this one. */
    val EDGE_BUSY = SmtpReply(452, "4.3.1", "Insufficient system storage, try again later")

    /** This client network already queued its hourly cap of mail in this recipient's inbox. */
    val FLOOD_CAP = SmtpReply(451, "4.7.1", "Too much mail for this recipient, try again later")

    /** Past the recipient cap: the sender sends the rest in another transaction (RFC 5321 §4.5.3.1.10). */
    val TOO_MANY_RECIPIENTS = SmtpReply(452, "4.5.3", "Too many recipients")

    /** Too many sessions at once. */
    val BUSY = SmtpReply(421, "4.3.2", "Too busy, try again later")

    /** The session sent nothing for [EdgeConfig.idleTimeoutMs]. */
    val TIMEOUT = SmtpReply(421, "4.4.2", "Timeout, closing")

    // A command refused; no message is.
    val NO_VALID_RECIPIENTS = SmtpReply(554, "5.5.1", "No valid recipients")
    val BAD_SEQUENCE = SmtpReply(503, "5.5.1", "Bad sequence of commands")
    val BAD_SENDER = SmtpReply(501, "5.1.7", "Bad sender address syntax")
    val BAD_RECIPIENT = SmtpReply(501, "5.1.3", "Bad recipient address syntax")
    val SYNTAX = SmtpReply(501, "5.5.4", "Syntax error in parameters")
    val UNRECOGNIZED = SmtpReply(500, "5.5.2", "Command unrecognized")
    val NOT_IMPLEMENTED = SmtpReply(502, "5.5.1", "Command not implemented")
    val LINE_TOO_LONG = SmtpReply(500, "5.5.6", "Line too long")

    /** The six replies that refuse a message for good. */
    val REFUSALS: Set<SmtpReply> = setOf(UNKNOWN_RECIPIENT, RELAY_DENIED, TOO_BIG, SPAM, MULTIPLE_FROM, TOO_MANY_ATTACHMENTS)
}
