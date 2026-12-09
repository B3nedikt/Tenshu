package org.tenshu.file.proxy

import org.tenshu.zip.ByteArrayZipSource
import org.tenshu.zip.Inflated
import org.tenshu.zip.ZipArchive
import org.tenshu.zip.ZipEntry
import org.tenshu.zip.inflateRaw

/**
 * Office documents (`drive-content-search.md` CS-D5 rung 3, CS-4): Word, Excel and PowerPoint
 * (OOXML) and OpenDocument text, spreadsheets and presentations — **one implementation in
 * `commonMain`**, the same on every platform.
 *
 * Both families are a ZIP of XML parts. What is read, in this order, until the text budget is spent:
 * - **Word**: `word/document.xml`, then footnotes, endnotes, headers and footers. The text of
 *   `w:t` runs; a paragraph is a line. Deleted tracked changes, a tracked move's source and field
 *   codes are never read.
 * - **Excel**: every `xl/worksheets/sheetN.xml` in `N` order, one row per line and its cells
 *   tab-separated; a shared string is looked up in `xl/sharedStrings.xml`, and a number is its
 *   stored value. Booleans and errors are left out.
 * - **PowerPoint**: every `ppt/slides/slideN.xml`, then every notes slide, in `N` order.
 * - **OpenDocument**: `content.xml`'s paragraphs and headings. Tracked changes and annotations
 *   are left out.
 *
 * ⚠ The **content** decides the family, the name only whether to look (`handles`): a `.docx` that
 * holds a workbook is read as one.
 *
 * ⚠⚠ **A ZIP is untrusted twice over** — its directory and its compression (CS4-D4):
 * - the file is refused past [maxBytes]: the directory is at the end, so a prefix is unreadable;
 * - each part is inflated to at most [maxPartBytes], and all parts together cost at most
 *   [maxInflatedBytes] (what each inflates to, or what is read of the archive for it if more),
 *   whatever sizes the archive claims ([inflateRaw]'s limit). A part past its share is read up to
 *   it and the document is marked truncated; at most [maxParts] parts are read;
 * - at most [maxChars] of text are kept.
 *
 * ⚠ **Encrypted documents are [TextExtraction.Failed]**: an encrypted OOXML file is not a ZIP at
 * all, and an encrypted OpenDocument declares it in its manifest. Nothing is guessed from ciphertext.
 */
