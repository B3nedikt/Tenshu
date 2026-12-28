package app.tenshu.mail.model

import org.tenshu.mail.MailBlock
import org.tenshu.mail.MailDocument

/**
 * A message body as plain values a native shell draws without walking [MailDocument] itself
 * (`mail-private-email-service.md` §3.9 *The iOS app*). The Compose shell renders [MailDocument]
 * directly (`MailDocumentView`); the SwiftUI shell renders these.
 *
 * ⚠⚠ The same rules as `MailDocumentView`: nothing here loads anything. An image is a span marked
 * [MailReadingSpan.image] with the text the HTML gave for it, and the shell draws a placeholder; a
 * link is only ever a web link (`MailHtml.toDocument` keeps no other kind, and [blocks] finds only
 * `http`/`https` ones in plain text).
 */
data class MailReadingSpan(
    val text: String,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val underline: Boolean = false,
    val strike: Boolean = false,
    val code: Boolean = false,
    /** A web link, or `null`. */
    val link: String? = null,
    /** An image the body names. ⚠ Never loaded on a shell that reads these: [text] is its alt text, maybe `""`. */
    val image: Boolean = false,
)

data class MailReadingBlock(
    val kind: Kind,
    val spans: List<MailReadingSpan>,
    val quoteDepth: Int = 0,
    val listDepth: Int = 0,
    /** A list item's marker (`•`, `1.`), or `""`. */
    val marker: String = "",
    /** 1–6 for [Kind.HEADING], else 0. */
    val headingLevel: Int = 0,
) {
    enum class Kind { PARAGRAPH, HEADING, PREFORMATTED, RULE }
}

object MailReading {

    /**
     * [message]'s body as blocks: its HTML document when it has one, else its plain text, split into
     * paragraphs at blank lines, with `>` quoting read as quote depth and web links found.
     */
    fun blocks(message: MailMessageDetail): List<MailReadingBlock> =
        message.document?.let(::fromDocument) ?: fromPlainText(message.body)

    fun fromDocument(document: MailDocument): List<MailReadingBlock> = document.blocks.map { block ->
        MailReadingBlock(
            kind = when (block.kind) {
                MailBlock.Kind.PARAGRAPH -> MailReadingBlock.Kind.PARAGRAPH
                MailBlock.Kind.HEADING -> MailReadingBlock.Kind.HEADING
                MailBlock.Kind.PREFORMATTED -> MailReadingBlock.Kind.PREFORMATTED
                MailBlock.Kind.RULE -> MailReadingBlock.Kind.RULE
            },
            spans = block.runs.map { run ->
                MailReadingSpan(
                    text = run.text,
                    bold = run.bold,
                    italic = run.italic,
                    underline = run.underline,
                    strike = run.strike,
                    code = run.code,
                    link = run.link?.takeIf(::isWebLink),
                    image = run.image,
                )
            },
            quoteDepth = block.quoteDepth,
            listDepth = block.listDepth,
            marker = block.marker.orEmpty(),
            headingLevel = block.headingLevel,
        )
    }

    /**
     * Plain text as paragraphs: lines are kept as written inside a paragraph, a blank line ends one,
     * and so does a change in how deeply a line is quoted (`> `, `>> `), which becomes [MailReadingBlock.quoteDepth].
     */
    fun fromPlainText(text: String): List<MailReadingBlock> {
        val blocks = ArrayList<MailReadingBlock>()
        val lines = ArrayList<String>()
        var depth = 0
        fun flush() {
            if (lines.isNotEmpty()) blocks += MailReadingBlock(MailReadingBlock.Kind.PARAGRAPH, spans(lines.joinToString("\n")), quoteDepth = depth)
            lines.clear()
        }
        for (raw in text.replace("\r\n", "\n").split('\n')) {
            val (lineDepth, line) = unquote(raw)
            if (line.isBlank()) {
                flush()
                depth = lineDepth
                continue
            }
            if (lineDepth != depth) {
                flush()
                depth = lineDepth
            }
            lines += line
        }
        flush()
        return blocks
    }

    /** [text] cut into plain spans and web-link spans. */
    fun spans(text: String): List<MailReadingSpan> {
        val spans = ArrayList<MailReadingSpan>()
        var from = 0
        for (match in WEB_LINK.findAll(text)) {
            val url = match.value.trimEnd(*TRAILING)
            val start = match.range.first
            val end = start + url.length
            if (start > from) spans += MailReadingSpan(text.substring(from, start))
            spans += MailReadingSpan(url, link = url)
            from = end
        }
        if (from < text.length || spans.isEmpty()) spans += MailReadingSpan(text.substring(from))
        return spans
    }

    /** Whether [link] is one a shell may hand to the system browser: `http` or `https` only. */
    fun isWebLink(link: String): Boolean {
        val lower = link.trim().lowercase()
        return lower.startsWith("https://") || lower.startsWith("http://")
    }

    private fun unquote(line: String): Pair<Int, String> {
        var depth = 0
        var at = 0
        while (true) {
            var probe = at
            while (probe < line.length && line[probe] == ' ' && probe - at < 3) probe++
            if (probe < line.length && line[probe] == '>') {
                depth++
                at = probe + 1
                if (at < line.length && line[at] == ' ') at++
            } else {
                break
            }
        }
        return depth to line.substring(at)
    }

    private val WEB_LINK = Regex("""(?i)\bhttps?://[^\s<>"]+""")

    /** Punctuation that ends a sentence around a link rather than belonging to it. */
    private val TRAILING = charArrayOf('.', ',', ';', ':', '!', '?', ')', ']', '\'', '"')
}
