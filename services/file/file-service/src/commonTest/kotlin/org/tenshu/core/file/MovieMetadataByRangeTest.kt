package org.tenshu.core.file

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** [readMovieMetadataByRange]: a movie's metadata without the movie (`file-streaming-upload.md` D4). */
class MovieMetadataByRangeTest {

    private val movie = mp4(durationUnits = 9000, timescale = 600, tracks = listOf(3840 to 2160), xyz = "+52.5200+013.4050/")
    private val ftyp = movie.copyOfRange(0, 16)
    private val moov = movie.copyOfRange(16, movie.size)

    /**
     * A file of [parts] laid end to end, where a part given as a size alone is sample data: it
     * reads as zeros, and [sampleBytesRead] counts how much of it was asked for.
     */
    private class Sparse(private val parts: List<Any>) {
        val size: Long = parts.sumOf { if (it is ByteArray) it.size.toLong() else it as Long }
        var bytesRead = 0L
        var sampleBytesRead = 0L

        fun read(offset: Long, length: Int): ByteArray? {
            if (offset < 0 || offset + length > size) return null
            val out = ByteArray(length)
            var start = 0L
            for (part in parts) {
                val partSize = if (part is ByteArray) part.size.toLong() else part as Long
                val from = maxOf(offset, start)
                val to = minOf(offset + length, start + partSize)
                if (from < to) {
                    if (part is ByteArray) {
                        part.copyInto(out, (from - offset).toInt(), (from - start).toInt(), (to - start).toInt())
                    } else {
                        sampleBytesRead += to - from
                    }
                }
                start += partSize
            }
            bytesRead += length
            return out
        }
    }

    /** The 16-byte header of an `mdat` holding [payload] bytes, in the 64-bit form. */
    private fun largeMdatHeader(payload: Long): ByteArray {
        val total = payload + 16
        return byteArrayOf(0, 0, 0, 1) + "mdat".encodeToByteArray() + ByteArray(8) { (total ushr (8 * (7 - it))).toByte() }
    }

    private fun smallMdatHeader(payload: Int): ByteArray {
        val total = payload + 8
        return ByteArray(4) { (total ushr (8 * (3 - it))).toByte() } + "mdat".encodeToByteArray()
    }

    @Test
    fun aMovieWhoseMoovFollowsItsSamples_readsAsTheWholeFileWould() {
        val file = Sparse(listOf(ftyp, smallMdatHeader(50_000_000), 50_000_000L, moov))

        val meta = readMovieMetadataByRange(file.size, file::read)

        assertEquals(readMediaMetadata(movie), meta)
        assertEquals(15_000L, meta?.durationMs)
        assertTrue(file.bytesRead < 4096, "the headers and the moov, nothing else: ${file.bytesRead}")
        assertTrue(file.sampleBytesRead <= 8, "a box header is read 16 bytes at a time: ${file.sampleBytesRead}")
    }

    /** ⚠ The whole-file reader gives up on a box this large; a phone's long 4K video is one. */
    @Test
    fun samplesPastFourGigabytes_areSteppedOver() {
        val file = Sparse(listOf(ftyp, largeMdatHeader(6L * 1024 * 1024 * 1024), 6L * 1024 * 1024 * 1024, moov))

        assertEquals(readMediaMetadata(movie), readMovieMetadataByRange(file.size, file::read))
    }

    @Test
    fun aMoovBeforeTheSamples_isFoundWithoutLookingFurther() {
        val file = Sparse(listOf(ftyp, moov, smallMdatHeader(1_000_000), 1_000_000L))

        assertEquals(readMediaMetadata(movie), readMovieMetadataByRange(file.size, file::read))
    }

    /** ⚠ The whole-file reader prefers a top-level `meta` to the movie's own, wherever it sits. */
    @Test
    fun aMovieThatAlsoCarriesAStillsMetadata_isNotReadByRange_evenWhenItFollowsTheMoov() {
        val meta = byteArrayOf(0, 0, 0, 12) + "meta".encodeToByteArray() + ByteArray(4)
        val file = Sparse(listOf(ftyp, moov, meta, smallMdatHeader(1000), 1000L))

        assertNull(readMovieMetadataByRange(file.size, file::read))
    }

    @Test
    fun aStill_isNotReadByRange() {
        val heic = heic(tiff = tiffBlock(make = "Apple"), ispe = listOf(4032 to 3024))

        assertNull(readMovieMetadataByRange(heic.size.toLong()) { offset, length -> heic.copyOfRange(offset.toInt(), offset.toInt() + length) })
    }

    @Test
    fun whatIsNoMovie_isNull_andNeverAThrow() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + ByteArray(64)
        assertNull(readMovieMetadataByRange(jpeg.size.toLong()) { o, l -> jpeg.copyOfRange(o.toInt(), o.toInt() + l) })
        assertNull(readMovieMetadataByRange(0) { _, _ -> ByteArray(0) })
        assertNull(readMovieMetadataByRange(movie.size.toLong()) { _, _ -> null }, "a range that cannot be read")
        assertNull(readMovieMetadataByRange(movie.size.toLong()) { _, _ -> error("the disk went away") })
        // No moov at all.
        val file = Sparse(listOf(ftyp, smallMdatHeader(1000), 1000L))
        assertNull(readMovieMetadataByRange(file.size, file::read))
        // A box that claims more than the file holds.
        val cut = Sparse(listOf(ftyp, smallMdatHeader(1000), 500L))
        assertNull(readMovieMetadataByRange(cut.size, cut::read))
    }

    @Test
    fun aMoovOverTheBound_isNotHeld() {
        val header = ByteArray(4) { (0x7000_0000 ushr (8 * (3 - it))).toByte() } + "moov".encodeToByteArray()
        val file = Sparse(listOf(ftyp, header, 0x7000_0000L - 8))

        assertNull(readMovieMetadataByRange(file.size, file::read))
    }
}
