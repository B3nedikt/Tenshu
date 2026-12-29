package org.tenshu.mail.mime

/**
 * Reads an internet message (RFC 5322 with MIME, RFCs 2045 to 2047 and 2231) into a
 * [MailMimeMessage]: the addresses, subject, date and threading headers, a plain-text and an HTML
 * body, and every other part as an attachment (`docs/proposals/mail-private-email-service.md` §3.2
 * step 5, *Reading internet mail*).
 *
 * ⚠⚠ **The input is the sender's, and it is hostile until proven otherwise.** The reader never
 * throws on what a message contains, and its work is bounded by the input: at most [MAX_BYTES]
 * are read, multiparts nest at most [MAX_DEPTH] deep, at most [MAX_PARTS] parts are read, and a
 * header section is at most [MAX_HEADER_BYTES]. Each level of nesting is one pass over its own
 * bytes, so the whole read is at most [MAX_DEPTH] passes. What was left out is said in
 * [MailMimeMessage.problems].
 *
 * Which parts are the body: a `text/plain` or `text/html` part that is not marked as an attachment
 * and has no file name. Of a `multipart/alternative`, the last alternative that has each kind
 * (RFC 2046: the last is the sender's preferred). Body parts outside an alternative are joined in
 * order, as clients show a footer a mailing list appended. Every other part is an attachment,
 * a forwarded message (`message/rfc822`) included, unread.
 */
object MailMime {
    /**
     * The version of what this reader makes of a message: its fields, its body and its pieces
     * (`ImportedBody` included). Imported mail read by an older version is read again from its
     * source piece (`mail-private-email-service.md` §3.9 *Reading imported mail again*).
     *
     * ⚠⚠ **Bump it with any change to what a message reads as**, a charset or a header fix as much
     * as a new field: mail imported before the change is read again only if this moves. A change
     * that leaves every reading as it was needs no bump.
     * ⚠⚠ **Not before every build a user may run carries the re-read's sweep rule** (the exchange's
     * sweep leaves readings alone, `isAnotherReading`). A build without it sweeps a newer reading's
     * rows that reach it ahead of their message's row, on every device, the source's with them.
     * Version 1 shipped with the rule, so the first bump is the first one that matters.
     */
    const val READER_VERSION: Int = 1

    const val MAX_BYTES: Int = 64 * 1024 * 1024
    const val MAX_DEPTH: Int = 8
    const val MAX_PARTS: Int = 300
    const val MAX_HEADER_BYTES: Int = 256 * 1024
    const val MAX_HEADER_FIELDS: Int = 1_000
    const val MAX_ADDRESSES: Int = 500
    const val MAX_IDS: Int = 100

    /** The longest Gmail thread id read: Gmail writes an unsigned 64-bit number, at most 20 digits. */
    internal const val GMAIL_THREAD_ID_MAX: Int = 20

    fun read(raw: ByteArray): MailMimeMessage = MimeReader(raw).read()

    /**
     * How many attachments [read] finds in [raw], without decoding any part or body: the mail edge
     * asks it of mail a stranger sent, where decoding would cost many times the message's size.
     */
    fun attachmentCount(raw: ByteArray): Int = MimeReader(raw, counting = true).attachmentCount()

    /** [MailMimeMessage.deliveredTo] of [raw], reading its headers only ([readHeaders]). */
    fun deliveredTo(raw: ByteArray): List<String> = readHeaders(raw).deliveredTo

    /**
     * [raw] read as far as its headers: no body and no attachments. The import asks it of the
     * first messages of a file before importing any (§3.9 *The user's own addresses*, *Importing
     * mail*), and the mail edge of every message a stranger sends.
     *
     * ⚠⚠ A message that never ends its headers is not read on as one long body: no more than [MAX_HEADER_BYTES] are looked at.
     */
    fun readHeaders(raw: ByteArray): MailMimeMessage = MimeReader(raw, withBody = false).read()
}

private class Header(val name: String, val value: String)

