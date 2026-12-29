package org.tenshu.core.common.util

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue

class WholeFileHashingWriterTest {

    private fun patterned(size: Int) = ByteArray(size) { (it * 31 % 251).toByte() }

    private class Written {
        var bytes = ByteArray(0)
        val strides = mutableListOf<Int>()
        fun write(offset: Long, piece: ByteArray) {
            assertEquals(bytes.size.toLong(), offset, "strides arrive in order, each at its offset")
            bytes += piece
            strides += piece.size
        }
    }

    /** ⚠ The pieces a source pushes have nothing to do with the hash's chunks. */
    @Test
    fun piecesOfAnySize_giveTheHashOfTheWholeFile_andTheFileItself() {
        val file = patterned(10_000)
        for (pieceSize in listOf(1, 7, 100, 1024, 4096, 9_999, 10_000, 25_000)) {
            val written = Written()
            val writer = WholeFileHashingWriter(chunkSize = 1024, write = written::write)

            file.asList().chunked(pieceSize).forEach { writer.append(it.toByteArray()) }
            val hash = writer.finish()

            assertEquals(wholeFileHashOf(file, chunkSize = 1024), hash, "pieces of $pieceSize")
            assertTrue(file.contentEquals(written.bytes), "pieces of $pieceSize")
            assertEquals(file.size.toLong(), writer.size)
            assertTrue(written.strides.all { it <= 1024 }, "never more than a chunk in hand")
        }
    }

    @Test
    fun aFileOfExactlyWholeChunks_hasNoEmptyTail() {
        val file = patterned(4096)
        val written = Written()
        val writer = WholeFileHashingWriter(chunkSize = 1024, write = written::write)

        writer.append(file)

        assertEquals(wholeFileHashOf(file, chunkSize = 1024), writer.finish())
        assertEquals(listOf(1024, 1024, 1024, 1024), written.strides)
    }

    @Test
    fun nothingAppended_isAnEmptyFile_thatIsStillWritten() {
        val written = Written()
        val writer = WholeFileHashingWriter(chunkSize = 1024, write = written::write)

        assertEquals(wholeFileHashOf(ByteArray(0)), writer.finish())
        assertEquals(listOf(0), written.strides)
    }

    @Test
    fun theDefaultChunk_isTheFilesOwn() {
        val file = patterned(FileContentChunkSizeBytes + 5)
        val writer = WholeFileHashingWriter { _, _ -> }

        writer.append(file)

        assertEquals(wholeFileHashOf(file), writer.finish())
    }

    @Test
    fun aFinishedFile_takesNoMore() {
        val writer = WholeFileHashingWriter(chunkSize = 16) { _, _ -> }
        writer.finish()

        assertFails { writer.append(byteArrayOf(1)) }
        assertFails { writer.finish() }
    }

    @Test
    fun aWriteThatFails_isTheAppendsFailure() {
        val writer = WholeFileHashingWriter(chunkSize = 4) { _, _ -> error("the disk is full") }

        assertFails { writer.append(patterned(8)) }
    }
}
