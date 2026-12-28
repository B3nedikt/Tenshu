package org.tenshu.mail.proxy.smtp

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.random.Random

/** One address on a message being written: its address and the name to show, which may be `""`. */
internal data class MimeAddress(val address: String, val name: String = "")

/** One attached file. [contentId] is set for an image the HTML body draws (`cid:`), else `null`. */
internal class MimeAttachment(
    val fileName: String,
    val mimeType: String,
    val bytes: ByteArray,
    val contentId: String? = null,
)

/** What [MailMimeWriter.write] turns into a message. Ids are without their angle brackets. */
internal class MimeOutgoing(
    val from: MimeAddress,
    val to: List<MimeAddress>,
    val cc: List<MimeAddress>,
    val replyTo: List<MimeAddress>,
    val subject: String,
    val dateEpochMs: Long,
    val messageId: String,
    val inReplyTo: String?,
    val references: List<String>,
    val text: String,
    val html: String?,
    val attachments: List<MimeAttachment>,
)

/**
 * Writes a message as the internet carries it (RFC 5322, MIME): what Mail sends from an account
 * (`mail-private-email-service.md` §3.11 *Sending from an account*).
 *
 * - **Bcc is never written.** Its recipients go in `RCPT TO` only; a header would show them to
 *   everyone.
 * - **Text is UTF-8**, sent as 7-bit when it is ASCII with short lines, else base64: both are read
 *   by every client, and neither changes a byte of what the user wrote.
 * - **The structure** is the least that holds the parts: the text alone; text and HTML as
 *   `multipart/alternative`; images the HTML draws with it in `multipart/related`; files in
 *   `multipart/mixed` around the rest.
 */
internal object MailMimeWriter {

    fun write(message: MimeOutgoing, random: Random = Random.Default): ByteArray {
        val out = StringBuilder()
        header(out, "From", addressList(listOf(message.from)))
        if (message.to.isNotEmpty()) header(out, "To", addressList(message.to))
        if (message.cc.isNotEmpty()) header(out, "Cc", addressList(message.cc))
        if (message.replyTo.isNotEmpty()) header(out, "Reply-To", addressList(message.replyTo))
        header(out, "Subject", encodedText(message.subject))
        header(out, "Date", rfc5322Date(message.dateEpochMs))
        header(out, "Message-ID", "<${message.messageId}>")
        message.inReplyTo?.takeIf { it.isNotEmpty() }?.let { header(out, "In-Reply-To", "<$it>") }
        if (message.references.isNotEmpty()) header(out, "References", message.references.joinToString(FOLD) { "<$it>" })
        header(out, "MIME-Version", "1.0")

        val inline = message.attachments.filter { it.contentId != null && message.html != null }
        val files = message.attachments - inline.toSet()
        var body: Part = textPart("text/plain", message.text)
        if (message.html != null) {
            body = Multipart("alternative", listOf(body, textPart("text/html", message.html)), boundary(random))
        }
        if (inline.isNotEmpty()) body = Multipart("related", listOf(body) + inline.map(::filePart), boundary(random))
        if (files.isNotEmpty()) body = Multipart("mixed", listOf(body) + files.map(::filePart), boundary(random))
        body.writeTo(out)
        return out.toString().encodeToByteArray()
    }

    // ── parts ─────────────────────────────────────────────────────────────────────────────────

    private sealed interface Part {
        fun writeTo(out: StringBuilder)
    }

    private class Leaf(val headers: List<Pair<String, String>>, val content: String) : Part {
        override fun writeTo(out: StringBuilder) {
            for ((name, value) in headers) header(out, name, value)
            out.append("\r\n").append(content)
        }
    }

    private class Multipart(val subtype: String, val parts: List<Part>, val boundary: String) : Part {
        override fun writeTo(out: StringBuilder) {
            header(out, "Content-Type", "multipart/$subtype; boundary=\"$boundary\"")
            out.append("\r\n")
            for (part in parts) {
                out.append("--").append(boundary).append("\r\n")
                part.writeTo(out)
                if (!out.endsWith("\r\n")) out.append("\r\n")
            }
            out.append("--").append(boundary).append("--\r\n")
        }
    }

    private fun textPart(type: String, text: String): Part {
        val normalised = text.replace("\r\n", "\n").replace('\r', '\n')
        val plain = normalised.all { it.code in 0x20..0x7e || it == '\n' || it == '\t' } &&
            normalised.split('\n').all { it.length <= MAX_7BIT_LINE }
        val headers = listOf("Content-Type" to "$type; charset=utf-8")
        return if (plain) {
            Leaf(headers + ("Content-Transfer-Encoding" to "7bit"), normalised.replace("\n", "\r\n").let { if (it.endsWith("\r\n")) it else "$it\r\n" })
        } else {
            Leaf(headers + ("Content-Transfer-Encoding" to "base64"), base64Lines(normalised.encodeToByteArray()))
        }
    }

    private fun filePart(file: MimeAttachment): Part {
        val type = file.mimeType.takeIf(::isMimeType) ?: "application/octet-stream"
        val headers = buildList {
            add("Content-Type" to "$type; ${fileNameParameter("name", file.fileName)}")
            add("Content-Transfer-Encoding" to "base64")
            if (file.contentId != null) {
                add("Content-ID" to "<${file.contentId}>")
                add("Content-Disposition" to "inline; ${fileNameParameter("filename", file.fileName)}")
            } else {
                add("Content-Disposition" to "attachment; ${fileNameParameter("filename", file.fileName)}")
            }
        }
        return Leaf(headers, base64Lines(file.bytes))
    }

    // ── headers ───────────────────────────────────────────────────────────────────────────────

