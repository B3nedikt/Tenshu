package org.tenshu.mail

/**
 * Builds a [MailDocument] from an HTML body whose comments and closed hidden elements are already
 * gone ([MailHtml.toDocument]). One walk over the text: every tag is read once, and the state kept
 * between tags is counters, a list stack, and the block being built.
 */
internal class MailDocumentReader(private val html: String) {

    private val blocks = ArrayList<MailBlock>()
    private var runs = ArrayList<MailRun>()
    private val text = StringBuilder()

    private var bold = 0
    private var italic = 0
    private var underline = 0
    private var strike = 0
    private var code = 0
    private var pre = 0
    private var quote = 0
    private var heading = 0
    private var link: String? = null

    /** Open lists, innermost last: the next number of an ordered one, or [BULLETED]. */
    private val lists = ArrayList<Int>()

    /** The marker of a list item that has no text yet. */
    private var marker: String? = null

    /** Whether the text so far in this block ends in a space, or there is none: a space here is dropped. */
    private var atSpace = true

    /**
     * Line breaks at the end of this block's text, counted to [MAX_BREAKS]: further ones are dropped,
     * as are breaks before any text, so a body of nothing but breaks cannot become a million lines.
     */
    private var breaks = MAX_BREAKS

    /** Whether the block being built has visible text or an image yet. */
    private var blockVisible = false

    /**
     * Past [MailHtml.MAX_BLOCKS]: the last block, whose kind, depths and marker are those it had
     * when the cap was reached, and into which the rest of the body runs on.
     */
    private var runOn: MailBlock? = null

    fun read(): MailDocument {
        var from = 0
        var at = html.indexOf('<', 0)
        while (at >= 0) {
            var nameStart = at + 1
            val closing = nameStart < html.length && html[nameStart] == '/'
            if (closing) nameStart++
            val isNamed = nameStart < html.length && isAsciiLetter(html[nameStart])
            val isOther = at + 1 < html.length && (html[at + 1] == '!' || html[at + 1] == '?')
            if (isNamed || isOther) {
                val tagEnd = html.indexOf('>', at + 1)
                // No `>` left: nothing after this can be a tag either.
                if (tagEnd < 0) break
                appendText(html, from, at)
                if (isNamed) {
                    var nameEnd = nameStart + 1
                    while (nameEnd < tagEnd && isNameChar(html[nameEnd])) nameEnd++
                    tag(html.substring(nameStart, nameEnd).lowercase(), closing, nameEnd, tagEnd)
                }
                from = tagEnd + 1
                at = html.indexOf('<', from)
                continue
            }
            at = html.indexOf('<', at + 1)
        }
        appendText(html, from, html.length)
        endBlock(atEnd = true)
        return MailDocument(blocks)
    }

    private fun tag(name: String, closing: Boolean, attrsStart: Int, tagEnd: Int) {
        when (name) {
            "br" -> if (!closing) lineBreak()
            "hr" -> if (!closing) {
                endBlock()
                if (runOn == null && blocks.size < MailHtml.MAX_BLOCKS - 1) blocks += MailBlock(MailBlock.Kind.RULE, emptyList(), quoteDepth(), listDepth())
            }
            "h1", "h2", "h3", "h4", "h5", "h6" -> {
                endBlock()
                heading = if (closing) 0 else name[1] - '0'
            }
            "pre" -> {
                endBlock()
                pre = step(pre, closing)
            }
            "blockquote" -> {
                endBlock()
                quote = step(quote, closing)
            }
            "ul", "ol" -> {
                endBlock()
                if (closing) {
                    if (lists.isNotEmpty()) lists.removeAt(lists.lastIndex)
                } else {
                    lists += if (name == "ol") (attribute(attrsStart, tagEnd, "start")?.trim()?.toIntOrNull()?.takeIf { it != BULLETED } ?: 1) else BULLETED
                }
            }
            "li" -> {
                endBlock()
                if (!closing) {
                    val number = lists.lastOrNull() ?: BULLETED
                    marker = if (number == BULLETED) "•" else "$number."
                    if (number != BULLETED && number < Int.MAX_VALUE) lists[lists.lastIndex] = number + 1
                }
            }
            in BLOCKS -> endBlock()
            "b", "strong" -> { endRun(); bold = step(bold, closing) }
            "i", "em", "cite", "var" -> { endRun(); italic = step(italic, closing) }
            "u", "ins" -> { endRun(); underline = step(underline, closing) }
            "s", "strike", "del" -> { endRun(); strike = step(strike, closing) }
            "code", "tt", "kbd", "samp" -> { endRun(); code = step(code, closing) }
            "a" -> {
                endRun()
                link = if (closing) null else attribute(attrsStart, tagEnd, "href")?.let(::safeLink)
            }
            "img" -> if (!closing) {
                endRun()
                val alt = attribute(attrsStart, tagEnd, "alt")?.let(::oneLine).orEmpty().take(MAX_ALT)
                // ⚠ Past [MAX_RUNS] an image is left out: the text around it runs on unstyled.
                if (text.isEmpty() && runs.size < MAX_RUNS - 1) {
                    val src = attribute(attrsStart, tagEnd, "src")
                    runs += MailRun(
                        alt,
                        link = link,
                        image = true,
                        imageSource = src?.let(MailHtml::safeImageSource),
                        imageCid = src?.let(MailHtml::contentIdOf),
                    )
                }
                atSpace = false
                blockVisible = true
            }
        }
    }

