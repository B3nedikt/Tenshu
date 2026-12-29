package org.tenshu.core.file

/**
 * The caption a photo carries in its own bytes (`photos-embedded-captions.md` CAP-D2).
 *
 * Three places hold it, and the first one present wins, the order the Metadata Working Group
 * gives:
 * 1. XMP `dc:description` ([readXmpDescription]);
 * 2. IPTC IIM 2:120 Caption-Abstract ([readIimCaption]);
 * 3. EXIF `ImageDescription`, with camera boilerplate dropped ([exifDescriptionOrNull]).
 *
 * ⚠⚠ Everything here parses text from files the user did not author, inside the proxy. Nothing
 * throws, every read is bounds-checked, and the XMP reader is a scan, not an XML parser: it has no
 * DTD, no external entity and no entity expansion to exploit.
 */
internal fun pickCaption(xmp: String?, iim: String?, exif: String?): String? =
    xmp ?: iim ?: exif

/** ⚠ IIM's own limit for 2:120, applied to every source so one source cannot outgrow the others. */
internal const val MAX_CAPTION_CHARS = 2000

/**
 * ⚠ An upper bound on an XMP packet this reads. A JPEG segment cannot exceed 64 KiB anyway; a HEIC
 * item or a PNG chunk can, and a description does not need more than this.
 */
internal const val MAX_XMP_BYTES = 256 * 1024

// ── XMP ──────────────────────────────────────────────────────────────────────────────────────

private const val DC_NAMESPACE = "http://purl.org/dc/elements/1.1/"
private const val RDF_NAMESPACE = "http://www.w3.org/1999/02/22-rdf-syntax-ns#"

/**
 * `dc:description` from an XMP packet: the `x-default` entry of its `rdf:Alt`, else the first
 * entry, else the element's plain text, else the attribute form some tools write
 * (`dc:description="…"` on `rdf:Description`).
 *
 * ⚠ The prefix is whatever the packet binds the Dublin Core namespace to, read from its `xmlns:`
 * declaration. Almost every writer says `dc`, but the prefix is the writer's choice, and a reader
 * that hardcodes it reads nothing from a file that chose another.
 */
internal fun readXmpDescription(xmp: String): String? {
    val dc = prefixFor(xmp, DC_NAMESPACE) ?: return null
    val rdf = prefixFor(xmp, RDF_NAMESPACE) ?: "rdf"

    val open = "<$dc:description"
    var at = xmp.indexOf(open)
    while (at >= 0) {
        val afterName = at + open.length
        val next = xmp.getOrNull(afterName)
        // ⚠ `<dc:descriptionX` is another element. Only `>`, `/` or whitespace ends the name.
        if (next == '>' || next == '/' || next?.isWhitespace() == true) {
            val tagEnd = xmp.indexOf('>', afterName)
            if (tagEnd < 0) return null
            if (xmp[tagEnd - 1] == '/') return attributeDescription(xmp, dc)
            val close = xmp.indexOf("</$dc:description>", tagEnd)
            if (close < 0) return null
            return descriptionContent(xmp.substring(tagEnd + 1, close), rdf)
        }
        at = xmp.indexOf(open, afterName)
    }
    return attributeDescription(xmp, dc)
}

/** The prefix [namespace] is bound to, from `xmlns:p="namespace"` (either quote), or `null`. */
private fun prefixFor(xmp: String, namespace: String): String? {
    for (quote in charArrayOf('"', '\'')) {
        val value = "$quote$namespace$quote"
        var at = xmp.indexOf(value)
        var guard = 0
        // ⚠ Every occurrence, not the first: the URI can also appear as an attribute's value.
        while (at >= 0 && guard++ < MAX_NAMESPACE_OCCURRENCES) {
            declaredPrefix(xmp, at)?.let { return it }
            at = xmp.indexOf(value, at + value.length)
        }
    }
    return null
}

/** The `p` of `xmlns:p =` ending just before [valueAt], spaces around `=` allowed; else `null`. */
private fun declaredPrefix(xmp: String, valueAt: Int): String? {
    var k = valueAt - 1
    while (k >= 0 && xmp[k].isWhitespace()) k--
    if (k < 0 || xmp[k] != '=') return null
    k--
    while (k >= 0 && xmp[k].isWhitespace()) k--
    val end = k + 1
    while (k >= 0 && (xmp[k].isLetterOrDigit() || xmp[k] == '_' || xmp[k] == '-' || xmp[k] == '.')) k--
    val prefix = xmp.substring(k + 1, end)
    if (prefix.isEmpty() || k < 5 || !xmp.startsWith("xmlns:", k - 5)) return null
    return prefix
}

