package app.tenshu.drive.export

import app.tenshu.drive.data.ExportStamp
import app.tenshu.drive.data.FilesRepository
import app.tenshu.drive.data.RepositoryResult
import app.tenshu.drive.data.SHARED_FILE_READ_BYTES
import app.tenshu.drive.data.safeSharedFileName
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.tenshu.sync.StreamingContentHandle
import kotlin.coroutines.cancellation.CancellationException

/**
 * Where an exported file goes on this device (`docs/proposals/drive-save-to-device.md`): the public
 * Downloads collection on Android, a staging directory handed to the system's export picker on iOS.
 *
 * ⚠ [available] is the whole offer. A shell with nothing bound draws no *Save to device* entry.
 */
interface DeviceExports {
    val available: Boolean

    /** One export run, or `null` when none can start. */
    fun begin(): DeviceExportBatch?
}

/** The files of one export run. */
interface DeviceExportBatch {
    /**
     * A new file at [relativePath], whose segments are already safe names and whose parents are
     * created as needed. [modifiedAtMs] is the file's own date; the copy carries it, not today's.
     */
    fun create(relativePath: String, modifiedAtMs: Long?): DeviceExportWriter?

    /**
     * Hand over what was written. `true` delivered, `false` failed, `null` the user declined the
     * platform's own step (iOS's picker). ⚠ Where files are published one by one (Android) this
     * has nothing left to do and answers `true`.
     */
    suspend fun commit(): Boolean?

    /** Drop whatever is still staged. Idempotent, never throws. */
    fun discard()
}

interface DeviceExportWriter {
    fun write(bytes: ByteArray): Boolean

    /** Close and keep the file. `false`: it is not there. */
    fun finish(): Boolean

    /** Close and remove the file. */
    fun abort()
}

object NoDeviceExports : DeviceExports {
    override val available: Boolean get() = false
    override fun begin(): DeviceExportBatch? = null
}

/** What an export reads. Narrow, so the walk is testable without a whole [FilesRepository]. */
interface ExportSource {
    /**
     * Every file under [folderPath], recursively; folders themselves are not listed.
     * ⚠ `null` when any listing on the way failed: an empty list means an empty folder only.
     */
    suspend fun filesUnder(folderPath: String): List<String>?

    /** A content stream for [path], or `null` when it has none to open. */
    suspend fun open(path: String): StreamingContentHandle?

    /**
     * The whole file in one read, for a file with no stream. ⚠ A file that never reached the
     * content plane (a realm with no sync, an upload still waiting) is stored whole on this
     * device and opens no stream; without this fallback it could not be exported at all.
     */
    suspend fun readWhole(path: String): ByteArray?

    /** The file's own date and stated size, or `null` when its row cannot be read. */
    suspend fun stamp(path: String): ExportStamp?
}

/**
 * The largest file read whole. ⚠ A stream can also fail to open for a reason that passes (the
 * proxy restarting), and the answer does not say which; without a ceiling that would pull a
 * synced video of any size into memory in one piece.
 */
const val WHOLE_READ_MAX_BYTES: Long = 32L * 1024 * 1024

fun FilesRepository.asExportSource(): ExportSource = object : ExportSource {
    override suspend fun filesUnder(folderPath: String): List<String>? = listFilesRecursivelyOrNull(folderPath)

    override suspend fun open(path: String): StreamingContentHandle? =
        (openStreamingContent(path) as? RepositoryResult.Success)?.value

    override suspend fun readWhole(path: String): ByteArray? =
        (getRemoteFile(path) as? RepositoryResult.Success)?.value

    override suspend fun stamp(path: String): ExportStamp? = exportStamp(path)
}

/** One thing the user chose to export. */
data class ExportItem(val path: String, val isFolder: Boolean)

data class ExportProgress(val done: Int, val total: Int, val name: String)

/**
 * How an export ended. [saved] files are on the device; [failed] are not. ⚠ [declined] means the
 * user closed the platform's own step, so nothing was kept and that is not a failure.
 */
data class ExportOutcome(val saved: Int, val failed: Int, val declined: Boolean = false) {
    val nothingToSave: Boolean get() = saved == 0 && failed == 0 && !declined
}

/**
 * Copies files and whole folders out of the realm onto this device.
 *
 * - **Bounded memory.** Each file is read through the content stream in reads of at most
 *   [SHARED_FILE_READ_BYTES], so a folder of videos costs one read buffer. ⚠ Only a file with
 *   no stream is read whole ([ExportSource.readWhole]), and only up to [WHOLE_READ_MAX_BYTES].
 * - **A folder keeps its shape**: `Trip/day1/a.jpg` under a folder `Trip` arrives as
 *   `Trip/day1/a.jpg`. ⚠ Only files are walked, so an empty folder is not recreated.
 * - **A short stream is no file.** Unless exactly `totalSize` bytes were written the copy is
 *   removed and counted as failed, so a truncated file never passes as the real one.
 * - **One at a time, and a failure does not stop the rest.**
 */
