package org.tenshu.mail

/**
 * Two readings of an HTML mail body (`docs/proposals/mail-private-email-service.md` §3.6): plain
 * text, and text with structure.
 *
 * ⚠⚠ Neither reading loads anything an HTML body points at (images, style sheets, frames, fonts)
 * or runs a script. [toPlainText] is text, and links lose their target; [toDocument] is text and
 * structure, and keeps a link's target only when it is `http` or `https`.
 *
 * Pure string transforms with no parser state to exploit: a malformed body yields odd text, never
 * an error.
 */
object MailHtml {

    /** Elements whose content is never text the reader should see. */
    private val HIDDEN_ELEMENTS = listOf("script", "style", "head", "title", "template", "noscript", "iframe", "object", "svg")

    /** Elements that start a new line where they open or close. */
    private val BLOCK_ELEMENTS = setOf(
        "p", "div", "br", "li", "ul", "ol", "tr", "table", "h1", "h2", "h3", "h4", "h5", "h6",
        "blockquote", "pre", "hr", "section", "article", "header", "footer",
    )

    private val ENTITY = Regex("&#([0-9]{1,7});|&#[xX]([0-9A-Fa-f]{1,6});|&([A-Za-z][A-Za-z0-9]{1,31});")
    private val SPACES = Regex("[ \\t\\u00A0]+")
    private val BLANK_LINES = Regex("\\n{3,}")
    private const val HEX = "0123456789abcdefABCDEF"

    private val NAMED_ENTITIES = mapOf(
        "amp" to "&", "nbsp" to " ", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'",
        "lsquo" to "\u2018", "rsquo" to "\u2019", "ldquo" to "\u201C", "rdquo" to "\u201D",
        "ndash" to "\u2013", "mdash" to "\u2014", "hellip" to "\u2026", "bull" to "\u2022",
        "middot" to "\u00B7", "copy" to "\u00A9", "reg" to "\u00AE", "trade" to "\u2122",
        "euro" to "\u20AC", "pound" to "\u00A3", "yen" to "\u00A5", "cent" to "\u00A2",
        "deg" to "\u00B0", "times" to "\u00D7", "divide" to "\u00F7", "laquo" to "\u00AB",
        "raquo" to "\u00BB", "shy" to "", "zwnj" to "", "zwj" to "",
    )

    /**
     * Characters that are not text the reader should see: C0 and C1 controls other than tab and
     * line feed, and the bidirectional overrides and isolates, which can make text read in an order
     * other than the one it is stored in.
     */
    private fun isHidden(code: Int): Boolean =
        (code < 0x20 && code != 0x0A && code != 0x09) || code in 0x7F..0x9F ||
            code in 0x202A..0x202E || code in 0x2066..0x2069 || code == 0x200E || code == 0x200F

    /** The deepest quote or list nesting a [MailDocument] keeps; deeper is shown at this depth. */
    const val MAX_DEPTH = 6

    /** The most blocks a [MailDocument] has; the rest of a longer body runs on in the last one. */
    const val MAX_BLOCKS = 4_000

    /**
     * [html] as text and structure, for a screen that renders it (§3.9 *Showing an HTML body*).
     * Hidden elements and comments go as in [toPlainText]; what is left is read into paragraphs,
     * headings, lists, quotes, preformatted text and a few inline styles, and links keep their
     * target only when it is `http` or `https`.
     *
     * ⚠⚠ **Linear in the length of [html]**, like [toPlainText], and for the same reason.
     */
    fun toDocument(html: String): MailDocument {
        var text = dropComments(html)
        for (element in HIDDEN_ELEMENTS) text = dropClosedElements(text, element)
        return MailDocumentReader(text).read()
    }

    /**
     * [source] as an image source a renderer may load when the user asks: `https`, with no user
     * part or invisible characters, as a [MailRun.imageSource] holds; else `null`.
     */
    fun safeImageSource(source: String): String? =
        MailDocumentReader.safeLink(source)?.takeIf { it.startsWith("https://", ignoreCase = true) }

