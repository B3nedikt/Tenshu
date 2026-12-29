package org.tenshu.mail.proxy.imap

/** One value of an IMAP response (RFC 3501 §4 and §9). */
internal sealed interface ImapValue {
    /** An atom, a number or a flag; a section such as `BODY[]` is one atom. */
    data class Atom(val text: String) : ImapValue

    /** A quoted string or a literal, as bytes: a literal can be a message. */
    class Str(val bytes: ByteArray) : ImapValue {
        val text: String get() = bytes.decodeToString()

        override fun toString(): String = "Str(${bytes.size} bytes)"
    }

    data object Nil : ImapValue

    /** A parenthesised list. */
    data class Items(val values: List<ImapValue>) : ImapValue
}

/** The text of a string or an atom; null for `NIL` and lists. */
internal val ImapValue.string: String?
    get() = when (this) {
        is ImapValue.Atom -> text
        is ImapValue.Str -> text
        else -> null
    }

/** One response from the server. */
internal sealed interface ImapResponse {
    /** `+`: the server waits for the rest of a command. */
    data class Continuation(val text: String) : ImapResponse

    /**
     * `OK`, `NO`, `BAD`, `BYE` or `PREAUTH`, tagged when it ends a command ([tag] null when not).
     *
     * @property code what is in the brackets after the status, such as `UIDVALIDITY 3857529045`.
     */
    data class Status(val tag: String?, val status: String, val code: String?, val text: String) : ImapResponse

    /** Untagged data, such as `CAPABILITY …`, `LIST …` or `12 FETCH (…)`: every value after `*`. */
    data class Data(val values: List<ImapValue>) : ImapResponse
}

/**
 * Reads [ImapResponse]s from a server.
 *
 * ⚠⚠ The server is another provider's: what it sends is bounded by [limits] and never trusted to
 * be well formed. A response over a limit, or one that is not IMAP, throws [ImapException] with
 * [ImapException.Reason.PROTOCOL] or [ImapException.Reason.TOO_LARGE]; the reader is then in the
 * middle of the stream, so the session must end ([ImapClient] closes it).
 */
internal class ImapReader(private val transport: ImapTransport, private val limits: ImapLimits) {
    private val buffer = ByteArray(BUFFER_BYTES)
    private var position = 0
    private var end = 0
    private var responseBytes = 0
    private var responseValues = 0
    private var messageLiteralRead = false

    /** The bytes of the last response, but a message-sized literal: what [ImapLimits.maxCommandBytes] counts. */
    val lastResponseBytes: Int get() = responseBytes

    /**
     * Whether bytes the server sent are waiting here. After `STARTTLS` there must be none: anything
     * already received came before TLS, and acting on it would let a third party inject commands
     * into the protected session.
     */
    val hasBufferedBytes: Boolean get() = position < end

    suspend fun read(): ImapResponse {
        responseBytes = 0
        responseValues = 0
        messageLiteralRead = false
        val first = peek()
        if (first < 0) throw ImapException(ImapException.Reason.CLOSED, "The server closed the connection")
        if (first == '+'.code) {
            next()
            if (peek() == ' '.code) next()
            return ImapResponse.Continuation(readText())
        }
        val tag = readWord()
        expect(' ')
        val word = readWord()
        val upper = word.uppercase()
        if (upper in STATUSES) {
            val (code, text) = readResponseText()
            return ImapResponse.Status(tag.takeUnless { it == "*" }, upper, code, text)
        }
        if (tag != "*") throw protocol("A tagged response without a status")
        return ImapResponse.Data(listOf(ImapValue.Atom(word)) + readValuesToLineEnd())
    }

    private suspend fun readResponseText(): Pair<String?, String> {
        if (peek() == ' '.code) next()
        var code: String? = null
        if (peek() == '['.code) {
            next()
            val bytes = ByteBuilder()
            while (true) {
                val c = next()
                if (c == ']'.code) break
                if (c == '\r'.code || c == '\n'.code) throw protocol("A response code without its end")
                bytes.add(c)
            }
            code = bytes.toByteArray().decodeToString()
            if (peek() == ' '.code) next()
        }
        return code to readText()
    }

    private suspend fun readValuesToLineEnd(): List<ImapValue> {
        val values = mutableListOf<ImapValue>()
        while (true) {
            when (peek()) {
                ' '.code -> next()
                '\r'.code, '\n'.code -> {
                    readLineEnd()
                    return values
                }
                -1 -> throw ImapException(ImapException.Reason.CLOSED, "The server closed the connection")
                else -> values += readValue(0)
            }
        }
    }

    private suspend fun readValue(depth: Int): ImapValue {
        if (++responseValues > limits.maxValuesPerResponse) throw protocol("A response with more values than the client reads")
        return readValueAt(depth)
    }

    private suspend fun readValueAt(depth: Int): ImapValue = when (peek()) {
        '('.code -> readList(depth)
        '"'.code -> readQuoted()
        '{'.code -> readLiteral()
        else -> readAtom()
    }

    private suspend fun readList(depth: Int): ImapValue.Items {
        if (depth >= limits.maxDepth) throw protocol("Lists nest too deep")
        next()
        val values = mutableListOf<ImapValue>()
        while (true) {
            when (peek()) {
                ' '.code -> next()
                ')'.code -> {
                    next()
                    return ImapValue.Items(values)
                }
                '\r'.code, '\n'.code, -1 -> throw protocol("A list without its end")
                else -> values += readValue(depth + 1)
            }
        }
    }