class ExportToDevice(private val source: ExportSource, private val exports: DeviceExports) {

    val available: Boolean get() = exports.available

    suspend fun export(items: List<ExportItem>, onProgress: (ExportProgress) -> Unit = {}): ExportOutcome {
        val batch = exports.takeIf { it.available }?.begin() ?: return ExportOutcome(0, items.size)
        try {
            val planned = plan(items)
            val plan = planned.files
            var saved = 0
            // ⚠ A folder that could not be listed counts as a failure: its files are not "none".
            var failed = planned.unlisted
            plan.forEachIndexed { index, file ->
                onProgress(ExportProgress(index, plan.size, file.relativePath.substringAfterLast('/')))
                if (copy(file, batch)) saved++ else failed++
            }
            onProgress(ExportProgress(plan.size, plan.size, ""))
            if (saved == 0) return ExportOutcome(0, failed)
            return when (batch.commit()) {
                true -> ExportOutcome(saved, failed)
                false -> ExportOutcome(0, saved + failed)
                null -> ExportOutcome(0, 0, declined = true)
            }
        } finally {
            batch.discard()
        }
    }

    private suspend fun plan(items: List<ExportItem>): Plan {
        val files = mutableListOf<PlannedFile>()
        var unlisted = 0
        // ⚠ Two names can reduce to one safe name, and two chosen items can share a name. A
        // device that overwrites (iOS staging) would keep one and count both, so the plan
        // itself hands every file a path of its own.
        val taken = mutableSetOf<String>()
        fun add(path: String, relativePath: String) {
            files += PlannedFile(path, unique(relativePath, taken))
        }
        for (item in items) {
            val root = item.path.trimEnd('/')
            val name = root.substringAfterLast('/')
            if (!item.isFolder) {
                add(item.path, safeSharedFileName(name))
                continue
            }
            val under = source.filesUnder(root)
            if (under == null) {
                unlisted++
                continue
            }
            under.filter { it.startsWith("$root/") }.forEach { path ->
                val inside = path.removePrefix("$root/").split('/')
                add(path, (listOf(name) + inside).joinToString("/", transform = ::safeSharedFileName))
            }
        }
        return Plan(files, unlisted)
    }

    private fun unique(relativePath: String, taken: MutableSet<String>): String {
        // Compared without case: the phones' file systems hold `A.txt` and `a.txt` as one file.
        if (taken.add(relativePath.lowercase())) return relativePath
        val folder = relativePath.substringBeforeLast('/', "")
        val file = relativePath.substringAfterLast('/')
        val base = file.substringBeforeLast('.', file)
        val extension = if ('.' in file) "." + file.substringAfterLast('.') else ""
        var n = 1
        while (true) {
            val candidate = listOf(folder, "$base ($n)$extension").filter { it.isNotEmpty() }.joinToString("/")
            if (taken.add(candidate.lowercase())) return candidate
            n++
        }
    }

    private suspend fun copy(file: PlannedFile, batch: DeviceExportBatch): Boolean = try {
        copyChecked(file, batch)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // One file's failure, whatever it is, is that file's alone.
        false
    }

    private suspend fun copyChecked(file: PlannedFile, batch: DeviceExportBatch): Boolean {
        val stamp = source.stamp(file.path)
        val handle = source.open(file.path) ?: return copyWhole(file, stamp, batch)
        var writer: DeviceExportWriter? = null
        try {
            writer = batch.create(file.relativePath, stamp?.modifiedAtMs) ?: return false
            var offset = 0L
            while (offset < handle.totalSize) {
                val wanted = minOf(SHARED_FILE_READ_BYTES.toLong(), handle.totalSize - offset).toInt()
                val bytes = handle.readRange(offset, wanted)
                if (bytes == null || bytes.isEmpty() || bytes.size > wanted || !writer.write(bytes)) {
                    writer.abort()
                    return false
                }
                offset += bytes.size
            }
            return writer.finish()
        } catch (e: CancellationException) {
            writer?.abort()
            throw e
        } catch (e: Exception) {
            writer?.abort()
            return false
        } finally {
            withContext(NonCancellable) { runCatching { handle.close() } }
        }
    }

    private suspend fun copyWhole(file: PlannedFile, stamp: ExportStamp?, batch: DeviceExportBatch): Boolean {
        // ⚠ Only a file whose stated size is known and small: see [WHOLE_READ_MAX_BYTES].
        val size = stamp?.sizeBytes ?: return false
        if (size > WHOLE_READ_MAX_BYTES) return false
        val bytes = source.readWhole(file.path) ?: return false
        if (bytes.size.toLong() != size) return false
        val writer = batch.create(file.relativePath, stamp.modifiedAtMs) ?: return false
        try {
            if (!writer.write(bytes)) {
                writer.abort()
                return false
            }
            return writer.finish()
        } catch (e: CancellationException) {
            writer.abort()
            throw e
        }
    }

    private class Plan(val files: List<PlannedFile>, val unlisted: Int)

    private class PlannedFile(val path: String, val relativePath: String)
}
