package org.tenshu.core.file

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The caption a photo carries (`photos-embedded-captions.md` CAP-D2).
 *
 * ⚠ Every fixture is built byte by byte, as `MediaFixtures` explains: a reader that silently finds
 * nothing looks exactly like a file with no caption, so each test states the caption it expects.
 */
class EmbeddedCaptionTest {

    // ── fixtures ──────────────────────────────────────────────────────────────────────────────

    /** A JPEG of SOI, the given (marker, payload) segments, a frame header and EOI. */
    private fun jpegWith(vararg segments: Pair<Int, ByteArray>): ByteArray {
        val b = Bytes().u8(0xFF).u8(0xD8)
        for ((marker, payload) in segments) b.u8(0xFF).u8(marker).be16(payload.size + 2).bytes(payload)
        b.u8(0xFF).u8(0xC0).be16(8).u8(8).be16(3000).be16(4000).u8(3)
        b.u8(0xFF).u8(0xD9)
        return b.build()
    }

    private fun xmpSegment(packet: String): Pair<Int, ByteArray> =
        0xE1 to Bytes().ascii("http://ns.adobe.com/xap/1.0/").u8(0).bytes(packet.encodeToByteArray()).build()

    private fun exifSegment(tiff: ByteArray): Pair<Int, ByteArray> =
        0xE1 to Bytes().ascii("Exif").zeros(2).bytes(tiff).build()

    /** An IIM record: optional 1:90 charset, then 2:120 caption. */
    private fun iim(caption: ByteArray, utf8: Boolean = false): ByteArray {
        val b = Bytes()
        if (utf8) b.u8(0x1C).u8(1).u8(90).be16(3).u8(0x1B).ascii("%G")
        b.u8(0x1C).u8(2).u8(0).be16(2).be16(4) // 2:00 record version, as real files start
        b.u8(0x1C).u8(2).u8(120).be16(caption.size).bytes(caption)
        return b.build()
    }

    /** An image resource block holding [resources] as (id, data), with an empty Pascal name each. */
    private fun irb(vararg resources: Pair<Int, ByteArray>): ByteArray {
        val b = Bytes()
        for ((id, data) in resources) {
            b.ascii("8BIM").be16(id).u8(0).u8(0) // empty name, padded to even
            b.be32(data.size).bytes(data)
            if (data.size % 2 != 0) b.u8(0)
        }
        return b.build()
    }

    private fun app13(irb: ByteArray): Pair<Int, ByteArray> =
        0xED to Bytes().ascii("Photoshop 3.0").u8(0).bytes(irb).build()

    private fun xmpPacket(body: String, dcPrefix: String = "dc"): String = """
        <?xpacket begin="" id="W5M0MpCehiHzreSzNTczkc9d"?>
        <x:xmpmeta xmlns:x="adobe:ns:meta/">
         <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
          <rdf:Description rdf:about="" xmlns:$dcPrefix="http://purl.org/dc/elements/1.1/">
           $body
          </rdf:Description>
         </rdf:RDF>
        </x:xmpmeta>
        <?xpacket end="w"?>
    """.trimIndent()

    private fun langAlt(vararg entries: Pair<String, String>, prefix: String = "dc") =
        "<$prefix:description><rdf:Alt>" +
            entries.joinToString("") { (lang, text) -> "<rdf:li xml:lang=\"$lang\">$text</rdf:li>" } +
            "</rdf:Alt></$prefix:description>"

    private fun captionOf(bytes: ByteArray) = readMediaMetadata(bytes).description

    // ── XMP ───────────────────────────────────────────────────────────────────────────────────

    @Test
    fun lightroomStyleXmpGivesTheDefaultLanguageEntry() {
        val packet = xmpPacket(langAlt("de-DE" to "Omas 80. Geburtstag", "x-default" to "Grandma's 80th, garden in Linz"))
        assertEquals("Grandma's 80th, garden in Linz", captionOf(jpegWith(xmpSegment(packet))))
    }

