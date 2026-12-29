package org.tenshu.mail.proxy.smtp

import kotlin.coroutines.cancellation.CancellationException

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import org.tenshu.mail.proxy.imap.ImapConnector
import org.tenshu.mail.proxy.imap.ImapSecurity
import org.tenshu.mail.proxy.imap.ImapTransport

/** Why an SMTP session failed (`mail-private-email-service.md` §3.11 *Sending from an account*). */
class SmtpException(val reason: Reason, val replyCode: Int? = null, message: String) : Exception(message) {
    enum class Reason {
        /** The server refused the user name or password (`535`), or offers no way to sign in. */
        AUTH_FAILED,

        /** The connection could not be protected as asked: no `STARTTLS`. */
        INSECURE,

        /** A permanent refusal (`5xx`) of the sender, a recipient or the message. Sending it again fails the same way. */
        REFUSED,

        /** A temporary refusal (`4xx`): the same message may go through later. */
        TEMPORARY,

        /** More than the server takes (its `SIZE`), or than the client sends. */
        TOO_LARGE,

        /** A reply the client cannot read, or one it did not expect. */
        PROTOCOL,

        /** The connection ended. */
        CLOSED,

        /**
         * The session broke after the whole message was handed over, before the server said whether
         * it took it: it may have been delivered. ⚠⚠ Never sent again on its own.
         */
        UNKNOWN,
    }
}

/**
 * A minimal SMTP submission client (RFC 5321, RFC 6409), our own as [org.tenshu.mail.proxy.imap.ImapClient]
 * is, over the same platform socket ([ImapConnector]).
 *
 * ⚠⚠ **Never signs in over a plain connection**: TLS from the first byte, or `STARTTLS` before
 * `AUTH`. [ImapSecurity.NONE] is only to this machine, which the connector enforces (Proton Mail
 * Bridge).
 *
 * ⚠⚠ **All recipients or none.** A recipient the server refuses ends the transaction before `DATA`,
 * so a message never goes to some of its recipients and silently not to the others.
 */