private const val MAX_NAMESPACE_OCCURRENCES = 64

/** The `rdf:li` to use: the one marked `x-default`, else the first. Plain text when there is none. */
private fun descriptionContent(content: String, rdf: String): String? {
    val open = "<$rdf:li"
    val close = "</$rdf:li>"
    var first: String? = null
    var at = content.indexOf(open)
    if (at < 0) return cleanCaption(decodeXmlText(content))
    while (at >= 0) {
        val tagEnd = content.indexOf('>', at + open.length)
        if (tagEnd < 0) break
        val tag = content.substring(at, tagEnd)
        val end = content.indexOf(close, tagEnd)
        if (end < 0) break
        val text = cleanCaption(decodeXmlText(content.substring(tagEnd + 1, end)))
        if (text != null) {
            if (attributeValue(tag, "xml:lang") == "x-default") return text
            if (first == null) first = text
        }
        at = content.indexOf(open, end + close.length)
    }
    return first
}

/** The attribute form: `dc:description="…"`, anywhere in the packet. */
private fun attributeDescription(xmp: String, dc: String): String? {
    for (quote in charArrayOf('"', '\'')) {
        val open = "$dc:description=$quote"
        var at = xmp.indexOf(open)
        while (at >= 0) {
            // ⚠ Preceded by whitespace, or it is `xdc:description=` and another namespace.
            if (at > 0 && xmp[at - 1].isWhitespace()) {
                val start = at + open.length
                val end = xmp.indexOf(quote, start)
                if (end < 0) return null
                return cleanCaption(decodeXmlText(xmp.substring(start, end)))
            }
            at = xmp.indexOf(open, at + open.length)
        }
    }
    return null
}

private fun attributeValue(tag: String, name: String): String? {
    for (quote in charArrayOf('"', '\'')) {
        val open = "$name=$quote"
        val at = tag.indexOf(open)
        if (at < 0) continue
        val end = tag.indexOf(quote, at + open.length)
        if (end < 0) continue
        return tag.substring(at + open.length, end)
    }
    return null
}

/**
 * XML character data to text: a `CDATA` section as written, the five predefined entities and
 * numeric references decoded, any element inside it dropped.
 *
 * ⚠⚠ Nothing else is expanded. An entity this does not know stays literally `&name;`, so a packet
 * that declares its own entities gets them printed, not expanded: the billion-laughs file reads as
 * text and costs nothing.
 */
internal fun decodeXmlText(raw: String): String = buildString {
    var i = 0
    while (i < raw.length) {
        val c = raw[i]
        when {
            raw.startsWith("<![CDATA[", i) -> {
                val end = raw.indexOf("]]>", i + 9)
                val stop = if (end < 0) raw.length else end
                append(raw, i + 9, stop)
                i = if (end < 0) raw.length else end + 3
            }
            c == '<' -> {
                val end = raw.indexOf('>', i)
                i = if (end < 0) raw.length else end + 1
            }
            c == '&' -> {
                // ⚠⚠ Looked for within the next ten characters only. `indexOf(';', i)` scans to the
                // end of the packet for every `&`, and a packet of 250,000 of them is a second of CPU.
                val end = semicolonWithin(raw, i + 1, MAX_ENTITY_CHARS)
                val entity = if (end > i + 1) raw.substring(i + 1, end) else null
                val decoded = entity?.let(::decodeEntity)
                if (decoded != null) {
                    append(decoded)
                    i = end + 1
                } else {
                    append(c)
                    i++
                }
            }
            else -> {
                append(c)
                i++
            }
        }
    }
}

private const val MAX_ENTITY_CHARS = 10

/** The index of `;` in `raw[from, from + within)`, or -1. */
private fun semicolonWithin(raw: String, from: Int, within: Int): Int {
    val stop = minOf(raw.length, from + within)
    for (k in from until stop) if (raw[k] == ';') return k
    return -1
}