    @Test
    fun withoutXDefaultTheFirstEntryIsUsed() {
        val packet = xmpPacket(langAlt("de" to "Brücke, Pfeiler 3", "en" to "Bridge, pier 3"))
        assertEquals("Brücke, Pfeiler 3", captionOf(jpegWith(xmpSegment(packet))))
    }

    @Test
    fun anyPrefixBoundToDublinCoreIsRead() {
        val packet = xmpPacket(langAlt("x-default" to "Pier 3 crack", prefix = "purl"), dcPrefix = "purl")
        assertEquals("Pier 3 crack", captionOf(jpegWith(xmpSegment(packet))))
    }

    @Test
    fun theAttributeFormIsRead() {
        val packet = """<x:xmpmeta xmlns:x="adobe:ns:meta/"><rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">""" +
            """<rdf:Description rdf:about="" xmlns:dc="http://purl.org/dc/elements/1.1/" dc:description="Harbour at dusk"/>""" +
            "</rdf:RDF></x:xmpmeta>"
        assertEquals("Harbour at dusk", captionOf(jpegWith(xmpSegment(packet))))
    }

    @Test
    fun entitiesAndCdataAreDecoded() {
        val packet = xmpPacket(langAlt("x-default" to "Tom &amp; Jerry &lt;3 &#233;t&#xE9; <![CDATA[a<b]]>"))
        assertEquals("Tom & Jerry <3 été a<b", captionOf(jpegWith(xmpSegment(packet))))
    }

    @Test
    fun aDescriptionElementWithAnotherNameIsNotTheDescription() {
        val packet = xmpPacket("<dc:descriptionOld>not this</dc:descriptionOld>" + langAlt("x-default" to "this"))
        assertEquals("this", captionOf(jpegWith(xmpSegment(packet))))
    }

    @Test
    fun xmpWithoutDublinCoreHasNoCaption() {
        val packet = """<x:xmpmeta xmlns:x="adobe:ns:meta/"><rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">""" +
            """<rdf:Description xmlns:xmp="http://ns.adobe.com/xap/1.0/" xmp:CreatorTool="Lightroom"/></rdf:RDF></x:xmpmeta>"""
        assertNull(captionOf(jpegWith(xmpSegment(packet))))
    }

    @Test
    fun anEmptyDescriptionIsNoCaption() {
        assertNull(captionOf(jpegWith(xmpSegment(xmpPacket(langAlt("x-default" to "   "))))))
    }

    // ── IPTC ──────────────────────────────────────────────────────────────────────────────────

    @Test
    fun iptcCaptionIsReadFromAPhotoshopBlock() {
        val block = irb(0x03ED to ByteArray(16), 0x0404 to iim("Fischmarkt, Hamburg".encodeToByteArray(), utf8 = true))
        assertEquals("Fischmarkt, Hamburg", captionOf(jpegWith(app13(block))))
    }

    @Test
    fun iptcWithoutACharsetInLatin1KeepsItsUmlauts() {
        // "Grüße aus Köln" in Windows-1252: ü = FC, ß = DF, ö = F6. Not valid UTF-8.
        val latin1 = byteArrayOf(
            'G'.code.toByte(), 'r'.code.toByte(), 0xFC.toByte(), 0xDF.toByte(), 'e'.code.toByte(), ' '.code.toByte(),
            'a'.code.toByte(), 'u'.code.toByte(), 's'.code.toByte(), ' '.code.toByte(),
            'K'.code.toByte(), 0xF6.toByte(), 'l'.code.toByte(), 'n'.code.toByte(),
        )
        assertEquals("Grüße aus Köln", captionOf(jpegWith(app13(irb(0x0404 to iim(latin1))))))
    }

    @Test
    fun iptcWithoutACharsetThatIsValidUtf8IsReadAsUtf8() {
        val block = irb(0x0404 to iim("Grüße aus Köln".encodeToByteArray()))
        assertEquals("Grüße aus Köln", captionOf(jpegWith(app13(block))))
    }