class OfficeTextExtractor(
    override val maxBytes: Int = DEFAULT_MAX_BYTES,
    private val maxPartBytes: Int = DEFAULT_MAX_PART_BYTES,
    private val maxInflatedBytes: Int = DEFAULT_MAX_INFLATED_BYTES,
    private val maxChars: Int = DEFAULT_MAX_CHARS,
    private val maxParts: Int = DEFAULT_MAX_PARTS,
    /** `inflateRaw`; a test watches the limit each part is inflated to. */
    private val inflateRaw: (deflated: ByteArray, limit: Int) -> Inflated = ::inflateRaw,
) : TextExtractor {

    override val id: String = "office"

    override val version: Int = 1

    override val kind: TextKind = TextKind.TEXT_LAYER

    override fun handles(fileName: String): Boolean =
        fileName.substringAfterLast('.', "").lowercase() in EXTENSIONS

    override fun extract(bytes: ByteArray, cutShort: Boolean): TextExtraction {
        if (cutShort) return TextExtraction.Failed("larger than the ${maxBytes / (1 shl 20)} MiB this reader takes")
        val read = Read()
        val archive = ZipArchive.open(ByteArrayZipSource(bytes), read::inflate)
            ?: return TextExtraction.Failed("not a ZIP archive")
        read.archive = archive
        val names = archive.entries.associateBy { it.name }
        val family = when {
            "word/document.xml" in names -> read.word(names)
            "xl/workbook.xml" in names -> read.workbook(names)
            "ppt/presentation.xml" in names -> read.presentation(names)
            "content.xml" in names && read.isOpenDocument(names) -> read.openDocument(names)
            else -> return TextExtraction.Failed("not an Office document")
        }
        family?.let { return TextExtraction.Failed(it) }
        return TextExtraction.Text(read.text.result(), truncated = read.truncated || read.text.full)
    }

    /**
     * One document's read. ⚠ Created per [extract] call and dropped after it: the extractor holds
     * nothing between files ([TextExtractor]'s contract).
     */
    private inner class Read {
        lateinit var archive: ZipArchive
        val text = TextBudget(maxChars)
        var truncated = false
        private var inflatedLeft = maxInflatedBytes
        private var partsRead = 0
        private var allowance = 0

        /** The inflate [ZipArchive] calls: never past this part's [allowance]. */
        fun inflate(deflated: ByteArray, uncompressedSize: Int): ByteArray {
            val inflated = inflateRaw(deflated, minOf(uncompressedSize, allowance))
            // ⚠ Not complete is text not read, whichever limit stopped it: this part's share, or a
            // directory that understates the part's size.
            if (!inflated.complete) truncated = true
            return inflated.bytes
        }

        /** [entry]'s XML, cut to its share of the budget; `null` when it cannot be read. */
        fun part(entry: ZipEntry?): String? {
            entry ?: return null
            allowance = minOf(maxPartBytes, inflatedLeft)
            // ⚠⚠ A part costs what is read of the archive as well as what it inflates to, and the
            // number of parts is capped: a directory of a hundred thousand slides pointing at one
            // payload that inflates to nothing would otherwise cost no budget at all.
            if (allowance == 0 || partsRead == maxParts || entry.compressedSize > inflatedLeft) {
                truncated = true
                return null
            }
            partsRead++
            if (entry.uncompressedSize > allowance) truncated = true
            val raw = archive.read(entry)
            inflatedLeft -= entry.compressedSize.toInt()
            raw ?: return null
            // ⚠ A STORED part is returned as it lies in the archive, not through the inflate.
            val bytes = if (raw.size > allowance) raw.copyOf(allowance).also { truncated = true } else raw
            inflatedLeft = maxOf(0, inflatedLeft - maxOf(0, bytes.size - entry.compressedSize.toInt()))
            return decodeXml(bytes)
        }

        fun scan(entry: ZipEntry?, handler: XmlTextHandler): Boolean {
            val xml = part(entry) ?: return false
            scanXml(xml, handler) { text.full }
            text.lineBreak()
            return true
        }

        fun word(names: Map<String, ZipEntry>): String? {
            if (!scan(names["word/document.xml"], RunText(text))) return "word/document.xml is unreadable"
            for (name in listOf("word/footnotes.xml", "word/endnotes.xml")) scan(names[name], RunText(text))
            numbered(names, "word/header").forEach { scan(it, RunText(text)) }
            numbered(names, "word/footer").forEach { scan(it, RunText(text)) }
            return null
        }

        fun presentation(names: Map<String, ZipEntry>): String? {
            numbered(names, "ppt/slides/slide").forEach { scan(it, RunText(text)) }
            numbered(names, "ppt/notesSlides/notesSlide").forEach { scan(it, RunText(text)) }
            return null
        }

        fun workbook(names: Map<String, ZipEntry>): String? {
            val shared = SharedStrings()
            part(names["xl/sharedStrings.xml"])?.let { scanXml(it, shared) }
            numbered(names, "xl/worksheets/sheet").forEach { scan(it, SheetText(text, shared.strings)) }
            return null
        }

        fun isOpenDocument(names: Map<String, ZipEntry>): Boolean {
            return part(names["mimetype"])?.startsWith("application/vnd.oasis.opendocument") == true
        }

        fun openDocument(names: Map<String, ZipEntry>): String? {
            val manifest = names["META-INF/manifest.xml"]?.let { part(it) }
            if (manifest != null && "encryption-data" in manifest) return "encrypted"
            if (!scan(names["content.xml"], OpenDocumentText(text))) return "content.xml is unreadable"
            return null
        }
    }

    companion object {
        /** A ZIP's directory is at its end: a file past this is refused, never read from a prefix. */
        const val DEFAULT_MAX_BYTES: Int = 32 shl 20

        /** The most of one part that is inflated; a longer part is read up to it. */
        const val DEFAULT_MAX_PART_BYTES: Int = 8 shl 20

        /** The most all of a document's parts together are inflated to. */
        const val DEFAULT_MAX_INFLATED_BYTES: Int = 32 shl 20

        /** The most parts one document is read from: slides, sheets, headers and footers together. */
        const val DEFAULT_MAX_PARTS: Int = 4_096

        /** The most text one document puts in the index — the PDF readers' figure. */
        const val DEFAULT_MAX_CHARS: Int = 1 shl 20

        private val EXTENSIONS: Set<String> = setOf(
            "docx", "docm", "dotx", "dotm",
            "xlsx", "xlsm", "xltx", "xltm",
            "pptx", "pptm", "potx", "potm", "ppsx", "ppsm",
            "odt", "ott", "ods", "ots", "odp", "otp",
        )
    }
}

