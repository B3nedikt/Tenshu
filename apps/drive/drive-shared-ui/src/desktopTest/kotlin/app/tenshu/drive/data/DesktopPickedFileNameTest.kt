package app.tenshu.drive.data

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A picked file reaches the upload as this OS's absolute path, so its name has to be split with this
 * OS's separator. On Windows a split on `/` left the whole `C:\...` path as the file name, and the
 * upload failed.
 */
class DesktopPickedFileNameTest {

    @Test
    fun anAbsolutePathFromThePickerYieldsOnlyTheFileName() {
        val picked = File(File(System.getProperty("java.io.tmpdir"), "Pictures"), "scratch-1.png")

        assertEquals("scratch-1.png", DesktopFilesRepositoryPlatformDelegate().getPlatformFileName(picked.absolutePath))
    }

    @Test
    fun aBareFileNameIsUnchanged() {
        assertEquals("scratch-1.png", DesktopFilesRepositoryPlatformDelegate().getPlatformFileName("scratch-1.png"))
    }
}