    @Test
    fun aResourceBlockSplitAcrossTwoSegmentsIsJoined() {
        val block = irb(0x0404 to iim("Split across segments".encodeToByteArray()))
        val cut = block.size / 2
        val first = app13(block.copyOfRange(0, cut))
        val second = app13(block.copyOfRange(cut, block.size))
        assertEquals("Split across segments", captionOf(jpegWith(first, second)))
    }

    // ── EXIF ──────────────────────────────────────────────────────────────────────────────────

    @Test
    fun exifImageDescriptionIsTheLastResort() {
        val tiff = tiffBlock(make = "Canon", model = "Canon EOS 5D", imageDescription = "Wedding, first dance")
        assertEquals("Wedding, first dance", captionOf(jpegWith(exifSegment(tiff))))
    }

    @Test
    fun exifImageDescriptionInUtf8IsDecodedAsUtf8() {
        val tiff = tiffBlock(littleEndian = true, imageDescription = "Käsefondue in Zürich")
        assertEquals("Käsefondue in Zürich", captionOf(jpegWith(exifSegment(tiff))))
    }

    @Test
    fun cameraBoilerplateIsNotACaption() {
        for (junk in listOf("OLYMPUS DIGITAL CAMERA", "SONY DSC", "  sony dsc  ", "DCIM\\100OLYMP", "Canon EOS 5D")) {
            val tiff = tiffBlock(make = "Canon", model = "Canon EOS 5D", imageDescription = junk)
            assertNull(captionOf(jpegWith(exifSegment(tiff))), junk)
        }
    }

    @Test
    fun boilerplateIsDroppedFromExifOnly() {
        val packet = xmpPacket(langAlt("x-default" to "SONY DSC"))
        assertEquals("SONY DSC", captionOf(jpegWith(xmpSegment(packet))))
    }

    // ── precedence ────────────────────────────────────────────────────────────────────────────

    @Test
    fun xmpWinsOverIptcWhichWinsOverExif() {
        val tiff = exifSegment(tiffBlock(imageDescription = "from exif"))
        val iptc = app13(irb(0x0404 to iim("from iptc".encodeToByteArray())))
        val xmp = xmpSegment(xmpPacket(langAlt("x-default" to "from xmp")))
        assertEquals("from xmp", captionOf(jpegWith(tiff, xmp, iptc)))
        assertEquals("from iptc", captionOf(jpegWith(tiff, iptc)))
        assertEquals("from exif", captionOf(jpegWith(tiff)))
    }

    @Test
    fun anEmptyXmpDescriptionFallsThroughToIptc() {
        val iptc = app13(irb(0x0404 to iim("from iptc".encodeToByteArray())))
        val xmp = xmpSegment(xmpPacket(langAlt("x-default" to "")))
        assertEquals("from iptc", captionOf(jpegWith(xmp, iptc)))
    }

    @Test
    fun theCaptionDoesNotDisturbTheRestOfTheMetadata() {
        val tiff = exifSegment(tiffBlock(make = "Apple", model = "iPhone 15 Pro", orientation = 6))
        val media = readMediaMetadata(jpegWith(tiff, xmpSegment(xmpPacket(langAlt("x-default" to "Lake")))))
        assertEquals("Lake", media.description)
        assertEquals(4000, media.pixelWidth)
        assertEquals(6, media.orientation)
        assertEquals("iPhone 15 Pro", media.cameraModel)
    }

    // ── HEIC and PNG ──────────────────────────────────────────────────────────────────────────

    @Test
    fun heicXmpItemIsRead() {
        val packet = xmpPacket(langAlt("x-default" to "Ferry to Hvar")).encodeToByteArray()
        val bytes = heicWithXmp(packet)
        assertEquals("Ferry to Hvar", captionOf(bytes))
    }

