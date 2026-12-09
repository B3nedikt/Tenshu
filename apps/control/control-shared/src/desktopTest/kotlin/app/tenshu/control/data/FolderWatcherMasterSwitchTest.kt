package app.tenshu.control.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.tenshu.core.ingest.IngestSource
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Synced Folders' master switch reaches the desktop uploader. Drive only registers the selection;
 * [FolderWatcher] does the uploading, so "off" has to be honoured here.
 */
class FolderWatcherMasterSwitchTest {

    @get:Rule val temp = TemporaryFolder()

    private class FakeIo(var switch: Boolean? = true) : FolderWatcherIo {
        val uploaded = mutableListOf<String>()
        val statuses = mutableListOf<String>()
        var afterUpload: () -> Unit = {}
        var failUploads = false

        override suspend fun deviceId(): String = DEVICE
        override suspend fun hasStorage(): Boolean = true
        override suspend fun backupEnabled(deviceId: String): Boolean? = switch
        override suspend fun deviceName(deviceId: String): String = "Mac"
        override suspend fun upload(parentPath: String, fileName: String, file: File) {
            if (failUploads) error("upload refused")
            uploaded += fileName
            afterUpload()
        }
        override suspend fun reportStatus(sourceId: String, deviceId: String, status: String, pendingCount: Long) {
            statuses += status
        }
    }

    private class FakeManager(private val source: IngestSourceModel) : BackgroundIngestManager {
        override fun sources(): Flow<List<IngestSourceModel>> = flowOf(listOf(source))
        override suspend fun setEnabled(sourceId: String, deviceId: String, enabled: Boolean) = Unit
    }

    private fun source(dir: File, status: String = IngestSource.STATUS_UP_TO_DATE) = IngestSourceModel(
        key = "k",
        sourceId = "drive.gallery",
        appId = "app.tenshu.drive",
        deviceId = DEVICE,
        displayName = "Folders",
        sourceKind = IngestSource.KIND_GALLERY,
        enabled = true,
        status = status,
        pendingCount = 0,
        watchedPaths = dir.absolutePath,
    )

    private fun watcher(io: FakeIo, dir: File, status: String = IngestSource.STATUS_UP_TO_DATE) =
        FolderWatcher(io, FakeManager(source(dir, status)), SecurityScopedGrantStore(temp.newFolder()))

    private fun File.image(name: String, mtime: Long) = resolve(name).apply {
        writeBytes(byteArrayOf(1, 2, 3))
        setLastModified(mtime)
    }

    @Test
    fun switchOff_uploadsNothing_evenWithAFolderStillSelected() = runTest {
        val dir = temp.newFolder().apply { image("a.jpg", 1_000) }
        val io = FakeIo(switch = false)

        watcher(io, dir).tickOnce()

        assertEquals(emptyList(), io.uploaded)
    }

    @Test
    fun switchOff_reportsIdle_soControlDoesNotClaimUpToDate() = runTest {
        val dir = temp.newFolder().apply { image("a.jpg", 1_000) }
        val io = FakeIo(switch = false)

        watcher(io, dir).tickOnce()

        assertEquals(listOf(IngestSource.STATUS_IDLE), io.statuses)
    }

    @Test
    fun switchOff_alreadyIdle_writesNoStatus() = runTest {
        // The row is synced: a write per 30-second poll would be a sync block per poll.
        val dir = temp.newFolder().apply { image("a.jpg", 1_000) }
        val io = FakeIo(switch = false)

        watcher(io, dir, status = IngestSource.STATUS_IDLE).tickOnce()

        assertTrue(io.statuses.isEmpty())
    }

    @Test
    fun unreadableSwitch_uploadsNothing_andDoesNotReportOff() = runTest {
        val dir = temp.newFolder().apply { image("a.jpg", 1_000) }
        val io = FakeIo(switch = null)

        watcher(io, dir).tickOnce()

        assertEquals(emptyList(), io.uploaded)
        assertTrue(io.statuses.isEmpty(), "unknown is not off")
    }

