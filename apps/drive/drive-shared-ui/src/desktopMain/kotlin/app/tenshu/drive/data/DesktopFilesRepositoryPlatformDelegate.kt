package app.tenshu.drive.data

import org.tenshu.core.ingest.TenshuDriveLocation
import org.tenshu.core.ingest.containsOnThisMachine
import app.tenshu.macos.MacDatalessProbe
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import org.tenshu.core.Data
import org.tenshu.core.InternalError
import org.tenshu.core.TResult
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.common.storage.AppUploadStaging
import org.tenshu.core.file.system.replaceFile
import org.tenshu.core.file.system.replaceSourceFile
import org.tenshu.core.file.system.uploadFile
import org.tenshu.core.file.system.uploadSourceFile
import org.tenshu.file.client.fileService

class DesktopFilesRepositoryPlatformDelegate(
    /** ⚠ Resolved at the first upload, not at construction: it makes a directory under the user's data root. */
    stagingProvider: () -> AppUploadStaging = AppUploadStaging::shared,
) : FilesRepositoryPlatformDelegate {

    private val staging: AppUploadStaging by lazy(stagingProvider)

    override fun getPlatformFileName(uriString: String): String {
        // On desktop the uriString is a file name or this OS's path. `File` splits on the OS's own
        // separator: `\` is a separator on Windows, and a legal file-name character on macOS.
        return java.io.File(uriString).name
    }

    /** ⚠ On desktop a "uri" is a path — the same assumption [getPlatformFileName] makes. */
    override suspend fun contentHashOf(uriString: String): String? = withContext(Dispatchers.IO) {
        runCatching {
            java.io.File(uriString).takeIf { it.isFile }?.inputStream()?.use { stream ->
                foldPlatformContentHash { buffer -> stream.read(buffer) }
            }
        }.getOrNull()
    }

    override suspend fun listFolderEntries(uriString: String): FolderListing =
        withContext(Dispatchers.IO) {
            val root = java.io.File(uriString)
            if (!root.exists() || !root.isDirectory) {
                error("Folder not found: $uriString")
            }
            if (isOwnDriveLocation(root)) throw OwnDriveLocationException()
            val entries = mutableListOf<FolderEntry>()
            // walkTopDown visits a directory before its entries — directories
            // therefore precede the files they contain, as the contract requires.
            // A parent of the mount stays allowed, but its walk must not descend into the realm.
            for (file in root.walkTopDown().onEnter { !isOwnDriveLocation(it) }) {
                if (file == root || (file.isFile && isOwnDriveLocation(file))) continue
                val relativePath = file.relativeTo(root).invariantSeparatorsPath
                if (file.isDirectory) {
                    entries += FolderEntry(relativePath, isDirectory = true, fileName = file.name, leafUriString = "")
                } else {
                    entries += FolderEntry(
                        relativePath = relativePath,
                        isDirectory = false,
                        fileName = file.name,
                        leafUriString = file.absolutePath,
                        sizeBytes = file.length(),
                        // Metadata-only probe (no fault-in): flags a cloud placeholder
                        // (OneDrive / iCloud / Dropbox) so the read budget + "Downloading
                        // from the cloud…" label know it materialises on read (§11 P2).
                        isOnlineOnly = MacDatalessProbe.isDataless(file.absolutePath),
                    )
                }
            }
            FolderListing(rootFolderName = root.name, entries = entries)
        }

    private fun isOwnDriveLocation(file: java.io.File): Boolean =
        TenshuDriveLocation.containsOnThisMachine(file.path) ||
            // `toRealPath`, not `canonicalPath`: on Windows the latter does not resolve links.
            runCatching { TenshuDriveLocation.containsOnThisMachine(file.toPath().toRealPath().toString()) }
                .getOrDefault(false)

    override suspend fun uploadPlatformFile(
        client: TenshuClient,
        parentPath: String,
        fileName: String,
        uriString: String
    ): TResult<Data?> {
        val files = client.fileService.defaultFileSystem
        val modifiedAt = sourceModifiedAt(uriString)
        return staged(
            uriString,
            byName = { files.uploadSourceFile(parentPath, fileName, uri = it, sourceModifiedAt = modifiedAt) },
            byBytes = { files.uploadFile(parentPath, fileName, data = it, sourceModifiedAt = modifiedAt) },
        )
    }

    override suspend fun replacePlatformFile(
        client: TenshuClient,
        parentPath: String,
        fileName: String,
        uriString: String
    ): TResult<Data?> {
        val files = client.fileService.defaultFileSystem
        val modifiedAt = sourceModifiedAt(uriString)
        return staged(
            uriString,
            byName = { files.replaceSourceFile(parentPath, fileName, uri = it, sourceModifiedAt = modifiedAt) },
            byBytes = { files.replaceFile(parentPath, fileName, data = it, sourceModifiedAt = modifiedAt) },
        )
    }

    /**
     * Uploads the file at [uriString] by handing Control a staged copy's name ([byName]), and
     * removes the copy when the upload is over, a cancelled one included. ⚠ Control removes it
     * too, when its upload ends.
     *
     * ⚠⚠ The file is handed over, never read here (`file-streaming-upload.md` D5): as bytes in
     * a request it is in this heap and in Control's at once, and above 256 MiB no request at
     * all. Control cannot open the picked path itself: on macOS consent to a file is per binary.
     *
     * ⚠⚠ [byBytes] is for a Control that cannot take the name. Drive and Control are installed
     * and updated apart, a Control older than the by-name ops answers them with an
     * [InternalError], and nothing announces which it is. So that one answer, for a file small
     * enough to be a request, is asked again with the bytes.
     */
    private suspend fun staged(
        uriString: String,
        byName: suspend (name: String) -> TResult<Data?>,
        byBytes: suspend (data: ByteArray) -> TResult<Data?>,
    ): TResult<Data?> {
        val name = stage(uriString)
        val result = try {
            byName(name)
        } finally {
            staging.discard(name)
        }
        return if (result.wasNotTakenByName(uriString)) byBytes(readFileBytes(uriString)) else result
    }

    private fun TResult<Data?>.wasNotTakenByName(uriString: String): Boolean =
        this is TResult.Failure<*> && error is InternalError &&
            java.io.File(uriString).length() <= MAX_BYTES_IN_A_REQUEST

    // Dispatched for the same reason as [stage], and under the same budget.
    private suspend fun readFileBytes(uriString: String): ByteArray {
        val file = java.io.File(uriString)
        return readWithBudget(file.name, cloudReadTimeoutMs(file.length())) { file.readBytes() }
    }

    // `viewModelScope` collects on `Dispatchers.Main.immediate`; combined with
    // `rememberCoroutineScope().launch { upload(...) }` at the call site, the
    // coroutine starts executing inline on the EDT until its first real
    // suspension. Without the dispatch hop here, copying a 50 MB JPEG blocks the EDT:
    // the bottom sheet stays visible until the copy completes because
    // `onHideAddFileActions()` only runs after return.
    private suspend fun stage(uriString: String): String {
        val file = java.io.File(uriString)
        if (!file.exists()) {
            error("File not found: $uriString")
        }
        // A file that lives in a cloud File Provider (OneDrive / iCloud Drive /
        // Dropbox / Google Drive) can be a *dataless placeholder*: its bytes are
        // not on disk, and the first read blocks on a synchronous, network-backed
        // on-demand fault-in with NO OS timeout. A folder upload is a serial walk,
        // so one stuck placeholder freezes the whole job at "0 of N"
        // (drive-folder-upload.md §11). P1 mitigation: bound the read so a stuck
        // cloud file fails THIS file (→ FileOutcome.Failed, isolated in the loop)
        // instead of the whole upload. `length()` reads metadata only (no fault-in).
        return stageWithBudget(
            file.name, cloudReadTimeoutMs(file.length()),
            stage = { staging.stage(file.toPath(), MAX_UPLOAD_BYTES) },
            discard = { staging.discard(it) },
        )
    }

    // The source file's own last-modified time (epoch millis) so the proxy seeds
    // File.CreatedAt from the file's real date, not the import moment. `null`
    // (non-positive / unreadable) falls back to `now` proxy-side.
    private fun sourceModifiedAt(uriString: String): Long? =
        java.io.File(uriString).lastModified().takeIf { it > 0L }
}