private class Entity(val headers: List<Header>, val bodyStart: Int, val bodyEnd: Int) {
    fun header(name: String): String? = headers.firstOrNull { it.name == name }?.value
}

/** A header value's main token and its parameters, RFC 2231 values assembled and decoded. */
private class Field(val value: String, val params: Map<String, String>)

/**
 * @param counting walks the parts and reads the headers the walk needs, and nothing else ([attachmentCount]).
 * @param withBody `false` reads the message's own headers and stops there.
 */
private class MimeReader(private val raw: ByteArray, private val counting: Boolean = false, private val withBody: Boolean = true) {

    private val problems = mutableSetOf<MailMimeProblem>()
    private val attachments = mutableListOf<MailMimeAttachment>()
    private var parts = 0
    private var counted = 0

    fun attachmentCount(): Int {
        val end = minOf(raw.size, MailMime.MAX_BYTES)
        walk(entity(mboxLineEnd(end), end), 0, Bodies())
        return counted
    }

    fun read(): MailMimeMessage {
        val end = if (raw.size > MailMime.MAX_BYTES) {
            problems += MailMimeProblem.TOO_LARGE
            MailMime.MAX_BYTES
        } else {
            raw.size
        }
        val message = entity(mboxLineEnd(end), end)
        val bodies = Bodies()
        if (withBody) walk(message, 0, bodies)
        val decode = { value: String -> MailMimeCodecs.encodedWords(value) { problems += MailMimeProblem.UNKNOWN_CHARSET } }
        return MailMimeMessage(
            from = addresses(message.header("from"), decode),
            replyTo = addresses(message.header("reply-to"), decode),
            to = addresses(message.header("to"), decode),
            cc = addresses(message.header("cc"), decode),
            bcc = addresses(message.header("bcc"), decode),
            subject = decode(message.header("subject").orEmpty()).trim(),
            dateEpochMs = message.header("date")?.let(::date),
            messageId = ids(message.header("message-id")).firstOrNull().orEmpty(),
            inReplyTo = ids(message.header("in-reply-to")),
            references = ids(message.header("references")).let { all ->
                // The root, which names the thread, and the newest, which say where in it.
                if (all.size <= MailMime.MAX_IDS) all else listOf(all.first()) + all.takeLast(MailMime.MAX_IDS - 1)
            },
            listUnsubscribe = message.header("list-unsubscribe")?.let { angled(it) }.orEmpty(),
            readReceiptTo = addresses(message.header("disposition-notification-to"), decode).firstOrNull()?.address.orEmpty(),
            textBody = bodies.plain.takeIf { it.isNotEmpty() }?.joinToString("\n"),
            htmlBody = bodies.html.takeIf { it.isNotEmpty() }?.joinToString("\n"),
            attachments = attachments.toList(),
            problems = problems.toSet(),
            gmailLabels = exportersField(message, "x-gmail-labels", "x-gm-thrid")?.let { labels(it).map(decode) }.orEmpty(),
            gmailThreadId = exportersField(message, "x-gm-thrid", "x-gmail-labels")?.trim()
                ?.takeIf { id -> id.length in 1..MailMime.GMAIL_THREAD_ID_MAX && id.all { it in '0'..'9' } },
            mozillaStatus = exportersField(message, "x-mozilla-status", null)?.trim()
                ?.takeIf { it.length in 1..8 && it.all { c -> c in HEX_DIGITS } }?.toLong(16)?.toInt(),
            deliveredTo = message.headers.asSequence()
                .filter { it.name == "delivered-to" || it.name == "x-original-to" }
                .flatMap { addresses(it.value, decode) }
                .map { it.address.lowercase() }
                .distinct().take(MailMime.MAX_IDS).toList(),
        )
    }

