package org.tenshu.zip

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [inflateRaw] on every platform, against streams zlib wrote (the vectors below). `jvmTest` holds
 * the randomised comparison with `java.util.zip`; this one is what JS and iOS run.
 */
class InflateRawTest {

    @Test
    fun aFixedHuffmanBlock() {
        val inflated = inflateRaw(bytes(-53, 72, -51, -55, -55, -41, 81, -56, 64, -94, 0), limit = 1_000)
        assertEquals("hello, hello, hello", inflated.bytes.decodeToString())
        assertTrue(inflated.complete)
    }

    @Test
    fun aStoredBlock() {
        val inflated = inflateRaw(STORED, limit = 1_000)
        assertEquals("stored!", inflated.bytes.decodeToString())
        assertTrue(inflated.complete)
    }

    @Test
    fun aDynamicHuffmanBlock() {
        val inflated = inflateRaw(DYNAMIC, limit = 1 shl 20)
        assertEquals(dynamicText(), inflated.bytes.decodeToString())
        assertTrue(inflated.complete)
    }

    @Test
    fun theLimitStopsTheOutputAndSaysSo() {
        val inflated = inflateRaw(DYNAMIC, limit = 100)
        assertEquals(dynamicText().take(100), inflated.bytes.decodeToString())
        assertFalse(inflated.complete)
    }

    @Test
    fun aStreamExactlyAsLongAsTheLimitIsComplete() {
        val inflated = inflateRaw(STORED, limit = 7)
        assertEquals("stored!", inflated.bytes.decodeToString())
        assertTrue(inflated.complete)
    }

    @Test
    fun aLimitOfZeroWritesNothing() {
        val inflated = inflateRaw(DYNAMIC, limit = 0)
        assertEquals(0, inflated.bytes.size)
        assertFalse(inflated.complete)
    }

    @Test
    fun aStreamCutShortIsAFormatError() {
        assertFailsWith<DeflateFormatException> { inflateRaw(DYNAMIC.copyOf(DYNAMIC.size / 2), limit = 1 shl 20) }
    }

    @Test
    fun aStoredBlockWhoseLengthCheckFailsIsAFormatError() {
        val broken = STORED.copyOf().also { it[3] = -9 }
        assertFailsWith<DeflateFormatException> { inflateRaw(broken, limit = 1_000) }
    }

    @Test
    fun blockTypeThreeIsAFormatError() {
        assertFailsWith<DeflateFormatException> { inflateRaw(bytes(0b111), limit = 1_000) }
    }

    @Test
    fun aBackReferencePastTheStartIsAFormatError() {
        // Fixed Huffman: final=1, type=01, length symbol 257 (code 0000001, 3 bytes), distance code
        // 00000 (distance 1) — with nothing written yet.
        assertFailsWith<DeflateFormatException> { inflateRaw(bytes(0b00000011, 0b00000010, 0), limit = 1_000) }
    }