    @Test
    fun pngXmpChunkIsRead() {
        val packet = xmpPacket(langAlt("x-default" to "Screenshot of the itinerary"))
        assertEquals("Screenshot of the itinerary", captionOf(pngWithXmp(packet.encodeToByteArray(), compressed = false)))
    }

    @Test
    fun aCompressedPngXmpChunkIsInflated() {
        val packet = xmpPacket(langAlt("x-default" to "Compressed caption"))
        assertEquals("Compressed caption", captionOf(pngWithXmp(packet.encodeToByteArray(), compressed = true)))
    }

    // ── hostile input ─────────────────────────────────────────────────────────────────────────

    @Test
    fun declaredEntitiesAreNeverExpanded() {
        val packet = """<?xml version="1.0"?><!DOCTYPE lolz [<!ENTITY lol "lol"><!ENTITY lol2 "&lol;&lol;&lol;">]>""" +
            xmpPacket(langAlt("x-default" to "&lol2;"))
        assertEquals("&lol2;", captionOf(jpegWith(xmpSegment(packet))))
    }

    @Test
    fun anUnclosedDescriptionIsNoCaptionAndNoThrow() {
        val packet = xmpPacket("<dc:description><rdf:Alt><rdf:li xml:lang=\"x-default\">never closed")
        val media = readMediaMetadata(jpegWith(xmpSegment(packet)))
        assertNull(media.description)
        assertEquals(4000, media.pixelWidth)
    }

    @Test
    fun aVeryLongCaptionIsCapped() {
        val packet = xmpPacket(langAlt("x-default" to "x".repeat(10_000)))
        assertEquals(MAX_CAPTION_CHARS, captionOf(jpegWith(xmpSegment(packet)))?.length)
    }

    @Test
    fun brokenResourceBlocksAreNoCaption() {
        val oversized = Bytes().ascii("8BIM").be16(0x0404).u8(0).u8(0).be32(Int.MAX_VALUE).build()
        val extended = irb(0x0404 to Bytes().u8(0x1C).u8(2).u8(120).be16(0x8004).be32(4).build())
        val truncated = irb(0x0404 to Bytes().u8(0x1C).u8(2).u8(120).be16(500).ascii("short").build())
        for (block in listOf(oversized, extended, truncated, Bytes().ascii("8BI").build())) {
            assertNull(captionOf(jpegWith(app13(block))))
        }
    }

    @Test
    fun aTruncatedFileAtEveryLengthNeverThrows() {
        val full = jpegWith(
            exifSegment(tiffBlock(imageDescription = "exif text")),
            xmpSegment(xmpPacket(langAlt("x-default" to "xmp text"))),
            app13(irb(0x0404 to iim("iptc text".encodeToByteArray()))),
        )
        for (n in 0..full.size) readMediaMetadata(full.copyOfRange(0, n))
        val png = pngWithXmp(xmpPacket(langAlt("x-default" to "png")).encodeToByteArray(), compressed = true)
        for (n in 0..png.size) readMediaMetadata(png.copyOfRange(0, n))
        val heic = heicWithXmp(xmpPacket(langAlt("x-default" to "heic")).encodeToByteArray())
        for (n in 0..heic.size) readMediaMetadata(heic.copyOfRange(0, n))
    }

    @Test
    fun controlCharactersAreDroppedAndLineBreaksKept() {
        assertEquals("line one\nline two", cleanCaption("\u0000 line one\r\nline two\u0007 \u0000"))
    }

    @Test
    fun aDescriptionIsPartOfIsEmpty() {
        assertTrue(!MediaMetadata(description = "x").isEmpty)
    }

    // ── review regressions: a hostile caption costs the caption, never the rest ────────────────

