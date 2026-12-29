@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package app.tenshu.drive.export

import kotlinx.cinterop.CPointer
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.Foundation.NSDate
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileModificationDate
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUUID
import platform.Foundation.dateWithTimeIntervalSince1970
import platform.posix.FILE
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fwrite
import kotlin.coroutines.resume

private const val STAGING_PREFIX = "device-export-"

/**
 * Shows the system's export picker for [paths] (files and whole directories) and answers
 * `true` exported, `false` failed, `null` the user closed it.
 */
typealias ExportPresenter = (paths: List<String>, done: (Boolean?) -> Unit) -> Unit

/**
 * iOS has no folder an app may write into unasked, so an export is staged in the app's own tmp
 * directory, each file under its own date, and then handed to the system's export picker in one
 * go: the user picks where it lands, and a staged folder arrives as a folder.
 *
 * ⚠ Staging holds decrypted bytes on disk for as long as the picker is open, and needs free space
 * for the whole export. [DeviceExportBatch.discard] removes it whatever the outcome, and a
 * directory a killed process left behind is swept at the next launch and before each export.
 */
class IosDeviceExports : DeviceExports {

    /** Installed by the SwiftUI shell. ⚠ Without it there is nowhere to hand files to. */
    var presenter: ExportPresenter? = null

    override val available: Boolean get() = presenter != null

    override fun begin(): DeviceExportBatch? {
        val present = presenter ?: return null
        sweepLeftovers()
        val root = NSTemporaryDirectory().trimEnd('/') + "/" + STAGING_PREFIX + NSUUID().UUIDString
        val made = NSFileManager.defaultManager.createDirectoryAtPath(
            root, withIntermediateDirectories = true, attributes = null, error = null,
        )
        return if (made) Batch(root, present) else null
    }

    private class Batch(private val root: String, private val present: ExportPresenter) : DeviceExportBatch {
        private val topLevel = LinkedHashSet<String>()

        override fun create(relativePath: String, modifiedAtMs: Long?): DeviceExportWriter? {
            val path = "$root/$relativePath"
            val made = NSFileManager.defaultManager.createDirectoryAtPath(
                path.substringBeforeLast('/'), withIntermediateDirectories = true, attributes = null, error = null,
            )
            if (!made) return null
            val file = fopen(path, "wb") ?: return null
            return Writer(path, file, modifiedAtMs) { topLevel += "$root/" + relativePath.substringBefore('/') }
        }

        override suspend fun commit(): Boolean? {
            if (topLevel.isEmpty()) return false
            return suspendCancellableCoroutine { continuation ->
                present(topLevel.toList()) { answer -> if (continuation.isActive) continuation.resume(answer) }
            }
        }

        override fun discard() {
            NSFileManager.defaultManager.removeItemAtPath(root, error = null)
        }
    }

    private class Writer(
        private val path: String,
        private var file: CPointer<FILE>?,
        private val modifiedAtMs: Long?,
        private val kept: () -> Unit,
    ) : DeviceExportWriter {

        override fun write(bytes: ByteArray): Boolean {
            val handle = file ?: return false
            if (bytes.isEmpty()) return true
            val written = bytes.usePinned { fwrite(it.addressOf(0), 1.toULong(), bytes.size.toULong(), handle) }
            return written == bytes.size.toULong()
        }

        override fun finish(): Boolean {
            val handle = file ?: return false
            file = null
            if (fclose(handle) != 0) {
                NSFileManager.defaultManager.removeItemAtPath(path, error = null)
                return false
            }
            // The file's own date on the copy: the picker copies attributes along with the bytes.
            modifiedAtMs?.takeIf { it > 0 }?.let { at ->
                NSFileManager.defaultManager.setAttributes(
                    mapOf<Any?, Any?>(NSFileModificationDate to NSDate.dateWithTimeIntervalSince1970(at / 1000.0)),
                    ofItemAtPath = path,
                    error = null,
                )
            }
            kept()
            return true
        }

        override fun abort() {
            file?.let { fclose(it) }
            file = null
            NSFileManager.defaultManager.removeItemAtPath(path, error = null)
        }
    }

    /**
     * Removes every staging directory. ⚠ Called when the shell installs its presenter as well as
     * before each export: a process killed with the picker open leaves decrypted files behind,
     * and waiting for the next export could leave them there for good. Exports run one at a
     * time, so nothing found here is in use.
     */
    fun sweepLeftovers() {
        val manager = NSFileManager.defaultManager
        val tmp = NSTemporaryDirectory().trimEnd('/')
        manager.contentsOfDirectoryAtPath(tmp, error = null)
            ?.filterIsInstance<String>()
            ?.filter { it.startsWith(STAGING_PREFIX) }
            ?.forEach { name -> manager.removeItemAtPath("$tmp/$name", error = null) }
    }
}
