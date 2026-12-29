package org.tenshu.mail.mime

/**
 * Thunderbird's index of one mbox file, its `.msf` beside it: each message's flags, found by
 * where the message starts in the file (`docs/proposals/mail-private-email-service.md` §3.9
 * *Importing mail*).
 *
 * ⚠⚠ The index, not the message, says whether Thunderbird shows a message read. Its
 * `X-Mozilla-Status` field keeps the flags from when the message was written into the file, and
 * an IMAP account's offline store carries the field on some messages only, so years of read mail
 * would import unread from it.
 *
 * ⚠ The index is only as fresh as Thunderbird left it, and its offsets name a place in the file,
 * not a message. A row is used only when the `Message-ID` it records is the message's own
 * ([flagsOf]); one recorded with none is used only where it names the message's offset in its
 * `storeToken`, which Thunderbird writes for each message it stores in the file.
 *
 * The file is Mork, Mozilla's text database: dictionaries of column names and of values, then
 * tables of rows whose cells name both, and transactions appended as the index changes. Only the
 * message rows are read. ⚠ The file is the user's, written by another program: [read] never
 * throws on what it holds, its work is linear in its size, and it gives up past [MAX_BYTES].
 */
class ThunderbirdIndex private constructor(
    private val byStoreToken: Map<Long, Row>,
    private val byKey: Map<Long, Row>,
    private val messageIds: Set<String>,
    /** Every place in the file a message row names, flags or not. */
    private val places: Set<Long>,
) {
    /** How many messages the index describes. */
    val size: Int get() = byKey.size

    /** The furthest place in the file the index names, `-1` when it names none. */
    private val lastOffset: Long = places.maxOrNull() ?: -1L

    /**
     * The message at [offset] with the `Message-ID` [messageId] (without its angle brackets) is
     * surely one the index no longer describes. In an IMAP account's offline store that is a copy
     * of mail deleted or moved on the server, kept in the file until Thunderbird compacts it.
     *
     * ⚠⚠ Every doubt keeps the message, so mail still on the server is never taken for gone:
     * - one past the furthest place the index names is mail Thunderbird stored after it last
     *   saved its index (a crash, a copy taken while it ran, an index cut short);
     * - one at a place the index names is listed there, whatever its id says;
     * - one with no id is never gone, nor one whose id any row names, compared without angle
     *   brackets, a comment after them, white space or case ([normalized]): Thunderbird stores
     *   the field almost as written, the reader takes its first id.
     */
    fun isGone(offset: Long, messageId: String): Boolean {
        if (offset > lastOffset || offset in places) return false
        val id = normalized(messageId)
        return id.isNotEmpty() && id !in messageIds
    }

    /**
     * Thunderbird's flags for the message whose separator line starts at [offset] in the file,
     * with the `Message-ID` [messageId] (without its angle brackets, `""` for none), or `null`
     * when the index has no row that is surely this message.
     */
    fun flagsOf(offset: Long, messageId: String): Int? {
        byStoreToken[offset]?.let { row ->
            if (row.messageId.isEmpty() || messageId.isEmpty() || row.messageId == messageId) return row.flags
        }
        // A local folder written before Thunderbird kept `storeToken` keys a message by its
        // offset. ⚠ An IMAP folder keys it by its UID, which may equal some offset: only a
        // matching `Message-ID` makes it this message.
        val row = byKey[offset] ?: return null
        return row.flags.takeIf { messageId.isNotEmpty() && row.messageId == messageId }
    }

    private class Row(val flags: Int, val messageId: String)

    companion object {
        /** Read: the message has been opened. */
        const val READ = 0x0001

        /** Flagged, which Mail shows as Starred. */
        const val MARKED = 0x0004

        /** Deleted, kept in a local folder until it is compacted. */
        const val EXPUNGED = 0x0008

        /** Marked deleted on an IMAP server whose account deletes by marking, not by moving. */
        const val IMAP_DELETED = 0x200000

        /** The largest index read; a larger one is left unread, and the import goes on without it. */
        const val MAX_BYTES = 256 * 1024 * 1024

        private const val MESSAGES_SCOPE = "ns:msg:db:row:scope:msgs:all"

        /** The only cells kept: an index holds every message's subject, sender and more. */
        private val KEPT_COLUMNS = setOf("flags", "message-id", "storeToken", "msgOffset")

        /** The index in [bytes], or `null` when they are not one Mail can read. */
        fun read(bytes: ByteArray): ThunderbirdIndex? {
            if (bytes.size > MAX_BYTES || !startsWith(bytes, MORK_MAGIC)) return null
            // ⚠ Whatever the file holds, a failure is no index: never an import that stops.
            @Suppress("TooGenericExceptionCaught")
            val rows = try {
                Mork(bytes, KEPT_COLUMNS).parse()
            } catch (e: Exception) {
                return null
            }
            val byStoreToken = HashMap<Long, Row>()
            val byKey = HashMap<Long, Row>()
            val messageIds = HashSet<String>()
            val places = HashSet<Long>()
            for ((id, cells) in rows) {
                if (id.scope != MESSAGES_SCOPE) continue
                // `storeToken` is the offset in decimal; profiles from before it keep the same
                // offset in hexadecimal as `msgOffset` until Thunderbird next touches the row.
                val offset = cells["storeToken"]?.toLongOrNull() ?: cells["msgOffset"]?.toLongOrNull(16)
                offset?.let { places += it }
                // ⚠ A row lists its message whether or not it has flags: only a deleted message's
                // row, its cells all cut, lists none.
                cells["message-id"]?.let(::normalized)?.takeIf { it.isNotEmpty() }?.let { messageIds += it }
                // A row with no flags says nothing: a deleted message's row has its cells cut.
                // The flags are a 32-bit word written in hexadecimal.
                val flags = cells["flags"]?.toLongOrNull(16)?.takeIf { it in 0L..0xFFFFFFFFL }?.toInt() ?: continue
                val row = Row(flags, cells["message-id"].orEmpty())
                byKey[id.key] = row
                offset?.let { byStoreToken[it] = row }
            }
            return ThunderbirdIndex(byStoreToken, byKey, messageIds, places)
        }

        /** A `Message-ID` as compared for [isGone]: its first id, without brackets, space or case. */
        private fun normalized(messageId: String): String {
            val unbracketed = messageId.trim().removePrefix("<")
            val end = unbracketed.indexOf('>')
            val id = if (end >= 0) unbracketed.substring(0, end) else unbracketed
            return id.filterNot { it.isWhitespace() }.lowercase()
        }

        private val MORK_MAGIC = "// <!-- <mdb:mork:z".encodeToByteArray()

        private fun startsWith(bytes: ByteArray, prefix: ByteArray): Boolean =
            bytes.size >= prefix.size && prefix.indices.all { bytes[it] == prefix[it] }
    }
}