    @Test
    fun switchTurnedOffMidPass_stopsAtTheNextFile() = runTest {
        val dir = temp.newFolder().apply {
            image("a.jpg", 1_000)
            image("b.jpg", 2_000)
            image("c.jpg", 3_000)
        }
        val io = FakeIo(switch = true)
        io.afterUpload = { io.switch = false }

        watcher(io, dir).tickOnce()

        assertEquals(listOf("a.jpg"), io.uploaded)
        assertEquals(IngestSource.STATUS_IDLE, io.statuses.last())
    }

    @Test
    fun turnedBackOn_uploadsWhatTheStoppedPassNeverReached() = runTest {
        val dir = temp.newFolder().apply {
            image("a.jpg", 1_000)
            image("b.jpg", 2_000)
            image("c.jpg", 3_000)
        }
        val io = FakeIo(switch = true)
        io.afterUpload = { io.switch = false }
        val watcher = watcher(io, dir)
        watcher.tickOnce()

        io.afterUpload = {}
        io.switch = true
        watcher.tickOnce()

        assertEquals(listOf("a.jpg", "b.jpg", "c.jpg"), io.uploaded)
    }

    @Test
    fun stoppedBetweenTwoFilesWithTheSameMtime_theSecondIsNotLost() = runTest {
        // The scan is strictly `mtime > watermark`, so a watermark at the shared mtime would skip
        // the file the stopped pass never reached, for as long as Control stays up.
        val dir = temp.newFolder().apply {
            image("a.jpg", 1_000)
            image("b.jpg", 1_000)
        }
        val io = FakeIo(switch = true)
        io.afterUpload = { io.switch = false }
        val watcher = watcher(io, dir)
        watcher.tickOnce()
        val first = io.uploaded.single()

        io.afterUpload = {}
        io.switch = true
        watcher.tickOnce()

        assertTrue(io.uploaded.drop(1).any { it != first }, "uploaded: ${io.uploaded}")
    }

    @Test
    fun aSourceAlreadySavedOnTenshusOwnMount_uploadsNothing() = runTest {
        val mount = temp.newFolder("Library", "CloudStorage", "TenshuDrive-TenshuDrive", "Photos")
        mount.image("already-in-the-realm.jpg", 1_000)
        val io = FakeIo()

        watcher(io, mount).tickOnce()

        assertTrue(io.uploaded.isEmpty(), "uploaded the realm into itself: ${io.uploaded}")
    }

    @Test
    fun aPhotoCopiedInWithAnOlderModificationTime_isStillBackedUp() = runTest {
        val dir = temp.newFolder().apply { image("recent.jpg", 5_000) }
        val io = FakeIo()
        val watcher = watcher(io, dir)
        watcher.tickOnce()

        dir.image("copied-from-camera.jpg", 1_000)
        watcher.tickOnce()

        assertEquals(listOf("recent.jpg", "copied-from-camera.jpg"), io.uploaded)
    }

    @Test
    fun aFailedUpload_reportsError_andIsRetriedOnTheNextPass() = runTest {
        val dir = temp.newFolder().apply { image("a.jpg", 1_000) }
        val io = FakeIo().apply { failUploads = true }
        val watcher = watcher(io, dir)

        watcher.tickOnce()
        assertEquals(IngestSource.STATUS_ERROR, io.statuses.last())

        io.failUploads = false
        watcher.tickOnce()
        assertEquals(listOf("a.jpg"), io.uploaded)
        assertEquals(IngestSource.STATUS_UP_TO_DATE, io.statuses.last())
    }

    @Test
    fun aHandledFile_isNotUploadedAgain() = runTest {
        val dir = temp.newFolder().apply { image("a.jpg", 1_000) }
        val io = FakeIo()
        val watcher = watcher(io, dir)

        watcher.tickOnce()
        watcher.tickOnce()

        assertEquals(listOf("a.jpg"), io.uploaded)
    }

    @Test
    fun switchOn_stillUploads() = runTest {
        val dir = temp.newFolder().apply { image("a.jpg", 1_000) }
        val io = FakeIo(switch = true)

        watcher(io, dir).tickOnce()

        assertEquals(listOf("a.jpg"), io.uploaded)
        assertEquals(IngestSource.STATUS_UP_TO_DATE, io.statuses.last())
    }

    private companion object {
        const val DEVICE = "device-1"
    }
}
