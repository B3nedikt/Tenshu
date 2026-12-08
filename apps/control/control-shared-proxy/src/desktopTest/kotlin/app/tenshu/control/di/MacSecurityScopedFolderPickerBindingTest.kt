package app.tenshu.control.di

import app.tenshu.control.data.SecurityScopedGrantStore
import kotlinx.coroutines.test.runTest
import org.tenshu.core.ingest.SecurityScopedFolderGrant
import org.tenshu.ingest.proxy.SecurityScopedFolderPick
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MacSecurityScopedFolderPickerBindingTest {
    private val root: File = Files.createTempDirectory("picker-binding").toFile()
    private val grantsDir = root.resolve("grants")
    private val store = SecurityScopedGrantStore(grantsDir)

    @AfterTest
    fun tearDown() {
        root.deleteRecursively()
    }

    /** The fake bookmark's bytes are the folder path, so "resolving" it needs no AppKit. */
    private fun binding(picked: String?, onPresent: (String) -> Unit = {}) =
        MacSecurityScopedFolderPickerBinding(
            store = store,
            userHome = "/Users/someone/Library/Containers/app.tenshu.control/Data",
            presentPanel = { directory -> onPresent(directory); picked },
            createBookmark = { it.encodeToByteArray() },
            withGrantedPath = { bookmark, read -> read(bookmark.decodeToString()) },
        )

    @Test
    fun thePanelOpensAtTheUsersPictures() = runTest {
        var opened: String? = null
        binding(picked = null) { opened = it }.pick()
        assertEquals("/Users/someone/Pictures", opened)
    }

    @Test
    fun choosingTenshusOwnLocation_isRefused_andStoresNoBookmark() = runTest {
        val pick = binding("/Users/someone/Library/CloudStorage/TenshuDrive-TenshuDrive/Backup").pick()

        assertEquals(SecurityScopedFolderPick.RefusedOwnDrive, pick)
        assertTrue(grantsDir.listFiles().orEmpty().isEmpty(), "a refused folder left a grant behind")
    }

    @Test
    fun theCountIsTheImagesBackupWouldTake() = runTest {
        val folder = root.resolve("Stock").apply { mkdirs() }
        repeat(11) { folder.resolve("photo$it.jpg").writeText("x") }
        folder.resolve("notes.txt").writeText("x")
        folder.resolve("clip.mp4").writeText("x")
        folder.resolve("nested").mkdirs()
        folder.resolve("nested/deep.jpg").writeText("x")

        val subject = binding(folder.path)
        val grant = assertIs<SecurityScopedFolderPick.Granted>(subject.pick()).grant

        assertEquals(11, subject.count(grant))
    }

    @Test
    fun aFolderThatCannotBeListed_isUnknown_notEmpty() = runTest {
        val subject = binding(root.resolve("gone").path)
        val grant = assertIs<SecurityScopedFolderPick.Granted>(subject.pick()).grant

        assertNull(subject.count(grant))
    }

    @Test
    fun anUnknownGrant_isUnknown() = runTest {
        val stranger = SecurityScopedFolderGrant.encode("0".repeat(32), "Elsewhere")
        assertNull(binding(null).count(stranger))
        assertNull(binding(null).count("/Users/someone/Pictures"))
    }
}
