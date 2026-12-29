package org.tenshu.sync.proxy

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.tenshu.core.common.util.IncrementalSha256
import org.tenshu.core.common.util.toHexLower

/**
 * The bounded-memory + seek core of D2b streaming
 * (`docs/proposals/drive-streaming-preview.md` §3.5, S2). A per-open session over one file's
 * [FileChunkDecryptor]: it answers arbitrary **byte ranges** ([readRange]) by decrypting only
 * the chunks a range touches and assembling across chunk boundaries, holding at most
 * [maxCachedChunks] decrypted chunks in memory at once.
 *
 * This is the pull `ReadContentRange` engine (transport-independent — no op/IPC types here): the
 * future `ReadContentRange(handle, offset, length)` op (S2b) resolves its handle to a session and
 * calls [readRange]; the Android proxy-fd / iOS resource-loader / web Service-Worker bindings
 * (S3/S6/S7) all reduce to the same `readRange` call. Random-access reads are first-class — a
 * player's first read of a moov-at-tail MP4 seeks to EOF then back to 0 (§3.4) — because chunks
 * decrypt independently and the LRU is recency-ordered, not forward-only.
 *
 * **Offset arithmetic** uses the fixed [FileContentChunkSizeBytes] stride (§3.4: chunks are fixed
 * 2 MiB except the last, so `chunkIndex = offset / stride`, O(1), no offset table). Per-chunk
 * authenticity (cipherHash + AAD position-binding) is enforced on every decrypt by
 * [FileChunkDecryptor].
 *
 * **The whole-file hash holds for a reader that goes in order.** A seek reads chunk K without
 * 0…K-1, so a player cannot be held to it (§4). A reader that takes every chunk from the first to
 * the last can, and that is the reader producing a durable copy: when [expectedWholeFileHash] is
 * given, the chunks are folded as they first decrypt in order, and a last chunk that contradicts
 * the manifest fails the read and every read after it.
 *
 * ⚠⚠ **One read at a time.** A player keeps more than one request open on a handle (a file's index
 * and its samples), and a read suspends while a chunk is fetched. Two reads inside each other
 * would fold one chunk into the whole-file hash twice, failing a good file at its last chunk, and
 * would change the cache under each other. [reads] is what prevents that.
 */
internal class StreamingContentSession(
    private val decryptor: FileChunkDecryptor,
    /** The file's total plaintext size (from the manifest); reads are clamped to it. */
    override val totalSize: Long,
    private val chunkSizeBytes: Int = FileContentChunkSizeBytes,
    /** Max decrypted chunks held at once — the bounded-memory knob (SQ1). */
    private val maxCachedChunks: Int = 4,
    /** The manifest's whole-file hash, checked once the chunks have been read in order. */
    expectedWholeFileHash: String? = null,
    /** Access to this file's shared realm ended: an open stream stops serving, cached chunks included. */
    private val hasEnded: () -> Boolean = { false },
    /**
     * Keeps a verified copy if this stream is read in order to the end (§3.6). Needs [expectedWholeFileHash]:
     * without the gate nothing is verified, so nothing is kept.
     */
    private val copy: InOrderCopy? = null,
) : ContentRangeSession {
    private val inOrderGate = expectedWholeFileHash?.let {
        InOrderWholeFileGate(it, decryptor.chunkCount, totalSize)
    }

    /** Folds [plain] into the gate and hands it to [copy]; `false` when it fails the file. */
    private suspend fun admit(index: Int, plain: ByteArray): Boolean {
        val gate = inOrderGate ?: return true
        return when (gate.admit(index, plain)) {
            Admission.IGNORED -> true
            Admission.FOLDED -> {
                copy?.append(plain)
                true
            }
            Admission.COMPLETED -> {
                copy?.append(plain)
                copy?.complete()
                true
            }
            Admission.FAILED -> {
                copy?.abandon()
                false
            }
        }
    }

    /**
     * An empty file is one empty chunk that no reader ever asks for: a read of zero bytes, or at the end, never reaches
     * it. Taking it here lets its copy be kept like any other (§3.6). A no-op for a file with bytes.
     */
    suspend fun takeEmptyFile() {
        if (totalSize == 0L && copy != null) reads.withLock { chunk(0) }
    }

    private val reads = Mutex()

    override fun close() {
        copy?.abandon()
    }

    /** Recency-ordered decrypted-chunk cache (insertion order = LRU; reinsert-on-hit refreshes). */
    private val cache = LinkedHashMap<Int, ByteArray>()

    /** Number of decrypted chunks currently retained — bounded by [maxCachedChunks] (test seam). */
    val cachedChunkCount: Int get() = cache.size

    /** Decrypt chunk [index] via the LRU, or `null` on a per-chunk gate fail (tamper / missing). */
    private suspend fun chunk(index: Int): ByteArray? {
        if (inOrderGate?.hasFailed == true) return null
        cache.remove(index)?.let { hit ->
            // ⚠ A hit counts too: a reader that peeked at this chunk would otherwise never reach the check.
            if (!admit(index, hit)) {
                cache.clear()
                return null
            }
            cache[index] = hit // move to most-recent
            return hit
        }
        val plain = decryptor.decryptChunk(index) ?: return null
        if (!admit(index, plain)) {
            cache.clear()
            return null
        }
        cache[index] = plain
        while (cache.size > maxCachedChunks) {
            cache.remove(cache.keys.iterator().next()) // evict least-recent (front)
        }
        return plain
    }

    /**
     * Read up to [length] plaintext bytes starting at [offset], assembling across chunk
     * boundaries. The result is clamped to [totalSize]: a read at/after EOF returns an empty
     * array, and a read overlapping EOF returns only the bytes that exist. Returns `null` if any
     * chunk covering the range fails its per-chunk gate (tamper / missing blob) — the caller
     * surfaces that as a read error, never partial/forged bytes.
     */
    override suspend fun readRange(offset: Long, length: Int): ByteArray? = reads.withLock {
        readRangeLocked(offset, length)
    }

    private suspend fun readRangeLocked(offset: Long, length: Int): ByteArray? {
        if (offset < 0L || length < 0) return null
        if (hasEnded()) {
            cache.clear()
            copy?.abandon()
            return null
        }
        if (length == 0 || offset >= totalSize) return ByteArray(0)

        val end = minOf(offset + length, totalSize)
        val out = ByteArray((end - offset).toInt())
        var written = 0
        var pos = offset
        while (pos < end) {
            val index = (pos / chunkSizeBytes).toInt()
            val chunkStart = index.toLong() * chunkSizeBytes
            val plain = chunk(index) ?: return null
            if (hasEnded()) {
                cache.clear()
                return null
            }

            val intra = (pos - chunkStart).toInt()
            if (intra >= plain.size) break // manifest/totalSize disagreement — stop cleanly
            val n = minOf(plain.size - intra, (end - pos).toInt())
            plain.copyInto(out, written, intra, intra + n)
            written += n
            pos += n
        }
        // Exact fit in the common case; trim if a short final chunk ended the range early.
        return if (written == out.size) out else out.copyOf(written)
    }
}

