package org.tenshu.core.common.util

/**
 * The whole-file plaintext integrity anchor shared by the file-content emit,
 * read, and upload paths. Lifted to `:core-common` (from the former
 * `:sync-service-proxy` `FileContentChunking` internals) so there is a **single
 * source of truth**: `UploadFileImplementation` stamps `File.contentHash` with
 * exactly the value the emitter puts in the manifest and the reader re-folds to
 * gate integrity — a duplicated construction would silently drift and no file
 * would ever verify (content-addressing Phase 1, `file-content-addressing.md`
 * §8.4 "one shared hash pass").
 *
 * The construction is an order-sensitive hash-chain, `O(1)` memory on every
 * plane: `H = sha256(H || sha256(chunk))` from `H_0 = 32` zero bytes, folded one
 * chunk at a time. A true incremental SHA-256 over 64-byte blocks would need a
 * platform primitive not exposed in commonMain; this chain is collision-
 * resistant and catches chunk reorder / truncation at the whole-file level.
 */
class IncrementalSha256 {
    private var running: ByteArray = ByteArray(32) // H_0 = 32 zero bytes

    fun update(chunk: ByteArray) {
        val chunkDigest = sha256(chunk)
        running = sha256(running + chunkDigest)
    }

    fun digest(): ByteArray = running
}

/**
 * The fixed plaintext chunk size (2 MiB) the emitter cuts content at, and the
 * stride the streaming read path maps `offset → chunkIndex` with. The whole-file
 * hash-chain ([IncrementalSha256]) is order- *and boundary*-sensitive, so any
 * value computing the same hash MUST fold at this exact boundary — which is why
 * [wholeFileHashOf] takes it as the single shared constant.
 */
const val FileContentChunkSizeBytes: Int = 2 * 1024 * 1024

/**
 * The largest file an upload takes: 4,032 chunks, a little under 8 GiB.
 *
 * ⚠⚠ Not a limit of the upload, which holds no file. It is what the relay can be told about: a
 * file's chunks and its manifests are declared together, 4,096 references at most, and content
 * that was never declared can never be freed again, so a larger file would use its owner's
 * quota for good. ⚠ Manifests, plural: a file shared into a realm carries one more for every
 * key that realm has had, so 64 references are left for them.
 * `LargestUploadMatchesTheDeclarationCapTest` holds the numbers together.
 */
const val LargestUploadBytes: Long = 4_032L * FileContentChunkSizeBytes

/** The largest file that can be read as one array. */
const val LargestArrayBytes: Long = Int.MAX_VALUE - 16L

/** Lower-case hex of a byte array (hash / ciphertext-ref rendering). */
fun ByteArray.toHexLower(): String {
    val sb = StringBuilder(size * 2)
    for (b in this) {
        val v = b.toInt() and 0xFF
        sb.append("0123456789abcdef"[v ushr 4])
        sb.append("0123456789abcdef"[v and 0x0F])
    }
    return sb.toString()
}

/**
 * Compute the whole-file hash-chain of [data] in memory, folding at
 * [FileContentChunkSizeBytes] boundaries so the result is **byte-identical** to
 * the emitter's streaming fold over the same bytes (and to the reader's re-fold
 * over the decrypted chunks). An empty file folds a single empty chunk, matching
 * the emitter's `chunkCount >= 1` rule for a 0-byte file.
 *
 * `UploadFileImplementation` uses this on the just-uploaded in-memory bytes to
 * stamp `File.contentHash` once, before the entity is saved — the manifest then
 * reuses that value rather than re-hashing (one hash pass).
 */
fun wholeFileHashOf(data: ByteArray, chunkSize: Int = FileContentChunkSizeBytes): String {
    val hasher = IncrementalSha256()
    if (data.isEmpty()) {
        hasher.update(ByteArray(0))
    } else {
        var offset = 0
        while (offset < data.size) {
            val end = minOf(data.size, offset + chunkSize)
            hasher.update(data.copyOfRange(offset, end))
            offset = end
        }
    }
    return hasher.digest().toHexLower()
}

/**
 * [wholeFileHashOf] for bytes read by position: [size] bytes, asked for [chunkSize] at a time
 * through [readRange], never more than one chunk in memory. `null` when [readRange] answers
 * `null` or with a different length than asked: the bytes are not all there, and a hash over
 * what was returned would be folded at the wrong boundary and match nothing.
 */
inline fun wholeFileHashOfRanges(
    size: Long,
    chunkSize: Int = FileContentChunkSizeBytes,
    readRange: (offset: Long, length: Int) -> ByteArray?,
): String? {
    require(chunkSize > 0) { "chunkSize must be positive, was $chunkSize" }
    val hasher = IncrementalSha256()
    if (size == 0L) {
        hasher.update(ByteArray(0))
    } else {
        var offset = 0L
        while (offset < size) {
            val length = minOf(chunkSize.toLong(), size - offset).toInt()
            val chunk = readRange(offset, length) ?: return null
            if (chunk.size != length) return null
            hasher.update(chunk)
            offset += length
        }
    }
    return hasher.digest().toHexLower()
}

/**
 * [wholeFileHashOf] for bytes that arrive as a stream. [readChunk] fills [into] from the current
 * position and returns how many bytes it wrote, or `-1` at the end: the `InputStream.read` shape
 * without a JVM type.
 *
 * ⚠⚠ A short read is **not** the end. A real stream, notably one over an Android content
 * provider, returns fewer bytes than asked while more remain, so folding whatever one read
 * returned would cut the chain at the wrong boundary and give a hash that matches nothing. Bytes
 * are gathered into a full chunk before folding, and only the last chunk is short.
 *
 * ⚠ An empty stream folds a **single empty chunk**, as [wholeFileHashOf] does for a 0-byte file.
 */
inline fun wholeFileHashOfStream(
    chunkSize: Int = FileContentChunkSizeBytes,
    readChunk: (into: ByteArray) -> Int,
): String {
    require(chunkSize > 0) { "chunkSize must be positive, was $chunkSize" }
    val hash = IncrementalSha256()
    val chunk = ByteArray(chunkSize)
    // ⚠ The read stride, not the chunk size: it bounds this buffer, the fold boundary is `chunk`'s.
    val scratch = ByteArray(minOf(chunkSize, 64 * 1024))
    var filled = 0
    var folded = false

    while (true) {
        val read = readChunk(scratch)
        if (read <= 0) break
        var consumed = 0
        while (consumed < read) {
            val n = minOf(chunk.size - filled, read - consumed)
            scratch.copyInto(chunk, destinationOffset = filled, startIndex = consumed, endIndex = consumed + n)
            filled += n
            consumed += n
            if (filled == chunk.size) {
                hash.update(chunk.copyOf())
                folded = true
                filled = 0
            }
        }
    }

    if (filled > 0) {
        hash.update(chunk.copyOf(filled))
        folded = true
    }
    if (!folded) hash.update(ByteArray(0))
    return hash.digest().toHexLower()
}