private fun decodeEntity(name: String): String? = when {
    name == "lt" -> "<"
    name == "gt" -> ">"
    name == "amp" -> "&"
    name == "quot" -> "\""
    name == "apos" -> "'"
    name.startsWith("#x") || name.startsWith("#X") -> name.substring(2).toIntOrNull(16)?.let(::codePointText)
    name.startsWith("#") -> name.substring(1).toIntOrNull()?.let(::codePointText)
    else -> null
}

/** ⚠ A reference to a NUL, a surrogate or past U+10FFFF is not a character; it is dropped as unknown. */
private fun codePointText(cp: Int): String? = when {
    cp <= 0 || cp > 0x10FFFF || cp in 0xD800..0xDFFF -> null
    cp < 0x10000 -> cp.toChar().toString()
    else -> {
        val v = cp - 0x10000
        charArrayOf((0xD800 + (v shr 10)).toChar(), (0xDC00 + (v and 0x3FF)).toChar()).concatToString()
    }
}

// ── IPTC IIM, inside a Photoshop image resource block ─────────────────────────────────────────

/** `8BIM` resource 0x0404: the IPTC-NAA record. */
private const val RESOURCE_IPTC = 0x0404

/**
 * Caption-Abstract (2:120) from a Photoshop image resource block: the bytes after a JPEG `APP13`'s
 * `Photoshop 3.0\0`, every such segment joined in file order.
 */
internal fun readIimCaption(irb: ByteArray): String? {
    val iim = iptcResource(irb) ?: return null
    var utf8 = false
    var caption: ByteArray? = null
    var at = 0
    var guard = 0
    while (at + 5 <= iim.size && guard++ < MAX_IIM_DATASETS) {
        // Tag marker 0x1C, record, dataset, then a 16-bit length.
        if (iim[at] != 0x1C.toByte()) break
        val record = iim[at + 1].toInt() and 0xFF
        val dataset = iim[at + 2].toInt() and 0xFF
        val length = iim.u16(at + 3, littleEndian = false)
        // ⚠ The high bit marks an extended dataset (large binary data, never a caption): the low
        // fifteen bits say how many bytes the real length takes. It is walked past, not stopped at,
        // or a preview stored before 2:120 would hide the caption.
        if (length and 0x8000 != 0) {
            val lengthBytes = length and 0x7FFF
            if (lengthBytes !in 1..4 || at + 5 + lengthBytes > iim.size) break
            var size = 0L
            for (k in 0 until lengthBytes) size = (size shl 8) or (iim[at + 5 + k].toLong() and 0xFF)
            val next = at + 5L + lengthBytes + size
            if (next > iim.size) break
            at = next.toInt()
            continue
        }
        val start = at + 5
        if (start + length > iim.size) break
        when {
            // 1:90 CodedCharacterSet: `ESC % G` says UTF-8.
            record == 1 && dataset == 90 ->
                utf8 = length >= 3 && iim[start] == 0x1B.toByte() &&
                    iim[start + 1] == '%'.code.toByte() && iim[start + 2] == 'G'.code.toByte()
            record == 2 && dataset == 120 && caption == null ->
                caption = iim.copyOfRange(start, start + length)
        }
        at = start + length
    }
    val bytes = caption ?: return null
    return cleanCaption(if (utf8) bytes.decodeToString() else decodeLegacyText(bytes))
}

/** The data of resource 0x0404 in a run of `8BIM` resources, or `null`. */
private fun iptcResource(irb: ByteArray): ByteArray? {
    var at = 0
    var guard = 0
    while (at + 12 <= irb.size && guard++ < MAX_IRB_RESOURCES) {
        if (!(irb[at] == '8'.code.toByte() && irb[at + 1] == 'B'.code.toByte() &&
                irb[at + 2] == 'I'.code.toByte() && irb[at + 3] == 'M'.code.toByte())
        ) return null
        val id = irb.u16(at + 4, littleEndian = false)
        // A Pascal name: a length byte and the name, padded so the two together are even.
        val nameLength = irb[at + 6].toInt() and 0xFF
        var p = at + 7 + nameLength
        if ((1 + nameLength) % 2 != 0) p++
        if (p + 4 > irb.size) return null
        val size = irb.u32(p, littleEndian = false)
        p += 4
        if (size < 0 || p + size > irb.size) return null
        if (id == RESOURCE_IPTC) return irb.copyOfRange(p, p + size.toInt())
        // ⚠ The data is padded to an even length too.
        at = p + size.toInt() + (size.toInt() and 1)
    }
    return null
}

