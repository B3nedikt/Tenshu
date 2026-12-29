package app.tenshu.control.inference

import kotlinx.coroutines.CancellationException
import org.tenshu.inference.proxy.catalog.ModelDownloadProgressSnapshot
import org.tenshu.inference.proxy.catalog.ModelDownloader

/**
 * What the model download notification's bar shows (`photos-feature-onboarding.md` §20): the bytes of
 * every download this process is watching, as one share.
 */
data class ModelTransferShare(val writtenBytes: Long, val totalBytes: Long) {
    /** 0 to 100. */
    val percent: Int get() = ((writtenBytes * 100) / totalBytes).toInt()
}

/**
 * ⚠ Known limit: the holder drops a download when it ends, so with two downloads the bar falls back
 * when the first one finishes (100 MB done of 500 MB, then 0 of 400 MB). It is the bar only; the
 * Models row counts each download on its own.
 *
 * The share of [progress], or `null` when no download states its size (the bar is then indeterminate).
 *
 * ⚠ A download whose size is unknown is left out of both sums, so it cannot hold the bar at 0; a count
 * past its total is held at the total, so the bar never reads over 100.
 */
fun modelTransferShare(progress: Collection<ModelDownloadProgressSnapshot>): ModelTransferShare? {
    val sized = progress.filter { it.totalBytes > 0 }
    if (sized.isEmpty()) return null
    return ModelTransferShare(
        writtenBytes = sized.sumOf { it.writtenBytes.coerceIn(0L, it.totalBytes) },
        totalBytes = sized.sumOf { it.totalBytes },
    )
}

/**
 * The notification's **Stop**: ends every download the journal holds, each as the Models row's cancel
 * ends one (`cancelModelDownload`), dropping what it fetched. A feature being set up whose download
 * is stopped fails as *cancelled* and starts nothing more.
 *
 * ⚠ From the journal, not from [modelTransferShare]'s progress: a download this process has not seen
 * move yet (just resumed after a kill) is still one the notification stands for. Each cancel stands
 * alone, so one that fails does not keep the others running. A journal that cannot be read stops
 * nothing, and says so in the log. Returns how many were ended.
 */
suspend fun stopEveryModelDownload(downloader: ModelDownloader): Int {
    if (!downloader.cancels) return 0
    // ⚠⚠ The journal may be unreadable, or not looked at yet: that throws, and a throw out of the
    // notification's receiver would kill Control's process and every app's connection with it.
    val under = try {
        downloader.downloadsUnderWay()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (unknown: Exception) {
        println("stopEveryModelDownload -> downloads under way unknown: $unknown")
        return 0
    }
    var stopped = 0
    for (modelId in under.map { it.key.modelId }.distinct()) {
        try {
            downloader.cancel(modelId)
            stopped++
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failed: Exception) {
            println("stopEveryModelDownload -> $modelId not stopped: $failed")
        }
    }
    return stopped
}
