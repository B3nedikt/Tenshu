package org.tenshu.inference.proxy.fts

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.tenshu.inference.proxy.ExtractorStamp
import org.tenshu.inference.proxy.TextHit
import org.tenshu.inference.proxy.TextIndex
import org.tenshu.inference.proxy.TextIndexOutOfStep
import org.tenshu.inference.proxy.TextIndexState
import org.tenshu.inference.proxy.TextIndexWriteFailed
import org.tenshu.inference.proxy.snippetAround
import org.tenshu.inference.proxy.snippetWindow

/**
 * **The one place the tokenizer is chosen** (`drive-content-search.md` §4).
 *
 * `trigram` indexes every three-character window, so it matches **substrings** and needs no word
 * boundaries — which is what finds anything at all in Japanese or Chinese text, where `unicode61`
 * (split on whitespace and punctuation) sees a paragraph as one token.
 *
 * ⚠⚠ **What it costs, and what it cannot do:**
 * - **A term shorter than three characters is not in the index.** A `MATCH` for one finds nothing —
 *   and two-character words are ordinary in exactly the languages this tokenizer is chosen for.
 *   [Fts5TextIndex.search] therefore answers such a term with a **scan** (`LIKE`) over the stored
 *   text: correct, linear in the size of the index rather than logarithmic, case-insensitive for
 *   ASCII only, and **unranked** (see [TextHit.score]).
 * - The index is several times the size of a `unicode61` one. Not measured on a real library.
 * - Diacritics are significant: `tokyo` does not find `Tōkyō` (`unicode61` folds them by default).
 *
 * ⚠ Changing this value makes every existing index [TextIndexState.OutOfStep]: the stored one
 * names the tokenizer it was built with, and a pass rebuilds it. There is no conversion.
 */
const val TEXT_INDEX_TOKENIZER: String = "trigram"

/** The fewest characters of a term [TEXT_INDEX_TOKENIZER] can look up in the index. */
internal fun indexedTermMinimum(tokenizer: String): Int = if (tokenizer.startsWith("trigram")) 3 else 1

/**
 * The on-disk layout's version. ⚠ Moved by any change to the tables below; an index stamped with
 * another is out of step and rebuilt, never migrated — it is re-derivable by construction.
 */
internal const val TEXT_INDEX_FORMAT: Int = 1

/**
 * The durable [TextIndex]: SQLite **FTS5**, in a database file of its own (CS-1).
 *
 * ⚠⚠ **Its own file, never the object store's.** The object store is the realm's replica, with a
 * migration chain and a wipe that is data loss; this is a derived, re-buildable copy with neither.
 * Sharing a database would put a plaintext index inside the file whose integrity the sync engine
 * depends on, and make "clear the index" a delete from a store that must never lose a row.
 *
 * ⚠⚠ **Over [IndexSqlDriver]**: `androidx.sqlite:sqlite-bundled` on the JVM and Android, the
 * vendored amalgamation on iOS (`drive-content-search.md` §21). Both must have FTS5 and the trigram
 * tokenizer compiled in.
 *
 * Three tables and one FTS table:
 * - `content(id, content_id, extractor, has_text, source, truncated)` — one row per `File.contentId`
 *   this device has looked at, with or without text;
 * - `body` — the FTS5 table, `rowid = content.id`, holding the text of the rows that have any;
 * - `paths(path, content_id)` — which paths carry which content;
 * - `meta(key, value)` — [TEXT_INDEX_FORMAT] and the tokenizer, and [PASS_COMPLETED_KEY] once a
 *   pass has been through the whole library. ⚠ The marker is in the file, so [clear] and
 *   [rebuild] — which remove the file — take it with them; nothing else ever unsets it.
 *
 * ⚠ **Removal.** `secure_delete` is on for the database and for the FTS index, so a removed row's
 * pages are overwritten rather than left on a free list; [clear] removes the file. ⚠ Neither is a
 * claim against a forensic read of the device's flash: an unlinked journal's blocks are the
 * filesystem's (`inference-service.md` §16.1 makes the same reservation for the vector log).
 *
 * ⚠ Opened on first use, not at construction: resolving the binding must not touch the disk, and
 * a database that will not open is an index that is out of step, not a crash at start.
 */