    /**
     * The value of [name] where an exporter writes it: at the very top of the message, above every
     * header a server or the sender wrote (Thunderbird's first field; Takeout's first two, beside
     * [companion]). ⚠⚠ Anywhere else it is the sender's: a sender who wrote `X-Gmail-Labels: Sent`
     * or `X-Mozilla-Status: 0008` into a message must not make it the user's own or have it left out.
     */
    private fun exportersField(message: Entity, name: String, companion: String?): String? {
        val top = message.headers.take(if (companion == null) 1 else 2)
        if (companion != null && top.none { it.name == companion }) return null
        return top.firstOrNull { it.name == name }?.value
    }

    /**
     * A comma-separated list of labels, as Takeout writes it: one holding a comma or a quote is
     * quoted, a quote inside doubled or backslashed. One pass.
     */
    private fun labels(value: String): List<String> {
        val out = ArrayList<String>()
        val label = StringBuilder()
        var quoted = false
        var i = 0
        while (i < value.length && out.size < MailMime.MAX_IDS) {
            val c = value[i]
            when {
                quoted && c == '\\' && i + 1 < value.length -> { label.append(value[i + 1]); i++ }
                quoted && c == '"' && i + 1 < value.length && value[i + 1] == '"' -> { label.append('"'); i++ }
                c == '"' -> quoted = !quoted
                !quoted && c == ',' -> { label.toString().trim().takeIf { it.isNotEmpty() }?.let(out::add); label.clear() }
                else -> label.append(c)
            }
            i++
        }
        if (out.size < MailMime.MAX_IDS) label.toString().trim().takeIf { it.isNotEmpty() }?.let(out::add)
        return out
    }

    /**
     * Where the message starts: past an mbox `From ` separator line, which exports (Takeout,
     * Thunderbird) put before the first header and which is not a header.
     */
    private fun mboxLineEnd(end: Int): Int {
        if (!startsWith(0, end, MBOX_FROM)) return 0
        val newline = indexOf(NEWLINE, 0, end)
        return if (newline < 0) end else newline + 1
    }

    private class Bodies {
        val plain = mutableListOf<String>()
        val html = mutableListOf<String>()
    }

    // ---- structure ------------------------------------------------------------------------------

    private fun walk(entity: Entity, depth: Int, out: Bodies) {
        if (++parts > MailMime.MAX_PARTS) {
            problems += MailMimeProblem.TOO_MANY_PARTS
            return
        }
        val type = field(entity.header("content-type")) ?: Field("text/plain", emptyMap())
        val mimeType = type.value.lowercase().ifEmpty { "text/plain" }
        val disposition = field(entity.header("content-disposition"))
        val boundary = type.params["boundary"]
        if (mimeType.startsWith("multipart/") && !boundary.isNullOrEmpty()) {
            if (depth >= MailMime.MAX_DEPTH) {
                problems += MailMimeProblem.TOO_DEEP
                return
            }
            val children = children(entity, boundary, MailMime.MAX_PARTS - parts)
            if (mimeType == "multipart/alternative") {
                val each = children.map { child -> Bodies().also { walk(child, depth + 1, it) } }
                each.lastOrNull { it.plain.isNotEmpty() }?.let { out.plain += it.plain }
                each.lastOrNull { it.html.isNotEmpty() }?.let { out.html += it.html }
            } else {
                children.forEach { walk(it, depth + 1, out) }
            }
            return
        }
        val fileName = disposition?.params?.get("filename") ?: type.params["name"]
        val isBody = (mimeType == "text/plain" || mimeType == "text/html") &&
            disposition?.value?.lowercase() != "attachment" && fileName.isNullOrBlank()
        if (counting) {
            if (!isBody) counted++
            return
        }
        if (isBody) {
            val text = text(entity, type)
            if (mimeType == "text/html") out.html += text else out.plain += text
            return
        }
        val contentId = entity.header("content-id")?.trim()?.removePrefix("<")?.removeSuffix(">")?.trim().orEmpty()
        attachments += MailMimeAttachment(
            fileName = safeFileName(fileName?.let { MailMimeCodecs.encodedWords(it) }, mimeType, attachments.size + 1),
            mimeType = mimeType.takeIf { TYPE.matches(it) } ?: "application/octet-stream",
            bytes = content(entity),
            contentId = contentId,
            // Apple Mail sends every attachment `inline`: only a part a `cid:` can name is shown in the body.
            inline = contentId.isNotEmpty() && disposition?.value?.lowercase() != "attachment",
        )
    }

