package org.tenshu.file.proxy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * CS-4 on every platform (`drive-content-search.md` §25): what each Office family's text is, and
 * the budgets that hold on a hostile file. Archives are STORED, built by [storedZip], so `commonTest`
 * needs no deflate; `jvmTest` reads real, deflated ones.
 */
class OfficeTextExtractorTest {

    private val extractor = OfficeTextExtractor()

    private fun read(vararg parts: Pair<String, String>, extractor: OfficeTextExtractor = this.extractor): TextExtraction =
        extractor.extract(storedZip(*parts), cutShort = false)

    private fun text(vararg parts: Pair<String, String>): String = assertIs<TextExtraction.Text>(read(*parts)).text

    private fun word(body: String) = "word/document.xml" to "<w:document><w:body>$body</w:body></w:document>"

    @Test
    fun wordParagraphsAreLinesAndRunsJoin() {
        val text = text(
            word(
                "<w:p><w:r><w:t>Invoice </w:t></w:r><w:r><w:t>4711</w:t></w:r></w:p>" +
                    "<w:p><w:r><w:t>total</w:t><w:tab/><w:t>23,50 EUR</w:t><w:br/><w:t>paid</w:t></w:r></w:p>",
            ),
        )
        assertEquals("Invoice 4711\ntotal\t23,50 EUR\npaid", text)
    }

    @Test
    fun wordLeavesOutDeletedTextMoveSourcesFieldCodesTabStopsAndFallbacks() {
        val text = text(
            word(
                "<w:p><w:r><w:t>first</w:t></w:r></w:p>" +
                    "<w:p><w:pPr><w:tabs><w:tab w:val=\"left\" w:pos=\"720\"/></w:tabs></w:pPr>" +
                    "<w:del><w:r><w:delText>withdrawn</w:delText></w:r></w:del>" +
                    "<w:r><w:instrText>PAGE \\* MERGEFORMAT</w:instrText></w:r>" +
                    "<w:moveFrom><w:r><w:t>moved </w:t></w:r></w:moveFrom>" +
                    "<w:r><w:t>kept</w:t></w:r></w:p>" +
                    "<mc:AlternateContent><mc:Choice><w:p><w:r><w:t>box</w:t></w:r></w:p></mc:Choice>" +
                    "<mc:Fallback><w:p><w:r><w:t>box</w:t></w:r></w:p></mc:Fallback></mc:AlternateContent>",
            ),
        )
        assertEquals("first\nkept\nbox", text)
    }

    @Test
    fun wordReadsFootnotesThenHeadersThenFootersAfterTheBody() {
        val text = text(
            "word/footer1.xml" to "<w:ftr><w:p><w:r><w:t>footer</w:t></w:r></w:p></w:ftr>",
            "word/header2.xml" to "<w:hdr><w:p><w:r><w:t>header</w:t></w:r></w:p></w:hdr>",
            "word/footnotes.xml" to "<w:footnotes><w:p><w:r><w:t>footnote</w:t></w:r></w:p></w:footnotes>",
            word("<w:p><w:r><w:t>body</w:t></w:r></w:p>"),
        )
        assertEquals("body\nfootnote\nheader\nfooter", text)
    }

    @Test
    fun excelRowsAreLinesAndCellsTabSeparated() {
        val text = text(
            "xl/workbook.xml" to "<workbook/>",
            "xl/sharedStrings.xml" to "<sst><si><t>Rechnung</t></si>" +
                "<si><r><t>Lighthouse </t></r><r><t>project</t></r><rPh><t>phonetic</t></rPh></si></sst>",
            "xl/worksheets/sheet1.xml" to "<worksheet><sheetData>" +
                "<row r=\"1\"><c r=\"A1\" t=\"s\"><v>0</v></c><c r=\"B1\"><f>SUM(B2:B3)</f><v>23.5</v></c></row>" +
                "<row r=\"2\"><c t=\"inlineStr\"><is><t>inline</t></is></c><c t=\"b\"><v>1</v></c>" +
                "<c t=\"e\"><v>#DIV/0!</v></c><c t=\"s\"><v>1</v></c><c t=\"s\"><v>99</v></c></row>" +
                "<row r=\"3\"/></sheetData></worksheet>",
        )
        assertEquals("Rechnung\t23.5\ninline\tLighthouse project", text)
    }

