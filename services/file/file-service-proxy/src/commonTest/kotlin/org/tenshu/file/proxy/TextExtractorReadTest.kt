package org.tenshu.file.proxy

import org.tenshu.core.TByteArray
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.proxy.InMemoryFileDatabase
import org.tenshu.file.test.FakeTextExtractor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * [readAndExtract] — the size cap, and the four different things reading a document can come to.
 * ⚠⚠ An extractor parses untrusted bytes inside the proxy, so what happens when it fails is the
 * contract, not an edge case.
 */
class TextExtractorReadTest {

    private val files = InMemoryFileDatabase()

    /** Counts whole-file reads, so the cap can be shown to be a ranged read. */
    private class CountingReads(val inner: FileDatabase) : FileDatabase by inner {
        var wholeReads = 0
        var rangedBytes = 0
        override fun readBytes(filePath: String): TByteArray? {
            wholeReads++
            return inner.readBytes(filePath)
        }

        override fun readBytesRange(filePath: String, offset: Long, length: Int): ByteArray? =
            inner.readBytesRange(filePath, offset, length).also { rangedBytes += it?.size ?: 0 }
    }

    @Test
    fun aLocalFileIsReadAndExtracted() {
        files.writeRawByteArray("/a.fake", "apricots".encodeToByteArray())

        val text = assertIs<IndexText.Extracted>(FakeTextExtractor().readAndExtract(files, "/a.fake"))

        assertEquals("apricots", text.text)
        assertEquals(TextKind.TEXT_LAYER, text.kind)
        assertEquals(false, text.truncated)
    }

    /** ⚠⚠ Never fetched: a file stored only on the relay is counted by the pass and left there. */
    @Test
    fun aFileWhoseBytesAreNotHereIsNotOnDeviceAndTheExtractorIsNotAsked() {
        val extractor = FakeTextExtractor()

        assertIs<IndexText.NotOnDevice>(extractor.readAndExtract(files, "/relay-only.fake"))
        assertTrue(extractor.calls.isEmpty())
    }

    /**
     * ⚠⚠ The cap is applied BEFORE the read: the extractor sees at most `maxBytes`, the file is
     * never read whole, and the result says it was cut.
     */
    @Test
    fun aFileLongerThanTheCapIsReadUpToItAndMarkedTruncated() {
        val counting = CountingReads(files)
        files.writeRawByteArray("/long.fake", ByteArray(10_000) { 'a'.code.toByte() })
        val extractor = FakeTextExtractor(maxBytes = 64)

        val text = assertIs<IndexText.Extracted>(extractor.readAndExtract(counting, "/long.fake"))

        assertEquals(64, text.text.length)
        assertTrue(text.truncated)
        assertEquals(listOf(64 to true), extractor.calls)
        assertEquals(0, counting.wholeReads, "the whole file was read to index its first 64 bytes")
        assertEquals(64, counting.rangedBytes)
    }

    /** A store whose ranged read ignores its length must still not hand a parser more than the cap. */
    @Test
    fun aStoreThatReturnsMoreThanAskedIsCutToTheCap() {
        val generous = object : FileDatabase by files {
            override fun readBytesRange(filePath: String, offset: Long, length: Int): ByteArray? =
                files.readBytes(filePath)?.get()
        }
        files.writeRawByteArray("/long.fake", ByteArray(10_000) { 'a'.code.toByte() })
        val extractor = FakeTextExtractor(maxBytes = 64)

        extractor.readAndExtract(generous, "/long.fake")

        assertEquals(listOf(64 to true), extractor.calls)
    }

    @Test
    fun aFileExactlyAtTheCapIsNotTruncated() {
        files.writeRawByteArray("/exact.fake", ByteArray(64) { 'a'.code.toByte() })

        val text = assertIs<IndexText.Extracted>(FakeTextExtractor(maxBytes = 64).readAndExtract(files, "/exact.fake"))

        assertEquals(false, text.truncated)
    }

    /** A read that throws says nothing about the content, so it must not be remembered against it. */
    @Test
    fun aReadThatThrowsIsAReadFailureNotAnExtractorFailure() {
        val failing = object : FileDatabase by files {
            override fun readBytesRange(filePath: String, offset: Long, length: Int): ByteArray? = error("EIO")
        }
        files.writeRawByteArray("/a.fake", "apricots".encodeToByteArray())

        assertIs<IndexText.ReadFailed>(FakeTextExtractor().readAndExtract(failing, "/a.fake"))
    }

    @Test
    fun anExtractorsFailureIsAFailure() {
        files.writeRawByteArray("/a.fake", "unreadable".encodeToByteArray())
        val extractor = FakeTextExtractor().apply { failOn += "unreadable" }

        assertIs<IndexText.Failed>(extractor.readAndExtract(files, "/a.fake"))
    }

    /** ⚠⚠ An extractor that throws on a hostile file costs one failed document, never a pass. */
    @Test
    fun anExtractorThatThrowsIsAFailureNotAThrow() {
        files.writeRawByteArray("/a.fake", "hostile".encodeToByteArray())
        val extractor = FakeTextExtractor().apply { throwOn += "hostile" }

        assertIs<IndexText.Failed>(extractor.readAndExtract(files, "/a.fake"))
    }

    @Test
    fun theRealPlainTextExtractorReadsARealFile() {
        files.writeRawByteArray("/notes.txt", "Tōkyō 東京".encodeToByteArray())

        val text = assertIs<IndexText.Extracted>(PlainTextExtractor().readAndExtract(files, "/notes.txt"))

        assertEquals("Tōkyō 東京", text.text)
    }
}
