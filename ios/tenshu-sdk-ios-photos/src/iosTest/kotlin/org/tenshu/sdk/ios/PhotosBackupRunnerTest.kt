package org.tenshu.sdk.ios

import app.tenshu.ingest.backup.MediaAccess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.stringWithContentsOfFile
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Who runs the photo-library backup on an iPhone with Photos on it
 * (`photos-ios-standalone-library.md` §6): Drive while it is installed, Photos while it is not, and
 * Photos builds no engine, so reads no photo, until the photo-library question was answered.
 *
 * ⚠ The graph is Photos' real one over a temp replica; "Drive is installed" and the grant are the
 * seams Swift and PhotoKit fill on a phone.
 */
class PhotosBackupRunnerTest {

    @BeforeTest
    fun redirectMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun restore() {
        PhotosBackup.resetForTests()
        Dispatchers.resetMain()
        TestGraphs.stopAll()
    }

    private fun installed(): PhotosLocalRuntime.Assembly {
        val replica = NSTemporaryDirectory() + "photos-backup-runner-" + Random.nextLong().toString(16)
        val assembly = PhotosLocalRuntime.assemble(
            replicaDirectory = replica,
            secureStorage = InMemorySecureStorageDelegate(),
            inferenceRoot = "$replica-inference",
        )
        PhotosBackup.attach(assembly.tenshuClient, assembly.koin, assembly.scope)
        return assembly
    }

    @Test
    fun untilSwiftHasAnswered_theBackupIsDrives_andPhotosBuildsNoEngine() {
        PhotosBackup.libraryAccess = { MediaAccess.FULL }

        installed()

        assertEquals(PhotosBackup.Runner.DRIVE, PhotosBackup.observeRunner().value)
        assertNull(PhotoBackupSurface.controllerOrNull())
    }

    @Test
    fun driveInstalled_photosShowsTheSwitchAndBuildsNoEngine(): Unit = runBlocking {
        PhotosBackup.libraryAccess = { MediaAccess.FULL }
        PhotosBackup.installDriveProbe { true }

        installed()

        assertEquals("drive", PhotosBackup.runnerName())
        assertNull(PhotoBackupSurface.controllerOrNull())
        // The settings rows are readable all the same: the status row shows the stored switch.
        assertEquals(false, PhotoBackupSurface.observeEnabled().first())
    }

    @Test
    fun driveAbsent_beforeThePhotoLibraryQuestion_photosBuildsNoEngine() {
        PhotosBackup.libraryAccess = { MediaAccess.DENIED }
        PhotosBackup.installDriveProbe { false }

        installed()

        assertEquals(PhotosBackup.Runner.PHOTOS_WITHOUT_ACCESS, PhotosBackup.observeRunner().value)
        assertNull(PhotoBackupSurface.controllerOrNull())
    }

    @Test
    fun driveAbsent_andTheLibraryGranted_photosRunsTheBackup() {
        PhotosBackup.libraryAccess = { MediaAccess.FULL }
        PhotosBackup.installDriveProbe { false }

        installed()

        assertEquals(PhotosBackup.Runner.PHOTOS, PhotosBackup.observeRunner().value)
        assertNotNull(PhotoBackupSurface.controllerOrNull())
    }

    @Test
    fun theGrantArrives_andTheNextLookBuildsTheEngine() {
        var access = MediaAccess.DENIED
        PhotosBackup.libraryAccess = { access }
        PhotosBackup.installDriveProbe { false }
        installed()
        assertNull(PhotoBackupSurface.controllerOrNull())

        access = MediaAccess.PARTIAL
        PhotosBackup.refresh()

        assertNotNull(PhotoBackupSurface.controllerOrNull())
    }

    @Test
    fun driveShowsUp_andPhotosEngineEndsAtTheNextLook() {
        var drive = false
        PhotosBackup.libraryAccess = { MediaAccess.FULL }
        PhotosBackup.installDriveProbe { drive }
        installed()
        val scope = assertNotNull(PhotoBackupSurface.controllerScopeOrNull())

        drive = true
        PhotosBackup.refresh()

        assertEquals(PhotosBackup.Runner.DRIVE, PhotosBackup.observeRunner().value)
        assertNull(PhotoBackupSurface.controllerOrNull())
        assertEquals(false, scope.coroutineContext[kotlinx.coroutines.Job]!!.isActive)
    }

