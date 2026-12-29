package org.tenshu.inference.proxy.catalog

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.sync.Mutex
import org.tenshu.core.common.proxy.BackgroundLiveness
import org.tenshu.core.common.proxy.FileDatabase
import kotlin.concurrent.Volatile

/**
 * The downloader the **current** proxy graph built, for a transport that outlives graphs: a
 * WorkManager job, or a desktop coroutine, reports its transfer to whichever graph is up when it
 * ends (`photos-feature-onboarding.md` OB-1).
 *
 * ⚠⚠ One per process. A graph that was replaced is *retired* the moment another one is built
 * ([backgroundModelDownloaderFactory]): it installs nothing more, so two graphs never act on one
 * journal.
 */
class CurrentModelDownloader {
    @Volatile
    var current: BackgroundModelDownloader? = null
        internal set
}

/**
 * The lock every step of every downloader over this process's journal runs under. ⚠⚠ The
 * process's, never a graph's: the graph a new one replaces may be mid-step.
 */
val ProcessModelDownloadSteps: Mutex = Mutex()

/** Room beyond the bytes still to fetch: the index, the journal, and a filesystem's slack. */
const val ONNX_DISK_MARGIN_BYTES: Long = 64L * 1024 * 1024

/**
 * The free space an ONNX model needs: what is still to be fetched, plus [ONNX_DISK_MARGIN_BYTES].
 * ⚠ Nothing is prepared after the fetch (unlike Core ML's compile), and a delivered file is moved,
 * never copied, into the store.
 */
@Suppress("UNUSED_PARAMETER")
fun onnxAdditionalDiskNeed(entryBytes: Long, remainingDownloadBytes: Long): Long =
    remainingDownloadBytes + ONNX_DISK_MARGIN_BYTES

/**
 * The refs that have a delivered file, from the names in the downloads directory: an empty set when
 * the directory is not there yet, `null` when it could not be listed.
 */
fun deliveredRefsAmong(names: Collection<String>?): Set<String>? =
    names?.filter { it.endsWith(BackgroundModelDownloader.DELIVERED_SUFFIX) }
        ?.mapTo(mutableSetOf()) { it.removeSuffix(BackgroundModelDownloader.DELIVERED_SUFFIX) }
        ?.filterTo(mutableSetOf(), BackgroundModelDownloader::isRef)

/**
 * The Android and desktop [ModelDownloaderFactory] (OB-1): a [BackgroundModelDownloader] over
 * [transport], with the ONNX disk budget and nothing to prepare or stand down.
 *
 * ⚠⚠ Each downloader it builds becomes [current]'s, and the one before it is retired.
 */
fun backgroundModelDownloaderFactory(
    files: FileDatabase,
    current: CurrentModelDownloader,
    transport: () -> ModelTransferPort?,
    deliveredRefs: () -> Set<String>?,
): ModelDownloaderFactory = ModelDownloaderFactory { catalogSource, store, progress, baseUrl ->
    val made = arrayOfNulls<BackgroundModelDownloader>(1)
    val downloader = BackgroundModelDownloader(
        catalogSource = catalogSource,
        store = store,
        files = files,
        progress = progress,
        baseUrl = baseUrl,
        transport = transport,
        changes = ModelStoreChanges.Direct,
        additionalDiskNeed = ::onnxAdditionalDiskNeed,
        // ⚠ Asked during construction too, when nothing is current yet: not retired then.
        retired = { made[0]?.let { it !== current.current } ?: false },
        deliveredRefs = deliveredRefs,
        // ⚠ Its own: a transfer's completion is settled whoever is, or is not, waiting for it.
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        steps = ProcessModelDownloadSteps,
    )
    made[0] = downloader
    current.current = downloader
    downloader
}

/**
 * Holds [BackgroundLiveness.MODEL_DOWNLOAD] while any transfer runs in this process, for a
 * transport whose transfers each run on their own (one WorkManager job per artifact).
 */
class ModelTransferLiveness(private val liveness: BackgroundLiveness?) {
    private val lock = SynchronizedObject()
    private var running = 0

    suspend fun <T> during(transfer: suspend () -> T): T {
        synchronized(lock) {
            running++
            liveness?.setActive(true, BackgroundLiveness.MODEL_DOWNLOAD)
        }
        try {
            return transfer()
        } finally {
            synchronized(lock) {
                running--
                if (running == 0) liveness?.setActive(false, BackgroundLiveness.MODEL_DOWNLOAD)
            }
        }
    }
}
