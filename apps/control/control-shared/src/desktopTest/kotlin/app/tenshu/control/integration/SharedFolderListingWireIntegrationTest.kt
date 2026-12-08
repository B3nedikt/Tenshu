package app.tenshu.control.integration

import app.tenshu.control.integration.utils.startAppIntegrationKoin
import app.tenshu.control.integration.utils.stopAppIntegrationKoin
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test
import org.tenshu.core.TResult
import org.tenshu.core.collection.list.toList
import org.tenshu.core.file.shared.SharedFile
import org.tenshu.core.file.shared.SharedFileMetadata
import org.tenshu.core.file.shared.SharedFileRow
import org.tenshu.core.file.system.createFolder
import org.tenshu.core.file.system.listSharedFolder
import org.tenshu.core.file.system.shareFolderIntoRealm
import org.tenshu.core.file.system.uploadFile
import org.tenshu.file.client.fileService
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * `listSharedFolder` across the client wire (`BinarySerializer`), the way Drive reaches Control: each row arrives
 * as an entity that still carries its size and date (`drive-shared-placements.md` §4.3, PL1b).
 *
 * ⚠ The proxy-side tests call the op in-process, where an entity is handed over by reference; only this one proves
 * the slots survive the encoding, and that a client reads the rows through [SharedFileRow].
 */
class SharedFolderListingWireIntegrationTest {

    @After
    fun tearDown() = stopAppIntegrationKoin()

    @Test
    fun aListedFile_arrivesWithItsSizeAndDate(): Unit = runBlocking {
        val client = startAppIntegrationKoin()
        val fs = client.fileService.defaultFileSystem
        assertTrue(fs.createFolder("/trip") is TResult.Success<*>)
        assertTrue(fs.uploadFile("/trip", "a.txt", byteArrayOf(1, 2, 3, 4)) is TResult.Success<*>)
        val shared = fs.shareFolderIntoRealm("/trip", REALM)
        assertTrue(shared is TResult.Success<*>, "share failed: $shared")

        val wrapper = assertNotNull(
            (fs.listSharedFolder(REALM, SharedFile.ROOT_PARENT) as TResult.Success).value?.toList()
                ?.firstNotNullOfOrNull(SharedFileRow::of),
            "the realm root lists the shared folder",
        )
        assertEquals("trip", wrapper.name)
        assertEquals(SharedFileMetadata.NONE, wrapper.metadata, "a folder carries none")

        val file = assertNotNull(
            (fs.listSharedFolder(REALM, wrapper.fileId) as TResult.Success).value?.toList()
                ?.mapNotNull(SharedFileRow::of)?.singleOrNull { it.name == "a.txt" },
            "the shared folder lists its file",
        )
        assertEquals(4L, file.metadata.size, "⚠⚠ the size crosses the wire")
        assertNotNull(file.metadata.modifiedAt, "and the date")
    }

    private companion object {
        const val REALM = "realm-wire-1"
    }
}