/**
 * Folds chunks into the whole-file hash while they arrive as 0, 1, 2, … A chunk out of that order
 * is ignored, so a reader that seeks never reaches the comparison and is never failed by it.
 */
private class InOrderWholeFileGate(
    private val expectedHash: String,
    private val chunkCount: Int,
    private val totalSize: Long,
) {
    private val hasher = IncrementalSha256()
    private var nextIndex = 0
    private var foldedBytes = 0L

    var hasFailed = false
        private set

    /** Takes chunk [index]. */
    fun admit(index: Int, plain: ByteArray): Admission {
        if (index != nextIndex) return Admission.IGNORED
        hasher.update(plain)
        foldedBytes += plain.size
        nextIndex++
        if (nextIndex < chunkCount) return Admission.FOLDED
        hasFailed = foldedBytes != totalSize || hasher.digest().toHexLower() != expectedHash
        return if (hasFailed) Admission.FAILED else Admission.COMPLETED
    }
}

/** What [InOrderWholeFileGate.admit] did with a chunk. */
private enum class Admission {
    /** Out of order: not part of the check. */
    IGNORED,

    /** The next chunk in order, and not the last. */
    FOLDED,

    /** The last chunk, and the whole file matched the manifest. */
    COMPLETED,

    /** The last chunk, and the file is not the one the manifest describes. */
    FAILED,
}

/**
 * Per-session map of open [StreamingContentSession]s keyed by an opaque string handle — the
 * shared state the three pull ops (`OpenContentStream` → handle, `ReadContentRange(handle, …)`,
 * `CloseContentStream(handle)`, S2b) operate on across IPC calls. Mirrors the lifecycle shape of
 * `StreamRegistry` (one instance per session, [clear]ed on teardown) without the push-channel
 * machinery the v1.1 design dropped (§3.5).
 *
 * Single-threaded by the proxy's per-session dispatch (same assumption as `StreamRegistry`); the
 * handle counter is a plain monotone `Long` (no `Math.random`/clock — unavailable + would break
 * resume).
 */
internal class StreamingContentRegistry {
    private val sessions = LinkedHashMap<String, ContentRangeSession>()
    private var nextId = 0L

    /** Register [session] and return its fresh handle. */
    fun open(session: ContentRangeSession): String {
        val handle = "content-stream-${nextId++}"
        sessions[handle] = session
        return handle
    }

    fun get(handle: String): ContentRangeSession? = sessions[handle]

    /** Close [handle]; returns true iff it was open (idempotent otherwise). */
    fun close(handle: String): Boolean {
        val session = sessions.remove(handle) ?: return false
        session.close()
        return true
    }

    /** Drop all sessions — called on session teardown. */
    fun clear() {
        val open = sessions.values.toList()
        sessions.clear()
        open.forEach { it.close() }
    }

    /** Open-session count (test seam / observability). */
    val activeCount: Int get() = sessions.size
}