    /**
     * The parts of a multipart, delimited by `--boundary` lines and ended by `--boundary--`; at
     * most [budget] of them, so that a body of nothing but delimiters costs no more than its parts.
     */
    private fun children(entity: Entity, boundary: String, budget: Int): List<Entity> {
        val delimiter = "--$boundary".encodeToByteArray()
        val ranges = mutableListOf<IntRange>()
        var partStart = -1
        var closed = false
        var line = entity.bodyStart
        while (line < entity.bodyEnd) {
            val newline = indexOf(NEWLINE, line, entity.bodyEnd)
            val next = if (newline < 0) entity.bodyEnd else newline + 1
            if (startsWith(line, entity.bodyEnd, delimiter)) {
                val after = line + delimiter.size
                val closing = after + 1 < entity.bodyEnd && raw[after] == DASH && raw[after + 1] == DASH &&
                    blankUntilLineEnd(after + 2, next)
                if (closing || blankUntilLineEnd(after, next)) {
                    if (partStart >= 0) ranges += partStart until endBefore(line, partStart)
                    if (closing) {
                        closed = true
                        break
                    }
                    if (ranges.size >= budget) {
                        problems += MailMimeProblem.TOO_MANY_PARTS
                        return ranges.map { entity(it.first, it.last + 1) }
                    }
                    partStart = next
                }
            }
            line = next
        }
        if (!closed) {
            problems += MailMimeProblem.TRUNCATED
            if (partStart >= 0) ranges += partStart until entity.bodyEnd
        }
        return ranges.map { entity(it.first, it.last + 1) }
    }

    /** Where a part ends: before the line end that belongs to the delimiter line at [line]. */
    private fun endBefore(line: Int, partStart: Int): Int {
        var end = line
        if (end > partStart && raw[end - 1] == NEWLINE) end--
        if (end > partStart && raw[end - 1] == CR) end--
        return end
    }

    private fun blankUntilLineEnd(from: Int, to: Int): Boolean {
        for (i in from until to) {
            val b = raw[i]
            if (b != SPACE && b != TAB && b != CR && b != NEWLINE) return false
        }
        return true
    }

    /** One entity: its header section, up to the first empty line, then its body. */
    private fun entity(start: Int, end: Int): Entity {
        val headers = mutableListOf<Header>()
        var name: String? = null
        val value = StringBuilder()
        fun flush() {
            name?.let { if (headers.size < MailMime.MAX_HEADER_FIELDS) headers += Header(it, value.toString().trim()) }
            name = null
            value.clear()
        }
        var line = start
        var bodyStart = end
        while (line < end) {
            val newline = indexOf(NEWLINE, line, end)
            val next = if (newline < 0) end else newline + 1
            if (next - start > MailMime.MAX_HEADER_BYTES) {
                // Checked against the line's end, so one line with no break is bounded too.
                problems += MailMimeProblem.TRUNCATED
                bodyStart = line
                break
            }
            var lineEnd = if (newline < 0) end else newline
            if (lineEnd > line && raw[lineEnd - 1] == CR) lineEnd--
            if (lineEnd == line) {
                bodyStart = next
                break
            }
            if ((raw[line] == SPACE || raw[line] == TAB) && name != null) {
                if (isRead(name)) value.append(headerText(line, lineEnd))
            } else {
                val colon = fieldNameEnd(line, lineEnd)
                if (colon < 0) {
                    // Not a header line: the body starts here, with no empty line before it.
                    bodyStart = line
                    break
                }
                flush()
                name = raw.decodeToString(line, colon).lowercase()
                // A field name is ASCII, so its bytes are as many characters.
                if (isRead(name)) headerText(line, lineEnd).let { value.appendRange(it, colon + 1 - line, it.length) }
            }
            line = next
        }
        flush()
        return Entity(headers, bodyStart, end)
    }