    @Test
    fun sheetsAndSlidesAreReadInNumberOrderNotNameOrder() {
        val sheet = { value: String -> "<worksheet><sheetData><row><c t=\"inlineStr\"><is><t>$value</t></is></c></row></sheetData></worksheet>" }
        assertEquals(
            "two\nten",
            text("xl/workbook.xml" to "<workbook/>", "xl/worksheets/sheet10.xml" to sheet("ten"), "xl/worksheets/sheet2.xml" to sheet("two")),
        )
        val slide = { value: String -> "<p:sld><a:p><a:r><a:t>$value</a:t></a:r></a:p></p:sld>" }
        assertEquals(
            "first\nsecond\nnote",
            text(
                "ppt/presentation.xml" to "<p:presentation/>",
                "ppt/notesSlides/notesSlide1.xml" to slide("note"),
                "ppt/slides/slide11.xml" to slide("second"),
                "ppt/slides/slide9.xml" to slide("first"),
            ),
        )
    }

    @Test
    fun openDocumentParagraphsSpacesAndWhatItLeavesOut() {
        val text = text(
            "mimetype" to "application/vnd.oasis.opendocument.text",
            "content.xml" to "<office:document-content><office:body><office:text>" +
                "<text:tracked-changes><text:changed-region><text:deletion><text:p>removed</text:p></text:deletion></text:changed-region></text:tracked-changes>" +
                "<text:h>Report</text:h>" +
                "<text:p>a<text:s text:c=\"3\"/>b<text:tab/>c<text:line-break/>d\n   e</text:p>" +
                "<text:p>visible<office:annotation><text:p>a comment</text:p></office:annotation></text:p>" +
                "</office:text></office:body></office:document-content>",
        )
        assertEquals("Report\na   b\tc\nd e\nvisible", text)
    }

    @Test
    fun anOpenDocumentSpreadsheetReadsItsCellsDisplayText() {
        val text = text(
            "mimetype" to "application/vnd.oasis.opendocument.spreadsheet",
            "content.xml" to "<office:document-content><office:body><office:spreadsheet><table:table>" +
                "<table:table-row><table:table-cell office:value-type=\"float\" office:value=\"23.5\"><text:p>23,50 €</text:p></table:table-cell>" +
                "<table:table-cell table:number-columns-repeated=\"16384\"/></table:table-row>" +
                "</table:table></office:spreadsheet></office:body></office:document-content>",
        )
        assertEquals("23,50 €", text)
    }

    @Test
    fun aRunOfSpacesIsCappedWhateverCountTheFileStates() {
        val text = text(
            "mimetype" to "application/vnd.oasis.opendocument.text",
            "content.xml" to "<office:document-content><office:body><office:text>" +
                "<text:p>a<text:s text:c=\"2000000000\"/>b</text:p></office:text></office:body></office:document-content>",
        )
        assertEquals("a" + " ".repeat(64) + "b", text)
    }

    @Test
    fun noMoreThanMaxPartsArePartsRead() {
        val slides = (1..5).map { "ppt/slides/slide$it.xml" to "<p:sld><a:p><a:r><a:t>$it</a:t></a:r></a:p></p:sld>" }
        val outcome = read("ppt/presentation.xml" to "<p:presentation/>", *slides.toTypedArray(), extractor = OfficeTextExtractor(maxParts = 3))
        val text = assertIs<TextExtraction.Text>(outcome)
        assertEquals("1\n2\n3", text.text)
        assertTrue(text.truncated)
    }

