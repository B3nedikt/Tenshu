package org.tenshu.file.impl

import org.tenshu.core.common.proxy.IncomingFiles

import org.tenshu.core.common.util.wholeFileHashOfRanges

/**
 * The bytes of a file being uploaded, as something [UploadFileImplementation.uploadFile] reads by
 * range (`file-streaming-upload.md` D1), so that an upload need not hold the file to learn its
 * size, hash it, or compare it with the stored copy.
 *
 * Bytes in hand are an [InMemoryUploadSource]; any other source is streamed, written and hashed
 * in one pass without ever being whole in memory.
 */
internal interface UploadSource {
    /** The file's length in bytes. */
    val size: Long

    /**
     * [length] bytes starting at [offset]. Exactly [length], which the caller keeps within
     * [size]: a source that cannot deliver them throws, since a short answer would be hashed and
     * compared as if it were the file.
     */
    fun readRange(offset: Long, length: Int): ByteArray

    /** Whether the bytes from [offset] equal [other], all of it. */
    fun rangeEquals(offset: Long, other: ByteArray): Boolean = readRange(offset, other.size).contentEquals(other)
}

/** A file the caller already holds: what `UploadFile(data)` and every caller with an array uses. */
internal class InMemoryUploadSource(val bytes: ByteArray) : UploadSource {
    override val size: Long get() = bytes.size.toLong()

    override fun readRange(offset: Long, length: Int): ByteArray {
        require(offset >= 0 && length >= 0 && offset + length <= bytes.size) {
            "range $offset+$length is outside a source of ${bytes.size} bytes"
        }
        return bytes.copyOfRange(offset.toInt(), offset.toInt() + length)
    }

    /** In place: an unchanged overwrite of a large file compares without a second copy of it. */
    override fun rangeEquals(offset: Long, other: ByteArray): Boolean {
        if (offset < 0 || offset + other.size > bytes.size) return false
        val start = offset.toInt()
        for (i in other.indices) if (bytes[start + i] != other[i]) return false
        return true
    }
}

/**
 * A file its writer has already put into the store's [incoming] area under [name], and hashed on
 * the way ([contentHash], the whole-file hash of exactly those bytes). The upload takes the file
 * itself instead of writing a copy, and from then on it is the upload's: stored under the
 * destination's name, or removed however else the upload ends.
 *
 * ⚠⚠ [contentHash] is taken on trust. It becomes `File.ContentHash`, which every later "is this
 * the same file?" compares, so only code that wrote the file and folded the hash over what it
 * wrote may make one of these.
 */
internal class StagedUploadSource(
    val incoming: IncomingFiles,
    val name: String,
    val contentHash: String,
) : UploadSource {
    override val size: Long = checkNotNull(incoming.size(name)) { "no staged file '$name' to upload" }

    override fun readRange(offset: Long, length: Int): ByteArray {
        val bytes = checkNotNull(incoming.readRange(name, offset, length)) { "the staged file '$name' is gone" }
        check(bytes.size == length) { "range $offset+$length is outside the staged file '$name'" }
        return bytes
    }
}

/** The hash `File.ContentHash` carries for this source: `wholeFileHashOf` over the same bytes. */
internal fun UploadSource.wholeFileHash(): String =
    if (this is StagedUploadSource) contentHash else checkNotNull(wholeFileHashOfRanges(size) { offset, length -> readRange(offset, length) }) {
        "an upload source answered a range with fewer bytes than asked"
    }

/**
 * A source of [size] bytes read through a positional read that may come back short, as a file descriptor's
 * does: [read] puts up to `length` bytes from `offset` into `into` at `at` and answers how many, zero or
 * less where the file has ended.
 *
 * ⚠ [size] is stated once. A file that shrinks under the upload fails its next read.
 */
internal class RangedUploadSource(
    override val size: Long,
    private val read: (offset: Long, into: ByteArray, at: Int, length: Int) -> Int,
) : UploadSource {
    override fun readRange(offset: Long, length: Int): ByteArray {
        require(offset >= 0 && length >= 0 && offset + length <= size) {
            "range $offset+$length is outside a source of $size bytes"
        }
        val out = ByteArray(length)
        var done = 0
        while (done < length) {
            val got = read(offset + done, out, done, length - done)
            check(got > 0) { "the source ended at byte ${offset + done} of $size" }
            done += got
        }
        return out
    }
}