private class MorkException : RuntimeException()

/** A row's id: its key, in hexadecimal in the file, and the name of the scope it is in. */
private data class RowId(val key: Long, val scope: String?)

/**
 * Reads a Mork file's rows, in a single pass with no recursion beyond a table holding rows. Each
 * row's cells end as the file last set them; a transaction the file says was aborted is skipped.
 */
private class Mork(private val bytes: ByteArray, private val kept: Set<String>) {
    private var pos = 0
    /** The next group end at or after the group being read, so finding each one stays linear. */
    private var groupEnd = -1
    private val columns = HashMap<Long, String>()
    private val atoms = HashMap<Long, String>()
    private val rows = LinkedHashMap<RowId, HashMap<String, String>>()

    fun parse(): Map<RowId, Map<String, String>> {
        while (true) {
            skipSpace()
            if (pos >= bytes.size) break
            when (bytes[pos].toInt().toChar()) {
                '<' -> { pos++; dictionary() }
                '{' -> { pos++; table() }
                '[' -> { pos++; row(null) }
                '@' -> group()
                else -> pos++
            }
        }
        return rows
    }

    private fun skipSpace() {
        while (pos < bytes.size) {
            val c = bytes[pos].toInt().toChar()
            when {
                c == ' ' || c == '\t' || c == '\r' || c == '\n' || c == '\u000c' -> pos++
                c == '/' && pos + 1 < bytes.size && bytes[pos + 1].toInt().toChar() == '/' -> {
                    while (pos < bytes.size && bytes[pos].toInt().toChar() != '\n') pos++
                }
                else -> return
            }
        }
    }

