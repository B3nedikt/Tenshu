package org.tenshu.mail.edge

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.net.SocketTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.tenshu.mail.common.canonicalMailAddress

/**
 * One SMTP session from Postfix's `smtpd_proxy_filter` (§3.10 *How a message passes the edge*,
 * step 2, and *M1b-0 as built*).
 *
 * Postfix opens it when its client sends `MAIL FROM`, sends `EHLO`, then `XFORWARD` with the real
 * client's address, name and `HELO`, then relays the client's `MAIL`, each `RCPT` its own checks
 * passed, and `DATA` with the message as it arrives, and passes every reply of this session back
 * to its client. This session answers `RCPT` and `DATA` itself and forwards nothing, so Postfix
 * writes no queue file.
 *
 * ⚠⚠ The message is held in this session's memory only, from the first `DATA` line until the reply,
 * then dropped. Nothing here opens a file.
 * ⚠ Postfix does not pipeline to a proxy filter, but nothing here relies on that: each command is
 * read and answered in order.
 */
class SmtpSession(
    private val socket: Socket,
    private val config: EdgeConfig,
    private val registry: EdgeRegistry,
    private val delivery: Delivery,
    private val floodCap: FloodCap,
) {
    private val input: InputStream = BufferedInputStream(socket.getInputStream(), 64 * 1024)
    private val output: OutputStream = socket.getOutputStream()

    // XFORWARD's attributes: the real client, as Postfix saw it.
    private var clientAddress: String? = null
    private var clientName: String? = null
    private var helo: String? = null

    // The transaction.
    private var mailFrom: String? = null
    private var declaredSize = 0L
    private val recipients = ArrayList<AcceptedRecipient>()

    fun run() {
        try {
            socket.soTimeout = config.idleTimeoutMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            reply(Replies.greeting(config.hostname))
            while (true) {
                val line = readLine() ?: return
                if (line === TOO_LONG) {
                    reply(Replies.LINE_TOO_LONG)
                    continue
                }
                if (!handle(line)) return
            }
        } catch (e: SocketTimeoutException) {
            runCatching { reply(Replies.TIMEOUT) }
        } catch (e: java.io.IOException) {
            // Postfix or its client went away: the transaction is dropped, and nothing was committed
            // unless the batch commit had returned, which is the duplicate side (§3.10 *Known limits*).
        } catch (e: Exception) {
            // Anything else ends the session too, logged by class name only, like every edge failure.
            EdgeLog.failure(clientAddress, e)
        } finally {
            resetTransaction()
            runCatching { socket.close() }
        }
    }

    /** Answers one command line; `false` ends the session. */
    private fun handle(line: String): Boolean {
        val verb = line.substringBefore(' ').uppercase()
        val argument = line.substringAfter(' ', "").trim()
        when (verb) {
            "EHLO" -> {
                resetTransaction()
                replyMulti(
                    250,
                    listOf(
                        config.hostname,
                        "SIZE ${config.maxMessageBytes}",
                        "8BITMIME",
                        "ENHANCEDSTATUSCODES",
                        "XFORWARD NAME ADDR PORT PROTO HELO IDENT SOURCE",
                    ),
                )
            }
            "HELO" -> {
                resetTransaction()
                reply(Replies.ehlo(config.hostname))
            }
            "XFORWARD" -> xforward(argument)
            "MAIL" -> mail(argument)
            "RCPT" -> rcpt(argument)
            "DATA" -> return data()
            "RSET" -> {
                resetTransaction()
                reply(Replies.OK)
            }
            "NOOP" -> reply(Replies.OK)
            "QUIT" -> {
                reply(Replies.BYE)
                return false
            }
            "VRFY", "EXPN", "BDAT", "STARTTLS", "AUTH", "ETRN", "TURN" -> reply(Replies.NOT_IMPLEMENTED)
            else -> reply(Replies.UNRECOGNIZED)
        }
        return true
    }

    private fun xforward(argument: String) {
        if (mailFrom != null) return reply(Replies.BAD_SEQUENCE)
        for (pair in argument.split(' ').filter { it.isNotEmpty() }) {
            val name = pair.substringBefore('=').uppercase()
            val value = xtextDecode(pair.substringAfter('=', ""))
            val known = value.takeUnless { it.isEmpty() || it.startsWith("[UNAVAILABLE]") || it.startsWith("[TEMPUNAVAIL]") }
            when (name) {
                "ADDR" -> clientAddress = known?.removePrefix("IPv6:")
                "NAME" -> clientName = known
                "HELO" -> helo = known
            }
        }
        reply(Replies.OK)
    }

    private fun mail(argument: String) {
        if (mailFrom != null) return reply(Replies.BAD_SEQUENCE)
        if (!argument.startsWith("FROM:", ignoreCase = true)) return reply(Replies.SYNTAX)
        val (path, params) = splitPath(argument.substring(5)) ?: return reply(Replies.BAD_SENDER)
        val size = params.firstOrNull { it.startsWith("SIZE=", ignoreCase = true) }?.substring(5)?.toLongOrNull()
        if (size != null && size > config.maxMessageBytes) return reply(Replies.TOO_BIG)
        val sender = pathAddress(path) ?: return reply(Replies.BAD_SENDER)
        if (sender.length > MAX_ADDRESS_LENGTH) return reply(Replies.BAD_SENDER)
        mailFrom = sender
        declaredSize = size ?: 0
        reply(Replies.SENDER_OK)
    }

    private fun rcpt(argument: String) {
        if (mailFrom == null) return reply(Replies.BAD_SEQUENCE)
        if (!argument.startsWith("TO:", ignoreCase = true)) return reply(Replies.SYNTAX)
        val (path, _) = splitPath(argument.substring(3)) ?: return reply(Replies.BAD_RECIPIENT)
        var address = pathAddress(path)?.takeIf { it.isNotEmpty() } ?: return reply(Replies.BAD_RECIPIENT)
        // RFC 5321 §4.5.1: a bare `postmaster` is this domain's postmaster.
        if (address.equals("postmaster", ignoreCase = true)) address = "postmaster@${config.domain}"
        if (address.length > MAX_ADDRESS_LENGTH || '@' !in address) return reply(Replies.BAD_RECIPIENT)
        if (!address.substringAfterLast('@').equals(config.domain, ignoreCase = true)) return refuseRecipient(Replies.RELAY_DENIED)
        if (recipients.size >= config.maxRecipients) return refuseRecipient(Replies.TOO_MANY_RECIPIENTS)
        val canonical = canonicalMailAddress(address) ?: return refuseRecipient(Replies.UNKNOWN_RECIPIENT)
        // One copy per registered address: `ana.b@` and `anab@` in one message are one delivery.
        if (recipients.any { it.canonical == canonical }) return reply(Replies.RECIPIENT_OK)
        val registration = try {
            runBlocking { registry.lookup(canonical) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: EdgeUnavailable) {
            return refuseRecipient(Replies.REGISTRY_UNAVAILABLE)
        } ?: return refuseRecipient(Replies.UNKNOWN_RECIPIENT)
        if (!floodCap.reserve(clientAddress, registration.inboxId, declaredSize)) return refuseRecipient(Replies.FLOOD_CAP)
        recipients += AcceptedRecipient(address, canonical, registration)
        reply(Replies.RECIPIENT_OK)
    }

    private fun data(): Boolean {
        if (mailFrom == null) {
            reply(Replies.BAD_SEQUENCE)
            return true
        }
        if (recipients.isEmpty()) {
            reply(Replies.NO_VALID_RECIPIENTS)
            return true
        }
        reply(Replies.START_DATA)
        val raw = readData() ?: return false
        var claimed = 0L
        val fullInboxes = HashSet<String>()
        val outcome = when {
            raw === OVERSIZE -> Replies.TOO_BIG
            raw === BUSY -> Replies.EDGE_BUSY
            else -> try {
                // ⚠ The whole message: one `DATA` has one answer. A sender that declares its size is told at `RCPT`
                // instead, for the one recipient.
                if (!floodCap.claim(clientAddress, recipients.map { it.registration.inboxId }, raw.size.toLong())) {
                    Replies.FLOOD_CAP
                } else {
                    claimed = raw.size.toLong()
                    val facts = SessionFacts(clientAddress, clientName, helo, mailFrom!!, recipients.map { it.rcptTo })
                    runBlocking {
                        delivery.deliver(facts, recipients.toList(), raw) { full ->
                            if (full != null) fullInboxes += full else recipients.mapTo(fullInboxes) { it.registration.inboxId }
                        }
                    }
                }
            } finally {
                delivery.messageMemory.release(raw.size.toLong())
            }
        }
        EdgeLog.outcome(clientAddress, outcome)
        // ⚠ A full inbox counts too: finding out costs the mail server as much as a delivery, so a network may not
        // ask without end. ⚠⚠ That inbox alone: a stranger naming its own full inbox beside a user's would
        // otherwise use up what the network may send the user, and the user would see nothing.
        resetTransaction(claimedBytes = claimed) { outcome == Replies.DELIVERED || it in fullInboxes }
        reply(outcome)
        return true
    }

    /**
     * The message, dot-unstuffed, up to the line that is a single `.`; `null` when the connection
     * ends first. Past the size limit it is [OVERSIZE], and past what every session together may hold
     * ([MessageMemory]) it is [BUSY]: either way the rest is read and dropped, so the session can still
     * answer. ⚠⚠ A message it returns is charged to [Delivery.messageMemory] at its exact size, and the
     * caller releases it; on every other way out, a timeout included, nothing stays charged.
     *
     * Lines are read in pieces of at most [DATA_PIECE_BYTES], so a line without an end cannot grow a
     * buffer past the limit.
     */
    private fun readData(): ByteArray? {
        val message = MessageBuffer(delivery.messageMemory, config.maxMessageBytes)
        try {
            var refused: ByteArray? = null
            val piece = ByteArrayOutputStream(1024)
            var atLineStart = true
            while (true) {
                piece.reset()
                val lineEnded = readRawLine(piece, DATA_PIECE_BYTES) ?: return null
                val bytes = piece.toByteArray()
                var from = 0
                if (atLineStart) {
                    val content = if (bytes.size >= 2 && bytes[bytes.size - 2] == CR) bytes.size - 2 else if (bytes.isNotEmpty() && bytes.last() == LF) bytes.size - 1 else bytes.size
                    if (lineEnded && content == 1 && bytes[0] == DOT) break
                    if (bytes.isNotEmpty() && bytes[0] == DOT) from = 1
                }
                atLineStart = lineEnded
                if (refused != null) continue
                refused = when (message.add(bytes, from)) {
                    MessageBuffer.Added.YES -> null
                    MessageBuffer.Added.TOO_BIG -> OVERSIZE
                    MessageBuffer.Added.NO_MEMORY -> BUSY
                }
                if (refused != null) message.discard()
            }
            return refused ?: message.take()
        } finally {
            message.discard()
        }
    }

    /**
     * Appends one line, its CRLF or LF included, to [into], or its first [max] bytes: `true` when the
     * line ended, `false` when [max] bytes were read first, `null` at the end of the stream.
     */
    private fun readRawLine(into: ByteArrayOutputStream, max: Int): Boolean? {
        while (true) {
            val b = input.read()
            if (b < 0) return null
            into.write(b)
            if (b == LF.toInt()) return true
            if (into.size() >= max) return false
        }
    }

    /** One command line without its line end, [TOO_LONG] past the limit, `null` at the end of the stream. */
    private fun readLine(): String? {
        val bytes = ByteArrayOutputStream(256)
        var tooLong = false
        while (true) {
            val b = input.read()
            if (b < 0) return null
            if (b == LF.toInt()) break
            if (bytes.size() >= MAX_COMMAND_LINE) tooLong = true else bytes.write(b)
        }
        if (tooLong) return TOO_LONG
        return bytes.toString(Charsets.UTF_8).removeSuffix("\r")
    }

    private fun refuseRecipient(reply: SmtpReply) {
        EdgeLog.recipientRefused(clientAddress, reply)
        reply(reply)
    }

    /** Ends the transaction, settling each recipient's flood-cap place: it stays taken only where its inbox is [counted]. */
    private fun resetTransaction(claimedBytes: Long = 0, counted: (inboxId: String) -> Boolean = { false }) {
        recipients.forEach { floodCap.settle(clientAddress, it.registration.inboxId, counted(it.registration.inboxId), claimedBytes) }
        mailFrom = null
        declaredSize = 0
        recipients.clear()
    }

    private fun reply(reply: SmtpReply) {
        output.write((reply.line() + "\r\n").toByteArray(Charsets.UTF_8))
        output.flush()
    }

    private fun replyMulti(code: Int, lines: List<String>) {
        val text = lines.mapIndexed { i, l -> if (i < lines.size - 1) "$code-$l" else "$code $l" }.joinToString("\r\n", postfix = "\r\n")
        output.write(text.toByteArray(Charsets.UTF_8))
        output.flush()
    }

    internal companion object {
        const val MAX_COMMAND_LINE = 4096
        const val MAX_ADDRESS_LENGTH = 254
        const val CR: Byte = '\r'.code.toByte()
        const val LF: Byte = '\n'.code.toByte()
        const val DOT: Byte = '.'.code.toByte()

        // Sentinels compared by identity.
        val TOO_LONG = String(charArrayOf('\u0000'))
        val OVERSIZE = ByteArray(0)
        val BUSY = ByteArray(0)

        /** The most of one `DATA` line read at once; a longer line is read in several pieces. */
        const val DATA_PIECE_BYTES = 64 * 1024

        /**
         * `<path> params…` into the path and its parameters. A path without angle brackets is taken
         * up to the first space, as Postfix takes it from a lax client; `null` for an unclosed `<`.
         * A `>` or a space inside a quoted local part (`<"a b>"@example.org>`) belongs to the path.
         */
        fun splitPath(text: String): Pair<String, List<String>>? {
            val t = text.trim()
            if (!t.startsWith("<")) {
                val path = t.substringBefore(' ')
                return path to t.substringAfter(' ', "").split(' ').filter { it.isNotEmpty() }
            }
            val close = indexOutsideQuotes(t, '>')
            if (close < 0) return null
            val params = t.substring(close + 1).trim().split(' ').filter { it.isNotEmpty() }
            return t.substring(1, close) to params
        }

        /**
         * The mailbox of a path, without a source route (`@a,@b:user@d`): `""` for the null path.
         *
         * ⚠⚠ ASCII only, as `EHLO` offers no `SMTPUTF8`: rspamd is told the sender in an HTTP header, which cannot
         * carry anything else. Refused here the sender learns at once; later it would be deferred for days.
         */
        fun pathAddress(path: String): String? {
            val p = path.trim()
            if (p.isEmpty()) return ""
            val mailbox = if (p.startsWith("@")) p.substringAfter(':', "") else p
            if (mailbox.isEmpty() || mailbox.any { it.code !in 0x20..0x7E }) return null
            if (indexOutsideQuotes(mailbox, ' ') >= 0) return null
            return mailbox
        }

        /** The first [wanted] in [text] that is not inside a quoted string, or -1. */
        private fun indexOutsideQuotes(text: String, wanted: Char): Int {
            var quoted = false
            var i = 0
            while (i < text.length) {
                val c = text[i]
                when {
                    quoted && c == '\\' -> i++
                    c == '"' -> quoted = !quoted
                    !quoted && c == wanted -> return i
                }
                i++
            }
            return -1
        }

        /** RFC 3461 xtext: `+XX` is the byte XX. */
        fun xtextDecode(value: String): String {
            if ('+' !in value) return value
            val out = StringBuilder()
            var i = 0
            while (i < value.length) {
                val c = value[i]
                if (c == '+' && i + 2 < value.length) {
                    val hex = value.substring(i + 1, i + 3).toIntOrNull(16)
                    if (hex != null) {
                        out.append(hex.toChar())
                        i += 3
                        continue
                    }
                }
                out.append(c)
                i++
            }
            return out.toString()
        }
    }
}