    private suspend fun readQuoted(): ImapValue.Str {
        next()
        val bytes = ByteBuilder()
        while (true) {
            when (val c = next()) {
                '"'.code -> return ImapValue.Str(bytes.toByteArray())
                '\\'.code -> bytes.add(next())
                '\r'.code, '\n'.code -> throw protocol("A quoted string without its end")
                else -> bytes.add(c)
            }
        }
    }

    private suspend fun readLiteral(): ImapValue.Str {
        next()
        var length = 0L
        var digits = 0
        while (true) {
            val c = next()
            if (c in '0'.code..'9'.code) {
                length = length * 10 + (c - '0'.code)
                digits++
                if (length > Int.MAX_VALUE) throw tooLarge(length)
            } else if (c == '+'.code && peek() == '}'.code) {
                continue
            } else if (c == '}'.code && digits > 0) {
                break
            } else {
                throw protocol("A literal without its length")
            }
        }
        readLineEnd()
        // Within the response's own budget, or else the one message-sized literal a response may hold.
        if (responseBytes + length <= limits.maxResponseBytes) {
            responseBytes += length.toInt()
        } else if (!messageLiteralRead && length <= limits.maxMessageBytes) {
            messageLiteralRead = true
        } else {
            throw tooLarge(length)
        }
        return ImapValue.Str(readBytes(length.toInt()))
    }

    private suspend fun readAtom(): ImapValue {
        val bytes = ByteBuilder()
        while (true) {
            val c = peek()
            if (c < 0 || c == ' '.code || c == '('.code || c == ')'.code || c == '\r'.code || c == '\n'.code ||
                c == '"'.code || c == '{'.code
            ) {
                break
            }
            next()
            bytes.add(c)
            if (c == '['.code) {
                // A section, such as BODY[HEADER.FIELDS (SUBJECT)]: spaces and parentheses belong to it.
                while (true) {
                    val inner = next()
                    if (inner == '\r'.code || inner == '\n'.code) throw protocol("A section without its end")
                    bytes.add(inner)
                    if (inner == ']'.code) break
                }
            }
        }
        if (bytes.size == 0) throw protocol("An unexpected '${peek().toChar()}'")
        val text = bytes.toByteArray().decodeToString()
        return if (text.equals("NIL", ignoreCase = true)) ImapValue.Nil else ImapValue.Atom(text)
    }

    /** A tag or the first word of a response: up to the next space or the line's end. */
    private suspend fun readWord(): String {
        val bytes = ByteBuilder()
        while (true) {
            val c = peek()
            if (c < 0 || c == ' '.code || c == '\r'.code || c == '\n'.code) break
            bytes.add(next())
        }
        if (bytes.size == 0) throw protocol("An empty word where a tag or a status belongs")
        return bytes.toByteArray().decodeToString()
    }

    /** The rest of the line, as text. */
    private suspend fun readText(): String {
        val bytes = ByteBuilder()
        while (true) {
            val c = peek()
            if (c < 0) throw ImapException(ImapException.Reason.CLOSED, "The server closed the connection")
            if (c == '\r'.code || c == '\n'.code) break
            bytes.add(next())
        }
        readLineEnd()
        return bytes.toByteArray().decodeToString()
    }

    /** `CRLF`, or a bare `LF` from a lenient server. */
    private suspend fun readLineEnd() {
        if (peek() == '\r'.code) next()
        if (next() != '\n'.code) throw protocol("A line without its end")
    }

    private suspend fun expect(char: Char) {
        if (next() != char.code) throw protocol("Expected '$char'")
    }

    private suspend fun peek(): Int {
        if (position >= end && !fill()) return -1
        return buffer[position].toInt() and 0xFF
    }

    /** The next byte of the response's own text, counted against [ImapLimits.maxResponseBytes]. */
    private suspend fun next(): Int {
        if (position >= end && !fill()) {
            throw ImapException(ImapException.Reason.CLOSED, "The server closed the connection")
        }
        if (++responseBytes > limits.maxResponseBytes) throw protocol("A response larger than the client reads")
        return buffer[position++].toInt() and 0xFF
    }

    private suspend fun fill(): Boolean {
        val read = transport.read(buffer, 0, buffer.size)
        if (read <= 0) return false
        position = 0
        end = read
        return true
    }

    private suspend fun readBytes(length: Int): ByteArray {
        val out = ByteArray(length)
        val buffered = minOf(end - position, length)
        buffer.copyInto(out, 0, position, position + buffered)
        position += buffered
        var filled = buffered
        while (filled < length) {
            val read = transport.read(out, filled, length - filled)
            if (read <= 0) throw ImapException(ImapException.Reason.CLOSED, "The server closed the connection")
            filled += read
        }
        return out
    }

    private fun protocol(what: String) = ImapException(ImapException.Reason.PROTOCOL, what)

    private fun tooLarge(length: Long) =
        ImapException(ImapException.Reason.TOO_LARGE, "A literal of $length bytes, more than the client reads")

    private class ByteBuilder {
        private var bytes = ByteArray(16)
        var size = 0
            private set

        fun add(byte: Int) {
            if (size == bytes.size) bytes = bytes.copyOf(bytes.size * 2)
            bytes[size++] = byte.toByte()
        }

        fun toByteArray(): ByteArray = bytes.copyOf(size)
    }

    private companion object {
        const val BUFFER_BYTES = 16 * 1024
        val STATUSES = setOf("OK", "NO", "BAD", "BYE", "PREAUTH")
    }
}
