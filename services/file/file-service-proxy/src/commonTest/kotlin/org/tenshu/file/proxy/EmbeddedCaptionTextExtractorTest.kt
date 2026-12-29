package org.tenshu.file.proxy

import org.tenshu.core.common.proxy.InMemoryFileDatabase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * A photo's caption as its text layer, alone and beside an OCR reader
 * (`photos-embedded-captions.md` CAP-D4).
 */
class EmbeddedCaptionTextExtractorTest {

    /** A JPEG of SOI, one XMP segment with [caption] (if any), padding to [padTo] bytes, and EOI. */
    private fun jpeg(caption: String?, padTo: Int = 0): ByteArray {
        val out = mutableListOf<Byte>()
        fun u8(v: Int) { out += v.toByte() }
        fun be16(v: Int) { u8(v shr 8); u8(v) }
        u8(0xFF); u8(0xD8)
        if (caption != null) {
            val packet = (
                "http://ns.adobe.com/xap/1.0/\u0000" +
                    "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\"><rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">" +
                    "<rdf:Description xmlns:dc=\"http://purl.org/dc/elements/1.1/\"><dc:description><rdf:Alt>" +
                    "<rdf:li xml:lang=\"x-default\">$caption</rdf:li></rdf:Alt></dc:description>" +
                    "</rdf:Description></rdf:RDF></x:xmpmeta>"
                ).encodeToByteArray()
            u8(0xFF); u8(0xE1); be16(packet.size + 2); packet.forEach { out += it }
        }
        // A frame header, then filler standing in for the image data.
        u8(0xFF); u8(0xC0); be16(8); u8(8); be16(10); be16(10); u8(3)
        u8(0xFF); u8(0xDA); be16(2)
        while (out.size < padTo - 2) u8(0x55)
        u8(0xFF); u8(0xD9)
        return out.toByteArray()
    }

    private val reader = EmbeddedCaptionTextExtractor()

    @Test
    fun aCaptionIsTheTextAndTheLayer_andCountsNoMoney() {
        val text = assertIs<TextExtraction.Text>(reader.extract(jpeg("Team dinner, 45 €"), cutShort = false))

        assertEquals("Team dinner, 45 €", text.text)
        assertTrue(text.layerGiven)
        assertEquals("Team dinner, 45 €", text.layer)
        assertEquals("", text.mentionText, "a caption's amount is not money spent")
    }

    /** ⚠⚠ No layer at all, not an empty one: an empty one would be published, once per photo. */
    @Test
    fun noCaptionIsBlankTextAndNoLayer() {
        for (bytes in listOf(jpeg(null), "not an image".encodeToByteArray(), ByteArray(0))) {
            val text = assertIs<TextExtraction.Text>(reader.extract(bytes, cutShort = false))
            assertEquals("", text.text)
            assertTrue(text.layerGiven)
            assertNull(text.layer)
        }
    }

    @Test
    fun itReadsTheImageFormatsAndNothingElse() {
        for (name in listOf("a.jpg", "b.JPEG", "c.png", "d.heic", "e.HEIF")) assertTrue(reader.handles(name), name)
        for (name in listOf("a.pdf", "b.txt", "c.gif", "d.mp4", "noextension")) assertTrue(!reader.handles(name), name)
    }

    /**
     * ⚠⚠ A photo larger than the cap is read as a prefix, and its caption is NOT marked truncated:
     * the metadata is at the front, so the prefix holds all of it.
     */
    @Test
    fun aLargePhotoIsReadAsAPrefixAndItsCaptionIsWhole() {
        val files = InMemoryFileDatabase()
        val big = jpeg("Harbour at dusk", padTo = EmbeddedCaptionTextExtractor.MAX_BYTES * 3)
        files.writeRawByteArray("/big.jpg", big)

        val read = assertIs<IndexText.Extracted>(reader.readAndExtract(files, "/big.jpg"))

        assertEquals("Harbour at dusk", read.text)
        assertEquals(false, read.truncated)
        assertTrue(read.layerGiven)
        assertEquals("Harbour at dusk", read.layer)
    }

    // ── beside an OCR reader ──────────────────────────────────────────────────────────────────

