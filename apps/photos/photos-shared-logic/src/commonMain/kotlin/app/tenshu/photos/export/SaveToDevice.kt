package app.tenshu.photos.export

import app.tenshu.photos.data.PhotosRepository
import app.tenshu.photos.model.Photo

/**
 * The device's own photo library — Android's MediaStore, the iOS photo library — as a place to put
 * a copy of a photograph (`photos-app.md` §45).
 *
 * ⚠⚠ [GalleryItem.capturedAtMs] must reach the library as the item's capture date, written
 * explicitly. A library dates an item from its embedded metadata and, finding none, from the
 * moment it was added — so a screenshot or a messenger image saved without it lands under today.
 */
interface DeviceGallery {
    /** Whether this device has a library this app can add to. The shells offer no Save without it. */
    val available: Boolean

    /** Add [item] to the library. `false` when it was not added — refused permission included. */
    suspend fun save(item: GalleryItem): Boolean
}

/** One file on its way into the device's library. */
class GalleryItem(
    /** File name with its extension, which is what the platform derives the media type from. */
    val name: String,
    val bytes: ByteArray,
    val capturedAtMs: Long,
    val isVideo: Boolean,
)

/** A device with no library to add to. Desktop, and any shell that has not supplied one. */
object NoDeviceGallery : DeviceGallery {
    override val available: Boolean get() = false
    override suspend fun save(item: GalleryItem): Boolean = false
}

/**
 * *Save to device*: copy a photograph out of the realm into the device's library.
 *
 * ⚠⚠ What is handed out is [Photo.previewPath] — an edited photo's rendition, never its original,
 * which a redaction hides (`photos-editing.md` §12.4). An unedited photo's file is copied whole,
 * so its own metadata travels with it.
 *
 * ⚠ The whole file is held in memory for the copy, the limit `originalBytes` already has; a file
 * it cannot return is reported as not saved.
 */
class SaveToDevice(
    private val repository: PhotosRepository,
    private val gallery: DeviceGallery,
) {
    val available: Boolean get() = gallery.available

    suspend fun save(photo: Photo): Boolean {
        if (!gallery.available) return false
        val bytes = repository.originalBytes(photo.previewPath) ?: return false
        return gallery.save(GalleryItem(exportName(photo), bytes, photo.capturedAtMs, photo.isVideo))
    }
}

/**
 * The name a saved copy carries: the photograph's own, with the rendition's extension when it is
 * the rendition that is saved — a rendition's stored name is a content id, which means nothing in
 * a gallery, and its bytes are not the original's format.
 */
fun exportName(photo: Photo): String {
    val rendition = photo.renditionPath ?: return photo.name
    val extension = rendition.substringAfterLast('/').substringAfterLast('.', "")
    val stem = photo.name.substringBeforeLast('.')
    return if (extension.isEmpty()) stem else "$stem.$extension"
}