    private fun peek(): Char? = if (pos < bytes.size) bytes[pos].toInt().toChar() else null

    /** `<` seen: a dictionary of columns (`<(a=c)>` first) or of values, until `>`. */
    private fun dictionary() {
        var toColumns = false
        while (true) {
            skipSpace()
            when (peek() ?: throw MorkException()) {
                '>' -> { pos++; return }
                '<' -> {
                    // The dictionary's meta: `(a=c)` makes it one of column names.
                    pos++
                    while (true) {
                        skipSpace()
                        val c = peek() ?: throw MorkException()
                        if (c == '>') { pos++; break }
                        if (c == '(') {
                            pos++
                            val (name, value) = metaCell()
                            if (name == "a" && value == "c") toColumns = true
                        } else {
                            pos++
                        }
                    }
                }
                '(' -> {
                    pos++
                    val id = hex()
                    // ⚠ Thunderbird breaks a long line between an id and its value.
                    skipSpace()
                    if (peek() != '=') throw MorkException()
                    pos++
                    val value = literal()
                    (if (toColumns) columns else atoms)[id] = value
                }
                else -> pos++
            }
        }
    }

    /** A meta cell's name and value, `(a=c)`, after its `(`. */
    private fun metaCell(): Pair<String, String> {
        val start = pos
        while (peek() != '=' && peek() != ')') { if (peek() == null) throw MorkException(); pos++ }
        val name = text(start, pos)
        if (peek() == ')') { pos++; return name to "" }
        pos++
        return name to literal()
    }

    /** `{` seen: a table's id and scope, an optional meta `{…}`, rows and row references, until `}`. */
    private fun table() {
        skipSpace()
        if (peek() == '-') pos++
        hex()
        val scope = if (peek() == ':') { pos++; scopeName() } else null
        while (true) {
            skipSpace()
            when (peek() ?: throw MorkException()) {
                '}' -> { pos++; return }
                '{' -> { pos++; skipPast('}') }
                '[' -> { pos++; row(scope) }
                '@' -> group()
                else -> pos++
            }
        }
    }

    /**
     * `[` seen: a row's id and scope (else [tableScope]'s), then cells, until `]`. A `-` before the
     * id cuts the row's cells before these are set.
     */
    private fun row(tableScope: String?) {
        skipSpace()
        val cut = peek() == '-'
        if (cut) pos++
        val key = hex()
        val scope = if (peek() == ':') { pos++; scopeName() } else tableScope
        val id = RowId(key, scope)
        val cells = rows.getOrPut(id) { HashMap() }
        if (cut) cells.clear()
        while (true) {
            skipSpace()
            when (peek() ?: throw MorkException()) {
                ']' -> { pos++; return }
                '[' -> { pos++; skipPast(']') }
                '(' -> { pos++; cell(cells) }
                else -> pos++
            }
        }
    }

    /** `(` seen in a row: `(^col=value)`, `(^col^atom)`, or a column named in place. */
    private fun cell(cells: HashMap<String, String>) {
        val column: String? = if (peek() == '^') {
            pos++
            columns[hex()]
        } else {
            val start = pos
            while (peek() != '=' && peek() != '^' && peek() != ')') { if (peek() == null) throw MorkException(); pos++ }
            text(start, pos).trim()
        }
        skipSpace()
        val value: String? = when (peek()) {
            '=' -> { pos++; literal() }
            '^' -> { pos++; val atom = atoms[hex()]; skipPast(')'); atom }
            else -> { pos++; null }
        }
        if (column != null && value != null && column in kept) cells[column] = value
    }

