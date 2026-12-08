package org.tenshu.file.proxy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * How the plain-text family is decoded (`drive-content-search.md` CS-D5). ⚠ Every case here is a
 * statement about what a search can and cannot find in an old or odd text file.
 */
class PlainTextExtractorTest {

    private val extractor = PlainTextExtractor()

    private fun text(bytes: ByteArray, cutShort: Boolean = false): String =
        assertIs<TextExtraction.Text>(extractor.extract(bytes, cutShort)).text

    private fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

    @Test
    fun utf8IsDecodedWithOrWithoutItsMark() {
        assertEquals("Tōkyō 東京 😀", text("Tōkyō 東京 😀".encodeToByteArray()))
        assertEquals("marked", text(bytes(0xEF, 0xBB, 0xBF) + "marked".encodeToByteArray()))
    }

    @Test
    fun utf16IsDecodedByItsByteOrderMarkBothWays() {
        // "A€😀": 0041, 20AC, D83D DE00
        val littleEndian = bytes(0xFF, 0xFE, 0x41, 0x00, 0xAC, 0x20, 0x3D, 0xD8, 0x00, 0xDE)
        val bigEndian = bytes(0xFE, 0xFF, 0x00, 0x41, 0x20, 0xAC, 0xD8, 0x3D, 0xDE, 0x00)

        assertEquals("A€😀", text(littleEndian))
        assertEquals("A€😀", text(bigEndian))
    }

    /** A lone surrogate is not a character: it must not reach the index as half of one. */
    @Test
    fun utf16WithALoneSurrogateOrAnOddByteStillDecodes() {
        val loneHigh = bytes(0xFF, 0xFE, 0x41, 0x00, 0x3D, 0xD8, 0x42, 0x00, 0x99)

        assertEquals("A�B", text(loneHigh))
    }

    /**
     * ⚠ The lossy fallback: bytes that are not UTF-8 are read as Windows-1252, so a 1990s text
     * file is found by its words rather than refused for its age.
     */
    @Test
    fun bytesThatAreNotUtf8FallBackToWindows1252() {
        // "café – “ok”" in Windows-1252: é = E9, en dash = 96, quotes = 93 / 94.
        val legacy = bytes(0x63, 0x61, 0x66, 0xE9, 0x20, 0x96, 0x20, 0x93, 0x6F, 0x6B, 0x94)

        assertEquals("café – “ok”", text(legacy))
    }

    /** ⚠⚠ A binary file with a text name is refused, not indexed as a megabyte of noise. */
    @Test
    fun aNulByteWithNoMarkIsNotText() {
        val binary = bytes(0x89, 0x50, 0x4E, 0x47, 0x00, 0x00, 0x00, 0x0D)

        assertIs<TextExtraction.Failed>(extractor.extract(binary, cutShort = false))
    }

    @Test
    fun anEmptyFileIsEmptyTextNotAFailure() {
        assertEquals("", text(ByteArray(0)))
    }

    /**
     * ⚠⚠ A file cut at the cap can end inside a character. Without the trim, every long UTF-8
     * file with a non-ASCII character at the cut would fail strict decoding and be re-read as
     * Windows-1252 — the whole document turned to mojibake by its last byte.
     */
    @Test
    fun aCutInsideAMultiByteCharacterDoesNotTurnTheFileIntoMojibake() {
        val whole = "naïve 東京 😀".encodeToByteArray()
        for (cut in 1 until whole.size) {
            val decoded = text(whole.copyOf(cut), cutShort = true)
            assertTrue("naïve 東京 😀".startsWith(decoded), "cut at $cut gave '$decoded'")
        }
        assertTrue(assertIs<TextExtraction.Text>(extractor.extract(whole.copyOf(3), cutShort = true)).truncated)
    }

    /** The trim is for a cut only: a whole file that ends mid-sequence is simply not UTF-8. */
    @Test
    fun aWholeFileEndingMidSequenceIsNotTreatedAsCut() {
        val invalid = "abc".encodeToByteArray() + bytes(0xE6)

        assertEquals("abcæ", text(invalid, cutShort = false))
    }

    /** ⚠ Control characters are what the index marks its matches with; none may come from a file. */
    @Test
    fun controlCharactersBecomeSpacesAndLineBreaksStay() {
        val withControls = "a\u0002b\u0003c\u001Bd\te\nf\r\ng".encodeToByteArray()

        assertEquals("a b c d\te\nf\r\ng", text(withControls))
    }

    @Test
    fun whichNamesAreTextIsTheExtensionsAnswer() {
        for (name in listOf("notes.txt", "README.md", "data.CSV", "config.json", "Main.kt", "a.b.yaml")) {
            assertTrue(extractor.handles(name), name)
        }
        for (name in listOf("photo.jpg", "report.pdf", "letter.docx", "archive.zip", "noextension", ".txt.bak")) {
            assertFalse(extractor.handles(name), name)
        }
    }

    @Test
    fun theDefaultSetReadsPlainTextAndNothingElse() {
        assertIs<PlainTextExtractor>(TextExtractors.Default.forName("notes.txt"))
        assertEquals(null, TextExtractors.Default.forName("report.pdf"))
    }
}
