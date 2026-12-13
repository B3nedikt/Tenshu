package org.tenshu.mail.mime

/**
 * Splits an mbox file (the export format of Gmail's Takeout, Thunderbird and Apple Mail) into its
 * messages, as it is read: [feed] takes the file in chunks of any size, so a file of many
 * gigabytes is never held whole, and [onMessage] gets each message when its end is seen.
 *
 * A message starts at a separator line and ends before the next one, without the blank line that
 * may come before it. ⚠⚠ A separator is followed by a header line, and is either a `From ` line at
 * the start of the file or after a blank line, or an envelope ([isEnvelope]) anywhere:
 * - Thunderbird writes its separator straight after the last line of the message before, no blank
 *   line between, and in an IMAP account's offline store often a bare `From ` with nothing after
 *   it. A real profile read with a blank line required kept about one message in six whole.
 * - Thunderbird does not escape a body line that begins `From `; one after a blank line, where
 *   no header follows, is text, and must not cut its message in two.
 * The line after a `From ` line decides, so the splitter holds one line back. A body line the
 * exporter escaped (`>From `, `>>From `) loses one `>` (mboxrd, which also reads mboxo files
 * right but for a body line that began `>From ` itself).
 *
 * ⚠ A message larger than [MailMime.MAX_BYTES] is not kept: [onMessage] gets `null` for it, so
 * the caller can count it, and the memory it holds stays bounded.
 *
 * While [onMessage] runs, [offset] is where the message's separator line starts among the bytes
 * fed: Thunderbird's index finds a message by it (`ThunderbirdIndex`).
 */
class MailMbox(private val onMessage: (ByteArray?) -> Unit) {

    private val line = MailMimeCodecs.ByteSink()
    private val message = MailMimeCodecs.ByteSink()
    private var inMessage = false
    private var tooLarge = false
    /** The last line was blank, or there was none: a `From ` line here may start a message. */
    private var afterBlank = true
    /** A `From ` line that starts a message if the next line is a header, else is text. */
    private var held: ByteArray? = null
    /** Where [held] starts. */
    private var heldAt = 0L
    /** Where the line being read starts. */
    private var lineAt = 0L
    /** Bytes fed before the chunk being read. */
    private var fed = 0L
    /** Where the message being read starts. */
    private var messageAt = 0L

    /** Where the message [onMessage] is given starts, its separator line included. */
    var offset: Long = 0L
        private set

    /** Reads the next [length] bytes of the file from [chunk]. */
    fun feed(chunk: ByteArray, length: Int = chunk.size) {
        var start = 0
        for (i in 0 until length) {
            if (chunk[i] != NEWLINE) continue
            appendToLine(chunk, start, i + 1)
            endOfLine()
            start = i + 1
            lineAt = fed + start
        }
        if (start < length) appendToLine(chunk, start, length)
        fed += length
    }

    /** The file has ended: hands over the last message. */
    fun finish() {
        if (line.size > 0) endOfLine()
        // A `From ` line the file ends on has no header after it: it is text.
        held?.let(::appendToMessage)
        held = null
        emit()
    }

    private fun appendToLine(chunk: ByteArray, from: Int, to: Int) {
        // A line longer than a message may be is never kept whole. ⚠ It makes its message too large
        // once it is known which message that is (`appendToMessage`): the line after a held
        // separator belongs to the next message, not the one before.
        if (line.size > MailMime.MAX_BYTES) return
        line.append(chunk.copyOfRange(from, to))
    }

    private fun endOfLine() {
        val bytes = line.toByteArray()
        line.clear()
        val candidate = held
        held = null
        if (candidate != null) {
            if (isHeader(bytes)) {
                emit()
                inMessage = true
                messageAt = heldAt
            } else {
                appendToMessage(candidate)
            }
            afterBlank = false
        }
        if ((afterBlank && startsWith(bytes, 0, FROM)) || isEnvelope(bytes)) {
            held = bytes
            heldAt = lineAt
            return
        }
        afterBlank = isBlank(bytes)
        appendToMessage(bytes)
    }

    private fun appendToMessage(bytes: ByteArray) {
        if (!inMessage) return
        var skip = 0
        while (skip < bytes.size && bytes[skip] == GREATER) skip++
        val unescaped = if (skip > 0 && startsWith(bytes, skip, FROM)) bytes.copyOfRange(1, bytes.size) else bytes
        if (message.size + unescaped.size > MailMime.MAX_BYTES) {
            tooLarge = true
            message.clear()
        }
        if (!tooLarge) message.append(unescaped)
    }

    private fun emit() {
        if (!inMessage) return
        offset = messageAt
        if (tooLarge) {
            onMessage(null)
        } else {
            onMessage(withoutSeparatingBlankLine(message.toByteArray()))
        }
        message.clear()
        tooLarge = false
        inMessage = false
    }

    /** The message without the one blank line mbox puts before the next `From `. */
    private fun withoutSeparatingBlankLine(bytes: ByteArray): ByteArray {
        var end = bytes.size
        if (end > 0 && bytes[end - 1] == NEWLINE) end--
        if (end > 0 && bytes[end - 1] == CR) end--
        // The message's own last line end stays; only the blank line after it goes.
        if (end > 0 && bytes[end - 1] == NEWLINE) return bytes.copyOf(end)
        return bytes
    }

    /** A header line: a field name of printable characters other than `:`, then `:`. */
    private fun isHeader(bytes: ByteArray): Boolean {
        for (i in bytes.indices) {
            val b = bytes[i].toInt()
            if (b == ':'.code) return i > 0
            if (b < 0x21 || b > 0x7E) return false
        }
        return false
    }

    /**
     * An mbox envelope: a bare `From`, or `From`, a sender (`-` in Thunderbird's) and a date with a
     * time and a year (`From ana@x Thu Dec 10 17:53:58 2026`, `From - Thu, 10 Dec 2026 17:53:58 +0100`).
     * ⚠ A separator only with a header after it: a body line can look like this too.
     */
    private fun isEnvelope(bytes: ByteArray): Boolean {
        if (bytes.size > MAX_ENVELOPE || !startsWith(bytes, 0, FROM_BARE)) return false
        val text = CharArray(bytes.size) { (bytes[it].toInt() and 0xFF).toChar() }.concatToString().trimEnd('\r', '\n')
        return ENVELOPE.matches(text)
    }

    private fun isBlank(bytes: ByteArray): Boolean =
        bytes.all { it == NEWLINE || it == CR }

    private fun startsWith(bytes: ByteArray, at: Int, prefix: ByteArray): Boolean {
        if (at + prefix.size > bytes.size) return false
        for (i in prefix.indices) if (bytes[at + i] != prefix[i]) return false
        return true
    }

    private companion object {
        const val NEWLINE = '\n'.code.toByte()
        const val CR = '\r'.code.toByte()
        const val GREATER = '>'.code.toByte()
        val FROM = "From ".encodeToByteArray()
        val FROM_BARE = "From".encodeToByteArray()
        const val MAX_ENVELOPE = 256
        // ⚠ ASCII classes only: `\\S` and `.` differ between Kotlin/JS and the JVM on other bytes.
        // ⚠ Anchored in the pattern: Kotlin/JS's `matches` takes the first alternative that matches
        // a prefix and fails, where the JVM's would try the next.
        val ENVELOPE = Regex("^From(?: +[!-~]+ +[ -~]*[0-9]{1,2}:[0-9]{2}[ -~]*[0-9]{4})? *$")
    }
}