    /**
     * The `Content-ID` a `cid:` image [source] names (RFC 2392: percent-encoded, without the angle
     * brackets), or `null` for any other source or one no part could carry.
     */
    fun contentIdOf(source: String): String? {
        val trimmed = source.trim()
        if (!trimmed.startsWith("cid:", ignoreCase = true)) return null
        val encoded = trimmed.substring(4)
        val bytes = ArrayList<Byte>(encoded.length)
        var i = 0
        while (i < encoded.length) {
            val c = encoded[i]
            val hex = if (c == '%' && i + 2 <= encoded.lastIndex && encoded[i + 1] in HEX && encoded[i + 2] in HEX) encoded.substring(i + 1, i + 3).toInt(16) else null
            if (hex != null) {
                bytes += hex.toByte()
                i += 3
            } else {
                c.toString().encodeToByteArray().forEach { bytes += it }
                i++
            }
        }
        val id = bytes.toByteArray().decodeToString()
        return id.takeIf { it.isNotEmpty() && '\uFFFD' !in it && MailAttachment.isValidInlineCid(it) && it.none { ch -> ch.category == CharCategory.FORMAT } }
    }

    /** The host of an `http` or `https` link [target] of a [MailDocument], without its port. */
    fun linkHost(target: String): String? = MailDocumentReader.linkHost(target)

    /**
     * [html] as plain text.
     *
     * ⚠⚠ **Linear in the length of [html].** The body is a contact's, so it may be built to be slow:
     * a pattern that rescans the rest of the text from every unclosed `<` or `<script>` takes
     * minutes on a body of a few hundred kilobytes. Every pass below walks the text once.
     */
    fun toPlainText(html: String): String {
        var text = dropComments(html)
        for (element in HIDDEN_ELEMENTS) {
            // ⚠ Only a closed element is dropped whole: an unclosed one loses its tag alone below,
            // so one stray `<style>` cannot hide the rest of the body.
            text = dropClosedElements(text, element)
        }
        text = text.replace("\r\n", "\n").replace('\r', '\n')
        // Line breaks in the source are spacing in HTML; the block elements below make the lines.
        text = text.replace('\n', ' ')
        text = replaceTags(text)
        text = decodeEntities(text)
        return text.lines()
            // A line of nothing a reader can see is blank: newsletters pad the inbox preview with
            // invisible characters, which would otherwise be the whole preview.
            .joinToString("\n") { line -> SPACES.replace(line, " ").trim().takeUnless { it.all(::isInvisible) }.orEmpty() }
            .replace(BLANK_LINES, "\n\n")
            .trim()
    }

    /** Every `<!-- … -->` removed; an unclosed comment runs to the end. */
    private fun dropComments(text: String): String {
        val out = StringBuilder(text.length)
        var from = 0
        while (true) {
            val open = text.indexOf("<!--", from)
            if (open < 0) break
            out.append(text, from, open)
            val close = text.indexOf("-->", open + 4)
            if (close < 0) return out.toString()
            from = close + 3
        }
        return out.append(text, from, text.length).toString()
    }

    /**
     * Every closed `<name …>…</name>` of [name] (any case) replaced by a space: the first closing
     * tag after the opening one ends it, and an opening tag with no closing tag after it stays.
     */
    private fun dropClosedElements(text: String, name: String): String {
        // Where each closing tag `</name\s*>` starts and ends, found in one walk.
        val closeStarts = ArrayList<Int>()
        val closeEnds = ArrayList<Int>()
        var at = text.indexOf("</", 0)
        while (at >= 0) {
            var i = at + 2
            if (text.regionMatches(i, name, 0, name.length, ignoreCase = true)) {
                i += name.length
                while (i < text.length && isRegexSpace(text[i])) i++
                if (i < text.length && text[i] == '>') {
                    closeStarts += at
                    closeEnds += i + 1
                }
            }
            at = text.indexOf("</", at + 2)
        }
        if (closeStarts.isEmpty()) return text

        val out = StringBuilder(text.length)
        var from = 0
        var next = 0
        var at2 = text.indexOf('<', 0)
        while (at2 >= 0) {
            val afterName = at2 + 1 + name.length
            if (text.regionMatches(at2 + 1, name, 0, name.length, ignoreCase = true) &&
                (afterName >= text.length || !isWordChar(text[afterName]))
            ) {
                val tagEnd = text.indexOf('>', afterName)
                // No `>` left: nothing after this can be an opening tag either.
                if (tagEnd < 0) break
                while (next < closeStarts.size && closeStarts[next] <= tagEnd) next++
                // No closing tag left: no later opening tag can be closed either.
                if (next >= closeStarts.size) break
                out.append(text, from, at2).append(' ')
                from = closeEnds[next]
                next++
                at2 = text.indexOf('<', from)
                continue
            }
            at2 = text.indexOf('<', at2 + 1)
        }
        return out.append(text, from, text.length).toString()
    }

