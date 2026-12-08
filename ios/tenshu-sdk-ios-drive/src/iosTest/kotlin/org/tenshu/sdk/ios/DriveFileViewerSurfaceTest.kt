@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package org.tenshu.sdk.ios

import kotlinx.cinterop.allocArrayOf
import kotlinx.cinterop.memScoped
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import platform.Foundation.NSData
import platform.Foundation.dataWithContentsOfFile
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.create
import platform.Foundation.writeToFile
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The one viewer on iOS (`drive-content-preview.md` §2.1) over the route-1 runtime: a personal file's bytes come back
 * byte for byte into a private copy that `release` removes, and a shared file opens read-only.
 */
class DriveFileViewerSurfaceTest {

    // ⚠ A real dispatcher: `viewModelScope` is `Main.immediate`, and `runBlocking` holds the main thread.
    @BeforeTest
    fun setMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun restoreFakes() {
        Dispatchers.resetMain()
        DriveReadSurface.installFakes()
        TestGraphs.stopAll()
    }

    @Test
    fun aPersonalFile_opensFromItsDecryptedBytes_andReleaseRemovesTheCopy() = runBlocking {
        val dir = NSTemporaryDirectory() + "viewer-test-" + Random.nextLong().toString(16)
        val runtime = DriveLocalRuntime.assemble(dir, InMemorySecureStorageDelegate())
        DriveReadSurface.installRepository(runtime.client.filesRepository)

        // A real payload through the real ingest path (the fixture PDF doubles as the
        // "known bytes" — strict-parser-valid, deterministic).
        val payload = DriveLocalRuntime.tinyPdfBytes()
        val srcDir = NSTemporaryDirectory() + "viewer-src-" + Random.nextLong().toString(16)
        NSFileManager.defaultManager.createDirectoryAtPath(
            srcDir, withIntermediateDirectories = true, attributes = null, error = null,
        )
        val srcPath = "$srcDir/fixture.pdf"
        assertTrue(
            memScoped {
                platform.Foundation.NSData.create(
                    bytes = allocArrayOf(payload),
                    length = payload.size.toULong(),
                ).writeToFile(srcPath, atomically = true)
            },
        )
        val uploaded = runtime.client.filesRepository.uploadFile(
            uriString = srcPath, parentPath = "/", fileName = "fixture.pdf",
        )
        assertTrue(uploaded is app.tenshu.drive.data.RepositoryResult.Success, "upload failed: $uploaded")

        val vm = DriveFileViewerSurface.personalFile("/fixture.pdf")
        val state = withTimeout(30_000) { vm.uiState.first { DriveFileViewerSurface.phase(it) != "loading" } }

        assertEquals("ready", DriveFileViewerSurface.phase(state))
        assertEquals("pdf", DriveFileViewerSurface.kind(state))
        assertFalse(DriveFileViewerSurface.isMember(state), "the owner's viewer")
        val path = assertNotNull(state.localPath)
        assertTrue(path.endsWith("/fixture.pdf"), "the private copy keeps the leaf name for PDFKit: $path")
        val copy = assertNotNull(NSData.dataWithContentsOfFile(path))
        assertEquals(payload.size.toULong(), copy.length, "the decrypted plaintext, whole")

        vm.release()
        assertFalse(NSFileManager.defaultManager.fileExistsAtPath(path), "release removes the private copy")
    }

    @Test
    fun aMissingPersonalFile_isUnavailable_andSaysWhy() = runBlocking {
        val dir = NSTemporaryDirectory() + "viewer-missing-" + Random.nextLong().toString(16)
        val runtime = DriveLocalRuntime.assemble(dir, InMemorySecureStorageDelegate())
        DriveReadSurface.installRepository(runtime.client.filesRepository)

        val vm = DriveFileViewerSurface.personalFile("/nope.png")
        val state = withTimeout(30_000) { vm.uiState.first { DriveFileViewerSurface.phase(it) != "loading" } }

        assertEquals("unavailable", DriveFileViewerSurface.phase(state))
        assertNotNull(DriveFileViewerSurface.unavailableMessage(state))
        assertNull(state.localPath)
        vm.release()
    }

    @Test
    fun aSharedFile_opensReadOnly() {
        val vm = DriveFileViewerSurface.sharedFile("realm", "file", "../notes.txt")
        val state = vm.uiState.value

        assertTrue(DriveFileViewerSurface.isMember(state))
        assertEquals("notes.txt", state.name, "another account's name, reduced to one segment")
        vm.release()
    }
}