    /** Whether a header's value is wanted: every one, or the two [walk] asks for when [counting]. */
    private fun isRead(name: String?): Boolean = !counting || name == "content-type" || name == "content-disposition"

    /** Where the colon after a field name is (RFC 5322 §3.6.8: printable ASCII), or -1 when the line has none. */
    private fun fieldNameEnd(start: Int, end: Int): Int {
        for (i in start until end) {
            if (raw[i] == COLON) return if (i > start) i else -1
            if (raw[i] !in PRINTABLE) return -1
        }
        return -1
    }

    /** A header line: ASCII by the rules, UTF-8 in practice (RFC 6532), else Windows-1252. */
    private fun headerText(start: Int, end: Int): String =
        MailMimeCodecs.strictUtf8(raw, start, end) ?: MailMimeCodecs.decode(raw.copyOfRange(start, end), "windows-1252").first

    // ---- content --------------------------------------------------------------------------------

    private fun content(entity: Entity): ByteArray =
        when (entity.header("content-transfer-encoding")?.trim()?.lowercase()) {
            "base64" -> MailMimeCodecs.base64(raw, entity.bodyStart, entity.bodyEnd)
            "quoted-printable" -> MailMimeCodecs.quotedPrintable(raw, entity.bodyStart, entity.bodyEnd)
            else -> raw.copyOfRange(entity.bodyStart, entity.bodyEnd)
        }

    private fun text(entity: Entity, type: Field): String {
        val (decoded, known) = MailMimeCodecs.decode(content(entity), type.params["charset"])
        if (!known) problems += MailMimeProblem.UNKNOWN_CHARSET
        val text = decoded.replace("\r\n", "\n").replace('\r', '\n')
        return if (type.params["format"]?.lowercase() == "flowed") unflow(text, type.params["delsp"]?.lowercase() == "yes") else text
    }

    /**
     * RFC 3676 `format=flowed`: a line ending in a space continues on the next; a leading space
     * was added by the sender and is not text. The signature separator `-- ` is never flowed.
     */
    private fun unflow(text: String, deleteSpace: Boolean): String {
        val out = StringBuilder(text.length)
        // ⚠⚠ By index, never a list of lines: a message may be 25 MiB of empty ones, and a string for each costs
        // twenty times the message.
        var flowing = false
        var at = 0
        while (at <= text.length) {
            val end = text.indexOf('\n', at).let { if (it < 0) text.length else it }
            val from = if (at < end && text[at] == ' ') at + 1 else at
            flowing = from < end && text[end - 1] == ' ' && !(end - from == 3 && text.startsWith("-- ", from))
            out.appendRange(text, from, if (flowing && deleteSpace) end - 1 else end)
            if (!flowing) out.append('\n')
            at = end + 1
        }
        if (out.endsWith('\n')) out.setLength(out.length - 1)
        return out.toString()
    }

    // ---- header values --------------------------------------------------------------------------

    /**
     * A structured header value (`type/subtype; name=value; …`): the main token and the
     * parameters, names lower-cased, quoted values unquoted, RFC 2231 continuations and extended
     * values assembled and decoded.
     */
    private fun field(value: String?): Field? {
        if (value == null) return null
        val pieces = splitOutsideQuotes(value, ';')
        val plain = mutableMapOf<String, String>()
        val segments = mutableMapOf<String, MutableMap<Int, Pair<String, Boolean>>>()
        for (piece in pieces.drop(1)) {
            val eq = piece.indexOf('=')
            if (eq <= 0) continue
            val key = piece.substring(0, eq).trim().lowercase()
            val text = unquote(piece.substring(eq + 1).trim())
            val star = key.indexOf('*')
            if (star < 0) {
                plain.getOrPut(key) { text }
                continue
            }
            val base = key.substring(0, star)
            val rest = key.substring(star + 1)
            val extended = rest.endsWith('*') || rest.isEmpty()
            val index = rest.removeSuffix("*").ifEmpty { "0" }.toIntOrNull() ?: continue
            if (index > 100) continue
            segments.getOrPut(base) { mutableMapOf() }[index] = text to extended
        }
        val params = plain.toMutableMap()
        for ((base, parts) in segments) {
            var charset: String? = null
            var bytes = ByteArray(0)
            for (index in parts.keys.sorted()) {
                val (text, extended) = parts.getValue(index)
                if (extended) {
                    val (decoded, named) = MailMimeCodecs.extendedValue(text, first = index == 0)
                    if (index == 0) charset = named
                    bytes += decoded
                } else {
                    bytes += text.encodeToByteArray()
                }
            }
            // The extended form is the precise one: it wins over a plain value of the same name.
            params[base] = MailMimeCodecs.decode(bytes, charset ?: "utf-8").first
        }
        return Field(unquote(pieces.first().trim()), params)
    }