    @Test
    fun aPartThatInflatesToNothingStillCostsWhatIsReadOfIt() {
        // ⚠⚠ 100 empty stored blocks and an empty final one: 502 bytes that inflate to nothing.
        // Charged only by output, every slide pointing at such a payload would be free.
        val empty = ByteArray(100 * 5) { if (it % 5 >= 3) -1 else 0 } + byteArrayOf(3, 0)
        val slides = (1..5).map { RawPart("ppt/slides/slide$it.xml", empty, method = 8, uncompressedSize = 0) }
        var inflates = 0
        val extractor = OfficeTextExtractor(maxInflatedBytes = 1_000, inflateRaw = { deflated, limit ->
            inflates++
            org.tenshu.zip.inflateRaw(deflated, limit)
        })

        val outcome = extractor.extract(zipOf(listOf(RawPart("ppt/presentation.xml", "<p:presentation/>".encodeToByteArray())) + slides), false)

        assertEquals(1, inflates)
        assertTrue(assertIs<TextExtraction.Text>(outcome).truncated)
    }

    @Test
    fun aPartTheInflateCouldNotFinishMarksTheDocumentTruncated() {
        // A directory that understates a part's size: the inflate stops at the claim, and says so.
        val xml = "<w:document><w:body><w:p><w:r><w:t>start</w:t></w:r></w:p></w:body></w:document>"
        val extractor = OfficeTextExtractor(inflateRaw = { _, _ -> org.tenshu.zip.Inflated(xml.encodeToByteArray(), complete = false, consumed = 0) })

        val outcome = extractor.extract(zipOf(listOf(RawPart("word/document.xml", byteArrayOf(3, 0), method = 8, uncompressedSize = xml.length))), false)

        val text = assertIs<TextExtraction.Text>(outcome)
        assertEquals("start", text.text)
        assertTrue(text.truncated)
    }

    @Test
    fun anEncryptedOpenDocumentIsFailedNotGuessed() {
        val outcome = read(
            "mimetype" to "application/vnd.oasis.opendocument.text",
            "META-INF/manifest.xml" to "<manifest:manifest><manifest:file-entry manifest:full-path=\"content.xml\">" +
                "<manifest:encryption-data/></manifest:file-entry></manifest:manifest>",
            "content.xml" to "<text:p>ciphertext that happens to look like XML</text:p>",
        )
        assertEquals(TextExtraction.Failed("encrypted"), outcome)
    }

    @Test
    fun whatIsNotAnOfficeDocumentIsFailed() {
        assertEquals(TextExtraction.Failed("not a ZIP archive"), extractor.extract("plain text".encodeToByteArray(), false))
        assertEquals(TextExtraction.Failed("not an Office document"), read("readme.txt" to "hello"))
        // ⚠ A `content.xml` alone is not OpenDocument: the mimetype part says what the archive is.
        assertEquals(TextExtraction.Failed("not an Office document"), read("content.xml" to "<text:p>x</text:p>"))
        assertEquals(
            TextExtraction.Failed("not an Office document"),
            read("mimetype" to "application/epub+zip", "content.xml" to "<text:p>x</text:p>"),
        )
    }

    @Test
    fun theContentDecidesTheFamilyNotTheName() {
        assertTrue(extractor.handles("Report.DOCX"))
        assertTrue(extractor.handles("budget.ods"))
        assertFalse(extractor.handles("legacy.doc"))
        assertFalse(extractor.handles("archive.zip"))
        assertIs<OfficeTextExtractor>(TextExtractors.Default.forName("slides.pptx"))
        // A workbook in a file called .docx is read as a workbook.
        assertEquals(
            "cell",
            text(
                "xl/workbook.xml" to "<workbook/>",
                "xl/worksheets/sheet1.xml" to "<worksheet><sheetData><row><c t=\"inlineStr\"><is><t>cell</t></is></c></row></sheetData></worksheet>",
            ),
        )
    }

    @Test
    fun aFileCutAtTheCapIsRefusedNotReadFromAPrefix() {
        val outcome = extractor.extract(storedZip(word("<w:p><w:r><w:t>x</w:t></w:r></w:p>")), cutShort = true)
        assertIs<TextExtraction.Failed>(outcome)
    }

    @Test
    fun theTextBudgetCutsTheDocumentAndSaysSo() {
        val outcome = read(word("<w:p><w:r><w:t>${"a".repeat(100)}</w:t></w:r></w:p>"), extractor = OfficeTextExtractor(maxChars = 10))
        val text = assertIs<TextExtraction.Text>(outcome)
        assertEquals("a".repeat(10), text.text)
        assertTrue(text.truncated)
    }

