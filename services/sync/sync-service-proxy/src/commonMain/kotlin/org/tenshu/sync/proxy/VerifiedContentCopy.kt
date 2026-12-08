package org.tenshu.sync.proxy

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.util.FileContentChunkSizeBytes
import org.tenshu.core.common.util.IncrementalSha256
import org.tenshu.core.common.util.sha256
import org.tenshu.core.common.util.toHexLower

/**
 * One open byte range stream, whatever serves it: the relay ([StreamingContentSession]) or a verified copy on
 * this device ([LocalContentSession]). The pull ops (`OpenContentStream` → `ReadContentRange` →
 * `CloseContentStream`) see only this.
 */
internal interface ContentRangeSession {
    val totalSize: Long

    /** Up to [length] bytes from [offset], clamped to [totalSize]; `null` on any failure, never partial bytes. */
    suspend fun readRange(offset: Long, length: Int): ByteArray?

    /** The reader is done. Idempotent. */
    fun close() = Unit
}

/**
 * What a verified-copy record says (`drive-streaming-preview.md` §3.6): the bytes beside it are all of [contentId],
 * [size] bytes long, with whole-file hash [wholeFileHash], and chunk `i` (of [FileContentChunkSizeBytes]) hashes to
 * [chunkDigests]`[i]`.
 *
 * ⚠⚠ The chunk digests are what let a seeking reader be checked: every chunk a read touches is hashed against its
 * digest before a byte is served, as the relay path authenticates every chunk it decrypts. They are bound to the
 * manifest by [isConsistent]: folded, they must give [wholeFileHash], so a record cannot vouch for other chunks.
 */
internal data class VerifiedCopyRecord(
    val contentId: String,
    val size: Long,
    val wholeFileHash: String,
    val chunkDigests: List<String>,
) {
    fun encode(): ByteArray =
        (listOf(FORMAT, contentId, size.toString(), wholeFileHash) + chunkDigests).joinToString("\n").encodeToByteArray()

    /** The digests fold to [wholeFileHash] and there is one per chunk of [size]. */
    fun isConsistent(): Boolean {
        if (chunkDigests.size != chunkCountFor(size)) return false
        var running = ByteArray(32)
        for (digest in chunkDigests) running = sha256(running + (digest.hexToBytesOrNull() ?: return false))
        return running.toHexLower() == wholeFileHash
    }

    companion object {
        private const val FORMAT = "tenshu-verified-copy/v2"

        /** `null` for anything that is not exactly a record of this format. */
        fun decode(bytes: ByteArray?): VerifiedCopyRecord? {
            val lines = bytes?.decodeToString()?.split('\n') ?: return null
            if (lines.size < 5 || lines[0] != FORMAT) return null
            val size = lines[2].toLongOrNull()?.takeIf { it >= 0L } ?: return null
            if (lines[1].isEmpty() || lines[3].isEmpty()) return null
            return VerifiedCopyRecord(lines[1], size, lines[3], lines.drop(4))
        }

        /** An empty file is one empty chunk, as the emitter cuts it. */
        fun chunkCountFor(size: Long): Int =
            if (size == 0L) 1 else ((size + FileContentChunkSizeBytes - 1) / FileContentChunkSizeBytes).toInt()
    }
}

private fun String.hexToBytesOrNull(): ByteArray? {
    if (length != 64) return null
    return ByteArray(32) { i ->
        val hi = this[2 * i].digitToIntOrNull(16) ?: return null
        val lo = this[2 * i + 1].digitToIntOrNull(16) ?: return null
        ((hi shl 4) or lo).toByte()
    }
}

/** The digest a [VerifiedCopyRecord] keeps for one chunk: the same per-chunk hash [IncrementalSha256] folds. */
internal fun chunkDigest(plain: ByteArray): String = sha256(plain).toHexLower()

/**
 * Where one content's verified copy lives: its bytes at [path], its record at [recordPath]. [isCurrent] asks the row
 * again whether it still names [contentId]; a stream that opened before an owner's edit must not promote over the
 * edit's copy.
 */
internal data class VerifiedCopyTarget(
    val path: String,
    val recordPath: String,
    val contentId: String,
    val isCurrent: () -> Boolean = { true },
)

/**
 * Writes and reads verified copies. ⚠⚠ Every change of a copy's bytes or record goes through [lock], so the
 * record never names content other than the bytes it sits beside: a stream promoting content A and an apply
 * promoting content B for the same path would otherwise interleave as *move A, move B, record A*.
 */
internal object VerifiedCopies {
    private val lock = Mutex()

