package org.tenshu.inference.proxy.onnx

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** The engine around its sessions, with no model loaded (`drive-content-search.md` §26.6). */
class OnnxTextRecogniserTest {

    private val root: File = Files.createTempDirectory("onnx-text-recogniser").toFile()

    @AfterTest
    fun cleanUp() {
        root.deleteRecursively()
    }

    private val files = listOf("d.onnx", "r.onnx", "dict.txt").map { File(root, it).apply { writeText("x") } }
    private val located = TextRecognitionFiles(files[0].path, files[1].path, files[2].path)

    /**
     * ⚠ The model AND how it is read: a stamp written by an older reading names another revision,
     * so a document it read is read again (§26.6: lines set vertically).
     */
    private val revision = "${TextRecognitionModel.PpOcrV5MobileLatin.revision}+reading${TextLineReading.VERSION}"

    @Test
    fun theRevisionNamesTheReadingAsWellAsTheModel() {
        val recogniser = OnnxTextRecogniser(locate = { located }, sessions = OnnxSessionFactory(create = { _, _, _ -> error("not opened") }))
        assertEquals(revision, recogniser.revision())
        assertEquals(3, TextLineReading.VERSION, "a reading change moves this, and this test with it")
    }

    /**
     * ⚠⚠ A session that will not open (no native runtime, a damaged file of the right size) is not
     * retried on every page, and the engine stops reporting a revision, so the walk reads no pixels
     * and the screen does not say this device reads scans. New files are tried again.
     */
    @Test
    fun anEngineThatWillNotOpen_isRefusedUntilItsFilesChange() {
        var opens = 0
        val recogniser = OnnxTextRecogniser(
            locate = { located },
            sessions = OnnxSessionFactory(create = { _, _, _ -> opens++; throw IllegalStateException("no runtime") }),
        )
        assertEquals(revision, recogniser.revision())

        assertFailsWith<IllegalStateException> { recogniser.read(1, 1, IntArray(1)) }
        assertFailsWith<IllegalStateException> { recogniser.read(1, 1, IntArray(1)) }

        assertEquals(1, opens, "refused once, not per page")
        assertNull(recogniser.revision())
        files[0].writeText("a new download")
        assertEquals(revision, recogniser.revision())
    }

    /** §26.11: the revision is the located version's, so version 2 landing re-reads what version 1 read. */
    @Test
    fun theRevisionIsTheLocatedVersions() {
        val classifier = File(root, "o.onnx").apply { writeText("x") }
        val oriented = located.copy(orientation = classifier.path, model = TextRecognitionModel.PpOcrV5MobileLatinOriented)
        val recogniser = OnnxTextRecogniser(locate = { oriented }, sessions = OnnxSessionFactory(create = { _, _, _ -> error("not opened") }))
        assertEquals("ppocr-v5-mobile-latin-2+reading${TextLineReading.VERSION}", recogniser.revision())
    }

    /** No files is no revision, and no reading: a failure, never an empty page (CS5-D9). */
    @Test
    fun noFiles_noRevision_andAReadFails() {
        val recogniser = OnnxTextRecogniser(locate = { null }, sessions = OnnxSessionFactory(create = { _, _, _ -> error("not opened") }))
        assertNull(recogniser.revision())
        assertFailsWith<IllegalStateException> { recogniser.read(1, 1, IntArray(1)) }
    }
}