    @Test
    fun aPartPastItsShareIsReadUpToItAndTheDocumentIsTruncated() {
        val body = "<w:document><w:body><w:p><w:r><w:t>start</w:t></w:r></w:p>" +
            "<w:p><w:r><w:t>${"x".repeat(1_000)}</w:t></w:r></w:p></w:body></w:document>"
        val outcome = read("word/document.xml" to body, extractor = OfficeTextExtractor(maxPartBytes = 200))
        val text = assertIs<TextExtraction.Text>(outcome)
        assertTrue(text.text.startsWith("start\n"), text.text)
        assertTrue(text.text.length < 200)
        assertTrue(text.truncated)
    }

    @Test
    fun partsPastTheWholeDocumentsBudgetAreNotRead() {
        val paragraph = "<w:p><w:r><w:t>${"b".repeat(50)}</w:t></w:r></w:p>"
        val outcome = read(
            word(paragraph),
            "word/footnotes.xml" to "<w:footnotes><w:p><w:r><w:t>footnote</w:t></w:r></w:p></w:footnotes>",
            extractor = OfficeTextExtractor(maxInflatedBytes = word(paragraph).second.length),
        )
        val text = assertIs<TextExtraction.Text>(outcome)
        assertEquals("b".repeat(50), text.text)
        assertTrue(text.truncated)
    }

    @Test
    fun aDocumentWithinEveryBudgetIsNotTruncated() {
        val outcome = assertIs<TextExtraction.Text>(read(word("<w:p><w:r><w:t>whole</w:t></w:r></w:p>")))
        assertFalse(outcome.truncated)
    }

    @Test
    fun controlCharactersBecomeSpaces() {
        assertEquals("a b", text(word("<w:p><w:r><w:t>a&#1;b</w:t></w:r></w:p>")))
    }

    @Test
    fun anUnreadableMainPartIsFailed() {
        val zip = storedZip(word("<w:p><w:r><w:t>x</w:t></w:r></w:p>"))
        assertEquals(TextExtraction.Failed("word/document.xml is unreadable"), extractor.extract(brokenEntry(zip), false))
    }

    /** [zip] with its first entry's local header signature broken, so that entry cannot be read. */
    private fun brokenEntry(zip: ByteArray): ByteArray = zip.copyOf().also { it[0] = 0 }
}

/** The scanner on its own: what it decodes, and what it refuses to do. */
class XmlTextScannerTest {

    private fun textOf(xml: String): String {
        val out = StringBuilder()
        scanXml(xml, object : XmlTextHandler() {
            override fun text(chars: String) {
                out.append(chars)
            }
        })
        return out.toString()
    }

    @Test
    fun entitiesNumericReferencesAndCdata() {
        assertEquals(
            "<a> & \"b\" 'c' A 😀 &unknown; <raw>",
            textOf("<t>&lt;a&gt; &amp; &quot;b&quot; &apos;c&apos; &#65; &#x1F600; &unknown; <![CDATA[<raw>]]></t>"),
        )
    }

    @Test
    fun entityDecodingNeverLooksPastItsRange() {
        // ⚠⚠ Run on every segment of a part of megabytes: a search past `to` makes a sheet quadratic.
        val plain = CountingChars("abcdef" + "x".repeat(1_000_000) + "&amp;")
        assertEquals("abcdef", decodeXmlEntities(plain, 0, 6))
        assertTrue(plain.reads < 50, "read ${plain.reads} characters")

        val unfinished = CountingChars("ab&amp" + "x".repeat(1_000_000) + "&amp;")
        assertEquals("ab&amp", decodeXmlEntities(unfinished, 0, 6))
        assertTrue(unfinished.reads < 50, "read ${unfinished.reads} characters")

        val ampersands = CountingChars("&".repeat(10_000) + ";")
        assertEquals("&".repeat(10_000) + ";", decodeXmlEntities(ampersands, 0, 10_001))
        assertTrue(ampersands.reads < 200_000, "read ${ampersands.reads} characters")
    }

