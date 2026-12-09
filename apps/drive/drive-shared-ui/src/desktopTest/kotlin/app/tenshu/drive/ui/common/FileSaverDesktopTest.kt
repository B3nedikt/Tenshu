package app.tenshu.drive.ui.common

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A desktop save lands whole, and touches nothing in the folder except the file the user chose. */
class FileSaverDesktopTest {

    private val folder: File = Files.createTempDirectory("file-saver-test").toFile()
    private val source = File(folder, "source.bin").apply { writeBytes(ByteArray(4096) { it.toByte() }) }
    private val destination = File(folder, "chosen").apply { mkdir() }

    @AfterTest
    fun cleanUp() {
        folder.deleteRecursively()
    }

    @Test
    fun aSaveWritesTheFileAndLeavesNoStagingFile() {
        val target = File(destination, "report.txt")

        assertTrue(copyInto(source, target))

        assertContentEquals(source.readBytes(), target.readBytes())
        assertEquals(listOf("report.txt"), destination.list()!!.toList())
    }

    @Test
    fun aSaveReplacesTheChosenFile() {
        val target = File(destination, "report.txt").apply { writeText("old") }

        assertTrue(copyInto(source, target))

        assertContentEquals(source.readBytes(), target.readBytes())
    }

    @Test
    fun aFileThatHappensToHaveAStagingNameIsLeftAlone() {
        val unrelated = File(destination, ".report.txt.tenshu-saving").apply { writeText("someone else's") }
        val target = File(destination, "report.txt")

        assertTrue(copyInto(source, target))

        assertEquals("someone else's", unrelated.readText())
        assertContentEquals(source.readBytes(), target.readBytes())
    }

    @Test
    fun aFailedSaveKeepsTheOldFileAndLeavesNothingBehind() {
        val target = File(destination, "report.txt").apply { writeText("old") }

        assertFalse(copyInto(File(folder, "missing.bin"), target))

        assertEquals("old", target.readText())
        assertEquals(listOf("report.txt"), destination.list()!!.toList())
    }
}
