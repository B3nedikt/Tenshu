package app.tenshu.control.bridge

import org.tenshu.core.common.content.LargestSegmentedContentBytes
import org.tenshu.core.common.util.LargestArrayBytes
import org.tenshu.core.common.util.wholeFileHashOf
import org.tenshu.core.common.util.wholeFileHashOfRanges
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import kotlin.io.path.listDirectoryEntries
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The Explorer folder's upload copy and its not-yet-synced serving (`file-streaming-upload.md` §6m): a file larger than
 * an array is copied, hashed and served by position, never as one array. The sizes past 2 GiB and 4 GiB are generated,
 * not allocated: the bytes at any offset are a function of it.
 */
class ExplorerUploadStagingTest {

    private val dir = Files.createTempDirectory("explorer-staging")
    private val staging = ExplorerUploadStaging(dir)

    @AfterTest
    fun cleanUp() {
        dir.toFile().deleteRecursively()
    }

    @Test
    fun aStagedCopy_holdsTheBytes_andTheirWholeFileHash_however_shortTheReads() {
        val bytes = Random(7).nextBytes(5 * 1024 * 1024 + 123)
        var at = 0
        // Short and uneven reads, as a real handle may give: the fold must not cut at them.
        val staged = staging.stage { into ->
            if (at == bytes.size) return@stage -1
            val n = minOf(into.size, bytes.size - at, 1 + at % 7_919)
            bytes.copyInto(into, 0, at, at + n)
            at += n
            n
        }

        assertEquals(bytes.size.toLong(), staged.size)
        assertEquals(wholeFileHashOf(bytes), staged.hash)
        assertContentEquals(bytes, Files.readAllBytes(staged.path))
        staging.discard(staged)
        assertTrue(dir.listDirectoryEntries().isEmpty())
    }

    @Test
    fun anEmptyFile_isStaged_withTheEmptyFilesHash() {
        val staged = staging.stage { -1 }
        assertEquals(0L, staged.size)
        assertEquals(wholeFileHashOf(ByteArray(0)), staged.hash)
    }

    @Test
    fun aCopyThatFails_leavesNothingBehind() {
        var calls = 0
        assertFailsWith<IllegalStateException> {
            staging.stage { into -> if (++calls > 3) error("the handle failed") else into.size }
        }
        assertTrue(dir.listDirectoryEntries().isEmpty(), "a failed copy was left: ${dir.listDirectoryEntries()}")
    }

    @Test
    fun theSweep_removesWhatACrashLeft() {
        Files.write(dir.resolve("left-over"), ByteArray(10))
        staging.sweep()
        assertTrue(dir.listDirectoryEntries().isEmpty())
    }

    /** ⚠ The limit is the desktop's `LargestUpload`, no longer one array (`readAll`). */
    @Test
    fun theLimit_isTheDesktopsLargestUpload_notAnArray() {
        assertEquals(LargestSegmentedContentBytes, ExplorerUploadStaging.MAX_UPLOAD_BYTES)
        assertTrue(ExplorerUploadStaging.MAX_UPLOAD_BYTES > LargestArrayBytes)
        assertTrue(ExplorerUploadStaging.admits(LargestArrayBytes + 1))
        assertTrue(ExplorerUploadStaging.admits(3L shl 30))
        assertTrue(ExplorerUploadStaging.admits(9L shl 30))
        assertTrue(ExplorerUploadStaging.admits(LargestSegmentedContentBytes))
        assertFalse(ExplorerUploadStaging.admits(LargestSegmentedContentBytes + 1))
    }

    /**
     * Past 2 GiB, through the copy's own fold and the store reader the not-yet-synced serving uses: the count is a
     * `Long`, every byte lands at its offset, and the hash is the one the realm keeps for the same bytes.
     */
    @Test
    fun aFileLargerThanAnArray_isCopiedAndHashed_byPosition() {
        val size = (2L shl 30) + 3 * 1024 * 1024 + 17
        val asked = ArrayList<Long>()
        val reader = ExplorerUploadStaging.rangeReader(size) { offset, length ->
            asked += offset
            generated(offset, length)
        }
        val marks = listOf(0L, Int.MAX_VALUE.toLong() - 1, Int.MAX_VALUE.toLong() + 1, (2L shl 30) + 5, size - 1)
        val seen = HashMap<Long, Byte>()
        var written = 0L
        val (count, hash) = ExplorerUploadStaging.copyHashing(reader) { bytes, n ->
            for (mark in marks) if (mark in written until written + n) seen[mark] = bytes[(mark - written).toInt()]
            written += n
        }

        assertEquals(size, count)
        assertEquals(size, written)
        for (mark in marks) assertEquals(byteAt(mark), seen[mark], "byte at $mark")
        // One positional read per 2 MiB block, contiguous, at 64-bit offsets.
        assertEquals((0 until asked.size).map { it.toLong() * 2 * 1024 * 1024 }, asked)
        assertEquals(wholeFileHashOfRanges(size) { offset, length -> generated(offset, length) }, hash)
    }

    @Test
    fun aStoreReadThatComesBackShort_failsTheCopy() {
        val reader = ExplorerUploadStaging.rangeReader(10L * 1024 * 1024) { offset, length ->
            if (offset > 0) ByteArray(length - 1) else ByteArray(length)
        }
        assertFailsWith<IllegalStateException> { staging.stage(reader) }
        assertTrue(dir.listDirectoryEntries().isEmpty())
    }

    @Test
    fun aRangePastFourGib_isDeliveredAtItsOwnOffsets() {
        val size = (5L shl 30) + 11
        val from = (4L shl 30) - 700_000
        val end = (4L shl 30) + 1_500_000
        val delivered = ArrayList<Pair<Long, ByteArray>>()

        ExplorerUploadStaging.deliverRange(GeneratedChannel(size), from, end, 1 shl 20) { offset, bytes -> delivered += offset to bytes }

        assertEquals(from, delivered.first().first)
        var expect = from
        for ((offset, bytes) in delivered) {
            assertEquals(expect, offset)
            assertContentEquals(generated(offset, bytes.size), bytes)
            expect += bytes.size
        }
        assertEquals(end, expect)
    }

    private fun byteAt(offset: Long): Byte = ((offset * 31 + (offset ushr 32) * 7) and 0xFF).toByte()

    private fun generated(offset: Long, length: Int): ByteArray = ByteArray(length) { byteAt(offset + it) }

    /** A read-only channel of [size] generated bytes. */
    private inner class GeneratedChannel(private val size: Long) : SeekableByteChannel {
        private var position = 0L
        override fun read(dst: ByteBuffer): Int {
            if (position >= size) return -1
            val n = minOf(dst.remaining().toLong(), size - position).toInt()
            dst.put(generated(position, n))
            position += n
            return n
        }
        override fun write(src: ByteBuffer): Int = throw UnsupportedOperationException()
        override fun position(): Long = position
        override fun position(newPosition: Long): SeekableByteChannel = apply { position = newPosition }
        override fun size(): Long = size
        override fun truncate(size: Long): SeekableByteChannel = throw UnsupportedOperationException()
        override fun isOpen(): Boolean = true
        override fun close() = Unit
    }
}