    @Test
    fun driveVanishes_andPhotosRunsTheBackupAtTheNextLook() {
        var drive = true
        PhotosBackup.libraryAccess = { MediaAccess.FULL }
        PhotosBackup.installDriveProbe { drive }
        installed()
        assertNull(PhotoBackupSurface.controllerOrNull())

        drive = false
        PhotosBackup.refresh()

        assertNotNull(PhotoBackupSurface.controllerOrNull())
    }

    private val stagingRoot = NSTemporaryDirectory() + "photos-backup-staging-" + Random.nextLong().toString(16)

    @OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
    private fun makeDirectory(path: String) {
        platform.Foundation.NSFileManager.defaultManager.createDirectoryAtPath(path, withIntermediateDirectories = true, attributes = null, error = null)
    }

    @OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
    private fun write(path: String, text: String) {
        val file = platform.posix.fopen(path, "w")!!
        platform.posix.fputs(text, file)
        platform.posix.fclose(file)
    }

    @OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)
    private fun read(path: String): String? =
        platform.Foundation.NSString.stringWithContentsOfFile(path, platform.Foundation.NSUTF8StringEncoding, null)

    /** One sealed blob Drive staged and journalled, and never sent. */
    @OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
    private fun drivesUnfinishedUpload(): String {
        val drives = "$stagingRoot/upload-staging"
        PhotosBackup.driveStagingDir = { drives }
        PhotosBackup.photosStagingDir = { "$stagingRoot/photos-upload-staging" }
        makeDirectory(drives)
        write("$drives/blob-a", "sealed")
        write(uploadJournalPath(drives), "blob-a")
        return drives
    }

    @Test
    @OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
    fun whileDriveIsInstalled_whatItStagedIsNotTouched(): Unit = runBlocking {
        val drives = drivesUnfinishedUpload()
        PhotosBackup.libraryAccess = { MediaAccess.FULL }
        PhotosBackup.installDriveProbe { true }

        installed()
        PhotosBackup.refresh()

        assertNull(PhotosBackup.adoptionJob())
        assertNotNull(read("$drives/blob-a"))
        assertEquals("blob-a", read(uploadJournalPath(drives)))
    }

    @Test
    @OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
    fun driveRemoved_itsStagedUploadsAreTakenOver_thoughPhotosBackupWasNeverTurnedOn(): Unit = runBlocking {
        val drives = drivesUnfinishedUpload()
        // The photo-library question was never asked: Photos builds no engine.
        PhotosBackup.libraryAccess = { MediaAccess.DENIED }
        PhotosBackup.installDriveProbe { false }

        val assembly = installed()
        assertNotNull(PhotosBackup.adoptionJob()).join()

        assertNull(PhotoBackupSurface.controllerOrNull())
        assertNull(read("$drives/blob-a"))
        assertNotNull(read("$stagingRoot/photos-upload-staging/blob-a"))
        assertEquals(listOf("blob-a"), assembly.koin.get<BackgroundUploadJournal>().pendingRefs())
    }

    @Test
    @OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
    fun aCompletionDeliveredBeforeAnyGraphServes_isSettledWhenOneDoes(): Unit = runBlocking {
        // iOS relaunched Photos for the session's events: a chunk landed, and no runtime is up.
        val mine = "$stagingRoot/photos-upload-staging"
        PhotosBackup.driveStagingDir = { "$stagingRoot/upload-staging" }
        PhotosBackup.photosStagingDir = { mine }
        makeDirectory(mine)
        write("$mine/blob-landed", "sealed")
        write(uploadJournalPath(mine), "blob-landed")
        PhotosBackup.installDriveProbe { true }

        PhotosBackup.onBackgroundUploadCompleted("blob-landed", 200, null)
        val assembly = installed()

        val journal = assembly.koin.get<BackgroundUploadJournal>()
        kotlinx.coroutines.withTimeout(10_000) {
            while (journal.pendingRefs().isNotEmpty()) kotlinx.coroutines.delay(20)
        }
        assertNull(read("$mine/blob-landed"), "nothing is left for the next resume to send again")
    }

    @Test
    fun aProbeThatThrows_readsAsDrive() {
        PhotosBackup.libraryAccess = { MediaAccess.FULL }
        PhotosBackup.installDriveProbe { error("no application") }

        installed()

        assertEquals(PhotosBackup.Runner.DRIVE, PhotosBackup.observeRunner().value)
    }
}