class Fts5TextIndex(
    private val path: String,
    private val tokenizer: String = TEXT_INDEX_TOKENIZER,
    private val driver: IndexSqlDriver = platformIndexSqlDriver,
) : TextIndex {

    private val lock = Mutex()
    private var connection: IndexSql? = null

    /** Why the index cannot be used as it stands, or `null`. Set at open, reset by a drop. */
    private var outOfStep: String? = null

    /** Why the last open failed, when that says nothing about the file's contents. Never latched. */
    private var unavailable: String? = null

    /** ⚠ In memory: no pass outlives the process, so a restart needs no stored generation. */
    private var current = 0L

    private suspend fun <T> locked(block: () -> T): T = lock.withLock { withContext(driver.dispatcher) { block() } }

    override suspend fun state(): TextIndexState = locked {
        val opened = open()
        when {
            outOfStep != null -> TextIndexState.OutOfStep(outOfStep!!)
            opened == null -> TextIndexState.Unavailable(unavailable ?: "the text index is not open")
            else -> TextIndexState.Ready
        }
    }

    override suspend fun generation(): Long = locked { current }

    override suspend fun stampOf(contentId: String): ExtractorStamp? = read { db ->
        db.prepare("SELECT extractor FROM content WHERE content_id = ?").use { statement ->
            statement.bindText(1, contentId)
            if (statement.step()) ExtractorStamp.parse(statement.getText(0)) else null
        }
    }

    override suspend fun put(
        generation: Long,
        contentId: String,
        extractor: ExtractorStamp,
        text: String,
        source: String,
        truncated: Boolean,
    ): Boolean = write(generation) { db ->
        val id = upsertContent(db, contentId, extractor, hasText = true, source = source, truncated = truncated)
        db.prepare("INSERT INTO body(rowid, text) VALUES (?, ?)").use { statement ->
            statement.bindLong(1, id)
            statement.bindText(2, text)
            statement.step()
        }
    }

    override suspend fun markWithoutText(generation: Long, contentId: String, extractor: ExtractorStamp): Boolean =
        write(generation) { db ->
            upsertContent(db, contentId, extractor, hasText = false, source = "", truncated = false)
        }

    override suspend fun link(generation: Long, filePath: String, contentId: String): Boolean = write(generation) { db ->
        db.prepare("INSERT INTO paths(path, content_id) VALUES (?, ?) ON CONFLICT(path) DO UPDATE SET content_id = excluded.content_id")
            .use { statement ->
                statement.bindText(1, filePath)
                statement.bindText(2, contentId)
                statement.step()
            }
    }

    override suspend fun indexedCount(): Int = read { db ->
        db.prepare("SELECT count(*) FROM content WHERE has_text = 1").use { statement ->
            statement.step()
            statement.getLong(0).toInt()
        }
    }

    override suspend fun passCompleted(): Boolean = read { db ->
        db.prepare("SELECT 1 FROM meta WHERE key = ?").use { statement ->
            statement.bindText(1, PASS_COMPLETED_KEY)
            statement.step()
        }
    }

    override suspend fun markPassCompleted(generation: Long): Boolean = write(generation) { db ->
        db.prepare("INSERT OR REPLACE INTO meta(key, value) VALUES (?, '1')").use { statement ->
            statement.bindText(1, PASS_COMPLETED_KEY)
            statement.step()
        }
    }

    override suspend fun links(limit: Int, offset: Int): List<Pair<String, String>> = read { db ->
        db.prepare("SELECT path, content_id FROM paths ORDER BY path LIMIT ? OFFSET ?").use { statement ->
            statement.bindLong(1, limit.toLong())
            statement.bindLong(2, offset.toLong())
            buildList { while (statement.step()) add(statement.getText(0) to statement.getText(1)) }
        }
    }

    override suspend fun pathsOf(contentId: String): List<String> = read { db ->
        db.prepare("SELECT path FROM paths WHERE content_id = ? ORDER BY path").use { statement ->
            statement.bindText(1, contentId)
            buildList { while (statement.step()) add(statement.getText(0)) }
        }
    }

    /**
     * ⚠⚠ **Two paths, by the length of the terms** ([TEXT_INDEX_TOKENIZER]):
     * - Terms the tokenizer indexed go to `MATCH`, each as a quoted string — so nothing in a query
     *   is FTS5 syntax — joined by an implicit AND, ranked by `bm25`.
     * - A term too short for the index is a `LIKE` on the stored text: a filter on the `MATCH`
     *   rows when there are any, and a **scan of every indexed document** when every term is short.
     *   Scan results come back in index order with no score.
     */
    override suspend fun search(terms: List<String>, limit: Int, offset: Int, maxSnippetChars: Int): List<TextHit> =
        read { db ->
            if (terms.isEmpty() || limit <= 0) return@read emptyList()
            val minimum = indexedTermMinimum(tokenizer)
            val (indexed, short) = terms.partition { codePoints(it) >= minimum }
            val likes = short.joinToString("") { " AND body.text LIKE ? ESCAPE '\\'" }
            if (indexed.isNotEmpty()) {
                db.prepare(
                    "SELECT c.content_id, c.source, snippet(body, 0, char(2), char(3), '…', 64), bm25(body) " +
                        "FROM body JOIN content c ON c.id = body.rowid WHERE body MATCH ?$likes " +
                        "ORDER BY bm25(body), body.rowid LIMIT ? OFFSET ?",
                ).use { statement ->
                    var at = 1
                    statement.bindText(at++, indexed.joinToString(" ") { quoted(it) })
                    short.forEach { statement.bindText(at++, likePattern(it)) }
                    statement.bindLong(at++, limit.toLong())
                    statement.bindLong(at, offset.toLong())
                    buildList {
                        while (statement.step()) {
                            val raw = statement.getText(2)
                            // ⚠ bm25 is negative, more negative is better, and unbounded.
                            val strength = (-statement.getDouble(3)).coerceAtLeast(0.0)
                            add(
                                TextHit(
                                    contentId = statement.getText(0),
                                    snippet = markedSnippet(raw, maxSnippetChars),
                                    score = (strength / (strength + 1.0)).toFloat(),
                                    source = statement.getText(1),
                                ),
                            )
                        }
                    }
                }
            } else {
                db.prepare(
                    "SELECT c.content_id, c.source, " +
                        "substr(body.text, max(1, instr(lower(body.text), lower(?)) - $SCAN_LEAD), $SCAN_WINDOW) " +
                        "FROM body JOIN content c ON c.id = body.rowid WHERE 1 = 1$likes " +
                        "ORDER BY body.rowid LIMIT ? OFFSET ?",
                ).use { statement ->
                    var at = 1
                    statement.bindText(at++, short.first())
                    short.forEach { statement.bindText(at++, likePattern(it)) }
                    statement.bindLong(at++, limit.toLong())
                    statement.bindLong(at, offset.toLong())
                    buildList {
                        while (statement.step()) {
                            add(
                                TextHit(
                                    contentId = statement.getText(0),
                                    snippet = snippetAround(statement.getText(2), short, maxSnippetChars),
                                    score = null,
                                    source = statement.getText(1),
                                ),
                            )
                        }
                    }
                }
            }
        }

    override suspend fun forgetPaths(paths: Collection<String>): Int = locked {
        val db = usable() ?: return@locked 0
        mutate(db) {
            var removed = 0
            db.prepare("DELETE FROM paths WHERE path = ?").use { statement ->
                paths.forEach { path ->
                    statement.reset()
                    statement.bindText(1, path)
                    statement.step()
                    removed += changes(db)
                }
            }
            removed
        } ?: 0
    }

    override suspend fun unlinkedContentIds(): List<String> = read { db ->
        db.prepare("SELECT content_id FROM content WHERE content_id NOT IN (SELECT content_id FROM paths)").use { statement ->
            buildList { while (statement.step()) add(statement.getText(0)) }
        }
    }

    override suspend fun forgetUnlinked(): Int = locked {
        val db = usable() ?: return@locked 0
        mutate(db) {
            // ⚠ The text first, by the ids the second statement is about to drop.
            db.exec(
                "DELETE FROM body WHERE rowid IN " +
                    "(SELECT id FROM content WHERE content_id NOT IN (SELECT content_id FROM paths))",
            )
            db.exec("DELETE FROM content WHERE content_id NOT IN (SELECT content_id FROM paths)")
            changes(db)
        } ?: 0
    }

    override suspend fun contentIdsFrom(source: String): List<String> = read { db ->
        db.prepare("SELECT content_id FROM content WHERE source = ? ORDER BY content_id").use { statement ->
            statement.bindText(1, source)
            buildList { while (statement.step()) add(statement.getText(0)) }
        }
    }

    override suspend fun forgetContents(contentIds: Collection<String>): Int = locked {
        val db = usable() ?: return@locked 0
        mutate(db) {
            var removed = 0
            // ⚠ The text, then the row EMPTIED, never dropped: see the interface note. An empty
            // extractor is no stamp, so the next pass reads it again.
            db.prepare("DELETE FROM body WHERE rowid IN (SELECT id FROM content WHERE content_id = ?)").use { body ->
                db.prepare("UPDATE content SET extractor = '', has_text = 0, source = '', truncated = 0 WHERE content_id = ?").use { content ->
                    contentIds.toSet().forEach { id ->
                        body.reset()
                        body.bindText(1, id)
                        body.step()
                        content.reset()
                        content.bindText(1, id)
                        content.step()
                        removed += changes(db)
                    }
                }
            }
            removed
        } ?: 0
    }

    override suspend fun rebuild() = locked {
        drop()
        val opened = open()
        outOfStep?.let { throw TextIndexOutOfStep("the rebuilt index is not usable: $it") }
        // ⚠ Never "rebuilt" over an index that did not reopen: the caller would go on to write.
        if (opened == null) throw TextIndexOutOfStep("the rebuilt index did not open: ${unavailable ?: "unknown"}")
        Unit
    }

    override suspend fun clear() = locked { drop() }

    /** Closes the index (a test's seam, and a graph's teardown). The next use reopens it. */
    suspend fun close() = locked { closeQuietly() }

    // ── open, drop ──────────────────────────────────────────────────────────────────────────

    /**
     * Opens the database if it is not open, creating a fresh one stamped for this build, and
     * decides [outOfStep]. ⚠ Never throws. A file SQLite says is not a database, or a half-made
     * one, is the out-of-step state; any other failure to open is [unavailable], asked again at
     * the next call.
     */
    private fun open(): IndexSql? {
        connection?.let { return it }
        if (outOfStep != null) return null
        var opened: IndexSql? = null
        try {
            driver.makeParentDirectories(path)
            opened = driver.open(path)
            // ⚠ Freed pages are overwritten: a forgotten document's words do not sit on a free list.
            opened.exec("PRAGMA secure_delete = ON")
            opened.exec("PRAGMA synchronous = NORMAL")
            val stamped = readMeta(opened)
            when {
                stamped == null -> create(opened)
                stamped != stampOfThisBuild() -> {
                    outOfStep = "index is $stamped, this build writes ${stampOfThisBuild()}"
                    opened.close()
                    return null
                }
            }
            connection = opened
            unavailable = null
            return opened
        } catch (failure: Throwable) {
            runCatching { opened?.close() }
            val why = "will not open: ${failure.message ?: failure::class.simpleName}"
            // ⚠⚠ Latched only when the FILE is the problem. Out of step is answered with a
            // rebuild, which deletes the index; an I/O error or an exhausted descriptor table is
            // retried at the next call instead.
            if (saysTheFileIsNotAnIndex(failure)) outOfStep = why else unavailable = why
            println("Fts5TextIndex -> $why")
            return null
        }
    }

    /** SQLite's own words for a file that is not, or is no longer, a database it can read. */
    private fun saysTheFileIsNotAnIndex(failure: Throwable): Boolean {
        val said = generateSequence(failure) { it.cause }.mapNotNull { it.message }.joinToString(" ").lowercase()
        return NOT_AN_INDEX.any { it in said }
    }

    private fun stampOfThisBuild(): String = "$TEXT_INDEX_FORMAT/$tokenizer"

    /** `format/tokenizer` as stored, or `null` for a database with no `meta` table — a new file. */
    private fun readMeta(db: IndexSql): String? {
        val hasMeta = db.prepare("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'meta'").use { it.step() }
        if (!hasMeta) return null
        val values = HashMap<String, String>()
        db.prepare("SELECT key, value FROM meta").use { statement ->
            while (statement.step()) values[statement.getText(0)] = statement.getText(1)
        }
        // ⚠ A `meta` table with a key missing is a half-made file: out of step, never "new".
        return "${values["format"]}/${values["tokenizer"]}"
    }

    private fun create(db: IndexSql) {
        db.exec("BEGIN IMMEDIATE")
        try {
            db.exec("CREATE TABLE content(id INTEGER PRIMARY KEY, content_id TEXT NOT NULL UNIQUE, " +
                "extractor TEXT NOT NULL, has_text INTEGER NOT NULL, source TEXT NOT NULL, truncated INTEGER NOT NULL)")
            db.exec("CREATE TABLE paths(path TEXT PRIMARY KEY, content_id TEXT NOT NULL)")
            db.exec("CREATE INDEX paths_by_content ON paths(content_id)")
            db.exec("CREATE VIRTUAL TABLE body USING fts5(text, tokenize = '$tokenizer')")
            // ⚠ FTS5 keeps deleted text in its segments until a merge unless told otherwise.
            db.exec("INSERT INTO body(body, rank) VALUES ('secure-delete', 1)")
            // ⚠ LAST: `meta` is what says the file is whole, so a kill before here leaves a file
            // the next open reads as new and re-creates over (every CREATE above would then fail,
            // which is the out-of-step answer, cleared by a rebuild).
            db.exec("CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT NOT NULL)")
            db.prepare("INSERT INTO meta(key, value) VALUES (?, ?)").use { statement ->
                for ((key, value) in listOf("format" to TEXT_INDEX_FORMAT.toString(), "tokenizer" to tokenizer)) {
                    statement.reset()
                    statement.bindText(1, key)
                    statement.bindText(2, value)
                    statement.step()
                }
            }
            db.exec("COMMIT")
        } catch (failure: Throwable) {
            runCatching { db.exec("ROLLBACK") }
            throw failure
        }
    }

    /**
     * Closes and removes the database, and moves the generation.
     *
     * ⚠⚠ **The file goes, and its going is checked.** Emptying the tables would leave the text in
     * the file's free pages; a delete that silently failed would leave the whole index for the
     * next process to open, in the next realm. So a file still there afterwards is an error.
     */
    private fun drop() {
        // ⚠ First, and whatever follows: a pass that started before this must not write after it.
        current++
        closeQuietly()
        outOfStep = null
        val left = SIDECARS.map { path + it }.filter { !driver.delete(it) }
        if (left.isNotEmpty()) {
            outOfStep = "could not be removed: ${left.joinToString { it.substringAfterLast('/') }}"
            throw TextIndexOutOfStep("the text index $outOfStep")
        }
    }

    private fun closeQuietly() {
        runCatching { connection?.close() }
        connection = null
    }

    // ── read, write ─────────────────────────────────────────────────────────────────────────

    private fun usable(): IndexSql? = open()

    /** A read. ⚠ Throws [TextIndexOutOfStep] rather than answering from an index it cannot use. */
    private suspend fun <T> read(block: (IndexSql) -> T): T = locked {
        val db = usable() ?: throw TextIndexOutOfStep(outOfStep ?: unavailable ?: "the text index is not open")
        try {
            block(db)
        } catch (failure: Throwable) {
            // ⚠ Nothing is known about the connection after a failed statement: close it, and let
            // the next call open the file again and judge it afresh.
            closeQuietly()
            // ⚠ Corruption found mid-read is the file's fault too: latch it, so a pass rebuilds.
            if (saysTheFileIsNotAnIndex(failure)) outOfStep = "read failed: ${failure.message}"
            throw TextIndexOutOfStep("read failed: ${failure.message ?: failure::class.simpleName}", failure)
        }
    }

    /**
     * One write, in one transaction. `false` when [generation] is stale or the index out of step;
     * ⚠ a write that was tried and failed, or an index that would not open, throws
     * [TextIndexWriteFailed] instead — see that class for why the two must not be one answer.
     */
    private suspend fun write(generation: Long, block: (IndexSql) -> Unit): Boolean = locked {
        if (generation != current) return@locked false
        val db = usable()
        if (db == null) {
            if (outOfStep != null) return@locked false
            throw TextIndexWriteFailed(unavailable ?: "the text index is not open")
        }
        mutate(db) { block(db) } ?: throw TextIndexWriteFailed("the write was rolled back")
        true
    }

    /** [block] in a transaction; `null` when it failed (rolled back, the connection closed, and said so). */
    private fun <T : Any> mutate(db: IndexSql, block: () -> T): T? = try {
        db.exec("BEGIN IMMEDIATE")
        val result = block()
        db.exec("COMMIT")
        result
    } catch (failure: Throwable) {
        runCatching { db.exec("ROLLBACK") }
        closeQuietly()
        if (saysTheFileIsNotAnIndex(failure)) outOfStep = "write failed: ${failure.message}"
        println("Fts5TextIndex -> write failed, nothing stored: ${failure.message ?: failure::class.simpleName}")
        null
    }

    /** Inserts or re-stamps the content row, dropping any text it had, and answers its id. */
    private fun upsertContent(
        db: IndexSql,
        contentId: String,
        extractor: ExtractorStamp,
        hasText: Boolean,
        source: String,
        truncated: Boolean,
    ): Long {
        val existing = db.prepare("SELECT id FROM content WHERE content_id = ?").use { statement ->
            statement.bindText(1, contentId)
            if (statement.step()) statement.getLong(0) else null
        }
        if (existing != null) {
            db.prepare("DELETE FROM body WHERE rowid = ?").use { statement ->
                statement.bindLong(1, existing)
                statement.step()
            }
            db.prepare("UPDATE content SET extractor = ?, has_text = ?, source = ?, truncated = ? WHERE id = ?").use { statement ->
                statement.bindContent(extractor, hasText, source, truncated)
                statement.bindLong(5, existing)
                statement.step()
            }
            return existing
        }
        db.prepare("INSERT INTO content(extractor, has_text, source, truncated, content_id) VALUES (?, ?, ?, ?, ?)").use { statement ->
            statement.bindContent(extractor, hasText, source, truncated)
            statement.bindText(5, contentId)
            statement.step()
        }
        return db.prepare("SELECT last_insert_rowid()").use { statement ->
            statement.step()
            statement.getLong(0)
        }
    }

    private fun IndexStatement.bindContent(extractor: ExtractorStamp, hasText: Boolean, source: String, truncated: Boolean) {
        bindText(1, extractor.token)
        bindLong(2, if (hasText) 1 else 0)
        bindText(3, source)
        bindLong(4, if (truncated) 1 else 0)
    }

    private fun changes(db: IndexSql): Int = db.prepare("SELECT changes()").use { statement ->
        statement.step()
        statement.getLong(0).toInt()
    }

    private companion object {
        /** The `meta` key [markPassCompleted] writes. ⚠ Not part of the build stamp: [readMeta] reads only `format` and `tokenizer`. */
        const val PASS_COMPLETED_KEY = "passCompleted"

        /** The database and everything SQLite may leave beside it. */
        val SIDECARS = listOf("", "-journal", "-wal", "-shm")

        /** `SQLITE_NOTADB`, `SQLITE_CORRUPT` and a schema that will not parse, as their messages read. */
        val NOT_AN_INDEX = listOf(
            "not a database", "malformed", "corrupt",
            // A file killed half way through `create`: its tables are there and `meta` is not.
            "already exists",
            // ⚠ The driver's own prefix, for a build whose native side supplies no message text:
            // SQLITE_CORRUPT is 11 and SQLITE_NOTADB is 26.
            "error code: 11,", "error code: 26,",
        )

        /** How much text before a scan match is fetched, and how much in all. */
        const val SCAN_LEAD = 60
        const val SCAN_WINDOW = 600

        const val MATCH_OPEN = '\u0002'
        const val MATCH_CLOSE = '\u0003'

        /** How many characters [text] has as FTS5 counts them: a surrogate pair is one. */
        fun codePoints(text: String): Int {
            var count = 0
            var at = 0
            while (at < text.length) {
                at += if (text[at].isHighSurrogate() && at + 1 < text.length && text[at + 1].isLowSurrogate()) 2 else 1
                count++
            }
            return count
        }

        /** [term] as one FTS5 string: nothing inside it is an operator, a column or a prefix. */
        fun quoted(term: String): String = "\"" + term.replace("\"", "\"\"") + "\""

        /** `%term%` with the three characters `LIKE … ESCAPE '\'` would read as syntax escaped. */
        fun likePattern(term: String): String =
            "%" + term.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"

        /** FTS5's fragment, centred on its first match, without the match markers. */
        fun markedSnippet(raw: String, maxChars: Int): String {
            val at = raw.indexOf(MATCH_OPEN).coerceAtLeast(0)
            val clean = raw.filterNot { it == MATCH_OPEN || it == MATCH_CLOSE }
            return snippetWindow(clean, at, maxChars)
        }
    }
}
