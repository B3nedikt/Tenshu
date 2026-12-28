package app.tenshu.control.bridge

import app.tenshu.linux.FuseErrno
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Linux mount's write rules (`desktop-linux-file-manager.md` §3.6, F3). */
class LinuxDriveWritesTest {

    @Test
    fun editorTempFilesAreTemporaryAndOrdinaryNamesAreNot() {
        for (name in listOf(
            ".goutputstream-ABC123", "notes.txt~", ".#notes.txt", ".notes.txt.swp", ".notes.txt.swo",
            ".~lock.report.odt#", "lu12345abc.tmp", "download.crdownload", "~\$report.docx", "file.part",
        )) assertTrue(LinuxDriveWrites.isTemporary(name), name)
        for (name in listOf("notes.txt", ".gitignore", "swap.swp.txt", "report.odt", "photo.JPG", "tmp", "partial.pdf")) {
            assertFalse(LinuxDriveWrites.isTemporary(name), name)
        }
    }

    @Test
    fun theFreedesktopTrashIsRefusedAtTheTop() {
        assertTrue(LinuxDriveWrites.isRefusedTopFolder(".Trash-1000"))
        assertTrue(LinuxDriveWrites.isRefusedTopFolder(".Trash"))
        assertFalse(LinuxDriveWrites.isRefusedTopFolder("Trash"))
        assertFalse(LinuxDriveWrites.isRefusedTopFolder(".Trash-me"))
    }

    @Test
    fun theWriteLimitIsTheUploadsOrAThirdOfTheHeap() {
        assertEquals(Int.MAX_VALUE.toLong() - 64, LinuxDriveWrites.writeLimit(maxHeap = 64L shl 30))
        assertEquals(1L shl 30, LinuxDriveWrites.writeLimit(maxHeap = 3L shl 30))
    }

    @Test
    fun pathsMoveWithTheirFolder() {
        assertEquals("/b", LinuxDriveWrites.moved("/a", "/a", "/b"))
        assertEquals("/b/x/y", LinuxDriveWrites.moved("/a/x/y", "/a", "/b"))
        assertNull(LinuxDriveWrites.moved("/ab", "/a", "/b"))
        assertEquals("/x", LinuxDriveWrites.childPath("", "x"))
        assertEquals("/a/x", LinuxDriveWrites.childPath("/a", "x"))
    }

    @Test
    fun aFullPlanIsNoSpaceAndIsNotAskedAgainByTheClock() {
        assertEquals(FuseErrno.ENOSPC, LinuxDriveWrites.errnoOf("over_quota"))
        assertEquals(FuseErrno.EEXIST, LinuxDriveWrites.errnoOf("already_exists"))
        assertEquals(FuseErrno.ENOENT, LinuxDriveWrites.errnoOf("not_found"))
        assertEquals(FuseErrno.EIO, LinuxDriveWrites.errnoOf("unavailable"))
        assertEquals(FuseErrno.EIO, LinuxDriveWrites.errnoOf("internal"))
        assertTrue(LinuxDriveWrites.isLastingRefusal("over_quota"))
        assertTrue(LinuxDriveWrites.isLastingRefusal("not_found"))
        for (code in listOf("unavailable", "internal", "already_exists")) assertFalse(LinuxDriveWrites.isLastingRefusal(code), code)
    }
}