class SmtpClient private constructor(
    private val transport: ImapTransport,
    private val clientName: String,
) {
    private val buffer = ByteArray(BUFFER_BYTES)
    private var bufferStart = 0
    private var bufferEnd = 0
    private var extensions: Map<String, String> = emptyMap()
    private var closed = false
    private var authenticated = false

    /** Whether the server named [extension] in its last `EHLO` reply. */
    fun has(extension: String): Boolean = extension.uppercase() in extensions

    /** Signs in with `AUTH PLAIN`, or `AUTH LOGIN` where only that is offered. */
    @OptIn(ExperimentalEncodingApi::class)
    suspend fun login(user: String, password: String) {
        if (authenticated) return
        if (listOf(user, password).any { value -> value.any { it == '\r' || it == '\n' || it == '\u0000' } }) {
            throw SmtpException(SmtpException.Reason.AUTH_FAILED, message = "A user name or password cannot hold a line break")
        }
        val mechanisms = extensions["AUTH"].orEmpty().uppercase().split(' ').filter { it.isNotEmpty() }.toSet()
        val reply = when {
            "PLAIN" in mechanisms -> {
                val initial = Base64.encode("\u0000$user\u0000$password".encodeToByteArray())
                command("AUTH PLAIN $initial")
            }
            "LOGIN" in mechanisms -> {
                expect(command("AUTH LOGIN"), 334)
                expect(command(Base64.encode(user.encodeToByteArray())), 334)
                command(Base64.encode(password.encodeToByteArray()))
            }
            else -> throw SmtpException(SmtpException.Reason.AUTH_FAILED, message = "The server offers no way to sign in")
        }
        if (reply.code == 535 || reply.code == 534 || reply.code == 530) {
            throw SmtpException(SmtpException.Reason.AUTH_FAILED, reply.code, reply.text)
        }
        expect(reply, 235)
        authenticated = true
    }

    /**
     * Sends [message] from [from] to every one of [recipients], or to none: the whole transaction
     * is reset at the first recipient the server refuses.
     *
     * @param message the whole message, header and body; any line ending becomes CRLF and a line
     *   starting with `.` is doubled on the wire (RFC 5321 §4.5.2).
     */
    suspend fun send(from: String, recipients: List<String>, message: ByteArray) {
        require(recipients.isNotEmpty()) { "no recipients" }
        (recipients + from).forEach { address ->
            if (!isSendable(address)) throw SmtpException(SmtpException.Reason.REFUSED, message = "Not an address this client sends to")
        }
        val limit = extensions["SIZE"]?.trim()?.toLongOrNull()?.takeIf { it > 0 }
        if (message.size > MAX_MESSAGE_BYTES || (limit != null && message.size > limit)) {
            throw SmtpException(SmtpException.Reason.TOO_LARGE, message = "The message is larger than the server takes")
        }
        val size = if (limit != null || has("SIZE")) " SIZE=${message.size}" else ""
        expectSent(command("MAIL FROM:<$from>$size"))
        try {
            for (recipient in recipients.distinct()) expectSent(command("RCPT TO:<$recipient>"))
            expect(command("DATA"), 354)
        } catch (e: SmtpException) {
            // Nothing was handed over: the transaction is undone, and the session can go on.
            if (e.reason == SmtpException.Reason.REFUSED || e.reason == SmtpException.Reason.TEMPORARY) reset()
            throw e
        }
        // ⚠⚠ From the first byte of the message on, a broken session may still have delivered it.
        val reply = try {
            transport.write(dotStuffed(message))
            readReply()
        } catch (e: CancellationException) {
            close()
            throw e
        } catch (e: Exception) {
            close()
            throw SmtpException(SmtpException.Reason.UNKNOWN, message = "The session ended before the server answered the message")
        }
        expectSent(reply)
    }

    /** Ends the session politely; never throws. */
    suspend fun quit() {
        if (closed) return
        try {
            command("QUIT")
        } catch (_: Exception) {
            // Already gone: nothing to end.
        } finally {
            close()
        }
    }

    fun close() {
        if (closed) return
        closed = true
        transport.close()
    }

    private suspend fun reset() {
        try {
            command("RSET")
        } catch (_: SmtpException) {
            close()
        }
    }

    private suspend fun greet() {
        val greeting = readReply()
        if (greeting.code != 220) throw SmtpException(SmtpException.Reason.PROTOCOL, greeting.code, "The server did not greet: ${greeting.text}")
    }

    private suspend fun hello() {
        val reply = command("EHLO $clientName")
        expect(reply, 250)
        // The first line names the server; each later one is an extension and its parameters.
        extensions = reply.lines.drop(1).associate { line ->
            val words = line.trim().split(' ', limit = 2)
            words[0].uppercase() to words.getOrElse(1) { "" }
        }
    }

    private suspend fun startTls() {
        if (!has("STARTTLS")) throw SmtpException(SmtpException.Reason.INSECURE, message = "The server does not offer STARTTLS")
        expect(command("STARTTLS"), 220)
        // ⚠ Nothing read before the upgrade is kept: a reply injected into the plain stream must not
        // be read as the protected server's.
        bufferStart = 0
        bufferEnd = 0
        transport.startTls()
        hello()
    }

    private suspend fun command(line: String): Reply {
        if (closed) throw SmtpException(SmtpException.Reason.CLOSED, message = "The session is closed")
        require(line.none { it == '\r' || it == '\n' }) { "one line per command" }
        try {
            transport.write("$line\r\n".encodeToByteArray())
            return readReply()
        } catch (e: Throwable) {
            if (e !is SmtpException || e.reason == SmtpException.Reason.PROTOCOL || e.reason == SmtpException.Reason.CLOSED) close()
            throw e
        }
    }

    /** One reply: its lines (`250-…` then `250 …`), at most [MAX_REPLY_LINES] of them. */
    private suspend fun readReply(): Reply {
        val lines = mutableListOf<String>()
        var code: Int? = null
        while (true) {
            val line = readLine()
            if (line.length < 3) throw SmtpException(SmtpException.Reason.PROTOCOL, message = "A reply too short to read")
            val lineCode = line.substring(0, 3).toIntOrNull()
                ?: throw SmtpException(SmtpException.Reason.PROTOCOL, message = "A reply with no code")
            if (code != null && lineCode != code) throw SmtpException(SmtpException.Reason.PROTOCOL, message = "A reply whose lines disagree")
            code = lineCode
            val separator = line.getOrNull(3)
            lines += if (line.length > 4) line.substring(4) else ""
            if (lines.size > MAX_REPLY_LINES) throw SmtpException(SmtpException.Reason.PROTOCOL, message = "A reply longer than the client reads")
            when (separator) {
                '-' -> continue
                ' ', null -> return Reply(lineCode, lines)
                else -> throw SmtpException(SmtpException.Reason.PROTOCOL, message = "A reply line the client cannot read")
            }
        }
    }

    private suspend fun readLine(): String {
        val line = StringBuilder()
        while (true) {
            if (bufferStart == bufferEnd) {
                val read = transport.read(buffer, 0, buffer.size)
                if (read < 0) throw SmtpException(SmtpException.Reason.CLOSED, message = "The server closed the connection")
                bufferStart = 0
                bufferEnd = read
                continue
            }
            val byte = buffer[bufferStart++]
            when {
                byte == '\n'.code.toByte() -> return line.toString().removeSuffix("\r")
                line.length >= MAX_LINE_CHARS -> throw SmtpException(SmtpException.Reason.PROTOCOL, message = "A reply line longer than the client reads")
                // ⚠ Replies are ASCII; anything else is shown as `?` rather than decoded.
                else -> line.append(if (byte in 0x20..0x7e || byte == '\r'.code.toByte()) byte.toInt().toChar() else '?')
            }
        }
    }

    private fun expect(reply: Reply, code: Int) {
        if (reply.code != code) throw failure(reply)
    }

    /** A `2xx` reply, else the failure its code names. */
    private fun expectSent(reply: Reply) {
        if (reply.code !in 200..299) throw failure(reply)
    }

    private fun failure(reply: Reply): SmtpException = when (reply.code) {
        552 -> SmtpException(SmtpException.Reason.TOO_LARGE, reply.code, reply.text)
        in 500..599 -> SmtpException(SmtpException.Reason.REFUSED, reply.code, reply.text)
        in 400..499 -> SmtpException(SmtpException.Reason.TEMPORARY, reply.code, reply.text)
        else -> SmtpException(SmtpException.Reason.PROTOCOL, reply.code, reply.text)
    }

    private class Reply(val code: Int, val lines: List<String>) {
        val text: String get() = lines.joinToString(" ")
    }

    companion object {
        /** The largest message the client sends; providers take 25 to 35 MB. */
        const val MAX_MESSAGE_BYTES: Int = 40 * 1024 * 1024

        private const val BUFFER_BYTES = 8 * 1024
        private const val MAX_LINE_CHARS = 2048
        private const val MAX_REPLY_LINES = 64

        /**
         * Connects to [host] on [port] with [security], reads the greeting and says `EHLO`; after
         * `STARTTLS` too, when that is the [security]. The session is ready for [login].
         *
         * @param clientName what `EHLO` names this side as. ⚠ Never the device's host name, which often
         *   carries its owner's name: the default is an address literal that names no machine.
         */
        suspend fun connect(
            connector: ImapConnector,
            host: String,
            port: Int,
            security: ImapSecurity,
            clientName: String = ANONYMOUS_CLIENT_NAME,
        ): SmtpClient {
            val transport = connector.connect(host, port, security)
            val client = SmtpClient(transport, clientName)
            try {
                client.greet()
                client.hello()
                if (security == ImapSecurity.STARTTLS) client.startTls()
                return client
            } catch (e: Throwable) {
                client.close()
                throw e
            }
        }

        /** `[127.0.0.1]`: what `EHLO` says, so the user's machine is not named to the provider. */
        const val ANONYMOUS_CLIENT_NAME = "[127.0.0.1]"

        /**
         * Whether [address] can go in `MAIL FROM` or `RCPT TO` as it is: ASCII, one `@` with text on
         * both sides, and nothing that ends or breaks out of the angle brackets.
         */
        fun isSendable(address: String): Boolean {
            if (address.length > 254 || address.count { it == '@' } != 1) return false
            if (address.startsWith('@') || address.endsWith('@')) return false
            return address.all { it.code in 0x21..0x7e && it != '<' && it != '>' && it != '"' && it != '\\' && it != ',' }
        }

        /**
         * [message] as `DATA` carries it: every line ending CRLF, a line starting with `.` doubled,
         * and the closing `CRLF.CRLF`.
         */
        internal fun dotStuffed(message: ByteArray): ByteArray {
            // At most two bytes out per byte in, plus the closing line.
            val out = ByteArray(message.size * 2 + 5)
            var n = 0
            fun put(byte: Int) {
                out[n++] = byte.toByte()
            }
            var lineStart = true
            var i = 0
            while (i < message.size) {
                when (val byte = message[i].toInt()) {
                    '\r'.code, '\n'.code -> {
                        put('\r'.code)
                        put('\n'.code)
                        if (byte == '\r'.code && i + 1 < message.size && message[i + 1].toInt() == '\n'.code) i++
                        lineStart = true
                    }
                    else -> {
                        if (lineStart && byte == '.'.code) put('.'.code)
                        put(byte)
                        lineStart = false
                    }
                }
                i++
            }
            if (!lineStart) {
                put('\r'.code)
                put('\n'.code)
            }
            for (c in ".\r\n") put(c.code)
            return out.copyOf(n)
        }
    }
}