    /**
     * The mailboxes of an address header, groups flattened (`Team: a@x, b@y;`), names decoded.
     * A mailbox without an `@` is left out: it is nobody Mail could write to.
     */
    private fun addresses(value: String?, decode: (String) -> String): List<MailMimeAddress> {
        if (value.isNullOrBlank()) return emptyList()
        val out = mutableListOf<MailMimeAddress>()
        val current = StringBuilder()
        var quoted = false
        var escaped = false
        var comment = 0
        var angle = false
        fun flush() {
            mailbox(current.toString(), decode)?.let { if (out.size < MailMime.MAX_ADDRESSES) out += it }
            current.clear()
        }
        for (c in value) {
            if (escaped) {
                current.append(c)
                escaped = false
                continue
            }
            when {
                c == '\\' && (quoted || comment > 0) -> { escaped = true; current.append(c) }
                c == '"' && comment == 0 -> { quoted = !quoted; current.append(c) }
                quoted -> current.append(c)
                c == '(' -> { comment++; current.append(c) }
                c == ')' && comment > 0 -> { comment--; current.append(c) }
                comment > 0 -> current.append(c)
                c == '<' -> { angle = true; current.append(c) }
                c == '>' -> { angle = false; current.append(c) }
                angle -> current.append(c)
                // A group's name is not a mailbox; its end is a separator.
                c == ':' -> current.clear()
                c == ',' || c == ';' -> flush()
                else -> current.append(c)
            }
        }
        flush()
        return out
    }

    private fun mailbox(text: String, decode: (String) -> String): MailMimeAddress? {
        val open = text.lastIndexOf('<')
        val close = if (open >= 0) text.indexOf('>', open) else -1
        val address: String
        var name: String
        if (open >= 0 && close > open) {
            address = text.substring(open + 1, close).substringAfterLast(':')
            name = unquote(stripComments(text.substring(0, open)).trim())
        } else {
            address = stripComments(text)
            name = COMMENT.find(text)?.groupValues?.get(1).orEmpty()
        }
        val compact = address.filterNot { it.isWhitespace() }
        val at = compact.lastIndexOf('@')
        if (at <= 0 || at == compact.length - 1) return null
        // What is left of a broken header (an unclosed `<`) is nobody to write to.
        if (compact.any { it in NOT_IN_ADDRESS }) return null
        name = decode(name).trim().replace(WHITESPACE, " ")
        return MailMimeAddress(compact.substring(0, at) + "@" + compact.substring(at + 1).lowercase(), name)
    }

    /** The message ids of a header, without their angle brackets. */
    private fun ids(value: String?): List<String> {
        if (value.isNullOrBlank()) return emptyList()
        val angled = angled(value)
        if (angled.isNotEmpty()) return angled
        // Some senders leave the brackets off a lone id.
        return value.trim().takeIf { it.isNotEmpty() && it.none(Char::isWhitespace) }?.let(::listOf).orEmpty()
    }

    private fun angled(value: String): List<String> =
        ANGLED.findAll(value).map { it.groupValues[1] }.toList()

