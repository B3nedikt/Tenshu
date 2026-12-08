package org.tenshu.file.proxy

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * CS-4 against files another program wrote, with real DEFLATE: `office/fixture.docx` and
 * `office/fixture.odt` are macOS `textutil` conversions of one short synthetic page (a heading, two
 * paragraphs, a two-cell table). ⚠ A reader tested only against its own writer agrees with itself.
 */
class OfficeTextExtractorRealFilesTest {

    private val extractor = OfficeTextExtractor()

    private fun resource(name: String): ByteArray =
        checkNotNull(javaClass.classLoader.getResourceAsStream(name)) { "missing $name" }.readBytes()

    @Test
    fun aDocxAnotherProgramWrote() {
        val text = assertIs<TextExtraction.Text>(extractor.extract(resource("office/fixture.docx"), false))
        assertEquals(EXPECTED, text.text.lines().map { it.trim() }.filter { it.isNotEmpty() })
    }

    @Test
    fun anOdtAnotherProgramWrote() {
        val text = assertIs<TextExtraction.Text>(extractor.extract(resource("office/fixture.odt"), false))
        assertEquals(EXPECTED, text.text.lines().map { it.trim() }.filter { it.isNotEmpty() })
    }

    @Test
    fun aDeflateBombStopsAtThePartBudget() {
        // ⚠⚠ About 200 MiB of paragraphs deflated into a file of a few hundred KiB. Read whole, it
        // would cost the heap the file asks for; read here, it costs one part's share.
        val paragraph = "<w:p><w:r><w:t>aaaaaaaaaaaaaaaa</w:t></w:r></w:p>".encodeToByteArray()
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("word/document.xml"))
            zip.write("<w:document><w:body>".encodeToByteArray())
            repeat((200 shl 20) / paragraph.size) { zip.write(paragraph) }
            zip.write("</w:body></w:document>".encodeToByteArray())
            zip.closeEntry()
        }
        val file = out.toByteArray()
        assertTrue(file.size < extractor.maxBytes, "the bomb is ${file.size} bytes")

        val limits = mutableListOf<Int>()
        val extractor = OfficeTextExtractor(maxPartBytes = 1 shl 20, inflateRaw = { deflated, limit ->
            limits += limit
            org.tenshu.zip.inflateRaw(deflated, limit)
        })
        val text = assertIs<TextExtraction.Text>(extractor.extract(file, false))

        // ⚠⚠ The inflate itself is held to the part's share. Cut down only afterwards, the whole
        // 200 MiB would have been in memory first.
        assertEquals(listOf(1 shl 20), limits)
        assertTrue(text.truncated)
        // One MiB of XML, of which 16 bytes in 47 are text.
        assertTrue(text.text.length in 300_000..400_000, "read ${text.text.length} chars")
    }

    private companion object {
        val EXPECTED = listOf(
            "Quarterly report",
            "Invoice 4711 for the Lighthouse project, total 1.234,50 EUR.",
            "Second paragraph & an ampersand.",
            "Cell one",
            "Cell two",
        )
    }
}
