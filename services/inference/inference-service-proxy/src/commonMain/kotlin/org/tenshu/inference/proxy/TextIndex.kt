package org.tenshu.inference.proxy

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * **Where a document's text lives so it can be searched** (`drive-content-search.md` §4, CS-1) —
 * device-local, never synced, and the lexical counterpart of [EmbeddingStore].
 *
 * ⚠⚠ **A plaintext copy of the user's documents at rest.** A vector says something about a
 * photograph; this holds the words of a document, in the clear, in the proxy's storage (threat
 * model A47). So it is under the same custody as the vector store — cleared by a realm reset
 * ([clear]), by a withdrawal of `TEXT_IN_DOCUMENTS`, and never written to the sync or content
 * plane — and nothing but the proxy reads it: a client is handed a capped snippet, never a row.
 *
 * ⚠⚠ **Keyed by content, not by path** (CS-D8). A row of text hangs off a `File.contentId`; a
 * separate link says which paths carry that content. A rename or a move re-links and reads no
 * bytes, a copy adds a link, and an overwrite — which changes the `contentId` — is a new row. The
 * vector store is keyed by path and keeps a replaced photograph's old vector
 * (`inference-service.md` §32.8); this one cannot, by construction.
 *
 * ⚠⚠ **Every write names the [generation] it was started under**, and [clear] and [rebuild] move
 * it. A pass holds a list of documents from the realm it walked; resumed after a realm reset it
 * would write that realm's text into the next realm's index. The vector store closes that window
 * by having its runner cancelled before the clear (§34.6); this store closes it itself, so the
 * guarantee does not depend on who runs the pass.
 *
 * ⚠ Every member suspends, for [EmbeddingStore]'s reason: a search reads while a pass writes.
 */
interface TextIndex {

    /**
     * Whether what is stored can be searched and added to as it stands.
     *
     * ⚠⚠ [TextIndexState.OutOfStep] is **not** "empty": the index holds text this build cannot
     * trust (another format, another tokenizer) or cannot read at all. A search then throws
     * rather than answering from it, and only [rebuild] or [clear] makes it [TextIndexState.Ready].
     */
    suspend fun state(): TextIndexState

    /** Moves at every [clear] and [rebuild]. A write naming an older one is refused. */
    suspend fun generation(): Long

    /**
     * Who last looked at [contentId]: the stamp of the extractor that indexed it **or failed on
     * it**, or `null` when this device has never looked.
     *
     * ⚠⚠ **The pass's freshness check, and the reason a re-run reads no bytes.** A stamp equal to
     * the extractor about to run means there is nothing to do, whether the earlier look produced
     * text ([put]) or none ([markWithoutText]).
     */
    suspend fun stampOf(contentId: String): ExtractorStamp?

    /**
     * Stores [text] for [contentId], replacing whatever was held for it.
     *
     * @return `false` when [generation] is not the index's current one — the index was cleared or
     *   rebuilt under the caller — or the index is out of step. ⚠ A return value, not an
     *   exception, as [EmbeddingStore.put]: a pass counts it and stops, it does not crash.
     */
    suspend fun put(
        generation: Long,
        contentId: String,
        extractor: ExtractorStamp,
        text: String,
        source: String,
        truncated: Boolean,
    ): Boolean

    /**
     * Records that [extractor] looked at [contentId] and there is **no text to index** — the
     * extractor failed on it, or it is empty — dropping any text an earlier extractor stored.
     *
     * ⚠⚠ What keeps a file an extractor cannot read from being re-read on every pass, for ever
     * (CS-D3). The stamp is the extractor's, so a new version of it looks again; and the content's,
     * so an overwrite does too.
     */
    suspend fun markWithoutText(generation: Long, contentId: String, extractor: ExtractorStamp): Boolean

    /** Records that [filePath] carries [contentId] now, replacing whatever it carried before. */
    suspend fun link(generation: Long, filePath: String, contentId: String): Boolean

    /** How many contents hold searchable text — what a caller checks before claiming search works. */
    suspend fun indexedCount(): Int

    /**
     * Whether a document pass has been through the **whole** library into this index
     * (`drive-content-search.md` §17) — set by [markPassCompleted], dropped by [clear] and
     * [rebuild] with everything else.
     *
     * ⚠⚠ What tells "nothing matched" from "never looked". An index that holds no text after a
     * completed pass is a library with nothing readable in it, and a search of it is an honest
     * empty answer; one that holds no text and was never through the library is `notIndexed`.
     */
    suspend fun passCompleted(): Boolean

    /**
     * Records that a pass under [generation] reached the end of a complete walk.
     *
     * @return `false` when [generation] is stale (the index was cleared or rebuilt under the pass),
     *   as every write.
     */
    suspend fun markPassCompleted(generation: Long): Boolean