private const val MAX_IIM_DATASETS = 4096
private const val MAX_IRB_RESOURCES = 4096

// ── EXIF ImageDescription ─────────────────────────────────────────────────────────────────────

/**
 * What cameras write into `ImageDescription` by themselves. ⚠ Compared case-insensitively against
 * the trimmed whole value. A false hit hides a caption somebody wrote, so this holds only strings
 * no person would choose as one.
 */
private val CAMERA_BOILERPLATE = setOf(
    "OLYMPUS DIGITAL CAMERA",
    "SONY DSC",
    "DIGITAL CAMERA",
    "KODAK DIGITAL STILL CAMERA",
    "MINOLTA DIGITAL CAMERA",
    "SAMSUNG DIGITAL CAMERA",
    "PENTAX DIGITAL CAMERA",
    "DEFAULT",
    "IMAGE",
    "PICTURE",
    "DESCRIPTION",
    "UNTITLED",
)

/**
 * EXIF `ImageDescription`, unless it is something a camera wrote by itself: one of the strings
 * above, a `DCIM` folder path, or the camera's own make or model again.
 *
 * ⚠⚠ Applied to EXIF alone. XMP and IPTC are written by software a person drove, so whatever they
 * say is taken as written.
 */
internal fun exifDescriptionOrNull(description: String?, make: String?, model: String?): String? {
    val text = cleanCaption(description) ?: return null
    val upper = text.uppercase()
    if (upper in CAMERA_BOILERPLATE) return null
    if (upper.startsWith("DCIM")) return null
    val m = make?.trim()?.uppercase()
    val n = model?.trim()?.uppercase()
    if (upper == m || upper == n || (m != null && n != null && (upper == "$m $n" || upper == "$n $m"))) return null
    return text
}

// ── shared ────────────────────────────────────────────────────────────────────────────────────

/**
 * Trimmed, capped at [MAX_CAPTION_CHARS], `null` when nothing is left.
 *
 * ⚠ NULs and other C0 controls except tab and newline are dropped: a caption read from a
 * fixed-width field is often padded with them, and they render as boxes.
 */
internal fun cleanCaption(raw: String?): String? {
    if (raw == null) return null
    val kept = buildString {
        for (c in raw.replace("\r\n", "\n")) {
            if (c >= ' ' || c == '\n' || c == '\t') append(c) else if (c == '\r') append('\n')
        }
    }.trim()
    if (kept.isEmpty()) return null
    return if (kept.length <= MAX_CAPTION_CHARS) kept else kept.take(MAX_CAPTION_CHARS).trimEnd()
}

/**
 * Bytes in a field whose charset nobody stated: UTF-8 when they are valid UTF-8, else Windows-1252.
 *
 * ⚠⚠ Both halves are real. EXIF says ASCII and phones write UTF-8 into it; old Photoshop files
 * wrote IIM in the system codepage, and a German caption's umlauts are bytes that are not valid
 * UTF-8. Decoding the second as UTF-8 prints replacement boxes where the umlauts were.
 */
internal fun decodeLegacyText(bytes: ByteArray): String =
    try {
        bytes.decodeToString(throwOnInvalidSequence = true)
    } catch (e: CharacterCodingException) {
        buildString(bytes.size) {
            for (b in bytes) {
                val v = b.toInt() and 0xFF
                append(if (v in 0x80..0x9F) CP1252_HIGH[v - 0x80] else v.toChar())
            }
        }
    }

/** Windows-1252's 0x80–0x9F; the five it leaves undefined map to themselves, as Latin-1 does. */
private val CP1252_HIGH = charArrayOf(
    '€', '\u0081', '‚', 'ƒ', '„', '…', '†', '‡',
    'ˆ', '‰', 'Š', '‹', 'Œ', '\u008D', 'Ž', '\u008F',
    '\u0090', '‘', '’', '“', '”', '•', '–', '—',
    '˜', '™', 'š', '›', 'œ', '\u009D', 'ž', 'Ÿ',
)
