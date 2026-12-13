package org.tenshu.mail.mime

/**
 * Splits an mbox file (the export format of Gmail's Takeout, Thunderbird and Apple Mail) into its
 * messages, as it is read: [feed] takes the file in chunks of any size, so a file of many
 * gigabytes is never held whole, and [onMessage] gets each message when its end is seen.
 *
 * A message starts at a line that begins `From ` at the start of the file or after a blank line,
 * and ends before the next one, without the blank line that separates them. A `From ` line
 * inside a paragraph is text: an exporter that did not escape it must not cut the message in two. A body line the exporter escaped (`>From `, `>>From `) loses one `>`
 * (mboxrd, which also reads mboxo files right but for a body line that began `>From ` itself).
 *
 * ⚠ A message larger than [MailMime.MAX_BYTES] is not kept: [onMessage] gets `null` for it, so
 * the caller can count it, and the memory it holds stays bounded.
 */
class MailMbox(private val onMessage: (ByteArray?) -> Unit) {

    private val line = MailMimeCodecs.ByteSink()
    private val message = MailMimeCodecs.ByteSink()
    private var inMessage = false
    private var tooLarge = false
    /** The last line was blank, or there was none: a `From ` line here starts a message. */
    private var afterBlank = true

    /** Reads the next [length] bytes of the file from [chunk]. */
    fun feed(chunk: ByteArray, length: Int = chunk.size) {
        var start = 0
        for (i in 0 until length) {
            if (chunk[i] != NEWLINE) continue
            appendToLine(chunk, start, i + 1)
            endOfLine()
            start = i + 1
        }
        if (start < length) appendToLine(chunk, start, length)
    }

    /** The file has ended: hands over the last message. */
    fun finish() {
        if (line.size > 0) endOfLine()
        emit()
    }

    private fun appendToLine(chunk: ByteArray, from: Int, to: Int) {
        // A line longer than a message may be is never kept whole: it makes its message too large.
        if (line.size > MailMime.MAX_BYTES) {
            tooLarge = true
            return
        }
        line.append(chunk.copyOfRange(from, to))
    }

    private fun endOfLine() {
        val bytes = line.toByteArray()
        line.clear()
        val separates = afterBlank && startsWith(bytes, 0, FROM)
        afterBlank = isBlank(bytes)
        if (separates) {
            emit()
            inMessage = true
            return
        }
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
    }
}