    @Test
    fun aShortSegmentWhosePrefixRunsPastItsEndKeepsTheRestOfTheMetadata() {
        val tiff = exifSegment(tiffBlock(make = "Apple", model = "iPhone 15 Pro", orientation = 6))
        for ((marker, prefix) in listOf(0xE1 to "http://ns.adobe.com/xap/1.0/", 0xED to "Photoshop 3.0")) {
            // A segment that declares 8 bytes, followed by bytes that complete the prefix.
            val b = Bytes().u8(0xFF).u8(0xD8).bytes(jpegWith(tiff).copyOfRange(2, 2 + 4 + exifSegment(
                tiffBlock(make = "Apple", model = "iPhone 15 Pro", orientation = 6),
            ).second.size))
            b.u8(0xFF).u8(marker).be16(8).ascii(prefix).u8(0)
            b.u8(0xFF).u8(0xC0).be16(8).u8(8).be16(3000).be16(4000).u8(3).u8(0xFF).u8(0xD9)
            val media = readMediaMetadata(b.build())
            assertEquals("iPhone 15 Pro", media.cameraModel, "marker $marker")
            assertEquals(6, media.orientation, "marker $marker")
        }
    }

    @Test
    fun aHeicXmpOffsetNearIntMaxKeepsTheRestOfTheMetadata() {
        val packet = xmpPacket(langAlt("x-default" to "x")).encodeToByteArray()
        val media = readMediaMetadata(heicWithXmp(packet, offsetOverride = 0x7FFFFF00, ispe = 4032 to 3024))
        assertNull(media.description)
        assertEquals(4032, media.pixelWidth)
        assertEquals(3024, media.pixelHeight)
    }

    @Test
    fun anImageDescriptionOffsetNearIntMaxKeepsTheRestOfTheMetadata() {
        // IFD0 with ImageDescription (ASCII, count 100, offset 0x7FFFFFE0) and Orientation 6.
        val tiff = Bytes().ascii("MM").u16(42).u32(8)
            .u16(2)
            .u16(0x010E).u16(2).u32(100).u32(0x7FFFFFE0)
            .u16(0x0112).u16(3).u32(1).u16(6).u16(0)
            .u32(0)
            .build()
        val media = readMediaMetadata(jpegWith(exifSegment(tiff)))
        assertEquals(6, media.orientation)
        assertEquals(4000, media.pixelWidth)
        assertNull(media.description)
    }

    @Test
    fun anAmpersandWithoutANearbySemicolonStaysLiteral() {
        val packet = xmpPacket(langAlt("x-default" to "&" + "a".repeat(20) + ";" + " & co"))
        assertEquals("&" + "a".repeat(20) + "; & co", captionOf(jpegWith(xmpSegment(packet))))
    }

    @Test
    fun theFirstHeicXmpItemThatSaysSomethingWins() {
        val auxiliary = xmpPacket("<xmpGImg:x xmlns:xmpGImg=\"http://ns.adobe.com/xap/1.0/g/img/\"/>").encodeToByteArray()
        val primary = xmpPacket(langAlt("x-default" to "The primary's caption")).encodeToByteArray()
        assertEquals("The primary's caption", captionOf(heicWithXmp(auxiliary, primary)))
    }

    @Test
    fun anExtendedIimDatasetBeforeTheCaptionIsWalkedPast() {
        val preview = ByteArray(40) { 7 }
        val record = Bytes()
            .u8(0x1C).u8(2).u8(202).be16(0x8004).be32(preview.size).bytes(preview)
            .u8(0x1C).u8(2).u8(120).be16(5).ascii("after")
            .build()
        assertEquals("after", captionOf(jpegWith(app13(irb(0x0404 to record)))))
    }

    @Test
    fun aDublinCoreDeclarationWithSpacesAroundTheEqualsIsFound() {
        val packet = xmpPacket(langAlt("x-default" to "spaced")).replace(
            "xmlns:dc=\"http://purl.org/dc/elements/1.1/\"",
            "xmlns:dc = \"http://purl.org/dc/elements/1.1/\"",
        )
        assertEquals("spaced", captionOf(jpegWith(xmpSegment(packet))))
    }

    // ── container builders ────────────────────────────────────────────────────────────────────