    private fun step(count: Int, closing: Boolean) = if (closing) maxOf(0, count - 1) else count + 1

    private fun lineBreak() {
        if (breaks < MAX_BREAKS) {
            text.append('\n')
            breaks++
        }
        if (pre == 0) atSpace = true
    }

    private fun visible(c: Char) {
        text.append(c)
        atSpace = false
        breaks = 0
        if (!MailHtml.isInvisible(c)) blockVisible = true
    }

    /** [source] from [from] to [to], decoded, with runs of white space made one space outside `<pre>`. */
    private fun appendText(source: String, from: Int, to: Int) {
        if (from >= to) return
        val decoded = MailHtml.decodeEntities(source.substring(from, to))
        if (pre > 0) {
            for ((i, c) in decoded.withIndex()) {
                when {
                    c == '\r' && i + 1 < decoded.length && decoded[i + 1] == '\n' -> {}
                    c == '\n' || c == '\r' -> lineBreak()
                    else -> visible(c)
                }
            }
            return
        }
        for (c in decoded) {
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u000C' || c == '\u00A0') {
                if (!atSpace) {
                    text.append(' ')
                    atSpace = true
                }
            } else {
                visible(c)
            }
        }
    }

    /**
     * The text so far as a run in the style it was written in. ⚠ Past [MAX_RUNS] runs in a block
     * the text runs on instead, and is one plain run at the block's end ([last]): a block of
     * hundreds of thousands of styled spans would lay out slowly, and a styled or linked run must
     * never cover text that was not.
     */
    private fun endRun(last: Boolean = false) {
        if (text.isEmpty()) return
        if (runs.size >= MAX_RUNS - 1) {
            if (last) {
                runs += MailRun(text.toString())
                text.clear()
            }
            return
        }
        runs += MailRun(
            text.toString(),
            bold = bold > 0,
            italic = italic > 0,
            underline = underline > 0,
            strike = strike > 0,
            code = code > 0,
            link = link,
        )
        text.clear()
    }

    /**
     * The runs so far as a block. A block with no visible text is not kept, and a list item's
     * marker waits for the first one that is.
     *
     * ⚠ Past [MailHtml.MAX_BLOCKS] blocks the rest of the body runs on in the last one ([runOn]),
     * a line per block: a body built to be thousands of nested or empty blocks would lay out
     * slowly. ⚠⚠ Constant work per call there: nothing rescans what has run on.
     */
    private fun endBlock(atEnd: Boolean = false) {
        val running = runOn
        if (running != null) {
            if (!atEnd) {
                lineBreak()
                return
            }
            endRun(last = true)
            trimLastRun()
            blocks += running.copy(runs = runs)
            return
        }
        endRun(last = true)
        trimLastRun()
        if (!blockVisible) {
            runs.clear()
            atSpace = true
            breaks = MAX_BREAKS
            return
        }
        val block = MailBlock(
            kind = when {
                heading > 0 -> MailBlock.Kind.HEADING
                pre > 0 -> MailBlock.Kind.PREFORMATTED
                else -> MailBlock.Kind.PARAGRAPH
            },
            runs = runs,
            quoteDepth = quoteDepth(),
            listDepth = listDepth(),
            marker = marker,
            headingLevel = heading,
        )
        marker = null
        if (!atEnd && blocks.size >= MailHtml.MAX_BLOCKS - 1) {
            runOn = block
            lineBreak()
            return
        }
        blocks += block
        runs = ArrayList()
        atSpace = true
        breaks = MAX_BREAKS
        blockVisible = false
    }

    /** The last run without the spaces and breaks it ends in; gone if nothing is left of it. */
    private fun trimLastRun() {
        val last = runs.lastOrNull() ?: return
        if (last.image) return
        val trimmed = if (pre == 0) last.text.trimEnd(' ', '\n') else last.text.trimEnd('\n')
        when {
            trimmed.isEmpty() -> runs.removeAt(runs.lastIndex)
            trimmed.length != last.text.length -> runs[runs.lastIndex] = last.copy(text = trimmed)
        }
    }

    private fun quoteDepth() = minOf(quote, MailHtml.MAX_DEPTH)

    private fun listDepth() = minOf(lists.size, MailHtml.MAX_DEPTH)

    /**
     * The value of attribute [name] (any case) in the tag between [from] and [to], decoded, or
     * `null`. Reads the tag once, left to right.
     */
    private fun attribute(from: Int, to: Int, name: String): String? {
        var i = from
        while (i < to) {
            while (i < to && (isSpace(html[i]) || html[i] == '/')) i++
            val nameStart = i
            while (i < to && !isSpace(html[i]) && html[i] != '=' && html[i] != '/') i++
            val found = i - nameStart == name.length && html.regionMatches(nameStart, name, 0, name.length, ignoreCase = true)
            while (i < to && isSpace(html[i])) i++
            if (i >= to || html[i] != '=') {
                if (i == nameStart) i++
                continue
            }
            i++
            while (i < to && isSpace(html[i])) i++
            val valueStart: Int
            val valueEnd: Int
            if (i < to && (html[i] == '"' || html[i] == '\'')) {
                val quoteChar = html[i]
                valueStart = i + 1
                // ⚠ Not `indexOf`: an unclosed quote would scan the rest of the body from every tag.
                i = valueStart
                while (i < to && html[i] != quoteChar) i++
                valueEnd = i
                i++
            } else {
                valueStart = i
                while (i < to && !isSpace(html[i])) i++
                valueEnd = i
            }
            if (found) return MailHtml.decodeEntities(html.substring(valueStart, valueEnd))
        }
        return null
    }

    private fun isSpace(c: Char) = c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u000C'

    private fun isAsciiLetter(c: Char) = c in 'a'..'z' || c in 'A'..'Z'

    private fun isNameChar(c: Char) = isAsciiLetter(c) || c in '0'..'9' || c == '-'

    private fun oneLine(value: String) = value.split(' ', '\t', '\n', '\r').filter { it.isNotEmpty() }.joinToString(" ")

    companion object {
        /** Elements that start and end a paragraph. Tables are read cell by cell, in order. */
        private val BLOCKS = setOf(
            "p", "div", "section", "article", "header", "footer", "main", "aside", "nav", "center",
            "address", "figure", "figcaption", "dl", "dt", "dd", "table", "thead", "tbody", "tfoot",
            "tr", "td", "th", "caption", "form", "fieldset", "details", "summary",
        )

        private const val MAX_ALT = 200

        /** A list item's entry in `lists` when the list is bulleted, not numbered. */
        private const val BULLETED = Int.MIN_VALUE

        /** The most runs a block keeps; the rest of its text is one plain run. */
        private const val MAX_RUNS = 1_000

        /** Two breaks in a row: one empty line, as the plain-text reading keeps at most. */
        private const val MAX_BREAKS = 2
        private const val MAX_LINK = 4096

        /**
         * [raw] as an `http` or `https` target, or `null`. ⚠⚠ White space, control and invisible
         * format characters are removed first, as a browser removes the first two, so
         * `java\nscript:` is read as `javascript:` and dropped, and the target the user is asked
         * about holds nothing they cannot see.
         *
         * ⚠ A target with a user part (`https://bank.example@other.example/`) is dropped: it reads
         * as one host and opens another.
         */
        fun safeLink(raw: String): String? {
            val target = raw.filter { it.code > 0x20 && it.code != 0x7F && it.category != CharCategory.FORMAT }
            if (target.length > MAX_LINK) return null
            val lower = target.lowercase()
            val hostStart = when {
                lower.startsWith("https://") -> 8
                lower.startsWith("http://") -> 7
                else -> return null
            }
            val host = linkHost(target) ?: return null
            return if (target.length > hostStart && host.isNotEmpty() && '@' !in target.substring(hostStart, hostStart + authorityLength(target, hostStart))) target else null
        }

        /** The host of an `http` or `https` [target], without port, or `null` for another scheme. */
        fun linkHost(target: String): String? {
            val lower = target.lowercase()
            val start = when {
                lower.startsWith("https://") -> 8
                lower.startsWith("http://") -> 7
                else -> return null
            }
            val host = target.substring(start, start + authorityLength(target, start)).substringAfterLast('@')
            // An IPv6 literal keeps its brackets; a port follows the last of them.
            return if (host.startsWith('[')) host.substringBefore(']') + (if (']' in host) "]" else "") else host.substringBefore(':')
        }

        private fun authorityLength(target: String, start: Int): Int {
            var end = start
            while (end < target.length && target[end] != '/' && target[end] != '?' && target[end] != '#' && target[end] != '\\') end++
            return end - start
        }
    }
}
