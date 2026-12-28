package app.tenshu.control.integration

import app.tenshu.control.data.ClientFolderWatcherIo
import app.tenshu.control.integration.utils.startAppIntegrationKoin
import app.tenshu.control.integration.utils.stopAppIntegrationKoin
import app.tenshu.ingest.IngestPreferences
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.koin.core.context.GlobalContext
import org.tenshu.core.TResult
import org.tenshu.core.TenshuException
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.file.system.AlreadyExistsError
import org.tenshu.core.file.system.uploadFile
import org.tenshu.file.client.fileService
import org.tenshu.preference.client.preferenceService
import org.tenshu.preference.client.setForDevice
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/** [ClientFolderWatcherIo] reads the same stored row Drive's Synced Folders switch writes. */
class FolderWatcherSwitchReadIntegrationTest {

    @Before
    fun setup() {
        startAppIntegrationKoin(clientId = "app.tenshu.drive.test")
    }

    @After
    fun tearDown() {
        stopAppIntegrationKoin()
    }

    @Test
    fun readsTheStoredSwitch_perDevice_andAnAbsentRowIsOff() = runTest {
        val client = GlobalContext.get().get<TenshuClient>()
        val io = ClientFolderWatcherIo(client, GlobalContext.get().get())

        assertEquals(false, io.backupEnabled("this-device"))

        client.preferenceService.setForDevice(IngestPreferences.AutoBackupEnabled, true, "this-device")
        assertEquals(true, io.backupEnabled("this-device"))
        assertEquals(false, io.backupEnabled("other-device"))

        client.preferenceService.setForDevice(IngestPreferences.AutoBackupEnabled, false, "this-device")
        assertEquals(false, io.backupEnabled("this-device"))
    }

    @Test
    fun anUploadTheRealmRefuses_throws_soTheWatcherRetriesIt() = runTest {
        val client = GlobalContext.get().get<TenshuClient>()
        client.fileService.defaultFileSystem.uploadFile("/", "NotAFolder", byteArrayOf(1))
        val photo = File.createTempFile("photo", ".jpg").apply {
            writeBytes(byteArrayOf(1, 2, 3))
            deleteOnExit()
        }

        assertFailsWith<TenshuException> {
            ClientFolderWatcherIo(client, GlobalContext.get().get()).upload("/NotAFolder", "photo.jpg", photo)
        }
    }

    @Test
    fun aFirstUpload_createsItsBackupFolder_andTheFileIsInTheRealm() = runTest {
        val client = GlobalContext.get().get<TenshuClient>()
        val photo = File.createTempFile("photo", ".jpg").apply {
            writeBytes(byteArrayOf(1, 2, 3))
            deleteOnExit()
        }

        ClientFolderWatcherIo(client, GlobalContext.get().get()).upload("/Backup/Mac/Stock", "photo.jpg", photo)
        // The same file on the next pass (a restart forgets what was backed up): already there, and no failure.
        ClientFolderWatcherIo(client, GlobalContext.get().get()).upload("/Backup/Mac/Stock", "photo.jpg", photo)

        // A name already in the realm is refused, which only a real first upload can cause.
        val again = client.fileService.defaultFileSystem
            .uploadFile("/Backup/Mac/Stock", "photo.jpg", byteArrayOf(9))
        assertIs<AlreadyExistsError>(assertIs<TResult.Failure<*>>(again).error)
    }
}