/** [prefix]`N.xml` parts in `N` order — `slide10` after `slide9`, which a name sort gets wrong. */
private fun numbered(names: Map<String, ZipEntry>, prefix: String): List<ZipEntry> =
    names.values
        .mapNotNull { entry ->
            if (!entry.name.startsWith(prefix) || !entry.name.endsWith(".xml")) return@mapNotNull null
            entry.name.substring(prefix.length, entry.name.length - 4).toIntOrNull()?.let { it to entry }
        }
        .sortedBy { it.first }
        .map { it.second }

/**
 * A part's bytes as text. Office writes UTF-8; a UTF-16 part (allowed, never seen) is decoded by
 * its byte-order mark rather than read as noise.
 */
private fun decodeXml(bytes: ByteArray): String {
    if (bytes.size >= 2) {
        val first = bytes[0].toInt() and 0xFF
        val second = bytes[1].toInt() and 0xFF
        val littleEndian = first == 0xFF && second == 0xFE
        if (littleEndian || (first == 0xFE && second == 0xFF)) {
            val units = (bytes.size - 2) / 2
            return CharArray(units) { i ->
                val a = bytes[2 + i * 2].toInt() and 0xFF
                val b = bytes[3 + i * 2].toInt() and 0xFF
                (if (littleEndian) (b shl 8) or a else (a shl 8) or b).toChar()
            }.concatToString()
        }
    }
    return bytes.decodeToString()
}

/**
 * The text a document keeps, at most [maxChars] of it. Control characters other than tab and line
 * breaks become spaces, as in [PlainTextExtractor]: the index marks its own matches with some.
 */
internal class TextBudget(private val maxChars: Int) {
    private val out = StringBuilder()

    /** The budget is spent: the rest of the document is not read. */
    var full = false
        private set

    fun append(chars: String) {
        for (c in chars) {
            if (out.length >= maxChars) {
                full = true
                return
            }
            out.append(if (c < ' ' && c != '\t' && c != '\n' && c != '\r') ' ' else c)
        }
    }

    /** Ends a line, unless the text is empty or already ends one. */
    fun lineBreak() {
        if (out.isNotEmpty() && out.last() != '\n') append("\n")
    }

    fun result(): String = out.toString().trim()
}

/**
 * Word's and PowerPoint's text: the character data of `t` elements, `tab` inside a run, `br`
 * and `cr` as line breaks, and a line per paragraph (`p`).
 *
 * ⚠ A `tab` outside a run is a tab-stop *definition* in a paragraph's properties, not a tab.
 * ⚠ Never read: an `mc:Fallback`, which repeats its `mc:Choice` for older readers (a text box is
 * written twice), and a tracked move's source (`w:moveFrom`), whose text is at its `w:moveTo` too.
 */
private class RunText(private val text: TextBudget) : XmlTextHandler() {
    private var inText = 0
    private var inRun = 0
    private var inUnread = 0

    override fun start(name: String, attributes: XmlAttributes) {
        if (name in UNREAD) inUnread++
        if (inUnread > 0) return
        when (name) {
            "t" -> inText++
            "r" -> inRun++
            "tab" -> if (inRun > 0) text.append("\t")
            "br", "cr" -> text.append("\n")
        }
    }

    override fun end(name: String) {
        if (name in UNREAD) {
            if (inUnread > 0) inUnread--
            return
        }
        if (inUnread > 0) return
        when (name) {
            "t" -> if (inText > 0) inText--
            "r" -> if (inRun > 0) inRun--
            "p" -> text.lineBreak()
        }
    }

    override fun text(chars: String) {
        if (inText > 0 && inUnread == 0) text.append(chars)
    }