    /** Paths with an in-order copy being written. One writer per path; a second reader streams without a copy. */
    private val writing = MutableStateFlow<Set<String>>(emptySet())

    /** The record for [target] if its bytes are present, the right size, and of the content the row names now. */
    fun recordFor(fileDatabase: FileDatabase, target: VerifiedCopyTarget): VerifiedCopyRecord? {
        val record = VerifiedCopyRecord.decode(fileDatabase.readBytes(target.recordPath)?.get()) ?: return null
        if (record.contentId != target.contentId) return null
        if (!record.isConsistent()) return null
        if (fileDatabase.fileSize(target.path) != record.size) return null
        return record
    }

    /**
     * A copy failed its whole-file hash: drop the record, so the next open streams from the relay and keeps a new one.
     * ⚠ A record a concurrent promote just wrote goes too, which costs only a download.
     */
    fun discard(fileDatabase: FileDatabase, recordPath: String) {
        fileDatabase.deleteFile(recordPath)
    }

    fun claim(path: String): Boolean {
        var claimed = false
        writing.update { paths ->
            claimed = path !in paths
            if (claimed) paths + path else paths
        }
        return claimed
    }

    fun release(path: String) {
        writing.update { it - path }
    }

    /**
     * Move [partialPath] onto [target] and record it, or leave nothing. [hasEnded] is asked around every step,
     * as `FileContentManifestApplier.apply` does, so a copy finishing as the share ends cannot outlive the cleanup.
     *
     * [record] `null` replaces the bytes and drops any record: they are verified, but not as the row's content.
     */
    suspend fun promote(
        fileDatabase: FileDatabase,
        partialPath: String,
        path: String,
        recordPath: String?,
        record: VerifiedCopyRecord?,
        hasEnded: () -> Boolean,
        /** Asked under the lock: `false` leaves the path as it is and drops the partial. */
        stillCurrent: () -> Boolean = { true },
    ): Boolean = lock.withLock {
        if (!stillCurrent()) {
            fileDatabase.deleteFile(partialPath)
            return@withLock false
        }
        // ⚠⚠ The old record goes before the bytes change.
        recordPath?.let(fileDatabase::deleteFile)
        if (hasEnded()) {
            fileDatabase.deleteFile(partialPath)
            return@withLock false
        }
        fileDatabase.moveFile(partialPath, path)
        if (hasEnded()) {
            fileDatabase.deleteFile(path)
            return@withLock false
        }
        if (recordPath != null && record != null) {
            fileDatabase.writeRawByteArray(recordPath, record.encode())
            // ⚠⚠ After the write: the cleanup either saw this record, or this check sees the cleanup.
            if (hasEnded()) {
                fileDatabase.deleteFile(recordPath)
                fileDatabase.deleteFile(path)
                return@withLock false
            }
        }
        true
    }
}

/**
 * Keeps a verified copy of a stream that is read from the first chunk to the last (`drive-streaming-preview.md`
 * §3.6). The stream's in-order gate hands it each chunk as it folds it into the whole-file hash, and only a file
 * whose hash matched is promoted. A seek, a failure or a close before the end leaves no copy and no partial.
 *
 * ⚠ It never fails the read: a copy that cannot be written is simply not kept.
 */
