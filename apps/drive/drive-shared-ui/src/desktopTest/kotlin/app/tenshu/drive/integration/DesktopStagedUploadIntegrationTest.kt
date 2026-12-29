package app.tenshu.drive.integration

import app.tenshu.drive.data.DesktopFilesRepositoryPlatformDelegate
import app.tenshu.drive.integration.utils.AppIntegrationKoin
import app.tenshu.drive.integration.utils.startAppIntegrationKoin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.koin.dsl.module
import org.tenshu.core.TResult
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.storage.AppUploadStaging
import org.tenshu.core.file.system.AlreadyExistsError
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Drive on the desktop hands Control a file by staging it (`file-streaming-upload.md` §6f):
 * the delegate's uploads through a whole proxy, and what they leave in the staging
 * directory, which is nothing.
 */
class DesktopStagedUploadIntegrationTest {

    private lateinit var appKoin: AppIntegrationKoin
    private val stagingDir = Files.createTempDirectory("drive-staged").toFile()
    private val picked = File.createTempFile("picked", ".bin")

    /** As in production: Drive's instance and the proxy's are two, over one directory. */
    private val delegate = DesktopFilesRepositoryPlatformDelegate { AppUploadStaging(stagingDir) }

    private fun stored(path: String) = appKoin.koin.get<FileDatabase>().readBytes(path)?.get()
    private fun staged() = stagingDir.list().orEmpty().toList()
    private fun bytes(seed: Int, size: Int = 300_000) = ByteArray(size) { ((it + seed) % 251).toByte() }

    @Before
    fun setup() {
        appKoin = startAppIntegrationKoin(
            clientId = "app.tenshu.drive.test",
            additionalModules = listOf(module { single { AppUploadStaging(stagingDir) } }),
        )
    }

    @After
    fun tearDown() {
        picked.delete()
        stagingDir.deleteRecursively()
        appKoin.stop()
    }

    @Test
    fun anUpload_andAReplace_reachTheRealm_fromAStagedCopy() = runBlocking {
        picked.writeBytes(bytes(1))
        val uploaded = delegate.uploadPlatformFile(appKoin.client, "/", "film.bin", picked.absolutePath)
        assertTrue(uploaded is TResult.Success, "$uploaded")
        assertTrue(bytes(1).contentEquals(stored("/film.bin")))

        picked.writeBytes(bytes(2, size = 200_000))
        val replaced = delegate.replacePlatformFile(appKoin.client, "/", "film.bin", picked.absolutePath)
        assertTrue(replaced is TResult.Success, "$replaced")
        assertTrue(bytes(2, size = 200_000).contentEquals(stored("/film.bin")))

        assertEquals(emptyList(), staged(), "nothing staged outlives its upload")
    }

    @Test
    fun anUploadThatIsRefused_leavesNothingStaged() = runBlocking {
        picked.writeBytes(bytes(5))
        delegate.uploadPlatformFile(appKoin.client, "/", "twice.bin", picked.absolutePath)

        val again = delegate.uploadPlatformFile(appKoin.client, "/", "twice.bin", picked.absolutePath)

        // ⚠ By its type: Drive's "replace or keep both?" hangs on it, and the fallback must not take it for an old Control.
        assertIs<AlreadyExistsError>(assertIs<TResult.Failure<*>>(again).error)
        assertEquals(emptyList(), staged())
    }

    /**
     * ⚠⚠ Drive and Control update apart. A Control that cannot take the name answers as this
     * proxy does for a name it cannot find (its staging is another directory): the file still
     * arrives, as bytes.
     */
    @Test
    fun aControlThatCannotTakeTheName_getsTheBytes() = runBlocking {
        val elsewhere = Files.createTempDirectory("drive-staged-elsewhere").toFile()
        val delegate = DesktopFilesRepositoryPlatformDelegate { AppUploadStaging(elsewhere) }
        try {
            picked.writeBytes(bytes(7))
            val uploaded = delegate.uploadPlatformFile(appKoin.client, "/", "old.bin", picked.absolutePath)
            assertTrue(uploaded is TResult.Success, "$uploaded")
            assertTrue(bytes(7).contentEquals(stored("/old.bin")))

            picked.writeBytes(bytes(8))
            val replaced = delegate.replacePlatformFile(appKoin.client, "/", "old.bin", picked.absolutePath)
            assertTrue(replaced is TResult.Success, "$replaced")
            assertTrue(bytes(8).contentEquals(stored("/old.bin")))

            assertEquals(emptyList(), elsewhere.list().orEmpty().toList())
        } finally {
            elsewhere.deleteRecursively()
        }
    }

    /** A package is a directory: it fails as a source that cannot be read, before anything is sent. */
    @Test
    fun aPackage_isNotStaged() = runBlocking {
        val deck = Files.createTempDirectory("Deck.key").toFile()
        try {
            assertTrue(runCatching { delegate.uploadPlatformFile(appKoin.client, "/", "Deck.key", deck.absolutePath) }.isFailure)
            assertEquals(emptyList(), staged())
        } finally {
            deck.deleteRecursively()
        }
    }

    /** ⚠ Outside a task, and where each cancel lands is left to the scheduler: it pins the copy's removal alone. */
    @Test
    fun aCancelledUpload_leavesNothingStaged() = runBlocking {
        picked.writeBytes(bytes(6))

        for (attempt in 0 until 20) {
            val upload = launch(Dispatchers.Default) {
                delegate.uploadPlatformFile(appKoin.client, "/", "gone-$attempt.bin", picked.absolutePath)
            }
            repeat(attempt) { yield() }
            upload.cancelAndJoin()
        }

        // An abandoned copy finishes on its own thread and is discarded there.
        // wall-clock: a real file copy on another thread, bounded at five seconds
        withTimeoutOrNull(5_000) { while (staged().isNotEmpty()) delay(20) }
        assertEquals(emptyList(), staged())
    }

    @Test
    fun aFileThatIsNotThere_isNotStaged() = runBlocking {
        val missing = File(stagingDir.parentFile, "no-such-file.bin").absolutePath

        assertTrue(runCatching { delegate.uploadPlatformFile(appKoin.client, "/", "x.bin", missing) }.isFailure)
        assertEquals(emptyList(), staged())
    }
}
