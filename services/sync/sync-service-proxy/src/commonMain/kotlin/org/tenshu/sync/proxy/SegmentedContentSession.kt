package org.tenshu.sync.proxy

/**
 * A byte range stream over content stored as segments (`file-large-file-segments.md` §4): each
 * read goes to the segment its offset falls in, which is an ordinary stream over that segment's own
 * content object, opened when first read.
 *
 * ⚠ At most [maxOpenSegments] segment streams are held, least recently read closed first: each
 * keeps decrypted chunks, and a reader that seeks across a file of many segments would otherwise
 * hold them all.
 *
 * ⚠⚠ **A segment read in order is held to the hash the index states for it; the file as a whole is
 * not held to its own.** Every chunk is authenticated as it decrypts, and every segment is bound
 * to the index by its id, length and hash before it opens. No verified copy is kept.
 */
internal class SegmentedContentSession(
    override val totalSize: Long,
    private val segmentBytes: Long,
    private val segmentCount: Int,
    /** Access to this file's shared realm ended. */
    private val hasEnded: () -> Boolean = { false },
    private val maxOpenSegments: Int = 2,
    /** The stream over segment `index`, `null` when it cannot be opened now. */
    private val openSegment: suspend (index: Int) -> ContentRangeSession?,
) : ContentRangeSession {
    private val open = LinkedHashMap<Int, ContentRangeSession>()

    /** Segment streams held now (test seam). */
    val openSegmentCount: Int get() = open.size

    private suspend fun segment(index: Int): ContentRangeSession? {
        open.remove(index)?.let { held ->
            open[index] = held
            return held
        }
        val opened = openSegment(index) ?: return null
        open[index] = opened
        while (open.size > maxOpenSegments) {
            open.remove(open.keys.iterator().next())?.close()
        }
        return opened
    }

    override suspend fun readRange(offset: Long, length: Int): ByteArray? {
        if (offset < 0L || length < 0) return null
        if (hasEnded()) {
            close()
            return null
        }
        if (length == 0 || offset >= totalSize) return ByteArray(0)

        val end = minOf(offset + length, totalSize)
        val out = ByteArray((end - offset).toInt())
        var written = 0
        var pos = offset
        while (pos < end) {
            val index = (pos / segmentBytes).toInt()
            if (index >= segmentCount) return null
            val within = pos - index * segmentBytes
            val want = minOf(end - pos, segmentBytes - within).toInt()
            val part = segment(index)?.readRange(within, want) ?: return null
            // A segment shorter than the index states: never bytes shifted from the next one.
            if (part.size != want) return null
            part.copyInto(out, written)
            written += want
            pos += want
        }
        return out
    }

    override fun close() {
        open.values.forEach { it.close() }
        open.clear()
    }
}
