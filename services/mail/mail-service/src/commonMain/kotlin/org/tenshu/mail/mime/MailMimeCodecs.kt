package org.tenshu.mail.mime

/**
 * The decoders the MIME reader needs, in common code so that every platform reads a message the
 * same way: transfer encodings (base64, quoted-printable), the character sets mail is written in,
 * RFC 2047 encoded words and RFC 2231 parameter values. Each is lenient, as mail readers have to
 * be, and linear in its input.
 */
internal object MailMimeCodecs {

    /**
     * Base64, skipping anything outside the alphabet (line breaks, stray spaces). Padding ends a
     * group and drops its leftover bits, so separately padded chunks joined together still read.
     */
    fun base64(source: ByteArray, start: Int = 0, end: Int = source.size): ByteArray {
        val out = ByteArray((end - start) / 4 * 3 + 3)
        var size = 0
        var buffer = 0
        var bits = 0
        for (i in start until end) {
            val c = source[i].toInt() and 0xFF
            if (c == '='.code) {
                buffer = 0
                bits = 0
                continue
            }
            val value = BASE64[c]
            if (value < 0) continue
            buffer = (buffer shl 6) or value
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out[size++] = (buffer shr bits).toByte()
                buffer = buffer and ((1 shl bits) - 1)
            }
        }
        return out.copyOf(size)
    }

    /** Quoted-printable: `=XX` is a byte, `=` at a line's end joins it to the next. */
    fun quotedPrintable(source: ByteArray, start: Int = 0, end: Int = source.size): ByteArray {
        val out = ByteArray(end - start)
        var size = 0
        var i = start
        while (i < end) {
            val b = source[i]
            if (b != '='.code.toByte()) {
                out[size++] = b
                i++
                continue
            }
            // A soft line break: `=` then optional trailing white space, then the line end.
            var j = i + 1
            while (j < end && (source[j] == ' '.code.toByte() || source[j] == '\t'.code.toByte())) j++
            if (j < end && (source[j] == '\r'.code.toByte() || source[j] == '\n'.code.toByte())) {
                if (source[j] == '\r'.code.toByte() && j + 1 < end && source[j + 1] == '\n'.code.toByte()) j++
                i = j + 1
                continue
            }
            if (j == end) break
            val high = if (i + 1 < end) hex(source[i + 1]) else -1
            val low = if (i + 2 < end) hex(source[i + 2]) else -1
            if (high >= 0 && low >= 0) {
                out[size++] = ((high shl 4) or low).toByte()
                i += 3
            } else {
                out[size++] = b
                i++
            }
        }
        return out.copyOf(size)
    }

    /**
     * [bytes] as text in [charset]. `null` [charset] means unlabelled: UTF-8 if it is valid UTF-8,
     * else Windows-1252, which is what unlabelled mail almost always turns out to be. A label
     * names the charset the WHATWG Encoding Standard says it does, as in a browser: ASCII and
     * Latin-1 read as Windows-1252, which is what mail labelled so almost always is. A byte the
     * charset has no character for becomes U+FFFD.
     *
     * @return the text, and whether the charset was one this reader knows.
     */
    fun decode(bytes: ByteArray, charset: String?): Pair<String, Boolean> {
        val name = charset?.trim()?.trim('"')
        if (name.isNullOrEmpty()) return (strictUtf8(bytes) ?: singleByte(bytes, WINDOWS_1252)) to true
        val known = MailMimeCharsets.of(name) ?: return bytes.decodeToString() to false
        val high = MailMimeCharsets.highHalf(known)
        val text = if (high != null) singleByte(bytes, high) else MailMimeCjk.decode(bytes, known) ?: bytes.decodeToString()
        return text to true
    }

    /**
     * A header value with its RFC 2047 encoded words (`=?charset?B?…?=`) decoded. Adjacent encoded
     * words are joined, the white space between them dropped, and their bytes decoded together:
     * a sender may split one character's bytes across two words.
     *
     * @param unknown called when a word's charset is not one this reader knows.
     */
    fun encodedWords(value: String, unknown: () -> Unit = {}): String {
        if (!value.contains("=?")) return value
        val out = StringBuilder()
        // Joined words grow one buffer: concatenating arrays per word is quadratic in their number.
        val pending = ByteSink()
        var pendingCharset: String? = null
        var last = 0
        fun flush() {
            val charset = pendingCharset ?: return
            val (text, known) = decode(pending.toByteArray(), charset)
            if (!known) unknown()
            out.append(text)
            pending.clear()
            pendingCharset = null
        }
        for (match in ENCODED_WORD.findAll(value)) {
            val between = value.substring(last, match.range.first)
            val charset = match.groupValues[1].substringBefore('*').lowercase()
            val encoding = match.groupValues[2].lowercase()
            val bytes = if (encoding == "b") base64(match.groupValues[3].encodeToByteArray()) else qWord(match.groupValues[3])
            if (pendingCharset != null && between.isBlank() && charset == pendingCharset) {
                pending.append(bytes)
            } else {
                flush()
                // White space between two encoded words is not text; any other text is.
                if (!(between.isBlank() && last > 0 && out.isNotEmpty())) out.append(between)
                pending.append(bytes)
                pendingCharset = charset
            }
            last = match.range.last + 1
        }
        flush()
        out.append(value.substring(last))
        return out.toString()
    }

    /** An RFC 2231 extended value (`charset'language'%XX…`) as bytes, and its charset. */
    fun extendedValue(value: String, first: Boolean): Pair<ByteArray, String?> {
        var text = value
        var charset: String? = null
        if (first) {
            val quote = text.indexOf('\'')
            val second = if (quote >= 0) text.indexOf('\'', quote + 1) else -1
            if (quote >= 0 && second >= 0) {
                charset = text.substring(0, quote).ifEmpty { null }
                text = text.substring(second + 1)
            }
        }
        return percent(text) to charset
    }

    private fun percent(text: String): ByteArray {
        val raw = text.encodeToByteArray()
        val out = ByteArray(raw.size)
        var size = 0
        var i = 0
        while (i < raw.size) {
            val high = if (raw[i] == '%'.code.toByte()) hex(raw.getOrNull(i + 1)) else -1
            val low = if (high >= 0) hex(raw.getOrNull(i + 2)) else -1
            if (high >= 0 && low >= 0) {
                out[size++] = ((high shl 4) or low).toByte()
                i += 3
            } else {
                out[size++] = raw[i++]
            }
        }
        return out.copyOf(size)
    }

    /** The Q encoding of an encoded word: quoted-printable, with `_` for a space. */
    private fun qWord(text: String): ByteArray = quotedPrintable(text.replace('_', ' ').encodeToByteArray())

    /**
     * [bytes] as UTF-8, or `null` if they are not valid UTF-8. ⚠ Checked first rather than by catching
     * the decoder's exception: a message can hold millions of invalid header lines, and an exception
     * for each takes seconds.
     */
    fun strictUtf8(bytes: ByteArray, start: Int = 0, end: Int = bytes.size): String? =
        if (isUtf8(bytes, start, end)) bytes.decodeToString(start, end) else null

    /** RFC 3629: no overlong form, no surrogate, nothing past U+10FFFF. */
    private fun isUtf8(bytes: ByteArray, start: Int, end: Int): Boolean {
        var i = start
        while (i < end) {
            val first = bytes[i].toInt() and 0xFF
            val more = when (first) {
                in 0x00..0x7F -> 0
                in 0xC2..0xDF -> 1
                in 0xE0..0xEF -> 2
                in 0xF0..0xF4 -> 3
                else -> return false
            }
            if (i + more >= end) return false
            if (more > 0) {
                val second = bytes[i + 1].toInt() and 0xFF
                val allowed = when (first) {
                    0xE0 -> 0xA0..0xBF
                    0xED -> 0x80..0x9F
                    0xF0 -> 0x90..0xBF
                    0xF4 -> 0x80..0x8F
                    else -> 0x80..0xBF
                }
                if (second !in allowed) return false
                for (k in 2..more) if (bytes[i + k].toInt() and 0xC0 != 0x80) return false
            }
            i += more + 1
        }
        return true
    }

    private fun singleByte(bytes: ByteArray, high: String): String {
        val chars = CharArray(bytes.size)
        for (i in bytes.indices) {
            val b = bytes[i].toInt() and 0xFF
            chars[i] = if (b < 0x80) b.toChar() else high[b - 0x80]
        }
        return chars.concatToString()
    }

    /** A growable byte buffer, doubling, so that appending is amortised constant time. */
    class ByteSink {
        private var buffer = ByteArray(64)
        var size = 0
            private set

        fun append(bytes: ByteArray) {
            if (size + bytes.size > buffer.size) {
                var capacity = buffer.size
                while (capacity < size + bytes.size) capacity *= 2
                buffer = buffer.copyOf(capacity)
            }
            bytes.copyInto(buffer, size)
            size += bytes.size
        }

        fun clear() {
            size = 0
        }

        fun toByteArray(): ByteArray = buffer.copyOf(size)
    }

    private fun hex(byte: Byte?): Int {
        val c = byte?.toInt()?.toChar() ?: return -1
        return when (c) {
            in '0'..'9' -> c - '0'
            in 'A'..'F' -> c - 'A' + 10
            in 'a'..'f' -> c - 'a' + 10
            else -> -1
        }
    }

    private val ENCODED_WORD = Regex("""=\?([^?\s]+)\?([bBqQ])\?([^?\s]*)\?=""")

    private val BASE64 = IntArray(256) { -1 }.also { table ->
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".forEachIndexed { i, c -> table[c.code] = i }
        // The URL-safe alphabet, which some senders use.
        table['-'.code] = 62
        table['_'.code] = 63
    }

    private val WINDOWS_1252: String = MailMimeCharsets.highHalf(MailCharset.WINDOWS_1252)!!
}