    /**
     * Every tag (`<name …>`, `</name …>`, `<!…>`, `<?…>`) replaced by a line break for a
     * [BLOCK_ELEMENTS] name, else by nothing. A `<` that starts no tag stays as text.
     */
    private fun replaceTags(text: String): String {
        val out = StringBuilder(text.length)
        var from = 0
        var at = text.indexOf('<', 0)
        while (at >= 0) {
            var nameStart = at + 1
            if (nameStart < text.length && text[nameStart] == '/') nameStart++
            val isNamed = nameStart < text.length && isAsciiLetter(text[nameStart])
            val isOther = at + 1 < text.length && (text[at + 1] == '!' || text[at + 1] == '?')
            if (isNamed || isOther) {
                val tagEnd = text.indexOf('>', at + 1)
                // No `>` left: nothing after this can be a tag either.
                if (tagEnd < 0) break
                val name = if (isNamed) {
                    var nameEnd = nameStart + 1
                    while (nameEnd < text.length && (isAsciiLetter(text[nameEnd]) || text[nameEnd] in '0'..'9' || text[nameEnd] == '-')) nameEnd++
                    text.substring(nameStart, nameEnd).lowercase()
                } else {
                    ""
                }
                out.append(text, from, at)
                if (name in BLOCK_ELEMENTS) out.append('\n')
                from = tagEnd + 1
                at = text.indexOf('<', from)
                continue
            }
            at = text.indexOf('<', at + 1)
        }
        return out.append(text, from, text.length).toString()
    }

    private fun isAsciiLetter(c: Char) = c in 'a'..'z' || c in 'A'..'Z'

    private fun isWordChar(c: Char) = isAsciiLetter(c) || c in '0'..'9' || c == '_'

    /** The characters `\\s` matches on the JVM: space, tab, line feed, vertical tab, form feed, CR. */
    private fun isRegexSpace(c: Char) = c == ' ' || c == '\t' || c == '\n' || c == '\u000B' || c == '\u000C' || c == '\r'

    /**
     * Every entity decoded in **one pass**, so a decoded `&` never starts another entity
     * (`&amp;lt;` reads `&lt;`, `&#38;lt;` too). An unknown name stays as written. Hidden
     * characters ([isHidden]) are dropped whether written raw or as an entity.
     */
    /**
     * Whether [c] shows nothing: white space, a format character (a zero-width space or joiner, a
     * soft hyphen) or the combining grapheme joiner, which mailing tools repeat in a hidden
     * preheader to pad what the inbox shows of a message.
     */
    fun isInvisible(c: Char): Boolean =
        c.isWhitespace() || c.category == CharCategory.FORMAT || c == '\u034F'

    internal fun decodeEntities(text: String): String {
        val decoded = ENTITY.replace(text) { match ->
            val (decimal, hex, name) = match.destructured
            when {
                name.isNotEmpty() -> NAMED_ENTITIES[name] ?: NAMED_ENTITIES[name.lowercase()] ?: match.value
                else -> {
                    val code = if (decimal.isNotEmpty()) decimal.toIntOrNull() else hex.toIntOrNull(16)
                    if (code == null || code > 0x10FFFF || code in 0xD800..0xDFFF || isHidden(code)) "" else codePointToString(code)
                }
            }
        }
        return buildString(decoded.length) { decoded.forEach { if (!isHidden(it.code)) append(it) } }
    }

    private fun codePointToString(code: Int): String =
        if (code < 0x10000) {
            code.toChar().toString()
        } else {
            val offset = code - 0x10000
            charArrayOf((0xD800 + (offset shr 10)).toChar(), (0xDC00 + (offset and 0x3FF)).toChar()).concatToString()
        }
}
