package org.tenshu.mail.mime

/**
 * The East Asian decoders of the MIME reader: Shift_JIS, EUC-JP, ISO-2022-JP, GBK and gb18030,
 * Big5 and EUC-KR, each as the WHATWG Encoding Standard writes it, over its indexes
 * ([MailMimeCjkIndexes]). A byte sequence with no character becomes U+FFFD and decoding goes on;
 * where the standard puts bytes back to be read again, no byte is read more than three times,
 * so each decoder is linear in its input.
 *
 * One departure, in ISO-2022-JP: the standard reports an error for an escape sequence that
 * follows another with no text between. Mail does that whenever a subject is split into several
 * encoded words, each ending in ASCII, which the reader joins before decoding, so here a second
 * escape is not an error.
 */
internal object MailMimeCjk {

    /** [bytes] in multi-byte [charset], or `null` if [charset] is not one of the East Asian ones. */
    fun decode(bytes: ByteArray, charset: MailCharset): String? = when (charset) {
        MailCharset.SHIFT_JIS -> shiftJis(bytes)
        MailCharset.EUC_JP -> eucJp(bytes)
        MailCharset.ISO_2022_JP -> iso2022Jp(bytes)
        // GBK is gb18030's decoder in the standard: a GBK label on gb18030 bytes reads.
        MailCharset.GBK, MailCharset.GB18030 -> gb18030(bytes)
        MailCharset.BIG5 -> big5(bytes)
        MailCharset.EUC_KR -> eucKr(bytes)
        else -> null
    }

    private val JIS0208: IntArray by lazy { expand(MailMimeCjkIndexes.jis0208(), MailMimeCjkIndexes.JIS0208_SIZE) }
    private val JIS0212: IntArray by lazy { expand(MailMimeCjkIndexes.jis0212(), MailMimeCjkIndexes.JIS0212_SIZE) }
    private val GB18030: IntArray by lazy { expand(MailMimeCjkIndexes.gb18030(), MailMimeCjkIndexes.GB18030_SIZE) }
    private val BIG5: IntArray by lazy { expand(MailMimeCjkIndexes.big5(), MailMimeCjkIndexes.BIG5_SIZE) }
    private val EUC_KR: IntArray by lazy { expand(MailMimeCjkIndexes.euckr(), MailMimeCjkIndexes.EUC_KR_SIZE) }

    /**
     * An index read from its run-length form (see [MailMimeCjkIndexes]): the code point of each
     * pointer, 0 where it has none. A malformed table stops early rather than overrun.
     */
    fun expand(table: String, size: Int): IntArray {
        val out = IntArray(size)
        var pointer = 0
        var i = 0
        while (i < table.length && pointer < size) {
            val c = table[i++]
            when {
                c == '\uFFFE' && i < table.length -> pointer += table[i++].code
                c == '\uFFFF' && i < table.length && pointer > 0 -> {
                    val last = out[pointer - 1]
                    val count = minOf(table[i++].code, size - pointer)
                    for (k in 1..count) out[pointer++] = last + k
                }
                c.isHighSurrogate() && i < table.length && table[i].isLowSurrogate() ->
                    out[pointer++] = 0x10000 + ((c.code - 0xD800) shl 10) + (table[i++].code - 0xDC00)
                else -> out[pointer++] = c.code
            }
        }
        return out
    }

    private fun IntArray.at(pointer: Int): Int = if (pointer in indices) this[pointer] else 0

    private fun StringBuilder.appendCodePoint(code: Int) {
        if (code < 0x10000) {
            append(code.toChar())
        } else {
            val offset = code - 0x10000
            append((0xD800 + (offset shr 10)).toChar())
            append((0xDC00 + (offset and 0x3FF)).toChar())
        }
    }

    private fun StringBuilder.error() {
        append('\uFFFD')
    }

    private fun ascii(byte: Int) = byte < 0x80