/**
 * Runs [stage] under [readWithBudget] and returns the name it staged a copy under.
 *
 * ⚠⚠ An abandoned copy still finishes (a file copy does not answer an interrupt), on a timeout
 * and on a cancel alike, and its name reaches nobody. Whichever of the two sides comes second
 * [discard]s it: the copier sets the name before it reads the flag, and the abandoner sets the
 * flag before it reads the name.
 */
internal suspend fun stageWithBudget(
    fileName: String,
    timeoutMs: Long,
    stage: () -> String,
    discard: (String) -> Unit,
): String {
    val abandoned = AtomicBoolean(false)
    val copied = AtomicReference<String?>()
    return try {
        readWithBudget(fileName, timeoutMs) {
            stage().also { name ->
                copied.set(name)
                if (abandoned.get()) discard(name)
            }
        }
    } catch (e: Throwable) {
        abandoned.set(true)
        copied.get()?.let(discard)
        throw e
    }
}

/** The largest upload Drive hands over: what the proxy takes. */
private const val MAX_UPLOAD_BYTES = org.tenshu.core.common.content.LargestSegmentedContentBytes

/** The largest file sent as bytes in one request: under the socket's 256 MiB frame with room for the rest of it. */
private const val MAX_BYTES_IN_A_REQUEST = 128L * 1024 * 1024