    private companion object {
        val UNREAD = setOf("Fallback", "moveFrom")
    }
}

/**
 * `xl/sharedStrings.xml`: one string per `si`, its `t` runs joined. ⚠ A phonetic reading (`rPh`)
 * holds `t` elements too, and is not the cell's text.
 */
private class SharedStrings : XmlTextHandler() {
    val strings = ArrayList<String>()
    private val current = StringBuilder()
    private var inText = 0
    private var inPhonetic = 0

    override fun start(name: String, attributes: XmlAttributes) {
        when (name) {
            "si" -> current.clear()
            "t" -> inText++
            "rPh" -> inPhonetic++
        }
    }

    override fun end(name: String) {
        when (name) {
            "si" -> strings += current.toString()
            "t" -> if (inText > 0) inText--
            "rPh" -> if (inPhonetic > 0) inPhonetic--
        }
    }

    override fun text(chars: String) {
        if (inText > 0 && inPhonetic == 0) current.append(chars)
    }
}

/**
 * One worksheet: a line per `row`, its cells' values tab-separated. A cell's value is its `v`, or
 * its inline string's `t` runs; `t="s"` means `v` is an index into [shared].
 */
private class SheetText(private val text: TextBudget, private val shared: List<String>) : XmlTextHandler() {
    private var type: String? = null
    private val value = StringBuilder()
    private var capturing = 0
    private var inPhonetic = 0
    private var cellsInRow = 0

    override fun start(name: String, attributes: XmlAttributes) {
        when (name) {
            "row" -> cellsInRow = 0
            "c" -> {
                type = attributes["t"]
                value.clear()
            }
            "v", "t" -> capturing++
            "rPh" -> inPhonetic++
        }
    }

    override fun end(name: String) {
        when (name) {
            "v", "t" -> if (capturing > 0) capturing--
            "rPh" -> if (inPhonetic > 0) inPhonetic--
            "c" -> cell()
            "row" -> if (cellsInRow > 0) text.lineBreak()
        }
    }

    override fun text(chars: String) {
        if (capturing > 0 && inPhonetic == 0) value.append(chars)
    }

    private fun cell() {
        val raw = value.toString()
        val shown = when (type) {
            "s" -> raw.trim().toIntOrNull()?.let { shared.getOrNull(it) }
            "b", "e" -> null
            else -> raw
        }
        if (shown.isNullOrEmpty()) return
        if (cellsInRow > 0) text.append("\t")
        text.append(shown)
        cellsInRow++
    }
}

/**
 * OpenDocument's `content.xml`: the character data inside a paragraph (`p`) or heading (`h`), a
 * line each. Whitespace in character data collapses to one space, as the format defines; runs of
 * spaces are `s` elements (`c` of them), tabs `tab`, line breaks `line-break`.
 *
 * ⚠ Left out: `tracked-changes` (it holds deleted text) and `annotation` (comments).
 */
private class OpenDocumentText(private val text: TextBudget) : XmlTextHandler() {
    private var inParagraph = 0
    private var skipped = 0

    override fun start(name: String, attributes: XmlAttributes) {
        if (name in SKIPPED) {
            skipped++
            return
        }
        if (skipped > 0) return
        when (name) {
            "p", "h" -> inParagraph++
            "s" -> if (inParagraph > 0) {
                text.append(" ".repeat((attributes["c"]?.toIntOrNull() ?: 1).coerceIn(1, MAX_SPACES)))
            }
            "tab" -> if (inParagraph > 0) text.append("\t")
            "line-break" -> if (inParagraph > 0) text.append("\n")
        }
    }

    override fun end(name: String) {
        if (name in SKIPPED) {
            if (skipped > 0) skipped--
            return
        }
        if (skipped > 0) return
        if ((name == "p" || name == "h") && inParagraph > 0) {
            inParagraph--
            text.lineBreak()
        }
    }

    override fun text(chars: String) {
        if (inParagraph == 0 || skipped > 0) return
        text.append(WHITESPACE.replace(chars, " "))
    }

    private companion object {
        val SKIPPED = setOf("tracked-changes", "annotation")
        val WHITESPACE = Regex("[ \t\r\n]+")

        /** `text:c` is the file's number; a run of a billion spaces is not text. */
        const val MAX_SPACES = 64
    }
}
