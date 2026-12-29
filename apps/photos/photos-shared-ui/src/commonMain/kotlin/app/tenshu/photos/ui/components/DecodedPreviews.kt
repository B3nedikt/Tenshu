package app.tenshu.photos.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.ImageBitmap

/**
 * The pictures drawn last, decoded, so a tab that is composed again draws them in its first frame
 * instead of grey boxes until each is read and decoded once more.
 *
 * ⚠ Only a stand-in until the reader's own load answers: then its answer is drawn, a picture or none,
 * so a picture that is gone or no longer decodes is never kept. Any size stands in: a cover, a tile and
 * a face share a path, and one that went blank while a new size loads would flash.
 *
 * ⚠ Bounded in bytes, decoded ones: a tile is a quarter of a megabyte and up. Main thread only, like
 * the composition that reads it.
 */
class DecodedPreviews(private val maxBytes: Long = DEFAULT_MAX_BYTES) {
    private class Entry(val bitmap: ImageBitmap) {
        val bytes: Long get() = bitmap.width.toLong() * bitmap.height * BYTES_PER_PIXEL
    }

    /** By path: the picture drawn last, of any size. ⚠ Insertion-ordered and re-inserted on read, as [PreviewCache] is. */
    private val entries = LinkedHashMap<String, Entry>()
    private var heldBytes = 0L

    /** The picture of [path] drawn last, whatever its size. */
    fun held(path: String?): ImageBitmap? {
        if (path == null) return null
        val entry = entries[path] ?: return null
        entries.remove(path)
        entries[path] = entry
        return entry.bitmap
    }

    fun hold(path: String, bitmap: ImageBitmap) {
        entries.remove(path)?.let { heldBytes -= it.bytes }
        val entry = Entry(bitmap)
        if (entry.bytes > maxBytes) return
        entries[path] = entry
        heldBytes += entry.bytes
        while (heldBytes > maxBytes) {
            val oldest = entries.keys.first()
            entries.remove(oldest)?.let { heldBytes -= it.bytes }
        }
    }

    companion object {
        private const val BYTES_PER_PIXEL = 4

        /** About a hundred grid tiles, a few screens of them. */
        const val DEFAULT_MAX_BYTES: Long = 32L * 1024 * 1024
    }
}

/** The app's [DecodedPreviews]; `null` where none is provided, and then nothing is kept. */
val LocalDecodedPreviews = staticCompositionLocalOf<DecodedPreviews?> { null }

/** A reader's load once it has answered: [bitmap] is `null` for no picture or bytes that do not decode. */
internal class LoadedPreview(val bitmap: ImageBitmap?)

/** [loaded]'s picture once it has answered, and until then what was drawn of [path] before. */
@Composable
internal fun drawnPreview(path: String?, loaded: LoadedPreview?): ImageBitmap? =
    if (loaded != null) loaded.bitmap else LocalDecodedPreviews.current?.held(path)