    @Test
    fun theBoundedInflateNeverExceedsItsLimitWhateverTheArchiveClaims() {
        val inflate = boundedInflate(limit = 50)
        assertEquals(50, inflate(DYNAMIC, 1 shl 30).size)
        assertEquals(dynamicText().take(20), inflate(DYNAMIC, 20).decodeToString())
    }

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    private companion object {
        val STORED = ByteArray(12) { intArrayOf(1, 7, 0, -8, -1, 115, 116, 111, 114, 101, 100, 33)[it].toByte() }

        val WORDS = listOf(
            "invoice", "total", "amount", "receipt", "the", "of", "and", "Rechnung", "Betrag", "EUR",
            "19%", "date", "2026-12-07", "office", "sheet", "slide", "paragraph",
        )

        /** The text [DYNAMIC] holds, regenerated with the generator that made it. */
        fun dynamicText(): String {
            var x = 7L
            return (0 until 600).joinToString(" ") {
                x = (x * 1103515245L + 12345L) and 0x7fffffffL
                WORDS[(x % WORDS.size).toInt()]
            }
        }

        /** [dynamicText], deflated by zlib at level 9: one dynamic-Huffman block. */
        val DYNAMIC: ByteArray = intArrayOf(
            125, 86, 75, 110, 26, 65, 16, -67, -54, 108, -78, -76, 100, -77, 72, -108, 109, -92, 92,
            -64, 82, 14, 48, -126, -58, -125, -28, 0, -126, 113, -50, -97, -87, -18, -6, -68, 87,
            -35, 32, -39, 64, 119, -41, -65, 94, 125, -18, -97, -89, 67, -103, -82, -13, 109, -2,
            -72, -51, -41, 101, -102, -49, -121, 105, -2, 123, -7, 58, -81, -45, -81, -78, 110, -73,
            -16, 118, 58, -1, -69, -100, -10, 101, 58, -52, 107, -15, 67, 60, -65, -105, -3, 114,
            -2, 58, 127, 76, -9, -91, -108, 117, -70, -107, 125, 57, 93, 93, -52, -18, 117, -9, -3,
            -27, 109, -9, -14, -6, 99, 90, 47, -21, -4, -87, -97, -105, 35, -66, -88, -26, -53, -15,
            40, -94, -41, -91, -88, -84, -33, 127, -34, -19, -51, -12, -38, -9, -37, -49, 111, -2,
            -37, 45, 80, -99, 42, 7, 73, -102, -42, 123, -11, -38, -18, 54, 27, -60, 109, -91, 86,
            61, 102, 126, -17, 103, 51, 9, -84, 86, 70, -29, 104, -62, -77, 45, 53, 104, -30, -57,
            -90, -83, 73, -40, 126, -44, -53, 123, 74, -127, -104, -117, -1, -51, 100, 97, 53, 13,
            -64, 38, 49, 114, 85, -108, -96, -90, -124, 114, 37, 50, -48, 28, 117, -75, -58, -71,
            74, 107, 60, -94, 20, 112, 96, 84, -43, 12, 20, 21, 124, 16, 73, -107, -81, 95, 66, 34,
            -30, -36, 68, 115, 10, -62, 7, -92, 26, -55, 77, 76, -45, 70, 14, 111, -73, 118, 6, 110,
            6, -101, 25, 34, -26, -125, -73, -114, -121, -116, -94, -120, 122, 85, -63, -28, -61,
            -86, -88, 116, -96, -97, -127, 37, -124, -18, -85, 122, 99, 20, 1, 101, -80, 76, 24, 26,
            -85, 94, -56, -101, 115, -44, -32, 90, 53, 84, -86, 12, 43, -56, 93, -126, 81, 59, 119,
            -111, -86, -91, -76, 41, 13, 66, -110, -97, 108, 78, -2, 88, 16, 8, -4, -127, 104, -75,
            -55, -110, -63, -75, -19, 5, -96, 84, 28, 56, 11, -57, 8, 107, -24, 67, 117, 74, -87,
            -38, 33, 74, 100, -45, 103, 44, 42, 46, -75, -92, -128, -89, 43, 31, -107, 79, -109, 11,
            69, 6, -126, -123, -95, 7, 79, -4, 18, 7, -5, -114, -119, -36, 18, 82, -62, 53, -118,
            -108, -33, -38, 30, 23, -118, 86, 6, 56, -125, 42, 103, 125, -116, 5, -85, 61, -92, 17,
            53, -40, 18, 6, -56, 78, -112, -24, 1, -60, 39, -13, -47, 81, 17, 9, -94, 102, 52, -88,
            101, 22, -30, 45, -90, 74, -79, -100, 39, 127, -5, -31, 1, -75, 90, 77, 65, -66, 110, 8,
            1, 84, -97, -55, -116, 55, -18, 16, -61, 73, -121, -109, 9, -69, 74, 107, -71, -101,
            117, 122, -114, 84, 88, 123, -13, -15, -25, -43, 93, -115, 20, -62, 52, 99, 114, -82,
            -124, 4, 58, 10, -49, 63, 24, 110, -60, -113, 118, -71, -79, -64, 67, -115, 91, -17, -3,
            12, -54, -3, -114, 23, -121, 42, -82, 43, -82, -57, 0, 19, 117, 25, -26, -6, -60, 113,
            110, -89, 22, -101, 60, -106, -115, 38, -18, -19, -122, -115, -77, -37, -102, -124, -54,
            -119, 82, -35, -22, 39, -19, 84, -32, 25, -36, -44, -110, -28, -119, -67, -121, -88, 98,
            -71, 3, -4, -88, -77, 69, -33, -30, 93, -94, 29, 19, -34, 48, 110, -34, -81, -86, -6,
            -28, 58, -18, 65, -87, 81, -30, -8, -121, 116, 80, 123, -12, -126, -122, -11, 66, 23,
            26, -17, -19, 89, -68, 15, 116, 23, 73, -31, 50, -32, 91, 44, 93, 87, -12, -64, 20, 113,
            -98, 60, 104, 15, 52, -19, -72, -123, -59, 81, -43, -48, -76, -93, -103, -121, 126, -40,
            -2, 32, -101, -56, 66, -85, -121, 18, 119, 19, -80, 118, 43, 26, 91, -79, -73, 97, 71,
            8, -55, 71, 28, -15, 102, 37, -49, -113, 30, -59, 41, 36, -84, 17, -52, 124, -48, -68,
            -13, 96, -64, 45, -96, -3, 13, 54, -17, 110, -67, -122, 40, -13, -46, -84, 53, -76, 20,
            95, -4, 82, -65, -109, 99, 35, -22, -124, -42, 39, 47, -97, 92, 120, -93, -66, 99, 9,
            51, -92, 66, 8, 117, -51, -73, -87, -49, 109, 22, -62, 31, -87, 127, -76, -25, -25, 93,
            9, 75, -103, -121, 112, -105, 22, -97, -18, -98, 100, -114, -96, 2, -20, -31, 80, 26,
            -75, 88, -15, -107, 39, -17, -109, 22, -119, -97, 32, -52, -120, 108, 21, -11, 101, 47,
            15, -69, -104, 80, 16, 94, -47, 57, -98, 60, -40, -9, -121, -45, 52, -107, 119, -113,
            110, 90, 120, -87, 33, 112, 81, 37, 21, -79, 123, 67, -23, 19, 80, -2, 3,
        ).let { values -> ByteArray(values.size) { values[it].toByte() } }
    }
}
