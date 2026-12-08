package org.tenshu.file.proxy

/**
 * The plain-text family (`drive-content-search.md` CS-D5, rung 1): `.txt`, `.md`, `.csv`, `.json`
 * and source files — a decode, in common code, the same on every platform.
 *
 * **How the bytes are read**, in this order:
 * 1. a **byte-order mark** decides: UTF-8 (`EF BB BF`), UTF-16 little- or big-endian (`FF FE` /
 *    `FE FF`);
 * 2. with none, a NUL byte in the first [SNIFF_BYTES] means *not text* — [TextExtraction.Failed].
 *    ⚠ That refuses UTF-16 with no mark, knowingly: guessing an encoding from byte statistics is
 *    how a binary file becomes a megabyte of noise in the index;
 * 3. otherwise **strict UTF-8**;
 * 4. and if that fails, a **single-byte fallback** (Windows-1252). ⚠ Lossy by nature: every byte
 *    sequence decodes to *something*, so a file in another legacy encoding (Shift-JIS, KOI8-R)
 *    is indexed as mojibake — findable by its ASCII words and nothing else. That is the price of
 *    never refusing a text file for its age.
 *
 * ⚠ Control characters other than tab and line breaks become spaces: they carry nothing a search
 * could find, and some are what the index marks its own matches with.
 */