    /** The `Date` header as epoch milliseconds (RFC 5322 §3.3, with its obsolete zones). */
    private fun date(value: String): Long? {
        val match = DATE.find(stripComments(value)) ?: return null
        val (dayText, monthText, yearText, hourText, minuteText, secondText, zone) = match.destructured
        val month = MONTHS.indexOf(monthText.take(3).lowercase()) + 1
        if (month == 0) return null
        val written = yearText.toInt()
        // RFC 5322 §4.3: two digits are 1950 to 2049, three are counted from 1900.
        val year = when (yearText.length) {
            1, 2 -> written + if (written < 50) 2000 else 1900
            3 -> written + 1900
            else -> written
        }
        val day = dayText.toInt()
        val hour = hourText.toInt()
        val minute = minuteText.toInt()
        val second = secondText.ifEmpty { "0" }.toInt()
        if (day !in 1..31 || hour > 23 || minute > 59 || second > 60) return null
        val offsetMinutes = when {
            zone.startsWith('+') || zone.startsWith('-') -> {
                val sign = if (zone[0] == '-') -1 else 1
                sign * (zone.substring(1, 3).toInt() * 60 + zone.substring(3, 5).toInt())
            }
            else -> ZONES[zone.uppercase()] ?: 0
        }
        val days = daysFromCivil(year, month, day)
        return ((days * 86_400L + hour * 3_600L + minute * 60L + second) - offsetMinutes * 60L) * 1_000L
    }

    // ---- helpers --------------------------------------------------------------------------------

    private fun indexOf(byte: Byte, from: Int, to: Int): Int {
        for (i in from until to) if (raw[i] == byte) return i
        return -1
    }

    private fun startsWith(at: Int, end: Int, prefix: ByteArray): Boolean {
        if (at + prefix.size > end) return false
        for (i in prefix.indices) if (raw[at + i] != prefix[i]) return false
        return true
    }