    private fun shiftJis(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size)
        var leading = 0
        var i = 0
        while (i < bytes.size) {
            val byte = bytes[i].toInt() and 0xFF
            if (leading != 0) {
                val lead = leading
                leading = 0
                val offset = if (byte < 0x7F) 0x40 else 0x41
                val leadOffset = if (lead < 0xA0) 0x81 else 0xC1
                val pointer = if (byte in 0x40..0x7E || byte in 0x80..0xFC) (lead - leadOffset) * 188 + byte - offset else -1
                // Windows' end-user-defined characters, in the Private Use Area.
                val code = if (pointer in 8836..10715) 0xE000 - 8836 + pointer else JIS0208.at(pointer)
                if (code != 0) {
                    out.appendCodePoint(code)
                    i++
                } else {
                    out.error()
                    if (!ascii(byte)) i++
                }
                continue
            }
            when (byte) {
                in 0x00..0x80 -> out.append(byte.toChar())
                in 0xA1..0xDF -> out.append((0xFF61 - 0xA1 + byte).toChar())
                in 0x81..0x9F, in 0xE0..0xFC -> leading = byte
                else -> out.error()
            }
            i++
        }
        if (leading != 0) out.error()
        return out.toString()
    }

    private fun eucJp(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size)
        var leading = 0
        var jis0212 = false
        var i = 0
        while (i < bytes.size) {
            val byte = bytes[i].toInt() and 0xFF
            if (leading == 0x8E && byte in 0xA1..0xDF) {
                leading = 0
                out.append((0xFF61 - 0xA1 + byte).toChar())
                i++
                continue
            }
            if (leading == 0x8F && byte in 0xA1..0xFE) {
                jis0212 = true
                leading = byte
                i++
                continue
            }
            if (leading != 0) {
                val lead = leading
                leading = 0
                val code = if (lead in 0xA1..0xFE && byte in 0xA1..0xFE) {
                    (if (jis0212) JIS0212 else JIS0208).at((lead - 0xA1) * 94 + byte - 0xA1)
                } else {
                    0
                }
                jis0212 = false
                if (code != 0) {
                    out.appendCodePoint(code)
                    i++
                } else {
                    out.error()
                    if (!ascii(byte)) i++
                }
                continue
            }
            when {
                ascii(byte) -> out.append(byte.toChar())
                byte == 0x8E || byte == 0x8F || byte in 0xA1..0xFE -> leading = byte
                else -> out.error()
            }
            i++
        }
        if (leading != 0) out.error()
        return out.toString()
    }

    private enum class Iso2022 { ASCII, ROMAN, KATAKANA, LEADING, TRAILING, ESCAPE_START, ESCAPE }

    private fun iso2022Jp(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size)
        var state = Iso2022.ASCII
        var outputState = Iso2022.ASCII
        var leading = 0
        var i = 0
        // Each step reads bytes[i] and moves i on, or leaves it to be read again in another state.
        while (i < bytes.size) {
            val byte = bytes[i].toInt() and 0xFF
            i++
            when (state) {
                Iso2022.ASCII, Iso2022.ROMAN, Iso2022.KATAKANA, Iso2022.LEADING -> when {
                    byte == 0x1B -> state = Iso2022.ESCAPE_START
                    state == Iso2022.ASCII && byte < 0x80 && byte != 0x0E && byte != 0x0F -> out.append(byte.toChar())
                    state == Iso2022.ROMAN && byte == 0x5C -> out.append('\u00A5')
                    state == Iso2022.ROMAN && byte == 0x7E -> out.append('\u203E')
                    state == Iso2022.ROMAN && byte < 0x80 && byte != 0x0E && byte != 0x0F -> out.append(byte.toChar())
                    state == Iso2022.KATAKANA && byte in 0x21..0x5F -> out.append((0xFF61 - 0x21 + byte).toChar())
                    state == Iso2022.LEADING && byte in 0x21..0x7E -> {
                        leading = byte
                        state = Iso2022.TRAILING
                    }
                    else -> out.error()
                }
                Iso2022.TRAILING -> {
                    when (byte) {
                        0x1B -> {
                            state = Iso2022.ESCAPE_START
                            out.error()
                        }
                        in 0x21..0x7E -> {
                            state = Iso2022.LEADING
                            val code = JIS0208.at((leading - 0x21) * 94 + byte - 0x21)
                            if (code != 0) out.appendCodePoint(code) else out.error()
                        }
                        else -> {
                            state = Iso2022.LEADING
                            out.error()
                        }
                    }
                }
                Iso2022.ESCAPE_START -> {
                    if (byte == 0x24 || byte == 0x28) {
                        leading = byte
                        state = Iso2022.ESCAPE
                    } else {
                        i--
                        state = outputState
                        out.error()
                    }
                }
                Iso2022.ESCAPE -> {
                    val lead = leading
                    leading = 0
                    val next = when {
                        lead == 0x28 && byte == 0x42 -> Iso2022.ASCII
                        lead == 0x28 && byte == 0x4A -> Iso2022.ROMAN
                        lead == 0x28 && byte == 0x49 -> Iso2022.KATAKANA
                        lead == 0x24 && (byte == 0x40 || byte == 0x42) -> Iso2022.LEADING
                        else -> null
                    }
                    if (next != null) {
                        state = next
                        outputState = next
                    } else {
                        // The escape's second byte and this one are read again as text.
                        i -= 2
                        state = outputState
                        out.error()
                    }
                }
            }
        }
        when (state) {
            Iso2022.TRAILING, Iso2022.ESCAPE_START -> out.error()
            // An escape cut short: its second byte is read as text.
            Iso2022.ESCAPE -> {
                out.error()
                // The escape's second byte is 0x24 or 0x28, text in ASCII, Roman and katakana, and
                // in the leading-byte state a character cut short.
                when (outputState) {
                    Iso2022.KATAKANA -> out.append((0xFF61 - 0x21 + leading).toChar())
                    Iso2022.LEADING -> out.error()
                    else -> out.append(leading.toChar())
                }
            }
            else -> {}
        }
        return out.toString()
    }

    private fun gb18030(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size)
        var first = 0
        var second = 0
        var third = 0
        var i = 0
        while (i < bytes.size) {
            val byte = bytes[i].toInt() and 0xFF
            i++
            if (third != 0) {
                if (byte !in 0x30..0x39) {
                    // The second and third bytes, and this one, are read again.
                    i -= 3
                    first = 0
                    second = 0
                    third = 0
                    out.error()
                    continue
                }
                val pointer = (first - 0x81) * (10 * 126 * 10) + (second - 0x30) * (10 * 126) + (third - 0x81) * 10 + byte - 0x30
                first = 0
                second = 0
                third = 0
                val code = rangesCodePoint(pointer)
                if (code >= 0) out.appendCodePoint(code) else out.error()
                continue
            }
            if (second != 0) {
                if (byte in 0x81..0xFE) {
                    third = byte
                    continue
                }
                // The second byte, and this one, are read again.
                i -= 2
                first = 0
                second = 0
                out.error()
                continue
            }
            if (first != 0) {
                if (byte in 0x30..0x39) {
                    second = byte
                    continue
                }
                val lead = first
                first = 0
                val offset = if (byte < 0x7F) 0x40 else 0x41
                val pointer = if (byte in 0x40..0x7E || byte in 0x80..0xFE) (lead - 0x81) * 190 + byte - offset else -1
                val code = GB18030.at(pointer)
                if (code != 0) {
                    out.appendCodePoint(code)
                } else {
                    out.error()
                    if (ascii(byte)) i--
                }
                continue
            }
            when {
                ascii(byte) -> out.append(byte.toChar())
                byte == 0x80 -> out.append('\u20AC')
                byte in 0x81..0xFE -> first = byte
                else -> out.error()
            }
        }
        if (first != 0 || second != 0 || third != 0) out.error()
        return out.toString()
    }

    /** The standard's *index gb18030 ranges code point*: -1 where [pointer] has none. */
    private fun rangesCodePoint(pointer: Int): Int {
        if (pointer in 39420 until 189000 || pointer > 1237575) return -1
        if (pointer == 7457) return 0xE7C7
        val ranges = MailMimeCjkIndexes.GB18030_RANGES
        // The last range starting at or before the pointer, by binary search over the even slots.
        var low = 0
        var high = ranges.size / 2 - 1
        while (low < high) {
            val mid = (low + high + 1) / 2
            if (ranges[mid * 2] <= pointer) low = mid else high = mid - 1
        }
        return ranges[low * 2 + 1] + pointer - ranges[low * 2]
    }

    private fun big5(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size)
        var leading = 0
        var i = 0
        while (i < bytes.size) {
            val byte = bytes[i].toInt() and 0xFF
            if (leading != 0) {
                val lead = leading
                leading = 0
                val offset = if (byte < 0x7F) 0x40 else 0x62
                val pointer = if (byte in 0x40..0x7E || byte in 0xA1..0xFE) (lead - 0x81) * 157 + byte - offset else -1
                // Four pointers stand for two code points each, a letter and a combining mark.
                val pair = when (pointer) {
                    1133 -> "\u00CA\u0304"
                    1135 -> "\u00CA\u030C"
                    1164 -> "\u00EA\u0304"
                    1166 -> "\u00EA\u030C"
                    else -> null
                }
                val code = BIG5.at(pointer)
                when {
                    pair != null -> {
                        out.append(pair)
                        i++
                    }
                    code != 0 -> {
                        out.appendCodePoint(code)
                        i++
                    }
                    else -> {
                        out.error()
                        if (!ascii(byte)) i++
                    }
                }
                continue
            }
            when {
                ascii(byte) -> out.append(byte.toChar())
                byte in 0x81..0xFE -> leading = byte
                else -> out.error()
            }
            i++
        }
        if (leading != 0) out.error()
        return out.toString()
    }

    private fun eucKr(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size)
        var leading = 0
        var i = 0
        while (i < bytes.size) {
            val byte = bytes[i].toInt() and 0xFF
            if (leading != 0) {
                val lead = leading
                leading = 0
                val code = if (byte in 0x41..0xFE) EUC_KR.at((lead - 0x81) * 190 + byte - 0x41) else 0
                if (code != 0) {
                    out.appendCodePoint(code)
                    i++
                } else {
                    out.error()
                    if (!ascii(byte)) i++
                }
                continue
            }
            when {
                ascii(byte) -> out.append(byte.toChar())
                byte in 0x81..0xFE -> leading = byte
                else -> out.error()
            }
            i++
        }
        if (leading != 0) out.error()
        return out.toString()
    }
}
