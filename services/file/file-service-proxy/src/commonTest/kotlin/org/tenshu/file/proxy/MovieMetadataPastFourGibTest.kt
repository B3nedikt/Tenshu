package org.tenshu.file.proxy

import org.tenshu.core.file.readMovieMetadataByRange
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * A movie whose samples run past 4 GiB declares its `mdat` with a 64-bit size, and its `moov`
 * sits after it. The reader by range follows that size, so such a file still says how long it is.
 */
class MovieMetadataPastFourGibTest {

    private fun be32(value: Long) = ByteArray(4) { (value ushr (8 * (3 - it))).toByte() }
    private fun be64(value: Long) = ByteArray(8) { (value ushr (8 * (7 - it))).toByte() }

    @Test
    fun aMoovBehindSamplesPastFourGib_isFound() {
        val samples = 5L * 1024 * 1024 * 1024
        val ftyp = be32(16) + "ftypisom".encodeToByteArray() + be32(0)
        val mdatHeader = be32(1) + "mdat".encodeToByteArray() + be64(16 + samples)
        val mvhd = be32(0) + be32(0) + be32(0) + be32(600) + be32(9000) + ByteArray(80)
        val moov = be32(8L + 8 + mvhd.size) + "moov".encodeToByteArray() +
            be32(8L + mvhd.size) + "mvhd".encodeToByteArray() + mvhd
        val moovAt = ftyp.size + 16 + samples
        val size = moovAt + moov.size

        // The file is never built: each range is answered from the part it falls in.
        fun read(offset: Long, length: Int): ByteArray = ByteArray(length) { i ->
            val at = offset + i
            when {
                at < ftyp.size -> ftyp[at.toInt()]
                at < ftyp.size + 16 -> mdatHeader[(at - ftyp.size).toInt()]
                at >= moovAt -> moov[(at - moovAt).toInt()]
                else -> 0
            }
        }

        val metadata = assertNotNull(readMovieMetadataByRange(size, ::read))
        assertEquals(15_000L, metadata.durationMs)
    }
}
