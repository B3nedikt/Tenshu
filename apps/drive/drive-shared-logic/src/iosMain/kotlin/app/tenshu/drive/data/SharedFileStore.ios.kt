@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package app.tenshu.drive.data

import kotlinx.cinterop.CPointer
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.flow.MutableStateFlow
import platform.Foundation.NSDate
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileModificationDate
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUUID
import platform.Foundation.timeIntervalSince1970
import platform.posix.FILE
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fwrite

private const val DIRECTORY_PREFIX = "shared-open-"
private const val LEFTOVER_AGE_SECONDS = 60.0 * 60

actual fun platformSharedFileStore(): SharedFileStore = IosSharedFileStore

/** The app's own tmp directory, one directory per file so the leaf name survives for a share sheet. */
private object IosSharedFileStore : SharedFileStore {

    private val swept = MutableStateFlow(false)

    override fun create(fileName: String, realmId: String): SharedFileWriter? {
        if (swept.compareAndSet(expect = false, update = true)) {
            sweepSharedFileLeftovers(LEFTOVER_AGE_SECONDS)
        }
        val tag = if (realmId.isEmpty()) "" else sharedRealmDirectoryTag(realmId) + "-"
        val directory = NSTemporaryDirectory().trimEnd('/') + "/" + DIRECTORY_PREFIX + tag + NSUUID().UUIDString
        val made = NSFileManager.defaultManager.createDirectoryAtPath(
            directory,
            withIntermediateDirectories = false,
            attributes = null,
            error = null,
        )
        if (!made) return null
        val path = "$directory/$fileName"
        val file = fopen(path, "wb")
        if (file == null) {
            NSFileManager.defaultManager.removeItemAtPath(directory, error = null)
            return null
        }
        return IosSharedFileWriter(path, file)
    }

    override fun delete(path: String) {
        NSFileManager.defaultManager.removeItemAtPath(path, error = null)
        val directory = path.substringBeforeLast('/')
        if (directory.substringAfterLast('/').startsWith(DIRECTORY_PREFIX)) {
            NSFileManager.defaultManager.removeItemAtPath(directory, error = null)
        }
    }

    override fun deleteRealm(realmId: String, createdBefore: Long) {
        val manager = NSFileManager.defaultManager
        val root = NSTemporaryDirectory().trimEnd('/')
        val prefix = DIRECTORY_PREFIX + sharedRealmDirectoryTag(realmId) + "-"
        manager.contentsOfDirectoryAtPath(root, error = null)
            ?.filterIsInstance<String>()
            ?.filter { it.startsWith(prefix) }
            ?.filter { name ->
                val modified = manager.attributesOfItemAtPath("$root/$name", error = null)
                    ?.get(NSFileModificationDate) as? NSDate
                modified == null || modified.timeIntervalSince1970 * 1000.0 < createdBefore.toDouble()
            }
            ?.forEach { manager.removeItemAtPath("$root/$it", error = null) }
    }
}

/** Delete the private directories a killed process could not clean up (another account's plaintext). */
fun sweepSharedFileLeftovers(olderThanSeconds: Double) {
    val manager = NSFileManager.defaultManager
    val root = NSTemporaryDirectory().trimEnd('/')
    val cutoff = NSDate().timeIntervalSince1970 - olderThanSeconds
    manager.contentsOfDirectoryAtPath(root, error = null)
        ?.filterIsInstance<String>()
        ?.filter { it.startsWith(DIRECTORY_PREFIX) }
        ?.forEach { name ->
            val path = "$root/$name"
            val modified = manager.attributesOfItemAtPath(path, error = null)
                ?.get(NSFileModificationDate) as? NSDate
            if (modified != null && modified.timeIntervalSince1970 < cutoff) {
                manager.removeItemAtPath(path, error = null)
            }
        }
}

private class IosSharedFileWriter(
    override val path: String,
    private var file: CPointer<FILE>?,
) : SharedFileWriter {

    override fun write(bytes: ByteArray): Boolean {
        val handle = file ?: return false
        if (bytes.isEmpty()) return true
        val written = bytes.usePinned { pinned ->
            fwrite(pinned.addressOf(0), 1.convertSize(), bytes.size.convertSize(), handle)
        }
        return written == bytes.size.convertSize()
    }

    override fun close(): Boolean {
        val handle = file ?: return true
        file = null
        return fclose(handle) == 0
    }

    private fun Int.convertSize(): ULong = toULong()
}