    /** A HEIC: `ftyp`, `mdat` with the packet, `meta` whose `iinf` declares a `mime` XMP item. */
    private fun heicWithXmp(vararg packets: ByteArray, offsetOverride: Int? = null, ispe: Pair<Int, Int>? = null): ByteArray {
        val ftyp = Bytes().be32(16).ascii("ftyp").ascii("heic").be32(0).build()
        val all = packets.fold(ByteArray(0)) { acc, p -> acc + p }
        val mdat = Bytes().be32(all.size + 8).ascii("mdat").bytes(all).build()
        var xmpAt = ftyp.size + 8

        val iinf = Bytes().u8(0).zeros(3).be16(packets.size)
        val iloc = Bytes().u8(1).zeros(3).u8((4 shl 4) or 4).u8(0).be16(packets.size)
        packets.forEachIndexed { i, packet ->
            val infe = Bytes().u8(2).zeros(3).be16(7 + i).be16(0).ascii("mime").ascii("XMP").u8(0)
                .ascii("application/rdf+xml").u8(0).build()
            iinf.be32(infe.size + 8).ascii("infe").bytes(infe)
            iloc.be16(7 + i).be16(0).be16(0).be16(1).be32(offsetOverride ?: xmpAt).be32(packet.size)
            xmpAt += packet.size
        }
        val iinfBytes = iinf.build()
        val ilocBytes = iloc.build()
        val children = Bytes()
            .be32(iinfBytes.size + 8).ascii("iinf").bytes(iinfBytes)
            .be32(ilocBytes.size + 8).ascii("iloc").bytes(ilocBytes)
            .apply {
                if (ispe != null) {
                    val box = Bytes().u8(0).zeros(3).be32(ispe.first).be32(ispe.second).build()
                    val ipco = Bytes().be32(box.size + 8).ascii("ispe").bytes(box).build()
                    val ipcoBox = Bytes().be32(ipco.size + 8).ascii("ipco").bytes(ipco).build()
                    be32(ipcoBox.size + 8).ascii("iprp").bytes(ipcoBox)
                }
            }
            .build()
        val payload = Bytes().u8(0).zeros(3).bytes(children).build()
        val meta = Bytes().be32(payload.size + 8).ascii("meta").bytes(payload).build()
        return Bytes().bytes(ftyp).bytes(mdat).bytes(meta).build()
    }

    /** A PNG: signature, `IHDR`, one `iTXt` XMP chunk, `IEND`. CRCs are zero; nothing checks them. */
    private fun pngWithXmp(packet: ByteArray, compressed: Boolean): ByteArray {
        val text = if (compressed) zlibStored(packet) else packet
        val data = Bytes().ascii("XML:com.adobe.xmp").u8(0).u8(if (compressed) 1 else 0).u8(0)
            .u8(0).u8(0).bytes(text).build()
        return Bytes()
            .u8(0x89).ascii("PNG").u8(0x0D).u8(0x0A).u8(0x1A).u8(0x0A)
            .be32(13).ascii("IHDR").be32(640).be32(480).u8(8).u8(6).u8(0).u8(0).u8(0).be32(0)
            .be32(data.size).ascii("iTXt").bytes(data).be32(0)
            .be32(0).ascii("IEND").be32(0)
            .build()
    }

    /** zlib with one stored DEFLATE block: enough to exercise the inflate without an encoder. */
    private fun zlibStored(raw: ByteArray): ByteArray {
        require(raw.size <= 0xFFFF)
        val b = Bytes().u8(0x78).u8(0x01)
        b.u8(1) // BFINAL = 1, BTYPE = 00 (stored)
        b.u8(raw.size and 0xFF).u8(raw.size shr 8)
        val inverted = raw.size.inv() and 0xFFFF
        b.u8(inverted and 0xFF).u8(inverted shr 8)
        b.bytes(raw)
        return b.zeros(4).build() // an Adler-32 nothing checks
    }
}
