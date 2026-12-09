package org.tenshu.file.proxy

/**
 * What [scanXml] reports. Names are **local** (`w:t` arrives as `t`): Office parts are read by
 * their element names, and a prefix is whatever the writer chose for a namespace.
 */
internal abstract class XmlTextHandler {
    open fun start(name: String, attributes: XmlAttributes) {}
    open fun end(name: String) {}
    open fun text(chars: String) {}
}

/** A start tag's attributes, read on demand from the tag itself. */
internal class XmlAttributes(private val xml: String, private val from: Int, private val to: Int) {

    /** The value of the attribute whose local name is [name], entity-decoded; `null` when absent. */
    operator fun get(name: String): String? {
        var i = from
        while (i < to) {
            while (i < to && xml[i].isXmlSpace()) i++
            val nameStart = i
            while (i < to && xml[i] != '=' && !xml[i].isXmlSpace()) i++
            val attribute = xml.substring(nameStart, i)
            while (i < to && xml[i] != '=') i++
            i++
            while (i < to && xml[i].isXmlSpace()) i++
            if (i >= to) return null
            val quote = xml[i]
            if (quote != '"' && quote != '\'') return null
            var valueEnd = i + 1
            while (valueEnd < to && xml[valueEnd] != quote) valueEnd++
            if (attribute.substringAfter(':') == name) return decodeXmlEntities(xml, i + 1, valueEnd)
            i = valueEnd + 1
        }
        return null
    }
}

/**
 * Walks [xml] as a stream of start tags, end tags and character data — **a scanner for text, not a
 * parser** (`drive-content-search.md` CS4-D3).
 *
 * ⚠⚠ What it never does, and why each is safe on a file the user did not write:
 * - **No DTD.** A `<!DOCTYPE …>` is skipped whole, so no entity it declares is ever expanded: the
 *   billion-laughs file has nothing to expand, and an external entity is never fetched.
 * - **No validation, no tree.** A malformed or truncated part yields the text up to where it
 *   stops making sense; nothing is held but the current position.
 * - **Five named entities and numeric references**, nothing else; an unknown `&name;` stays as
 *   written.
 *
 * [stop] is asked before every tag: a reader whose text budget is spent ends the walk there.
 */
internal fun scanXml(xml: String, handler: XmlTextHandler, stop: () -> Boolean = { false }) {
    var i = 0
    val n = xml.length
    while (i < n) {
        if (stop()) return
        val open = xml.indexOf('<', i)
        if (open < 0) {
            handler.text(decodeXmlEntities(xml, i, n))
            return
        }
        if (open > i) handler.text(decodeXmlEntities(xml, i, open))
        i = when {
            xml.startsWith("<!--", open) -> xml.indexOf("-->", open + 4).let { if (it < 0) return else it + 3 }
            xml.startsWith("<![CDATA[", open) -> {
                val close = xml.indexOf("]]>", open + 9)
                handler.text(xml.substring(open + 9, if (close < 0) n else close))
                if (close < 0) return else close + 3
            }
            xml.startsWith("<?", open) -> xml.indexOf("?>", open + 2).let { if (it < 0) return else it + 2 }
            xml.startsWith("<!", open) -> skipDeclaration(xml, open).let { if (it < 0) return else it }
            xml.startsWith("</", open) -> {
                val close = xml.indexOf('>', open + 2)
                if (close < 0) return
                handler.end(xml.substring(open + 2, close).trim().substringAfter(':'))
                close + 1
            }
            else -> {
                val close = tagEnd(xml, open + 1)
                if (close < 0) return
                val selfClosing = xml[close - 1] == '/'
                var nameEnd = open + 1
                while (nameEnd < close && !xml[nameEnd].isXmlSpace() && xml[nameEnd] != '/') nameEnd++
                val name = xml.substring(open + 1, nameEnd).substringAfter(':')
                handler.start(name, XmlAttributes(xml, nameEnd, if (selfClosing) close - 1 else close))
                if (selfClosing) handler.end(name)
                close + 1
            }
        }
    }
}

/** The `>` that ends the tag starting before [from], outside quoted attribute values; -1 if none. */
private fun tagEnd(xml: String, from: Int): Int {
    var quote = ' '
    for (i in from until xml.length) {
        val c = xml[i]
        when {
            quote != ' ' -> if (c == quote) quote = ' '
            c == '"' || c == '\'' -> quote = c
            c == '>' -> return i
        }
    }
    return -1
}

/** Past a `<!…>` declaration, a bracketed internal subset included; -1 if it never ends. */
private fun skipDeclaration(xml: String, open: Int): Int {
    var depth = 0
    for (i in open + 2 until xml.length) {
        when (xml[i]) {
            '[' -> depth++
            ']' -> depth--
            '>' -> if (depth <= 0) return i + 1
        }
    }
    return -1
}

private fun Char.isXmlSpace(): Boolean = this == ' ' || this == '\n' || this == '\r' || this == '\t'

/**
 * [xml]`[from, to)` with `&lt;`, `&gt;`, `&amp;`, `&quot;`, `&apos;` and `&#…;` decoded.
 *
 * ⚠⚠ Every search stops at [to], and the one for an entity's `;` after [MAX_ENTITY_LENGTH]: this
 * runs on every text segment and attribute of a part of megabytes, and a search that ran on to the
 * end of the part each time would make an ordinary spreadsheet quadratic.
 */
internal fun decodeXmlEntities(xml: CharSequence, from: Int, to: Int): String {
    var firstAmpersand = from
    while (firstAmpersand < to && xml[firstAmpersand] != '&') firstAmpersand++
    if (firstAmpersand == to) return xml.subSequence(from, to).toString()
    val out = StringBuilder(to - from)
    out.append(xml, from, firstAmpersand)
    var i = firstAmpersand
    while (i < to) {
        val c = xml[i]
        if (c != '&') {
            out.append(c)
            i++
            continue
        }
        var semicolon = i + 1
        val searchEnd = minOf(to, i + MAX_ENTITY_LENGTH + 1)
        while (semicolon < searchEnd && xml[semicolon] != ';') semicolon++
        val decoded: String? = if (semicolon < searchEnd) entity(xml.subSequence(i + 1, semicolon).toString()) else null
        if (decoded == null) {
            out.append(c)
            i++
        } else {
            out.append(decoded)
            i = semicolon + 1
        }
    }
    return out.toString()
}

private fun entity(name: String): String? = when {
    name == "lt" -> "<"
    name == "gt" -> ">"
    name == "amp" -> "&"
    name == "quot" -> "\""
    name == "apos" -> "'"
    name.startsWith("#x") || name.startsWith("#X") -> codePoint(name.substring(2).toIntOrNull(16))
    name.startsWith("#") -> codePoint(name.substring(1).toIntOrNull())
    else -> null
}

private fun codePoint(value: Int?): String = when {
    value == null || value < 0 || value > 0x10FFFF || value in 0xD800..0xDFFF -> "�"
    value < 0x10000 -> value.toChar().toString()
    else -> {
        val offset = value - 0x10000
        charArrayOf((0xD800 + (offset shr 10)).toChar(), (0xDC00 + (offset and 0x3FF)).toChar()).concatToString()
    }
}

private const val MAX_ENTITY_LENGTH = 10