internal class InOrderCopy(
    private val fileDatabase: FileDatabase,
    private val target: VerifiedCopyTarget,
    private val totalSize: Long,
    private val wholeFileHash: String,
    private val hasEnded: () -> Boolean,
) {
    private val partialPath = target.path + PARTIAL_SUFFIX
    private val digests = ArrayList<String>()
    private var offset = 0L
    private var state = State.UNCLAIMED

    private enum class State { UNCLAIMED, WRITING, DONE }

    /** The next chunk in order arrived, as [plain] bytes. */
    fun append(plain: ByteArray) {
        if (state == State.UNCLAIMED) {
            if (!VerifiedCopies.claim(target.path)) {
                state = State.DONE
                return
            }
            state = State.WRITING
            fileDatabase.deleteFile(partialPath)
            if (!hasRoomFor(totalSize)) return abandon()
        }
        if (state != State.WRITING) return
        try {
            // ⚠⚠ Asked right before and after the write, with no suspension between.
            if (hasEnded()) return abandon()
            fileDatabase.writeBytesRange(partialPath, offset, plain)
            if (hasEnded()) return abandon()
        } catch (_: Throwable) {
            return abandon()
        }
        digests += chunkDigest(plain)
        offset += plain.size
    }

    /** The last chunk folded and the whole-file hash matched. */
    suspend fun complete() {
        if (state != State.WRITING) return
        if (offset != totalSize) return abandon()
        state = State.DONE
        var promoted = false
        try {
            promoted = VerifiedCopies.promote(
                fileDatabase = fileDatabase,
                partialPath = partialPath,
                path = target.path,
                recordPath = target.recordPath,
                record = VerifiedCopyRecord(target.contentId, totalSize, wholeFileHash, digests.toList()),
                hasEnded = hasEnded,
                stillCurrent = target.isCurrent,
            )
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (_: Throwable) {
            // Not kept; the finally below drops the partial.
        } finally {
            // ⚠ Also on a cancellation while waiting for the lock: `state` is already DONE, so nothing else would.
            if (!promoted) fileDatabase.deleteFile(partialPath)
            VerifiedCopies.release(target.path)
        }
    }

    /** The reader failed or stopped early. */
    fun abandon() {
        if (state != State.WRITING) {
            state = State.DONE
            return
        }
        state = State.DONE
        fileDatabase.deleteFile(partialPath)
        VerifiedCopies.release(target.path)
    }

    private fun hasRoomFor(bytes: Long): Boolean {
        val free = fileDatabase.availableSpaceBytes() ?: return true
        return free > bytes + MIN_FREE_BYTES
    }

    private companion object {
        /** Not the applier's `.tenshu-partial`: a resolve and a stream of one file may run at once. */
        const val PARTIAL_SUFFIX = ".tenshu-streamed"

        /** A copy is a cache, so it never takes the last of the disk. */
        const val MIN_FREE_BYTES = 256L * 1024 * 1024
    }
}

/**
 * A stream served from a verified copy on this device, so a file opens with no relay (`drive-streaming-preview.md`
 * §3.6). It holds at most [maxCachedChunks] chunks, as a relay stream does.
 *
 * ⚠⚠ Every chunk a read touches is read whole and hashed against the record's digest before a byte of it is
 * served, whatever the order: a player that seeks is checked exactly as a reader that goes in order, and as the relay
 * path checks every chunk it decrypts. A chunk that fails loses the copy its record ([onCorrupt]), so the next open
 * streams from the relay. ⚠ Reads go by path, so a newer copy promoted while this is open fails its first chunk read
 * against the old digests and ends this stream.
 */
internal class LocalContentSession(
    private val fileDatabase: FileDatabase,
    private val path: String,
    private val record: VerifiedCopyRecord,
    private val hasEnded: () -> Boolean = { false },
    /** A chunk failed its digest: called once, so the next open does not serve this copy again. */
    private val onCorrupt: () -> Unit = {},
    private val chunkSizeBytes: Int = FileContentChunkSizeBytes,
    private val maxCachedChunks: Int = 4,
) : ContentRangeSession {
    override val totalSize: Long get() = record.size

    private val cache = LinkedHashMap<Int, ByteArray>()
    private var failed = false

    private fun chunk(index: Int): ByteArray? {
        cache.remove(index)?.let { hit ->
            cache[index] = hit
            return hit
        }
        val start = index.toLong() * chunkSizeBytes
        val length = minOf(chunkSizeBytes.toLong(), totalSize - start).toInt()
        val bytes = fileDatabase.readBytesRange(path, start, length) ?: return null
        if (bytes.size != length || chunkDigest(bytes) != record.chunkDigests.getOrNull(index)) {
            failed = true
            cache.clear()
            onCorrupt()
            return null
        }
        cache[index] = bytes
        while (cache.size > maxCachedChunks) cache.remove(cache.keys.iterator().next())
        return bytes
    }

    override suspend fun readRange(offset: Long, length: Int): ByteArray? {
        if (offset < 0L || length < 0) return null
        if (hasEnded() || failed) {
            cache.clear()
            return null
        }
        if (length == 0 || offset >= totalSize) return ByteArray(0)
        val end = minOf(offset + length, totalSize)
        val out = ByteArray((end - offset).toInt())
        var pos = offset
        while (pos < end) {
            val index = (pos / chunkSizeBytes).toInt()
            val plain = chunk(index) ?: return null
            val intra = (pos - index.toLong() * chunkSizeBytes).toInt()
            val n = minOf(plain.size - intra, (end - pos).toInt())
            if (n <= 0) return null
            plain.copyInto(out, (pos - offset).toInt(), intra, intra + n)
            pos += n
        }
        // ⚠⚠ Asked after the read too, with no suspension between: the cleanup either saw this stream or ends it.
        if (hasEnded()) {
            cache.clear()
            return null
        }
        return out
    }

    override fun close() {
        cache.clear()
    }
}