// Shared daemon pool for the potentially-blocking cloud-file fault-in reads. Daemon
// so an ABANDONED (timed-out) read's still-parked thread never keeps the JVM alive;
// cached so idle threads are reclaimed. One pool for the whole process.
private val cloudReadExecutor = Executors.newCachedThreadPool { runnable ->
    Thread(runnable, "drive-cloud-read").apply { isDaemon = true }
}

/**
 * Run [reader] (a potentially-blocking file read) under a hard [timeoutMs] budget on
 * an ABANDONABLE daemon worker. Coroutine cancellation cannot interrupt a blocking
 * `java.io` read, so on timeout we drop the Future and let its thread unpark whenever
 * the provider finally responds (drive-folder-upload.md §11 P1). `runInterruptible`
 * keeps user-cancel responsive — it interrupts the `Future.get` wait rather than
 * parking for the whole budget. On timeout throws [CloudFileReadTimeout]; a failure
 * inside [reader] is unwrapped and rethrown.
 */
internal suspend fun <T> readWithBudget(
    fileName: String,
    timeoutMs: Long,
    reader: () -> T,
): T {
    val future = cloudReadExecutor.submit(Callable(reader))
    return try {
        // Map to the caller-facing exceptions *inside* the block: kotlinx
        // stacktrace-recovery COPIES an exception as it crosses the
        // runInterruptible/withContext boundary, and copying a `Future.get`
        // `ExecutionException` re-nests it (cause = the original ExecutionException,
        // not the reader's failure). Translating here means only the already-
        // unwrapped type crosses the boundary — a `CloudFileReadTimeout` (no copy
        // constructor, so it survives intact) or the reader's real cause.
        runInterruptible(Dispatchers.IO) {
            try {
                future.get(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (e: TimeoutException) {
                // Budget elapsed → this file failed, not the job.
                throw CloudFileReadTimeout(fileName, timeoutMs)
            } catch (e: ExecutionException) {
                // `Future.get` wraps a reader failure — surface the real cause.
                throw (e.cause ?: e)
            }
        }
    } catch (e: Throwable) {
        // Abandon the (possibly still-blocked) read on any exit — timeout, reader
        // error, or coroutine cancellation (user-cancel) — then propagate.
        future.cancel(true)
        throw e
    }
}

// Per-file read budget for a possibly-cloud-backed file. A 30 s floor even for a tiny
// placeholder; above that, allow a very slow 128 KiB/s download so a legitimately large
// online-only file isn't false-failed while it materialises.
internal fun cloudReadTimeoutMs(sizeBytes: Long): Long {
    val floorMs = 30_000L
    val minBytesPerSec = 128L * 1024
    val scaledMs = if (sizeBytes <= 0) floorMs else sizeBytes * 1000L / minBytesPerSec
    return maxOf(floorMs, scaledMs)
}

/**
 * A cloud-backed file (OneDrive / iCloud Drive / Dropbox) whose on-demand
 * materialisation didn't finish within the per-file read budget — see
 * `drive-folder-upload.md` §11. Surfaced as an ordinary per-file upload failure
 * (`FileOutcome.Failed`) so the rest of the folder still uploads.
 */
class CloudFileReadTimeout(fileName: String, timeoutMs: Long) : Exception(
    "Timed out after ${timeoutMs}ms reading '$fileName' — an online-only cloud file that didn't download in time.",
)