    /** `(path, contentId)` links, ordered by path, a page at a time. ⚠ What a reconcile enumerates. */
    suspend fun links(limit: Int, offset: Int): List<Pair<String, String>>

    /** Every path linked to [contentId]. More than one when the file was copied. */
    suspend fun pathsOf(contentId: String): List<String>

    /**
     * The contents whose text holds **every** term of [terms], best first.
     *
     * ⚠ What "holds" means is the implementation's: [InMemoryTextIndex] matches substrings; the
     * FTS5 index matches what its tokenizer indexed. ⚠ The snippet is cut to [maxSnippetChars] here
     * as well as at the wire, so no implementation hands a page of a document to its caller.
     *
     * @throws TextIndexOutOfStep when the index cannot be read
     */
    suspend fun search(terms: List<String>, limit: Int, offset: Int, maxSnippetChars: Int): List<TextHit>

    /** Drops the links of [paths]. Text is dropped by [forgetUnlinked], never here. */
    suspend fun forgetPaths(paths: Collection<String>): Int

    /**
     * Drops every content — text and stamp — that no path links to any more.
     *
     * ⚠⚠ **Gone from the store, not hidden**: this is how a deleted document's words leave the
     * device, so an implementation removes the text itself, not a pointer to it.
     */
    suspend fun forgetUnlinked(): Int

    /**
     * The contents [forgetUnlinked] would drop now: held, and linked by no path. ⚠ Asked first by
     * a caller that owes something per dropped content (its `AmountMention`s) and must keep the
     * content when that fails, so a later pass can find it again.
     */
    suspend fun unlinkedContentIds(): List<String>

    /**
     * The contents whose text came from [source] (`FileTextMatch.Sources`) — what withdrawing
     * `TEXT_IN_IMAGES` deletes when it is [TextHit.source]`= ocr` (`drive-content-search.md` CS5-D6).
     * A content stamped without text has no source.
     */
    suspend fun contentIdsFrom(source: String): List<String>

    /**
     * Drops [contentIds]' text and stamps and **keeps their links**, so the next pass finds each one
     * unstamped and reads it again. ⚠⚠ Gone from the store, as [forgetUnlinked]'s.
     *
     * ⚠⚠ **The content row stays, empty.** An image's link outlives its text, because no reader
     * outside OCR walks images (CS5-D14); [unlinkedContentIds] finds a content only by its row, so
     * a dropped row would hide the content from the reconcile when its file is deleted, and its
     * synced mentions would never be forgotten.
     */
    suspend fun forgetContents(contentIds: Collection<String>): Int

    /**
     * Drops everything and makes the index [TextIndexState.Ready] for this build — what a pass
     * does on finding it [TextIndexState.OutOfStep]. ⚠ Not a migration: text indexed under another
     * tokenizer is re-derived, never converted.
     */
    suspend fun rebuild()

    /**
     * Drops everything — **what a realm reset and a consent withdrawal owe**.
     *
     * ⚠⚠ A durable implementation removes its file: emptying tables leaves the text in freed pages.
     */
    suspend fun clear()
}

/** Which extractor produced, or failed to produce, a content's text (CS-D8). */
data class ExtractorStamp(val id: String, val version: Int) {

    /** The stored form. ⚠ `id` may hold no `/`: [parse] splits at the last one. */
    val token: String get() = "$id/$version"

    companion object {
        fun parse(token: String): ExtractorStamp? {
            val version = token.substringAfterLast('/', "").toIntOrNull() ?: return null
            return ExtractorStamp(token.substringBeforeLast('/'), version)
        }
    }
}

/** One search result, before it is resolved to the paths that carry the content. */
data class TextHit(
    val contentId: String,
    val snippet: String,
    /** `0f…1f`, higher is better, or `null` when the index could not rank this match. */
    val score: Float?,
    val source: String,
)

sealed interface TextIndexState {
    data object Ready : TextIndexState

    /** @property why for a log line, never for a screen. */
    data class OutOfStep(val why: String) : TextIndexState

    /**
     * The index could not be opened this time, for a reason that says nothing about what it holds:
     * an I/O error, no file descriptor, a locked file.
     *
     * ⚠⚠ Not [OutOfStep], and the difference is the user's library. A pass answers [OutOfStep]
     * with a rebuild, which deletes every indexed document; a failure that may be gone at the next
     * attempt must cost one skipped pass, never a full re-extraction.
     */
    data class Unavailable(val why: String) : TextIndexState
}