    /** A scope after `:`: `^col` names it through the column dictionary, else it is written in place. */
    private fun scopeName(): String? {
        if (peek() == '^') {
            pos++
            return columns[hex()]
        }
        val start = pos
        while (true) {
            val c = peek() ?: break
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n' || c == '(' || c == '[' || c == '{' || c == ']' || c == '}') break
            pos++
        }
        return text(start, pos)
    }

    /**
     * A group, `@$${id{@` … `@$$}id}@`: its rows are read as they come, but a group that ends
     * `@$$}~~}@` was aborted, and is skipped whole.
     */
    private fun group() {
        if (matches("@$$}")) {
            // The end of a group read already.
            skipPast('@')
            skipPast('@')
            return
        }
        if (!matches("@$\${")) { pos++; return }
        val start = pos
        if (groupEnd != Int.MAX_VALUE && groupEnd < start) groupEnd = indexOf("@$$}", start).let { if (it < 0) Int.MAX_VALUE else it }
        val end = groupEnd
        if (end == Int.MAX_VALUE) { pos = bytes.size; return }
        val closing = indexOf("}@", end + 4)
        val aborted = closing >= 0 && text(end + 4, closing) == "~~"
        if (aborted) {
            pos = closing + 2
        } else {
            // Past the opening `{@`; the rows inside are read by the caller's loop.
            val open = indexOf("{@", start + 4)
            pos = if (open < 0) bytes.size else open + 2
        }
    }

    private fun matches(token: String): Boolean {
        if (pos + token.length > bytes.size) return false
        for (i in token.indices) if (bytes[pos + i].toInt().toChar() != token[i]) return false
        return true
    }

    private fun indexOf(token: String, from: Int): Int {
        var i = from
        outer@ while (i + token.length <= bytes.size) {
            for (j in token.indices) if (bytes[i + j].toInt().toChar() != token[j]) { i++; continue@outer }
            return i
        }
        return -1
    }

    private fun skipPast(end: Char) {
        while (pos < bytes.size && bytes[pos].toInt().toChar() != end) pos++
        if (pos < bytes.size) pos++
    }

    /** A hexadecimal id. ⚠ At most 16 digits: a longer run is not an id Mail reads. */
    private fun hex(): Long {
        var value = 0L
        var digits = 0
        while (pos < bytes.size) {
            val d = Character.digitOf(bytes[pos].toInt().toChar()) ?: break
            if (++digits > 16) throw MorkException()
            value = (value shl 4) or d.toLong()
            pos++
        }
        if (digits == 0) throw MorkException()
        return value
    }

    /**
     * A value after `=`, until an unescaped `)`, which is consumed: `\` escapes the next byte, or
     * continues the line when a line end follows; `$` and two hex digits is that byte.
     */
    private fun literal(): String {
        val out = Bytes()
        while (true) {
            if (pos >= bytes.size) throw MorkException()
            val b = bytes[pos]
            when (b.toInt().toChar()) {
                ')' -> { pos++; break }
                '\\' -> {
                    pos++
                    if (pos >= bytes.size) throw MorkException()
                    when (bytes[pos].toInt().toChar()) {
                        '\r' -> { pos++; if (peek() == '\n') pos++ }
                        '\n' -> pos++
                        else -> { out.add(bytes[pos]); pos++ }
                    }
                }
                '$' -> {
                    val hi = if (pos + 1 < bytes.size) Character.digitOf(bytes[pos + 1].toInt().toChar()) else null
                    val lo = if (pos + 2 < bytes.size) Character.digitOf(bytes[pos + 2].toInt().toChar()) else null
                    if (hi != null && lo != null) {
                        out.add(((hi shl 4) or lo).toByte())
                        pos += 3
                    } else {
                        out.add(b)
                        pos++
                    }
                }
                else -> { out.add(b); pos++ }
            }
        }
        return out.toByteArray().decodeToString()
    }

    private fun text(from: Int, to: Int): String = bytes.copyOfRange(from, to).decodeToString()

    /** A growing run of bytes, one at a time. */
    private class Bytes {
        private var array = ByteArray(64)
        private var size = 0
        fun add(b: Byte) {
            if (size == array.size) array = array.copyOf(size * 2)
            array[size++] = b
        }
        fun toByteArray(): ByteArray = array.copyOf(size)
    }

    private object Character {
        fun digitOf(c: Char): Int? = when (c) {
            in '0'..'9' -> c - '0'
            in 'a'..'f' -> c - 'a' + 10
            in 'A'..'F' -> c - 'A' + 10
            else -> null
        }
    }
}