    private fun header(out: StringBuilder, name: String, value: String) {
        // Folded only where this writer folds: a line break followed by a space.
        require(value.replace(FOLD, " ").none { it == '\r' || it == '\n' }) { "a header value is one line" }
        out.append(name).append(": ").append(value).append("\r\n")
    }

    private fun addressList(addresses: List<MimeAddress>): String = addresses.joinToString(",$FOLD") { (address, name) ->
        require(SmtpClient.isSendable(address)) { "not a sendable address" }
        when {
            name.isBlank() -> address
            name.all { it.code in 0x20..0x7e } -> "\"${name.replace("\\", "\\\\").replace("\"", "\\\"")}\" <$address>"
            else -> "${encodedWords(name)} <$address>"
        }
    }

    /** [text] as is when it is printable ASCII, else as RFC 2047 encoded words. */
    private fun encodedText(text: String): String {
        val oneLine = text.replace(Regex("[\\r\\n\\t]+"), " ")
        return if (oneLine.all { it.code in 0x20..0x7e } && oneLine.length <= MAX_PLAIN_HEADER) oneLine else encodedWords(oneLine)
    }

    /**
     * `=?utf-8?B?…?=` words of at most [MAX_WORD_BYTES] UTF-8 bytes each, split between characters,
     * never inside one, so each word decodes on its own (RFC 2047 §5).
     */
    @OptIn(ExperimentalEncodingApi::class)
    private fun encodedWords(text: String): String {
        val words = mutableListOf<String>()
        val chunk = StringBuilder()
        var bytes = 0
        var i = 0
        while (i < text.length) {
            val end = if (text[i].isHighSurrogate() && i + 1 < text.length) i + 2 else i + 1
            val piece = text.substring(i, end)
            val size = piece.encodeToByteArray().size
            if (bytes + size > MAX_WORD_BYTES && chunk.isNotEmpty()) {
                words += chunk.toString()
                chunk.clear()
                bytes = 0
            }
            chunk.append(piece)
            bytes += size
            i = end
        }
        if (chunk.isNotEmpty() || words.isEmpty()) words += chunk.toString()
        // Folded between words, so no line passes the 998 characters a line may hold.
        return words.joinToString(FOLD) { "=?utf-8?B?${Base64.encode(it.encodeToByteArray())}?=" }
    }

    /** `name="file.pdf"`, or `name*=utf-8''…` (RFC 2231) for a name that is not plain ASCII. */
    private fun fileNameParameter(parameter: String, fileName: String): String {
        val name = fileName.replace(Regex("[\\r\\n\\t]+"), " ").ifBlank { "attachment" }
        if (name.all { it.code in 0x20..0x7e && it != '"' && it != '\\' }) return "$parameter=\"$name\""
        val encoded = StringBuilder()
        for (byte in name.encodeToByteArray()) {
            val c = byte.toInt() and 0xff
            if (c.toChar().isLetterOrDigit() && c < 0x80 || c.toChar() in "-._~") {
                encoded.append(c.toChar())
            } else {
                encoded.append('%').append(HEX[c shr 4]).append(HEX[c and 0xf])
            }
        }
        return "$parameter*=utf-8''$encoded"
    }

    private fun isMimeType(value: String): Boolean =
        Regex("[A-Za-z0-9][A-Za-z0-9!#$&^_.+-]*/[A-Za-z0-9][A-Za-z0-9!#$&^_.+-]*").matches(value)

    @OptIn(ExperimentalEncodingApi::class)
    private fun base64Lines(bytes: ByteArray): String {
        val encoded = Base64.encode(bytes)
        val out = StringBuilder(encoded.length + encoded.length / BASE64_LINE * 2 + 2)
        var i = 0
        while (i < encoded.length) {
            out.append(encoded, i, minOf(i + BASE64_LINE, encoded.length)).append("\r\n")
            i += BASE64_LINE
        }
        return out.toString()
    }

    private fun boundary(random: Random): String =
        "=_tenshu_" + (1..24).map { BOUNDARY_CHARS[random.nextInt(BOUNDARY_CHARS.length)] }.joinToString("")

    /** [epochMs] as an RFC 5322 date in UTC: `Fri, 18 Dec 2026 17:26:00 +0000`. */
    fun rfc5322Date(epochMs: Long): String {
        val seconds = epochMs.floorDiv(1000L)
        val days = seconds.floorDiv(86_400L)
        val secondOfDay = seconds - days * 86_400L
        // Howard Hinnant's days-to-civil.
        val z = days + 719_468L
        val era = z.floorDiv(146_097L)
        val doe = z - era * 146_097L
        val yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365
        val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
        val mp = (5 * doy + 2) / 153
        val day = doy - (153 * mp + 2) / 5 + 1
        val month = if (mp < 10) mp + 3 else mp - 9
        val year = yoe + era * 400 + if (month <= 2) 1 else 0
        // 1970-01-01 was a Thursday.
        val weekday = WEEKDAYS[((days % 7 + 7 + 3) % 7).toInt()]
        fun two(n: Long) = n.toString().padStart(2, '0')
        return "$weekday, $day ${MONTHS[(month - 1).toInt()]} $year " +
            "${two(secondOfDay / 3600)}:${two(secondOfDay % 3600 / 60)}:${two(secondOfDay % 60)} +0000"
    }

    private const val FOLD = "\r\n "
    private const val MAX_7BIT_LINE = 900
    private const val MAX_PLAIN_HEADER = 900
    private const val MAX_WORD_BYTES = 45
    private const val BASE64_LINE = 76
    private const val HEX = "0123456789ABCDEF"
    private const val BOUNDARY_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
    private val WEEKDAYS = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
    private val MONTHS = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
}