/** The index could not be read or written. ⚠ Never "no results": a caller reports it as unavailable. */
class TextIndexOutOfStep(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/**
 * A write that was attempted and did not land: the disk is full, the statement failed.
 *
 * ⚠⚠ Thrown, not answered as `false`. `false` from a write means the index moved on under the
 * caller (a clear or a rebuild — a realm reset) and every later write would be refused too, so a
 * pass stops there. A failed write says nothing about the next document, and folding the two
 * together ended every pass at the same document for as long as the disk stayed full.
 */
class TextIndexWriteFailed(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/**
 * The in-memory [TextIndex] — the test double, and the reference for what the interface means.
 *
 * ⚠ Named for what it is, as [InMemoryEmbeddingStore]: an index that forgot every document on
 * restart would be discovered as "indexing runs from scratch every launch".
 *
 * ⚠ It matches **substrings**, case-insensitively, and ranks by how often the terms occur. That is
 * close to the trigram FTS5 index and not identical to it: this one also matches a one- or
 * two-character term through the same path and ranks it. Tests of the op and the pass run on this;
 * tests of what FTS5 does with a query run on FTS5.
 */
class InMemoryTextIndex : TextIndex {

    private class Content(val extractor: ExtractorStamp?, val text: String?, val source: String, val truncated: Boolean)

    private val lock = Mutex()
    private val contents = LinkedHashMap<String, Content>()
    private val linked = LinkedHashMap<String, String>()
    private var current = 0L
    private var completed = false

    /** Set by a test to stand for an index this build cannot use; [rebuild] and [clear] reset it. */
    private var outOfStep: String? = null

    /** Makes the index out of step, as a format change would. For tests. */
    suspend fun breakStep(why: String) = lock.withLock { outOfStep = why }

    override suspend fun state(): TextIndexState =
        lock.withLock { outOfStep?.let { TextIndexState.OutOfStep(it) } ?: TextIndexState.Ready }

    override suspend fun generation(): Long = lock.withLock { current }

    override suspend fun stampOf(contentId: String): ExtractorStamp? = lock.withLock { contents[contentId]?.extractor }

    override suspend fun put(
        generation: Long,
        contentId: String,
        extractor: ExtractorStamp,
        text: String,
        source: String,
        truncated: Boolean,
    ): Boolean = lock.withLock {
        if (generation != current || outOfStep != null) return@withLock false
        contents[contentId] = Content(extractor, text, source, truncated)
        true
    }

    override suspend fun markWithoutText(generation: Long, contentId: String, extractor: ExtractorStamp): Boolean =
        lock.withLock {
            if (generation != current || outOfStep != null) return@withLock false
            contents[contentId] = Content(extractor, text = null, source = "", truncated = false)
            true
        }

    override suspend fun link(generation: Long, filePath: String, contentId: String): Boolean = lock.withLock {
        if (generation != current || outOfStep != null) return@withLock false
        linked[filePath] = contentId
        true
    }

    override suspend fun indexedCount(): Int = lock.withLock { contents.values.count { it.text != null } }

    override suspend fun passCompleted(): Boolean = lock.withLock { completed }

    override suspend fun markPassCompleted(generation: Long): Boolean = lock.withLock {
        if (generation != current || outOfStep != null) return@withLock false
        completed = true
        true
    }

    override suspend fun links(limit: Int, offset: Int): List<Pair<String, String>> = lock.withLock {
        linked.entries.sortedBy { it.key }.drop(offset).take(limit).map { it.key to it.value }
    }

    override suspend fun pathsOf(contentId: String): List<String> =
        lock.withLock { linked.filterValues { it == contentId }.keys.sorted() }

    override suspend fun search(terms: List<String>, limit: Int, offset: Int, maxSnippetChars: Int): List<TextHit> =
        lock.withLock {
            outOfStep?.let { throw TextIndexOutOfStep(it) }
            if (terms.isEmpty()) return@withLock emptyList()
            contents.entries
                .mapNotNull { (contentId, content) ->
                    val text = content.text ?: return@mapNotNull null
                    val counts = terms.map { occurrences(text, it) }
                    if (counts.any { it == 0 }) return@mapNotNull null
                    val weight = counts.sum().toFloat()
                    Triple(contentId, content, weight / (weight + 1f))
                }
                // ⚠ Best first; the content id breaks ties so a page boundary is stable.
                .sortedWith(compareByDescending<Triple<String, Content, Float>> { it.third }.thenBy { it.first })
                .drop(offset)
                .take(limit)
                .map { (contentId, content, score) ->
                    TextHit(contentId, snippetAround(content.text!!, terms, maxSnippetChars), score, content.source)
                }
        }

    override suspend fun forgetPaths(paths: Collection<String>): Int =
        lock.withLock { paths.count { linked.remove(it) != null } }

    override suspend fun unlinkedContentIds(): List<String> = lock.withLock {
        val live = linked.values.toSet()
        contents.keys.filterNot { it in live }
    }

    override suspend fun forgetUnlinked(): Int = lock.withLock {
        val live = linked.values.toSet()
        val dead = contents.keys.filterNot { it in live }
        dead.forEach { contents.remove(it) }
        dead.size
    }

    override suspend fun contentIdsFrom(source: String): List<String> =
        lock.withLock { contents.filterValues { it.source == source }.keys.sorted() }

    override suspend fun forgetContents(contentIds: Collection<String>): Int =
        lock.withLock {
            contentIds.toSet().count { id ->
                val present = id in contents
                if (present) contents[id] = Content(extractor = null, text = null, source = "", truncated = false)
                present
            }
        }

    override suspend fun rebuild() = lock.withLock { drop() }

    override suspend fun clear() = lock.withLock { drop() }

    private fun drop() {
        contents.clear()
        linked.clear()
        completed = false
        outOfStep = null
        current++
    }

    private fun occurrences(text: String, term: String): Int {
        var count = 0
        var from = text.indexOf(term, ignoreCase = true)
        while (from >= 0) {
            count++
            from = text.indexOf(term, from + term.length, ignoreCase = true)
        }
        return count
    }
}

/** How many terms of a query are used; the rest are ignored. */
internal const val MAX_QUERY_TERMS = 8

/**
 * [text] as the terms a [TextIndex] is asked for: split on whitespace, de-duplicated, at most
 * [MAX_QUERY_TERMS] of them and never more than [maxChars] of input read.
 *
 * ⚠ No operators. A `"`, a `-` or the word `OR` is a character to find, not syntax: the query
 * comes from a search box, and what the index's own query language would make of it is not the
 * caller's to learn by accident.
 */
fun queryTerms(text: String, maxChars: Int): List<String> =
    text.take(maxChars).searchable().split(WHITESPACE).filter { it.isNotEmpty() }.distinctBy { it.lowercase() }
        .take(MAX_QUERY_TERMS)

/**
 * [this] without what no document's text can match and an index may choke on: control characters
 * (NUL among them) become spaces, and half of a surrogate pair — which cutting at a length can
 * leave — is dropped.
 */
private fun String.searchable(): String = buildString(length) {
    var i = 0
    while (i < this@searchable.length) {
        val c = this@searchable[i]
        when {
            c.isHighSurrogate() && i + 1 < this@searchable.length && this@searchable[i + 1].isLowSurrogate() -> {
                append(c).append(this@searchable[i + 1])
                i++
            }
            c.isSurrogate() -> Unit
            c.isISOControl() -> append(' ')
            else -> append(c)
        }
        i++
    }
}

private val WHITESPACE = Regex("\\s+")

/**
 * The part of [text] around the first place any of [terms] occurs, at most [maxChars] long,
 * with runs of whitespace collapsed and `…` where it was cut.
 *
 * ⚠ When no term is found by a plain case-insensitive search (an index may match what this cannot
 * see) the snippet is the start of the text: never empty for a document that matched.
 */
fun snippetAround(text: String, terms: List<String>, maxChars: Int): String {
    val at = terms.map { text.indexOf(it, ignoreCase = true) }.filter { it >= 0 }.minOrNull() ?: 0
    return snippetWindow(text, at, maxChars)
}

/** [maxChars] of [text] placed so that [at] sits about a quarter of the way in. */
internal fun snippetWindow(text: String, at: Int, maxChars: Int): String {
    if (maxChars <= 0 || text.isEmpty()) return ""
    // ⚠ Twice the room before collapsing: whitespace runs only ever shrink it.
    var start = (at - maxChars / 4).coerceAtLeast(0)
    var end = (start + maxChars * 2).coerceAtMost(text.length)
    // ⚠ Never half a surrogate pair at either edge.
    if (start > 0 && start < text.length && text[start].isLowSurrogate()) start++
    if (end < text.length && end > start && text[end - 1].isHighSurrogate()) end--
    val collapsed = text.substring(start, end).replace(WHITESPACE, " ").trim()
    val head = if (start > 0) "…" else ""
    val room = maxChars - head.length
    if (room <= 0) return head.take(maxChars)
    val cutShort = collapsed.length > room || end < text.length
    if (!cutShort) return head + collapsed
    var body = collapsed.take((room - 1).coerceAtLeast(0))
    if (body.isNotEmpty() && body.last().isHighSurrogate()) body = body.dropLast(1)
    return head + body.trimEnd() + "…"
}
