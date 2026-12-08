package org.tenshu.core.file

import org.tenshu.zip.jvmDeflate
import org.tenshu.zip.platformDeflate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

/** `drive-content-search.md` CS3-D7: format 2 with the compressor a JVM peer publishes with. */
class ExtractedTextCodecDeflateTest {

    @Test
    fun aRealDocumentsText_roundTripsSmaller() {
        assertSame(jvmDeflate, platformDeflate)
        val text = (1..200).joinToString(" ") { "Rechnung $it über ${it * 3},50 € fällig am ${it % 28 + 1}.12." }
        val value = ExtractedText(extractor = "office", text = text)
        val bytes = ExtractedTextCodec.encode(value, platformDeflate)
        assertEquals(ExtractedTextCodec.FORMAT_DEFLATED, bytes[0].toInt())
        assert(bytes.size < text.encodeToByteArray().size / 2) { "${bytes.size} bytes" }
        assertEquals(value, ExtractedTextCodec.decode(bytes))
    }

    @Test
    fun aClaimPastTheCap_isNoText_evenWhenTheStreamHonoursIt() {
        // ⚠⚠ A few kilobytes of DEFLATE claiming, and holding, more than any reader writes.
        val over = ExtractedTextCodec.MAX_TEXT_BYTES + 1
        val deflated = jvmDeflate(ByteArray(over) { 'a'.code.toByte() })
        val blob = byteArrayOf(2, 0, 0, 1, 'x'.code.toByte(), (over ushr 24).toByte(), (over ushr 16).toByte(), (over ushr 8).toByte(), over.toByte()) + deflated
        assertNull(ExtractedTextCodec.decode(blob))
    }

    @Test
    fun aTextPastTheCap_isWrittenAsFormat1_soItStaysReadable() {
        val text = "a".repeat(ExtractedTextCodec.MAX_TEXT_BYTES + 1)
        val bytes = ExtractedTextCodec.encode(ExtractedText(extractor = "x", text = text), platformDeflate)
        assertEquals(ExtractedTextCodec.FORMAT, bytes[0].toInt())
        assertEquals(text, ExtractedTextCodec.decode(bytes)?.text)
    }
}