    private class FakeOcr(
        private val answer: TextExtraction,
        override val id: String = "imageOcr-fake",
        private val names: Set<String> = OcrImages.EXTENSIONS,
    ) : TextExtractor {
        override val version = 3
        override val kind = TextKind.OCR
        override val maxBytes = 1 shl 20
        override fun handles(fileName: String) = fileName.substringAfterLast('.').lowercase() in names
        override fun extract(bytes: ByteArray, cutShort: Boolean) = answer
    }

    @Test
    fun ocrTextCarriesTheCaptionBesideIt_andKeepsItsPixelMark() {
        val ocr = FakeOcr(TextExtraction.Text("SUMME 4,48", mentionsNeedATotal = true))
        val wrapped = CaptionedImageOcrExtractor(ocr)

        val text = assertIs<TextExtraction.Text>(wrapped.extract(jpeg("Team dinner"), cutShort = false))

        assertEquals("Team dinner\n\nSUMME 4,48", text.text)
        assertEquals("Team dinner", text.layer)
        assertTrue(text.layerGiven)
        assertTrue(text.mentionsNeedATotal)
        // ⚠⚠ The OCR text alone, so a caption counts no money, and still marked as read from
        // pixels, so a `TEXT_IN_IMAGES` off deletes its rows (CS5-D6).
        assertEquals("SUMME 4,48", text.mentionText)
        assertTrue(text.mentionTextFromPixels)
        assertEquals("imageOcr-fake" + CaptionedImageOcrExtractor.CAPTION_SUFFIX, wrapped.id)
        assertTrue(!CaptionedImageOcrExtractor.carriesCaption("imageOcr-fake/3"))
        assertTrue(CaptionedImageOcrExtractor.carriesCaption(ExtractorStampToken(wrapped)))
        assertEquals(3, wrapped.version)
    }

    @Test
    fun withoutACaptionTheOcrTextIsUnchangedAndThereIsNoLayer() {
        val wrapped = CaptionedImageOcrExtractor(FakeOcr(TextExtraction.Text("EXIT")))

        val text = assertIs<TextExtraction.Text>(wrapped.extract(jpeg(null), cutShort = false))

        assertEquals("EXIT", text.text)
        assertTrue(text.layerGiven)
        assertNull(text.layer)
    }

    @Test
    fun pixelsThatCannotBeReadStillGiveTheCaption_andNotNowStaysNotNow() {
        val failed = CaptionedImageOcrExtractor(FakeOcr(TextExtraction.Failed("too large")))
        val caption = assertIs<TextExtraction.Text>(failed.extract(jpeg("Lake"), cutShort = false))
        assertEquals("Lake", caption.text)
        assertEquals(TextKind.TEXT_LAYER, caption.kind)
        assertEquals("", caption.mentionText)
        assertIs<TextExtraction.Failed>(failed.extract(jpeg(null), cutShort = false))

        val notNow = TextExtraction.NotNow("engine busy")
        assertSame(notNow, CaptionedImageOcrExtractor(FakeOcr(notNow)).extract(jpeg("Lake"), cutShort = false))
    }

    /** ⚠ A PDF's OCR reader keeps its id, so the scans already read are not read again for nothing. */
    @Test
    fun onlyImageReadersAreWrapped_once() {
        val image = FakeOcr(TextExtraction.Text(""), id = "imageOcr")
        val pdf = FakeOcr(TextExtraction.Text(""), id = "pdfOcr", names = setOf("pdf"))

        val plain = EmbeddedCaptionTextExtractor()

        val wrapped = CaptionedImageOcrExtractor.wrapImageReaders(listOf(pdf, image, plain))

        assertSame(pdf, wrapped[0])
        assertIs<CaptionedImageOcrExtractor>(wrapped[1])
        assertSame(plain, wrapped[2], "the caption reader claims images, and is not an OCR reader")
        assertEquals(wrapped, CaptionedImageOcrExtractor.wrapImageReaders(wrapped), "wrapping twice changes nothing")
    }

    private fun ExtractorStampToken(extractor: TextExtractor) = "${extractor.id}/${extractor.version}"

    @Test
    fun theDefaultSetReadsPhotosForTheirCaptions() {
        assertIs<EmbeddedCaptionTextExtractor>(TextExtractors.Default.forName("IMG_0001.HEIC"))
    }
}
