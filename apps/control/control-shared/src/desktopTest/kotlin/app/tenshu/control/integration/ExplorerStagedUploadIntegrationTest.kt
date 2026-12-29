package app.tenshu.control.integration

import app.tenshu.control.bridge.ExplorerUploadStaging
import app.tenshu.control.bridge.readEntityItem
import app.tenshu.control.integration.utils.startAppIntegrationKoin
import app.tenshu.control.integration.utils.stopAppIntegrationKoin
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.koin.core.context.GlobalContext
import org.tenshu.core.TResult
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.file.system.uploadSourceFile
import org.tenshu.file.client.fileService
import org.tenshu.file.proxy.OfferedSourceFiles
import java.nio.file.Files
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The Explorer folder's upload (`file-streaming-upload.md` §6m) through **Control's own module graph and client**: the
 * staged copy is offered by name for its one upload, read by range by the desktop op, and the row's content hash is the
 * one folded while the copy was made (which is what decides "already there" and marks the file in sync).
 */
class ExplorerStagedUploadIntegrationTest {

    private val dir = Files.createTempDirectory("explorer-staging")

    @Before
    fun setup() {
        startAppIntegrationKoin(clientId = "app.tenshu.drive.test")
    }

    @After
    fun tearDown() {
        stopAppIntegrationKoin()
        dir.toFile().deleteRecursively()
    }

    @Test
    fun aStagedCopy_isUploadedAndReplacedByName_withTheHashFoldedWhileCopying() {
        val koin = GlobalContext.get()
        val fileSystem = koin.get<TenshuClient>().fileService.defaultFileSystem
        val offered = koin.get<OfferedSourceFiles>()
        val staging = ExplorerUploadStaging(dir)

        val first = ByteArray(3 * 1024 * 1024 + 5) { (it % 97).toByte() }
        val staged = staging.stage(reader(first))
        val uploaded = runBlocking { staging.upload(fileSystem, offered, staged, "/", "edit.bin", modifiedAtMillis = 1_700_000_000_000L) }
        assertTrue(uploaded is TResult.Success, "$uploaded")
        assertContentEquals(first, koin.get<FileDatabase>().readBytes("/edit.bin")?.get())
        assertEquals(staged.hash, runBlocking { fileSystem.readEntityItem("/edit.bin") }.contentHash)

        // The name was offered for that one upload only.
        val again = runCatching { runBlocking { fileSystem.uploadSourceFile("/", "other.bin", uri = staged.name) } }
        assertTrue(again.isFailure || again.getOrNull() is TResult.Failure<*>, "a spent staging name was uploaded")
        staging.discard(staged)

        val second = ByteArray(1_000_000) { (it % 89).toByte() }
        val edit = staging.stage(reader(second))
        val replaced = runBlocking { staging.replace(fileSystem, offered, edit, "/", "edit.bin") }
        assertTrue(replaced is TResult.Success, "$replaced")
        assertContentEquals(second, koin.get<FileDatabase>().readBytes("/edit.bin")?.get())
        assertEquals(edit.hash, runBlocking { fileSystem.readEntityItem("/edit.bin") }.contentHash)
        staging.discard(edit)
    }

    private fun reader(bytes: ByteArray): (ByteArray) -> Int {
        var at = 0
        return { into ->
            if (at == bytes.size) -1
            else minOf(into.size, bytes.size - at).also { n ->
                bytes.copyInto(into, 0, at, at + n)
                at += n
            }
        }
    }
}
