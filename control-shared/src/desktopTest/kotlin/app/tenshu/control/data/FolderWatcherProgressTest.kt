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

/**
 * A pass refreshes its row's pending count while it runs, throttled. Drive's Synced Folders footer
 * reads that row (desktop Drive runs no drain of its own), so a count written only at the start
 * left "Backing up" frozen at the first file, and one written per file would be a sync per photo.
 */
class FolderWatcherProgressTest {

    @get:Rule val temp = TemporaryFolder()

    private data class Report(val status: String, val pending: Long)

    private class FakeIo(private val onUpload: () -> Unit) : FolderWatcherIo {
        val reports = mutableListOf<Report>()
        override suspend fun deviceId(): String = "device-1"
        override suspend fun hasStorage(): Boolean = true
        override suspend fun backupEnabled(deviceId: String): Boolean? = true
        override suspend fun deviceName(deviceId: String): String = "Mac"
        override suspend fun upload(parentPath: String, fileName: String, file: File) = onUpload()
        override suspend fun reportStatus(sourceId: String, deviceId: String, status: String, pendingCount: Long) {
            reports += Report(status, pendingCount)
        }
    }

    private class FakeManager(private val source: IngestSourceModel) : BackgroundIngestManager {
        override fun sources(): Flow<List<IngestSourceModel>> = flowOf(listOf(source))
        override suspend fun setEnabled(sourceId: String, deviceId: String, enabled: Boolean) = Unit
    }

    private fun source(dir: File) = IngestSourceModel(
        key = "k",
        sourceId = "drive.gallery",
        appId = "app.tenshu.drive",
        deviceId = "device-1",
        displayName = "Folders",
        sourceKind = IngestSource.KIND_GALLERY,
        enabled = true,
        status = IngestSource.STATUS_UP_TO_DATE,
        pendingCount = 0,
        watchedPaths = dir.absolutePath,
    )

    private fun folderOf(count: Int) = temp.newFolder().apply {
        repeat(count) { i ->
            resolve("IMG_$i.jpg").apply {
                writeBytes(byteArrayOf(1, 2, 3))
                setLastModified(1_000L + i)
            }
        }
    }

    @Test
    fun aLongPass_reportsWhatIsLeft_atMostOncePerInterval() = runTest {
        var now = 0L
        // Each upload takes 4 s of the watcher's clock; the interval is 10 s.
        val io = FakeIo(onUpload = { now += 4_000 })
        val dir = folderOf(6)

        FolderWatcher(
            io, FakeManager(source(dir)), SecurityScopedGrantStore(temp.newFolder()),
            progressIntervalMs = 10_000, nowMs = { now },
        ).tickOnce()

        assertEquals(
            listOf(
                Report(IngestSource.STATUS_RUNNING, 6), // the pass starts
                Report(IngestSource.STATUS_RUNNING, 3), // 12 s in: three uploaded, three to go
                Report(IngestSource.STATUS_UP_TO_DATE, 0),
            ),
            io.reports,
        )
    }

    @Test
    fun aQuickPass_writesNoProgressBetweenStartAndEnd() = runTest {
        val io = FakeIo(onUpload = {})
        val dir = folderOf(5)

        FolderWatcher(
            io, FakeManager(source(dir)), SecurityScopedGrantStore(temp.newFolder()),
            progressIntervalMs = 10_000, nowMs = { 0L },
        ).tickOnce()

        assertEquals(
            listOf(Report(IngestSource.STATUS_RUNNING, 5), Report(IngestSource.STATUS_UP_TO_DATE, 0)),
            io.reports,
        )
    }
}
