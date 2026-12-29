package org.tenshu.core.common.util

/**
 * Writes a file that arrives in pieces of any size, and folds [wholeFileHashOf] over it on the
 * way: for a source that pushes its bytes (a download, a system export) and must not be held
 * whole. [write] receives the file in [chunkSize] strides, each at its offset, so one stride is
 * all that is ever in hand.
 *
 * ⚠ Not for concurrent use: [append] is called by one writer, in order.
 */
class WholeFileHashingWriter(
    private val chunkSize: Int = FileContentChunkSizeBytes,
    private val write: (offset: Long, bytes: ByteArray) -> Unit,
) {
    init {
        require(chunkSize > 0) { "chunkSize must be positive, was $chunkSize" }
    }

    private val hash = IncrementalSha256()
    private val chunk = ByteArray(chunkSize)
    private var filled = 0
    private var folded = false
    private var finished = false

    /** The bytes appended so far. */
    var size: Long = 0L
        private set

    /** Takes the next [bytes] of the file. */
    fun append(bytes: ByteArray) {
        check(!finished) { "the file was already finished" }
        var consumed = 0
        while (consumed < bytes.size) {
            val n = minOf(chunk.size - filled, bytes.size - consumed)
            bytes.copyInto(chunk, destinationOffset = filled, startIndex = consumed, endIndex = consumed + n)
            filled += n
            consumed += n
            size += n
            if (filled == chunk.size) flush()
        }
    }

    /**
     * Writes what is left and answers the hash of everything appended: [wholeFileHashOf] of the
     * same bytes. ⚠ A file nothing was appended to is still written, empty: a 0-byte file is a file.
     */
    fun finish(): String {
        check(!finished) { "the file was already finished" }
        finished = true
        if (filled > 0) flush()
        if (!folded) {
            write(0L, ByteArray(0))
            hash.update(ByteArray(0))
        }
        return hash.digest().toHexLower()
    }

    private fun flush() {
        val stride = chunk.copyOf(filled)
        write(size - filled, stride)
        hash.update(stride)
        folded = true
        filled = 0
    }
}
