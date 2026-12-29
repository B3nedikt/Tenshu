package app.tenshu.control.integration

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
import org.tenshu.core.common.storage.AppUploadStaging
import org.tenshu.core.file.system.replaceSourceFile
import org.tenshu.core.file.system.uploadSourceFile
import org.tenshu.file.client.fileService
import org.tenshu.file.proxy.OfferedSourceFiles
import java.nio.file.Files
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The desktop's upload by name through **Control's own module graph and client**, which is how
 * the Finder bridge calls it (`file-streaming-upload.md` §6e).
 *
 * ⚠⚠ The ops' client half needs a `FileUploader` from the graph and throws with none, before
 * the op is sent. Drive's harness has Drive's; only this graph shows whether Control has one.
 */
class UploadByNameIntegrationTest {

    @Before
    fun setup() {
        startAppIntegrationKoin(clientId = "app.tenshu.drive.test")
    }

    @After
    fun tearDown() {
        stopAppIntegrationKoin()
    }

    @Test
    fun controlsOwnClient_uploadsAndReplacesAFileOfferedByName() {
        val koin = GlobalContext.get()
        val fileSystem = koin.get<TenshuClient>().fileService.defaultFileSystem
        val offered = koin.get<OfferedSourceFiles>()
        val source = Files.createTempFile("upload-by-name", ".bin")
        try {
            val first = ByteArray(300_000) { (it % 97).toByte() }
            Files.write(source, first)
            val uploaded = runBlocking {
                offered.offering("upload-0001", { Files.newByteChannel(source) }) {
                    fileSystem.uploadSourceFile("/", "film.bin", uri = "upload-0001")
                }
            }
            assertTrue(uploaded is TResult.Success, "$uploaded")
            assertTrue(first.contentEquals(koin.get<FileDatabase>().readBytes("/film.bin")?.get()))

            val second = ByteArray(200_000) { (it % 89).toByte() }
            Files.write(source, second)
            val replaced = runBlocking {
                offered.offering("upload-0002", { Files.newByteChannel(source) }) {
                    fileSystem.replaceSourceFile("/", "film.bin", uri = "upload-0002")
                }
            }
            assertTrue(replaced is TResult.Success, "$replaced")
            assertTrue(second.contentEquals(koin.get<FileDatabase>().readBytes("/film.bin")?.get()))
        } finally {
            Files.deleteIfExists(source)
        }
    }

    /**
     * What another app does (`AppUploadStaging`): it stages a copy and sends the name. The proxy
     * opens it from the directory, and removes it when the upload is over.
     */
    @Test
    fun aFileAnAppStaged_isUploadedByItsName_andTheStagedCopyIsRemoved() {
        val koin = GlobalContext.get()
        val fileSystem = koin.get<TenshuClient>().fileService.defaultFileSystem
        val staging = koin.get<AppUploadStaging>()
        val source = Files.createTempFile("picked", ".bin")
        try {
            val bytes = ByteArray(300_000) { (it % 83).toByte() }
            Files.write(source, bytes)
            val name = staging.stage(source)

            val uploaded = runBlocking { fileSystem.uploadSourceFile("/", "picked.bin", uri = name) }

            assertTrue(uploaded is TResult.Success, "$uploaded")
            assertTrue(bytes.contentEquals(koin.get<FileDatabase>().readBytes("/picked.bin")?.get()))
            assertNull(staging.open(name), "consumed")

            // The name again, a path, and a name that was never staged: nothing to open.
            for (uri in listOf(name, source.toString(), "../${source.fileName}", "00000000-0000-0000-0000-000000000000")) {
                val refused = runCatching { runBlocking { fileSystem.uploadSourceFile("/", "other.bin", uri = uri) } }
                assertTrue(refused.isFailure || refused.getOrNull() is TResult.Failure<*>, "'$uri' was uploaded")
            }
            assertNull(koin.get<FileDatabase>().readBytes("/other.bin"))
        } finally {
            Files.deleteIfExists(source)
        }
    }

    @Test
    fun aStagedFileWhoseUploadIsRefused_isRemovedToo() {
        val koin = GlobalContext.get()
        val fileSystem = koin.get<TenshuClient>().fileService.defaultFileSystem
        val staging = koin.get<AppUploadStaging>()
        val source = Files.createTempFile("picked", ".bin")
        try {
            Files.write(source, ByteArray(1_000))
            runBlocking { fileSystem.uploadSourceFile("/", "picked.bin", uri = staging.stage(source)) }
            val again = staging.stage(source)

            val refused = runCatching { runBlocking { fileSystem.uploadSourceFile("/", "picked.bin", uri = again) } }

            assertTrue(refused.isFailure || refused.getOrNull() is TResult.Failure<*>, "the name is taken")
            assertNull(staging.open(again))
        } finally {
            Files.deleteIfExists(source)
        }
    }
}
