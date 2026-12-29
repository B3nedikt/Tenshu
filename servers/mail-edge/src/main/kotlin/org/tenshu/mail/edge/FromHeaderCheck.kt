package org.tenshu.mail.edge

/**
 * Who a message says wrote it. rspamd judges one `From` domain, and every device shows the first mailbox of the first
 * `From` (§3.10 *The sender check is shown*), so a message with two authors, in two headers or in one list, is
 * refused (RFC 7489 §6.6.1).
 *
 * ⚠⚠ Anything else that is not plainly one mailbox is delivered, with no [Author.address]: no DMARC pass then holds
 * for it (`dmarcResultFor`), so however rspamd and a device each read it, nobody shows as verified. Sloppy headers
 * are common in real mail, and refusing them would lose it.
 *
 * Reads the header section only, byte for byte as ISO-8859-1, so no charset can hide a comma.
 */
object FromHeaderCheck {

    /**
     * @property address the one mailbox the `From` plainly is, or `null` when there is none or its form has two
     *   readings. For its domain only: a quoted local part is shortened to `"`.
     */
    class Author(val address: String?)

    /** The author of [raw], or `null` when it names two and is to be refused. */
    fun authorOf(raw: ByteArray): Author? {
        val froms = headerFields(raw).filter { it.first.equals("From", ignoreCase = true) }
        if (froms.size > 1) return null
        return if (froms.isEmpty()) Author(null) else authorOfValue(froms[0].second)
    }

    /** The unfolded header fields, name and value, up to the first empty line. */
    internal fun headerFields(raw: ByteArray): List<Pair<String, String>> {
        val text = String(raw, 0, headerEnd(raw), Charsets.ISO_8859_1)
        val fields = ArrayList<Pair<String, String>>()
        var name: String? = null
        val value = StringBuilder()
        fun flush() {
            name?.let { fields += it to value.toString() }
            name = null
            value.setLength(0)
        }
        var at = 0
        while (at < text.length) {
            var end = text.indexOf('\n', at)
            if (end < 0) end = text.length
            val line = text.substring(at, end).removeSuffix("\r")
            at = end + 1
            if (line.isEmpty()) break
            if (line[0] == ' ' || line[0] == '\t') {
                if (name != null) value.append(' ').append(line.trim())
                continue
            }
            flush()
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            name = line.substring(0, colon).trim()
            value.append(line.substring(colon + 1).trim())
        }
        flush()
        return fields
    }

    /** Where the header section ends: the start of its first empty line, or the end of [raw]. */
    private fun headerEnd(raw: ByteArray): Int {
        var at = 0
        while (at < raw.size) {
            if (raw[at] == LF) return at
            if (raw[at] == CR && at + 1 < raw.size && raw[at + 1] == LF) return at
            while (at < raw.size && raw[at] != LF) at++
            at++
        }
        return raw.size
    }

    private const val CR: Byte = '\r'.code.toByte()
    private const val LF: Byte = '\n'.code.toByte()

    /** [authorOf] for an address header's unfolded value. */
    internal fun authorOfValue(value: String): Author? {
        val list = entries(value)
        if (list.entries.count { '@' in it.text } > 1) return null
        return Author(list.entries.singleOrNull()?.takeIf { list.isPlain }?.let { plainAddress(value, it) })
    }

    /**
     * The address when [entry], the only one in [value], is `a@b` or `name <a@b>`, with comments anywhere but inside the address.
     *
     * ⚠⚠ A `<` after the address leaves none, even inside quotes or a comment: the device takes the last one it finds.
     */
    private fun plainAddress(value: String, entry: Entry): String? {
        if (value.lastIndexOf('<') != entry.angleAt) return null
        val text = entry.text.trim()
        if (entry.angleAt < 0) return text.takeIf(::isAddress)
        if (!text.endsWith('>')) return null
        return text.substringAfter('<').dropLast(1).trim().takeIf(::isAddress)
    }

    /** `local@domain`, with no space, special character or second `@`; a quoted local part reads as `"` ([Entry]). */
    private fun isAddress(text: String): Boolean {
        val local = text.substringBefore('@')
        val domain = text.substringAfter('@', "")
        fun plain(part: String) = part.isNotEmpty() && part.all { it.code in 0x21..0x7E && it !in SPECIALS }
        return (local == "\"" || plain(local)) && plain(domain)
    }

    private const val SPECIALS = "<>,;:\"()[]\\@"

    /**
     * One top-level entry of an address list: its [text] without comments, each quoted string as a single `"`, and
     * where in the header's value its `<` is (-1 for none).
     */
    private class Entry(val text: String, val angleAt: Int)

    /** @property isPlain no group, and every quote, comment and angle closed. */
    private class Entries(val entries: List<Entry>, val isPlain: Boolean)

    /**
     * The comma-separated entries that are not empty, a group's members among them; never split inside a quoted
     * string, a comment or an angle-bracketed address.
     */
    private fun entries(value: String): Entries {
        val out = ArrayList<Entry>()
        val text = StringBuilder()
        var angleAt = -1
        var inQuotes = false
        var commentDepth = 0
        var inAngle = false
        var hasGroup = false
        fun flush() {
            if (text.isNotBlank()) out += Entry(text.toString(), angleAt)
            text.setLength(0)
            angleAt = -1
        }
        var i = 0
        while (i < value.length) {
            val c = value[i]
            when {
                inQuotes -> when (c) {
                    '\\' -> i++
                    '"' -> inQuotes = false
                }
                commentDepth > 0 -> when (c) {
                    '\\' -> i++
                    '(' -> commentDepth++
                    ')' -> commentDepth--
                }
                c == '"' -> { inQuotes = true; text.append(c) }
                c == '(' -> commentDepth++
                inAngle -> {
                    if (c == '>') inAngle = false
                    text.append(c)
                }
                c == '<' -> {
                    inAngle = true
                    if (angleAt < 0) angleAt = i
                    text.append(c)
                }
                // A group's display name ends at ':'; its members follow, so the name is not one.
                c == ':' -> { hasGroup = true; text.setLength(0); angleAt = -1 }
                c == ',' || c == ';' -> flush()
                else -> text.append(c)
            }
            i++
        }
        flush()
        return Entries(out, isPlain = !hasGroup && !inQuotes && commentDepth == 0 && !inAngle)
    }
}
