package org.tenshu.core.file

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `drive-content-search.md` §24, CS3-D1: the byte shape of an extracted-text blob. */
class ExtractedTextCodecTest {

    @Test
    fun roundTrips_includingNonAsciiText() {
        val value = ExtractedText(extractor = "pdfTextLayer+layout2", text = "Rechnung über 12,50 € — 東京", truncated = true)
        assertEquals(value, ExtractedTextCodec.decode(ExtractedTextCodec.encode(value)))
    }

    @Test
    fun anEmptyReadAndAWithdrawalAreDifferentBlobs() {
        // ⚠⚠ A scan's empty layer is a verdict ("nothing here"); a withdrawal says nothing about the document.
        val empty = ExtractedText(extractor = "pdfTextLayer", text = "")
        val decodedEmpty = ExtractedTextCodec.decode(ExtractedTextCodec.encode(empty))!!
        val decodedWithdrawn = ExtractedTextCodec.decode(ExtractedTextCodec.encode(ExtractedText.WITHDRAWN))!!
        assertEquals(false, decodedEmpty.withdrawn)
        assertTrue(decodedWithdrawn.withdrawn)
        assertNotEquals(decodedEmpty, decodedWithdrawn)
    }

    @Test
    fun theLayoutIsPinned() {
        // Format 1, flags 0, extractor "x", text "ab": the bytes other platforms must read.
        val bytes = ExtractedTextCodec.encode(ExtractedText(extractor = "x", text = "ab"))
        assertEquals(listOf(1, 0, 0, 1, 'x'.code, 0, 0, 0, 2, 'a'.code, 'b'.code), bytes.map { it.toInt() and 0xFF })
    }

    @Test
    fun aDamagedOrForeignBlobDecodesToNull_neverThrows() {
        val good = ExtractedTextCodec.encode(ExtractedText(extractor = "x", text = "ab"))
        assertNull(ExtractedTextCodec.decode(null))
        assertNull(ExtractedTextCodec.decode(ByteArray(0)))
        assertNull(ExtractedTextCodec.decode(good.copyOf(good.size - 1)), "truncated text")
        assertNull(ExtractedTextCodec.decode(good + 0), "trailing bytes")
        assertNull(ExtractedTextCodec.decode(good.copyOf().also { it[0] = 3 }), "a later format")
        assertNull(ExtractedTextCodec.decode(good.copyOf().also { it[1] = 4 }), "an unknown flag")
        assertNull(ExtractedTextCodec.decode(good.copyOf().also { it[3] = 9 }), "an extractor longer than the blob")
    }

    // ── Format 2 (CS3-D7): raw DEFLATE ──────────────────────────────────────────────────────

    /** `hello, hello, hello` as raw DEFLATE, fixed Huffman: what a peer's zlib writes. */
    private val helloText = "hello, hello, hello"
    private val helloDeflated = byteArrayOf(-53, 72, -51, -55, -55, -41, 81, -56, 64, -94, 0)
    private val fixedDeflate: (ByteArray) -> ByteArray = { bytes ->
        assertEquals(helloText, bytes.decodeToString())
        helloDeflated
    }

    private fun format2(textLength: Int, deflated: ByteArray, flags: Int = 0): ByteArray =
        byteArrayOf(2, flags.toByte(), 0, 1, 'x'.code.toByte()) +
            byteArrayOf((textLength ushr 24).toByte(), (textLength ushr 16).toByte(), (textLength ushr 8).toByte(), textLength.toByte()) +
            deflated

    @Test
    fun format2_isWrittenWhenItIsSmaller_andItsLayoutIsPinned() {
        val bytes = ExtractedTextCodec.encode(ExtractedText(extractor = "x", text = helloText, truncated = true), fixedDeflate)
        assertEquals(format2(helloText.length, helloDeflated, flags = 1).toList(), bytes.toList())
        assertEquals(ExtractedText(extractor = "x", text = helloText, truncated = true), ExtractedTextCodec.decode(bytes))
    }

    @Test
    fun format1_isWrittenWhenCompressionDoesNotPay_orThereIsNoText() {
        val longer: (ByteArray) -> ByteArray = { ByteArray(it.size) }
        assertEquals(1, ExtractedTextCodec.encode(ExtractedText(extractor = "x", text = "ab"), longer)[0].toInt(), "not smaller")
        var asked = false
        val spy: (ByteArray) -> ByteArray = { asked = true; ByteArray(0) }
        assertEquals(1, ExtractedTextCodec.encode(ExtractedText.WITHDRAWN, spy)[0].toInt(), "a withdrawal")
        assertEquals(1, ExtractedTextCodec.encode(ExtractedText(extractor = "x", text = ""), spy)[0].toInt(), "an empty read")
        assertEquals(false, asked, "nothing to compress is never compressed")
    }

    @Test
    fun aFormat2BlobWhoseClaimAndStreamDisagree_decodesToNull() {
        assertEquals(helloText, ExtractedTextCodec.decode(format2(helloText.length, helloDeflated))?.text)
        assertNull(ExtractedTextCodec.decode(format2(helloText.length + 1, helloDeflated)), "the stream ends short of the claim")
        assertNull(ExtractedTextCodec.decode(format2(helloText.length - 1, helloDeflated)), "the stream goes on past the claim")
        assertNull(ExtractedTextCodec.decode(format2(helloText.length, helloDeflated.copyOf(5))), "a truncated stream")
        assertNull(ExtractedTextCodec.decode(format2(helloText.length, byteArrayOf(7, 0))), "block type 3")
        assertNull(ExtractedTextCodec.decode(format2(helloText.length, helloDeflated + 0)), "bytes after the final block")
    }

    @Test
    fun aFormat2ClaimOf4GiB_decodesToNull() {
        assertNull(ExtractedTextCodec.decode(format2(-1, helloDeflated)))
    }
}
