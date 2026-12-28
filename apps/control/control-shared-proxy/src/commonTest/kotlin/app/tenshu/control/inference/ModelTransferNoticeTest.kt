package app.tenshu.control.inference

import kotlinx.coroutines.test.runTest
import org.tenshu.inference.proxy.catalog.InstalledModelData
import org.tenshu.inference.proxy.catalog.JournalledModelDownload
import org.tenshu.inference.proxy.catalog.ModelDownloadException
import org.tenshu.inference.proxy.catalog.ModelDownloadKey
import org.tenshu.inference.proxy.catalog.ModelDownloadProgressSnapshot
import org.tenshu.inference.proxy.catalog.ModelDownloader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** `photos-feature-onboarding.md` §20: the download notification's bar and its Stop. */
class ModelTransferNoticeTest {

    private fun snap(id: String, written: Long, total: Long) = ModelDownloadProgressSnapshot(id, written, total)

    @Test
    fun theBarIsEveryDownloadAsOneShare() {
        val share = modelTransferShare(listOf(snap("a", 50, 100), snap("b", 0, 300)))!!
        assertEquals(50L, share.writtenBytes)
        assertEquals(400L, share.totalBytes)
        assertEquals(12, share.percent)
    }

    @Test
    fun nothingWithASizeIsAnIndeterminateBar() {
        assertNull(modelTransferShare(emptyList()))
        assertNull(modelTransferShare(listOf(snap("a", 10, 0))))
    }

    @Test
    fun aDownloadOfUnknownSizeNeitherHoldsTheBarDownNorPushesItPastFull() {
        val share = modelTransferShare(listOf(snap("a", 100, 100), snap("b", 999, 0), snap("c", 500, 100)))!!
        assertEquals(100, share.percent)
        assertEquals(200L, share.totalBytes)
    }

    @Test
    fun stopEndsEveryDownloadTheJournalHoldsEvenOneThatFails() = runTest {
        val downloader = FakeDownloader(under = listOf("a", "b", "a", "c"), failing = setOf("b"))
        assertEquals(2, stopEveryModelDownload(downloader))
        assertEquals(listOf("a", "b", "c"), downloader.asked)
    }

    @Test
    fun aDownloaderThatCannotCancelIsLeftAlone() = runTest {
        val downloader = FakeDownloader(under = listOf("a"), cancels = false)
        assertEquals(0, stopEveryModelDownload(downloader))
        assertEquals(emptyList(), downloader.asked)
    }

    @Test
    fun aJournalThatCannotBeReadStopsNothingAndDoesNotThrow() = runTest {
        val downloader = FakeDownloader(under = listOf("a"), unreadable = true)
        assertEquals(0, stopEveryModelDownload(downloader))
        assertEquals(emptyList(), downloader.asked)
    }

    private class FakeDownloader(
        private val under: List<String>,
        private val unreadable: Boolean = false,
        private val failing: Set<String> = emptySet(),
        override val cancels: Boolean = true,
    ) : ModelDownloader {
        val asked = mutableListOf<String>()

        override suspend fun download(modelId: String): InstalledModelData = error("not here")
        override suspend fun isDownloading(modelId: String): Boolean = modelId in under

        override suspend fun cancel(modelId: String) {
            asked += modelId
            if (modelId in failing) throw ModelDownloadException("no")
        }

        override suspend fun downloadsUnderWay(): List<JournalledModelDownload> = if (unreadable) {
            throw ModelDownloadException("journal unreadable")
        } else under.map {
            JournalledModelDownload(ModelDownloadKey(it, 1, 1, "MIT", emptyList()), allowsCellular = false)
        }
    }
}