class PlainTextExtractor(
    override val maxBytes: Int = DEFAULT_MAX_BYTES,
) : TextExtractor {

    override val id: String = "plainText"

    override val version: Int = 1

    override val kind: TextKind = TextKind.TEXT_LAYER

    override fun handles(fileName: String): Boolean =
        fileName.substringAfterLast('.', "").lowercase() in EXTENSIONS

    override fun extract(bytes: ByteArray, cutShort: Boolean): TextExtraction {
        if (bytes.isEmpty()) return TextExtraction.Text("", truncated = cutShort)
        val decoded = when {
            bytes.startsWith(UTF8_MARK) -> bytes.decodeToString(startIndex = UTF8_MARK.size)
            bytes.startsWith(UTF16_LE_MARK) -> utf16(bytes, littleEndian = true)
            bytes.startsWith(UTF16_BE_MARK) -> utf16(bytes, littleEndian = false)
            hasNul(bytes) -> return TextExtraction.Failed("not text: a NUL byte and no byte-order mark")
            else -> strictUtf8(bytes, cutShort) ?: windows1252(bytes)
        }
        return TextExtraction.Text(clean(decoded), truncated = cutShort)
    }

    private fun hasNul(bytes: ByteArray): Boolean {
        for (i in 0 until minOf(bytes.size, SNIFF_BYTES)) if (bytes[i] == 0.toByte()) return true
        return false
    }

    /**
     * [bytes] as UTF-8, or `null` when they are not. ⚠ A file cut at the cap may end inside a
     * character: the incomplete tail is dropped first, or every long UTF-8 file with a non-ASCII
     * character at the cut would be judged "not UTF-8" and re-read as Windows-1252.
     */
    private fun strictUtf8(bytes: ByteArray, cutShort: Boolean): String? {
        val end = if (cutShort) completeUtf8Length(bytes) else bytes.size
        return try {
            bytes.decodeToString(startIndex = 0, endIndex = end, throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            null
        }
    }

    /** The length of [bytes] without a multi-byte sequence left unfinished at its end. */
    private fun completeUtf8Length(bytes: ByteArray): Int {
        var lead = bytes.size - 1
        // Back over at most three continuation bytes (10xxxxxx) to the byte that starts the sequence.
        while (lead >= 0 && bytes.size - lead <= 3 && (bytes[lead].toInt() and 0xC0) == 0x80) lead--
        if (lead < 0) return bytes.size
        val first = bytes[lead].toInt() and 0xFF
        val needed = when {
            first and 0x80 == 0 -> 1
            first and 0xE0 == 0xC0 -> 2
            first and 0xF0 == 0xE0 -> 3
            first and 0xF8 == 0xF0 -> 4
            else -> return bytes.size
        }
        return if (bytes.size - lead < needed) lead else bytes.size
    }

    /** UTF-16 after its two-byte mark. An odd last byte is dropped; a lone surrogate becomes U+FFFD. */
    private fun utf16(bytes: ByteArray, littleEndian: Boolean): String {
        val units = (bytes.size - 2) / 2
        val out = CharArray(units)
        for (i in 0 until units) {
            val a = bytes[2 + i * 2].toInt() and 0xFF
            val b = bytes[3 + i * 2].toInt() and 0xFF
            out[i] = (if (littleEndian) (b shl 8) or a else (a shl 8) or b).toChar()
        }
        for (i in out.indices) {
            val c = out[i]
            val paired = when {
                c.isHighSurrogate() -> i + 1 < units && out[i + 1].isLowSurrogate()
                c.isLowSurrogate() -> i > 0 && out[i - 1].isHighSurrogate()
                else -> true
            }
            if (!paired) out[i] = REPLACEMENT
        }
        return out.concatToString()
    }

    private fun windows1252(bytes: ByteArray): String {
        val out = CharArray(bytes.size)
        for (i in bytes.indices) {
            val b = bytes[i].toInt() and 0xFF
            out[i] = if (b in 0x80..0x9F) WINDOWS_1252_HIGH[b - 0x80] else b.toChar()
        }
        return out.concatToString()
    }

    private fun clean(text: String): String {
        if (text.none { it.isStrippedControl() }) return text
        return buildString(text.length) { text.forEach { append(if (it.isStrippedControl()) ' ' else it) } }
    }

    private fun Char.isStrippedControl(): Boolean = this < ' ' && this != '\t' && this != '\n' && this != '\r'

    private fun ByteArray.startsWith(mark: ByteArray): Boolean {
        if (size < mark.size) return false
        for (i in mark.indices) if (this[i] != mark[i]) return false
        return true
    }

    companion object {
        /**
         * One mebibyte of a file is read, and no more. ⚠ A starting value: text sizes on a real
         * library are unmeasured (`drive-content-search.md` §8). It bounds the heap one document
         * costs and the index one document can fill; a longer file is indexed up to it.
         */
        const val DEFAULT_MAX_BYTES: Int = 1 shl 20

        private const val SNIFF_BYTES = 8 * 1024
        private const val REPLACEMENT = '�'

        private val UTF8_MARK = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        private val UTF16_LE_MARK = byteArrayOf(0xFF.toByte(), 0xFE.toByte())
        private val UTF16_BE_MARK = byteArrayOf(0xFE.toByte(), 0xFF.toByte())

        /** Windows-1252's `0x80…0x9F`; the five positions it leaves undefined are U+FFFD. */
        private val WINDOWS_1252_HIGH: CharArray = charArrayOf(
            '€', '�', '‚', 'ƒ', '„', '…', '†', '‡',
            'ˆ', '‰', 'Š', '‹', 'Œ', '�', 'Ž', '�',
            '�', '‘', '’', '“', '”', '•', '–', '—',
            '˜', '™', 'š', '›', 'œ', '�', 'ž', 'Ÿ',
        )

        /**
         * ⚠ The **name**'s answer, like [org.tenshu.core.file.fileCategoryForName] — and wider than
         * its `Document` category on purpose: a `.json` or a `.kt` is `Other` to Drive's row glyph
         * and is plain text to a search.
         */
        private val EXTENSIONS: Set<String> = setOf(
            "txt", "text", "md", "markdown", "rst", "org", "tex", "log",
            "csv", "tsv", "json", "jsonl", "xml", "yaml", "yml", "toml", "ini", "conf", "properties",
            "html", "htm", "css", "svg",
            "kt", "kts", "java", "py", "js", "mjs", "ts", "tsx", "jsx", "c", "h", "cc", "cpp", "hpp",
            "cs", "go", "rs", "rb", "php", "swift", "m", "sh", "bash", "zsh", "ps1", "sql", "gradle",
        )
    }
}
