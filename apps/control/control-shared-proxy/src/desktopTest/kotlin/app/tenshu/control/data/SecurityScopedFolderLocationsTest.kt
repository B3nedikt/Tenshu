package app.tenshu.control.data

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SecurityScopedFolderLocationsTest {
    @Test
    fun sandboxedControl_opensAtTheUsersPictures_notItsContainers() {
        assertEquals(
            "/Users/someone/Pictures",
            SecurityScopedFolderLocations.picturesDirectory(
                "/Users/someone/Library/Containers/app.tenshu.control/Data",
            ),
        )
    }

    @Test
    fun unsandboxedControl_opensAtHomePictures() {
        assertEquals(
            "/Users/someone/Pictures",
            SecurityScopedFolderLocations.picturesDirectory("/Users/someone/"),
        )
    }

    @Test
    fun theMountAndEverythingInsideIt_areRefused() {
        val mount = "/Users/someone/Library/CloudStorage/TenshuDrive-TenshuDrive"
        assertTrue(SecurityScopedFolderLocations.isOwnDriveLocation(mount))
        assertTrue(SecurityScopedFolderLocations.isOwnDriveLocation("$mount/Backup/Mac/Photos"))
        assertTrue(SecurityScopedFolderLocations.isOwnDriveLocation(mount.lowercase()))
    }

    @Test
    fun aSymlinkIntoTheMount_isRefused() {
        val root = Files.createTempDirectory("own-drive").toFile()
        try {
            val inside = root.resolve("Library/CloudStorage/TenshuDrive-TenshuDrive/Photos")
            inside.mkdirs()
            val link = root.resolve("Holiday").toPath()
            // ⚠ Windows lets only an elevated or Developer Mode account create a symlink; without
            // that the test is skipped, and still runs on macOS and in CI.
            val made = try {
                Files.createSymbolicLink(link, inside.toPath())
                true
            } catch (_: java.nio.file.FileSystemException) {
                false
            }
            org.junit.Assume.assumeTrue("this account cannot create symbolic links", made)
            assertTrue(SecurityScopedFolderLocations.isOwnDriveLocation(link.toString()))
        } finally {
            root.deleteRecursively()
        }
    }

    /** A folder not created yet below a link into the mount: `toRealPath` cannot resolve it, `canonicalPath` can. */
    @Test
    fun aMissingFolderBelowASymlinkIntoTheMount_isRefused() {
        val root = Files.createTempDirectory("own-drive").toFile()
        try {
            val inside = root.resolve("Library/CloudStorage/TenshuDrive-TenshuDrive/Photos")
            inside.mkdirs()
            val link = root.resolve("Holiday").toPath()
            val made = try {
                Files.createSymbolicLink(link, inside.toPath())
                true
            } catch (_: java.nio.file.FileSystemException) {
                false
            }
            org.junit.Assume.assumeTrue("this account cannot create symbolic links", made)
            assertTrue(SecurityScopedFolderLocations.isOwnDriveLocation(link.resolve("not-yet").toString()))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun otherFolders_includingLookalikes_areAccepted() {
        listOf(
            "/Users/Shared/Stock",
            "/Users/someone/Library/CloudStorage/OneDrive-Personal/Photos",
            "/Users/someone/Library/CloudStorage/TenshuDriveExport/Photos",
            "/Users/someone/Pictures/TenshuDrive-TenshuDrive",
        ).forEach { assertFalse(SecurityScopedFolderLocations.isOwnDriveLocation(it), it) }
    }
}
