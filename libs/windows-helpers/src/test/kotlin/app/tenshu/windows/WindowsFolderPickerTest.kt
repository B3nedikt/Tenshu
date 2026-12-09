package app.tenshu.windows

import org.junit.Assume.assumeTrue
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class WindowsFolderPickerTest {

    private val isWindows = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)

    @Test
    fun theRealDialogCanOnlyChooseFileSystemFolders() {
        assumeTrue("needs Windows: the shell's IFileOpenDialog", isWindows)
        val options = assertNotNull(WindowsFolderPicker.configuredOptions())
        assertTrue(options and FOS_PICKFOLDERS != 0, "the dialog must pick folders, not files")
        assertTrue(options and FOS_FORCEFILESYSTEM != 0, "the dialog must return a real path")
    }

    @Test
    fun theImagePickerStartsInPicturesTheFirstTime() {
        val home = Files.createTempDirectory("upload-start").toFile()
        val pictures = home.resolve("Pictures").apply { mkdir() }
        assertEquals(pictures.path, WindowsUploadStartDirectory.resolve(lastUsed = null, home = home.path))
    }

    @Test
    fun theImagePickerReturnsToTheFolderLastUsed() {
        val home = Files.createTempDirectory("upload-start").toFile()
        home.resolve("Pictures").mkdir()
        val last = home.resolve("Holiday").apply { mkdir() }
        assertEquals(last.path, WindowsUploadStartDirectory.resolve(last.path, home.path))
    }

    @Test
    fun aDeletedLastFolderFallsBackToPicturesThenHome() {
        val home = Files.createTempDirectory("upload-start").toFile()
        val gone = home.resolve("Gone").path
        assertEquals(home.path, WindowsUploadStartDirectory.resolve(gone, home.path))
        val pictures = home.resolve("Pictures").apply { mkdir() }
        assertEquals(pictures.path, WindowsUploadStartDirectory.resolve(gone, home.path))
    }

    private companion object {
        const val FOS_PICKFOLDERS = 0x20
        const val FOS_FORCEFILESYSTEM = 0x40
    }
}
