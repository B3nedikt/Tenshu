package org.tenshu.core.common.util

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The three ways to the whole-file hash agree: over an array ([wholeFileHashOf]), by position
 * ([wholeFileHashOfRanges]) and from a stream ([wholeFileHashOfStream]). ⚠ The chain is
 * boundary-sensitive, so a fold that cuts anywhere but the chunk size yields a hash that matches
 * no stored one, and nothing fails: a duplicate check simply never fires.
 */
class WholeFileHashFoldsTest {

    private val chunk = 64

    /** Around every boundary: empty, one byte, a chunk less one, a chunk, a chunk and one, several. */
    private val sizes = listOf(0, 1, chunk - 1, chunk, chunk + 1, 3 * chunk, 3 * chunk + 7)

    private fun bytes(size: Int) = ByteArray(size) { (it * 31 + 7).toByte() }

    @Test
    fun byPosition_equalsTheArrayFold() {
        for (size in sizes) {
            val data = bytes(size)
            val asked = mutableListOf<Int>()
            val hash = wholeFileHashOfRanges(size.toLong(), chunk) { offset, length ->
                asked += length
                data.copyOfRange(offset.toInt(), offset.toInt() + length)
            }
            assertEquals(wholeFileHashOf(data, chunk), hash, "size $size")
            assertEquals(true, asked.all { it <= chunk }, "never more than a chunk at once: $asked")
        }
    }

    @Test
    fun byPosition_aMissingOrShortRange_isNoHash() {
        val data = bytes(3 * chunk)
        assertNull(wholeFileHashOfRanges(data.size.toLong(), chunk) { offset, _ -> if (offset == 0L) null else ByteArray(chunk) })
        assertNull(
            wholeFileHashOfRanges(data.size.toLong(), chunk) { offset, length ->
                data.copyOfRange(offset.toInt(), offset.toInt() + length - if (offset > 0) 1 else 0)
            },
            "a short range is not folded as if it were the chunk",
        )
    }

    @Test
    fun fromAStream_equalsTheArrayFold_howeverTheReadsAreCut() {
        for (size in sizes) {
            val data = bytes(size)
            for (stride in listOf(1, 5, chunk - 1, chunk, chunk + 3, 1000)) {
                var at = 0
                val hash = wholeFileHashOfStream(chunk) { into ->
                    if (at >= data.size) {
                        -1
                    } else {
                        // ⚠ Fewer bytes than there is room for, as a content provider does.
                        val n = minOf(stride, into.size, data.size - at)
                        data.copyInto(into, 0, at, at + n)
                        at += n
                        n
                    }
                }
                assertEquals(wholeFileHashOf(data, chunk), hash, "size $size, reads of $stride")
            }
        }
    }

    @Test
    fun theDefaultChunk_isTheEmitters() {
        val data = bytes(FileContentChunkSizeBytes + 5)
        var at = 0
        assertEquals(
            wholeFileHashOf(data),
            wholeFileHashOfStream { into ->
                val n = minOf(into.size, data.size - at)
                if (n <= 0) -1 else n.also { data.copyInto(into, 0, at, at + n); at += n }
            },
        )
        assertEquals(wholeFileHashOf(data), wholeFileHashOfRanges(data.size.toLong()) { o, l -> data.copyOfRange(o.toInt(), o.toInt() + l) })
    }
}
