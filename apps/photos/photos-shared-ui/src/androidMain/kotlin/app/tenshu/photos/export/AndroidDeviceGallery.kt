package app.tenshu.photos.export

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import kotlinx.coroutines.Dispatchers
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.withContext

/**
 * The device's gallery, through MediaStore: a saved photograph lands in `Pictures/Tenshu`, a video
 * in `Movies/Tenshu`.
 *
 * ⚠ Android 10 and later only. An app adds its own items there with no permission; before that
 * the same insert needs `WRITE_EXTERNAL_STORAGE`, which this app does not hold, so [available] is
 * `false` and no Save is offered.
 *
 * ⚠⚠ The scanner that runs when `IS_PENDING` clears fills `DATE_TAKEN` from the file's own
 * metadata and writes NULL for a file that has none (a PNG, a screenshot), discarding the value
 * given on insert. Such an item would sort under the day it was saved. [keepCaptureDate] therefore
 * reads the column back and, when it is empty, moves the file's modification time to
 * the capture date, which is what a gallery sorts by when `DATE_TAKEN` is empty and what any later
 * rescan reads again, then writes `DATE_TAKEN` once more.
 */
class AndroidDeviceGallery(private val context: Context) : DeviceGallery {

    override val available: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    override suspend fun save(item: GalleryItem): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        return withContext(Dispatchers.IO) { runCatching { insert(item) }.getOrDefault(false) }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
    private fun insert(item: GalleryItem): Boolean {
        val resolver = context.contentResolver
        val collection =
            if (item.isVideo) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            else MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val folder = if (item.isVideo) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES
        val pending = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, item.name)
            mimeTypeOf(item.name)?.let { put(MediaStore.MediaColumns.MIME_TYPE, it) }
            put(MediaStore.MediaColumns.RELATIVE_PATH, "$folder/$ALBUM")
            if (item.capturedAtMs > 0) put(MediaStore.MediaColumns.DATE_TAKEN, item.capturedAtMs)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, pending) ?: return false
        return try {
            val out = resolver.openOutputStream(uri) ?: error("no stream for $uri")
            out.use { it.write(item.bytes) }
            val published = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
                if (item.capturedAtMs > 0) put(MediaStore.MediaColumns.DATE_TAKEN, item.capturedAtMs)
            }
            if (resolver.update(uri, published, null, null) <= 0) error("not published: $uri")
            runCatching { keepCaptureDate(uri, item.capturedAtMs) }
            true
        } catch (e: Exception) {
            // ⚠ A half-written pending row is invisible to the gallery but still takes the space.
            runCatching { resolver.delete(uri, null, null) }
            false
        }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
    private fun keepCaptureDate(uri: Uri, capturedAtMs: Long) {
        val resolver = context.contentResolver
        // ⚠ Only when the library found NO date. One it read from the file's own metadata stands,
        // even where it differs from the realm's by a time zone or a fraction of a second.
        if (capturedAtMs <= 0 || dateTaken(uri) != null) return
        val path = resolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
        if (path != null && File(path).setLastModified(capturedAtMs)) {
            // ⚠ Waited for, bounded: a scan that lands after the write below would empty it again.
            val scanned = CountDownLatch(1)
            MediaScannerConnection.scanFile(context, arrayOf(path), null) { _, _ -> scanned.countDown() }
            scanned.await(SCAN_WAIT_SECONDS, TimeUnit.SECONDS)
        }
        val taken = ContentValues().apply { put(MediaStore.MediaColumns.DATE_TAKEN, capturedAtMs) }
        resolver.update(uri, taken, null, null)
    }

    private fun dateTaken(uri: Uri): Long? =
        context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DATE_TAKEN), null, null, null)
            ?.use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null }

    private fun mimeTypeOf(name: String): String? =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())

    private companion object {
        const val ALBUM = "Tenshu"
        const val SCAN_WAIT_SECONDS = 5L
    }
}
