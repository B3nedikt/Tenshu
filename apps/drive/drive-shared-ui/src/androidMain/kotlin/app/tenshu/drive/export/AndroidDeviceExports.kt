package app.tenshu.drive.export

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.annotation.RequiresApi
import java.io.File
import java.io.OutputStream

/**
 * Exports into the public Downloads collection, under `Download/Tenshu Drive`, through MediaStore.
 *
 * ⚠ Android 10 and later only: an app adds its own items there with no permission. Before that
 * the same write needs `WRITE_EXTERNAL_STORAGE`, which Drive does not hold, so [available] is
 * `false` and no entry is drawn.
 *
 * ⚠⚠ Why Downloads and not a folder the user picks: a document-tree grant has no way to set a
 * file's modification time, so every export would be dated today. A file this app added to
 * Downloads is its own, and its time can be set.
 *
 * Each file is published as it completes, so a cancelled or half-failed export leaves whole files
 * and nothing partial: [DeviceExportBatch.commit] has nothing left to do.
 */
class AndroidDeviceExports(private val context: Context) : DeviceExports {

    override val available: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    override fun begin(): DeviceExportBatch? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Batch() else null

    @RequiresApi(Build.VERSION_CODES.Q)
    private inner class Batch : DeviceExportBatch {
        override fun create(relativePath: String, modifiedAtMs: Long?): DeviceExportWriter? = runCatching {
            val resolver = context.contentResolver
            val name = relativePath.substringAfterLast('/')
            val folder = relativePath.substringBeforeLast('/', "")
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                mimeTypeOf(name)?.let { put(MediaStore.MediaColumns.MIME_TYPE, it) }
                put(
                    MediaStore.MediaColumns.RELATIVE_PATH,
                    listOf(Environment.DIRECTORY_DOWNLOADS, ROOT, folder).filter { it.isNotEmpty() }.joinToString("/"),
                )
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uri = resolver.insert(collection, values) ?: return null
            val out = resolver.openOutputStream(uri)
            if (out == null) {
                resolver.delete(uri, null, null)
                return null
            }
            Writer(uri, out, modifiedAtMs)
        }.getOrNull()

        override suspend fun commit(): Boolean = true

        override fun discard() = Unit
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private inner class Writer(
        private val uri: Uri,
        private val out: OutputStream,
        private val modifiedAtMs: Long?,
    ) : DeviceExportWriter {
        private var open = true

        override fun write(bytes: ByteArray): Boolean = runCatching { out.write(bytes) }.isSuccess

        override fun finish(): Boolean {
            if (!open) return false
            open = false
            val resolver = context.contentResolver
            val published = runCatching {
                out.close()
                resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) > 0
            }.getOrDefault(false)
            if (!published) {
                // ⚠ A pending row is invisible to the user but still takes the space.
                runCatching { resolver.delete(uri, null, null) }
                return false
            }
            runCatching { stamp() }
            return true
        }

        override fun abort() {
            if (!open) return
            open = false
            runCatching { out.close() }
            runCatching { context.contentResolver.delete(uri, null, null) }
        }

        /** The file's own date on the copy. Best-effort: a copy dated today is still the file. */
        private fun stamp() {
            val at = modifiedAtMs?.takeIf { it > 0 } ?: return
            val path = context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: return
            // ⚠ Not waited for: the scan only refreshes the collection's own copy of the time.
            if (File(path).setLastModified(at)) MediaScannerConnection.scanFile(context, arrayOf(path), null, null)
        }
    }

    private fun mimeTypeOf(name: String): String? =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())

    private companion object {
        const val ROOT = "Tenshu Drive"
    }
}