    private class CountingChars(private val inner: String) : CharSequence {
        var reads = 0
        override val length: Int get() = inner.length
        override fun get(index: Int): Char = inner[index].also { reads++ }
        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = inner.subSequence(startIndex, endIndex)
    }

    @Test
    fun aDeclaredEntityIsNeverExpanded() {
        // ⚠⚠ The billion-laughs shape: every entity it declares stays as written.
        val xml = "<?xml version=\"1.0\"?><!DOCTYPE lolz [<!ENTITY lol \"lol\"><!ENTITY lol2 \"&lol;&lol;&lol;\">" +
            "<!ENTITY ext SYSTEM \"file:///etc/passwd\">]><t>&lol2;&ext;</t>"
        assertEquals("&lol2;&ext;", textOf(xml))
    }

    @Test
    fun commentsAndProcessingInstructionsAreNotText() {
        assertEquals("ab", textOf("<t>a<!-- hidden --><?pi data?>b</t>"))
    }

    @Test
    fun anAttributeValueMayHoldAnAngleBracket() {
        var seen: String? = null
        val names = mutableListOf<String>()
        scanXml("<w:c w:t=\"a>b\" other='x'>text</w:c>", object : XmlTextHandler() {
            override fun start(name: String, attributes: XmlAttributes) {
                names += name
                seen = attributes["t"]
            }

            override fun text(chars: String) {
                names += chars
            }
        })
        assertEquals("a>b", seen)
        assertEquals(listOf("c", "text"), names)
    }

    @Test
    fun aTruncatedPartYieldsWhatCameBeforeTheCut() {
        assertEquals("before", textOf("<t>before</t><t a=\"unterminated"))
        assertEquals("before tail", textOf("<t>before</t><t> tail"))
    }

    @Test
    fun theWalkStopsWhenAsked() {
        var tags = 0
        scanXml("<a/><b/><c/><d/>", object : XmlTextHandler() {
            override fun start(name: String, attributes: XmlAttributes) {
                tags++
            }
        }) { tags >= 2 }
        assertEquals(2, tags)
    }
}

/**
 * A ZIP of STORED entries, in the order given. Each part's bytes are its UTF-8 text; nothing is
 * compressed, so the reader's inflate is never reached.
 */
internal fun storedZip(vararg parts: Pair<String, String>): ByteArray =
    zipOf(parts.map { (name, content) -> RawPart(name, content.encodeToByteArray()) })

/** One entry as it lies in the archive: [data] under [method], claiming [uncompressedSize]. */
internal class RawPart(val name: String, val data: ByteArray, val method: Int = 0, val uncompressedSize: Int = data.size)

internal fun zipOf(parts: List<RawPart>): ByteArray {
    val out = ArrayList<Byte>()
    fun u16(value: Int) = repeat(2) { out += ((value shr (8 * it)) and 0xFF).toByte() }
    fun u32(value: Int) = repeat(4) { out += ((value shr (8 * it)) and 0xFF).toByte() }
    fun bytes(value: ByteArray) = value.forEach { out += it }

    val offsets = ArrayList<Int>()
    parts.forEach { part ->
        val name = part.name.encodeToByteArray()
        offsets += out.size
        u32(0x04034b50); u16(20); u16(0); u16(part.method); u16(0); u16(0); u32(0)
        u32(part.data.size); u32(part.uncompressedSize); u16(name.size); u16(0)
        bytes(name); bytes(part.data)
    }
    val directoryAt = out.size
    parts.forEachIndexed { index, part ->
        val name = part.name.encodeToByteArray()
        u32(0x02014b50); u16(20); u16(20); u16(0); u16(part.method); u16(0); u16(0); u32(0)
        u32(part.data.size); u32(part.uncompressedSize); u16(name.size); u16(0); u16(0); u16(0); u16(0); u32(0)
        u32(offsets[index]); bytes(name)
    }
    val directorySize = out.size - directoryAt
    u32(0x06054b50); u16(0); u16(0); u16(parts.size); u16(parts.size)
    u32(directorySize); u32(directoryAt); u16(0)
    return out.toByteArray()
}