    companion object {
        private const val NEWLINE = '\n'.code.toByte()
        private const val CR = '\r'.code.toByte()
        private const val DASH = '-'.code.toByte()
        private const val SPACE = ' '.code.toByte()
        private const val TAB = '\t'.code.toByte()
        private const val COLON = ':'.code.toByte()
        private val PRINTABLE = '!'.code.toByte()..'~'.code.toByte()

        private val MBOX_FROM = "From ".encodeToByteArray()
        private const val HEX_DIGITS = "0123456789abcdefABCDEF"
        private const val NOT_IN_ADDRESS = "<>,;:\"()[]\\"
        private val TYPE = Regex("[a-z0-9!#$&^_.+-]+/[a-z0-9!#$&^_.+-]+")
        private val COMMENT = Regex("""\(([^()]*)\)""")
        private val ANGLED = Regex("<([^<>\\s]+)>")
        private val WHITESPACE = Regex("\\s+")
        private val DATE = Regex(
            """(\d{1,2})\s+([A-Za-z]{3,9})\s+(\d{2,4})\s+(\d{1,2}):(\d{2})(?::(\d{2}))?\s*([+-]\d{4}|[A-Za-z]{1,5})?""",
        )
        private val MONTHS = listOf("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec")
        private val ZONES = mapOf(
            "UT" to 0, "UTC" to 0, "GMT" to 0, "Z" to 0,
            "EST" to -300, "EDT" to -240, "CST" to -360, "CDT" to -300,
            "MST" to -420, "MDT" to -360, "PST" to -480, "PDT" to -420,
        )

        private val EXTENSIONS = mapOf(
            "image/png" to "png", "image/jpeg" to "jpg", "image/gif" to "gif", "image/webp" to "webp",
            "application/pdf" to "pdf", "text/plain" to "txt", "text/html" to "html",
            "text/calendar" to "ics", "message/rfc822" to "eml",
        )

        /**
         * A file name every platform may store and show as it is: the last path segment, without
         * control or format characters (a right-to-left override would show `exe.pdf` for a
         * `.exe`), with the characters Windows refuses replaced, not hidden or a reserved device
         * name, and at most 255 UTF-8 bytes, never splitting a character. `attachment-N` (with the
         * type's extension) when nothing is left.
         */
        fun safeFileName(name: String?, mimeType: String, number: Int): String {
            val segment = name.orEmpty()
                .substringAfterLast('/').substringAfterLast('\\')
                .filterNot { it.isISOControl() || it.category == CharCategory.FORMAT || it == '\u2028' || it == '\u2029' }
                .map { if (it in WINDOWS_REFUSED) '_' else it }
                .joinToString("")
                .trim { it.isWhitespace() || it == '.' }
            val reserved = WINDOWS_DEVICE.matches(segment.substringBefore('.'))
            val cleaned = utf8Prefix(if (reserved) "_$segment" else segment, 255)
            if (cleaned.isNotBlank()) return cleaned
            val extension = EXTENSIONS[mimeType]
            return if (extension != null) "attachment-$number.$extension" else "attachment-$number"
        }

        /** The longest prefix of [text] that is at most [maxBytes] in UTF-8, whole code points only. */
        private fun utf8Prefix(text: String, maxBytes: Int): String {
            var bytes = 0
            var i = 0
            while (i < text.length) {
                val c = text[i]
                val pair = c.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate()
                val size = when {
                    pair -> 4
                    c.code < 0x80 -> 1
                    c.code < 0x800 -> 2
                    else -> 3
                }
                if (bytes + size > maxBytes) break
                bytes += size
                i += if (pair) 2 else 1
            }
            return text.substring(0, i)
        }

        private const val WINDOWS_REFUSED = "<>:\"|?*"
        private val WINDOWS_DEVICE = Regex("(con|prn|aux|nul|com[0-9]|lpt[0-9])", RegexOption.IGNORE_CASE)

        /** Splits on [separator] outside double quotes. */
        fun splitOutsideQuotes(value: String, separator: Char): List<String> {
            val out = mutableListOf<String>()
            val current = StringBuilder()
            var quoted = false
            var escaped = false
            for (c in value) {
                when {
                    escaped -> { current.append(c); escaped = false }
                    c == '\\' && quoted -> { current.append(c); escaped = true }
                    c == '"' -> { quoted = !quoted; current.append(c) }
                    c == separator && !quoted -> { out += current.toString(); current.clear() }
                    else -> current.append(c)
                }
            }
            out += current.toString()
            return out
        }

        fun unquote(value: String): String {
            if (value.length < 2 || !value.startsWith('"') || !value.endsWith('"')) return value
            val out = StringBuilder()
            var escaped = false
            for (c in value.substring(1, value.length - 1)) {
                if (escaped) {
                    out.append(c)
                    escaped = false
                } else if (c == '\\') {
                    escaped = true
                } else {
                    out.append(c)
                }
            }
            return out.toString()
        }

        /** [value] without its parenthesised comments, nested ones included. */
        fun stripComments(value: String): String {
            if ('(' !in value) return value
            val out = StringBuilder()
            var depth = 0
            var quoted = false
            for (c in value) {
                when {
                    c == '"' && depth == 0 -> { quoted = !quoted; out.append(c) }
                    quoted -> out.append(c)
                    c == '(' -> depth++
                    c == ')' && depth > 0 -> depth--
                    depth == 0 -> out.append(c)
                }
            }
            return out.toString()
        }

        /** Days from 1970-01-01 to the given date in the proleptic Gregorian calendar. */
        fun daysFromCivil(year: Int, month: Int, day: Int): Long {
            val y = (if (month <= 2) year - 1 else year).toLong()
            val era = (if (y >= 0) y else y - 399) / 400
            val yearOfEra = y - era * 400
            val dayOfYear = (153 * (if (month > 2) month - 3 else month + 9) + 2) / 5 + day - 1
            val dayOfEra = yearOfEra * 365 + yearOfEra / 4 - yearOfEra / 100 + dayOfYear
            return era * 146_097 + dayOfEra - 719_468
        }
    }
}
