package app.tenshu.timeline.data

import app.tenshu.takeout.PhotoSidecar
import app.tenshu.takeout.TakeoutArchive
import app.tenshu.takeout.TakeoutEntryKind
import app.tenshu.takeout.TakeoutRouter
import app.tenshu.takeout.readPhotoSidecar
import org.tenshu.core.TResult
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.file.FileService
import org.tenshu.core.file.Folder
import org.tenshu.core.ifEmptyError
import org.tenshu.core.fold
import org.tenshu.core.entity.get
import org.tenshu.core.collection.list.relations
import org.tenshu.core.collection.list.fields
import org.tenshu.core.resolve
import org.tenshu.core.file.files
import org.tenshu.core.equalTo
import org.tenshu.core.collection.list.select
import org.tenshu.core.collection.list.search
import org.tenshu.photo.setPhotoCaption
import org.tenshu.photo.contentId
import org.tenshu.photo.PhotoService
import org.tenshu.photo.PhotoCaption
import org.tenshu.core.getOrNull
import org.tenshu.core.get
import org.tenshu.core.file.path
import org.tenshu.core.file.ContentId
import org.tenshu.core.file.File
import org.tenshu.core.common.util.runCatchingCancellable
import org.tenshu.core.file.system.createFolder
import org.tenshu.core.file.system.uploadFile
import org.tenshu.sync.client.withBulkWriteTask

/** Where a Takeout import puts the photos it brings in. */
const val TAKEOUT_PHOTOS_FOLDER: String = "/Takeout Photos"

/** C4 lane id for the photo half of a Takeout import. */
private const val TAKEOUT_PHOTO_IMPORT_TASK_KIND = "takeout/photo-import"

/** What the photo half of an import produced. */
data class TakeoutPhotoResult(
    /** Photos uploaded (or already present — the upload is idempotent by path). */
    val imported: Int,
    /** Of those, how many carried a coordinate. ⚠ The number Track A's search actually depends on. */
    val located: Int,
    /** Photos seen in the archive. */
    val found: Int,
    /** Photos whose bytes could not be read (truncated, over the entry ceiling). */
    val unreadable: Int,
    /**
     * Of those imported, how many got the caption their Google Photos sidecar carried
     * (`photos-embedded-captions.md` CAP-5b). ⚠ Not counted: one already captioned, which is kept.
     */
    val captioned: Int = 0,
) {
    companion object {
        val None = TakeoutPhotoResult(imported = 0, located = 0, found = 0, unreadable = 0)
    }
}

/**
 * Brings a Takeout export's **photos** into Drive, with the coordinate its sidecar knows (B5,
 * `takeout-import-and-recall.md` TB-D4).
 *
 * ⭐⭐ **This is what makes Track A's "pictures taken in Munich" answer anything.** Photos backed up
 * from a Tenshu device carry EXIF; photos a user has in Google Photos are the corpus that is
 * actually years deep, and they arrive with their location in a JSON sidecar rather than in the
 * image. Without this, the place search works perfectly over a handful of recent photos.
 *
 * ⚠⚠ **Two passes over the archive, not one.** A sidecar can appear *after* the image it describes,
 * and the streaming reader cannot go back — so pass one reads only the sidecars (small, JSON) and
 * pass two uploads the images with what pass one learned. Buffering the images instead would mean
 * holding a photo export in memory, which is the one thing this whole design avoids.
 *
 * ⚠ Photos are uploaded **one at a time**, each dropped before the next is read. A 40 GB export is
 * a long import, not a large allocation.
 */
class TakeoutPhotoImporter(
    private val client: TenshuClient,
    private val folder: String = TAKEOUT_PHOTOS_FOLDER,
) {

    suspend fun import(archive: TakeoutArchive): TakeoutPhotoResult {
        // ── pass one: the sidecars ────────────────────────────────────────────
        val sidecars = mutableMapOf<String, PhotoSidecar>()
        archive.walk(
            wanted = { TakeoutRouter.kindOfName(it) == TakeoutEntryKind.PHOTO_SIDECAR },
        ) { name, bytes ->
            val parsed = bytes?.let(::readPhotoSidecar) ?: return@walk
            // ⚠⚠ Keyed by the archive folder too: two different pictures named IMG_0001.jpg in two
            // years' folders (a wrapped camera counter, a second phone) must not share one sidecar's
            // time, place or caption.
            sidecars[dirOf(name) + "/" + photoNameOf(name)] = parsed
        }

        // ── pass two: the images ──────────────────────────────────────────────
        var found = 0
        var imported = 0
        var located = 0
        var unreadable = 0
        var captioned = 0

        val fileSystem = client.getService<FileService>(FileService.ID).defaultFileSystem
        // ⚠ Created up front, and a failure here is not fatal: an existing folder answers with an
        // AlreadyExists that the upload below does not care about.
        fileSystem.createFolder(folder)

        // C4: one lane for the whole import, so a decade of photos rides the relay as batched
        // deltas rather than a `SyncBlock` each — the same treatment the timeline half gets.
        client.withBulkWriteTask(TAKEOUT_PHOTO_IMPORT_TASK_KIND) {
            archive.walk(
                wanted = { TakeoutRouter.kindOfName(it) == TakeoutEntryKind.PHOTO },
            ) { name, bytes ->
                found++
                if (bytes == null) {
                    unreadable++
                    return@walk
                }
                val leaf = name.substringAfterLast('/')
                val sidecar = sidecars[dirOf(name) + "/" + leaf]
                // ⚠⚠ Uploaded HERE, inside the walk, so this photo's bytes are collectable before
                // the next entry is read. Queueing them up to upload afterwards would hold the
                // whole export in memory.
                val result = fileSystem.uploadFile(
                    parentPath = folder,
                    fileName = leaf,
                    data = bytes,
                    sourceModifiedAt = sidecar?.takenAtMs,
                    captureLatE7 = sidecar?.latE7,
                    captureLngE7 = sidecar?.lngE7,
                )
                if (result is TResult.Success) {
                    imported++
                    if (sidecar?.hasCoordinate == true) located++
                    val description = sidecar?.description
                    if (description != null && captionFromGoogle("$folder/$leaf", description)) captioned++
                }
            }
        }

        return TakeoutPhotoResult(
            imported = imported,
            located = located,
            found = found,
            unreadable = unreadable,
            captioned = captioned,
        )
    }

    /**
     * The caption the user wrote in Google Photos, as *their* caption here (CAP-D7): they did write it,
     * in Google. ⚠⚠ Never into the file (CAP-D1), and never the file's text layer, which would claim
     * the file said it.
     *
     * ⚠⚠ **Never over a caption that exists**: one there is the user's later word. ⚠ No path reaches
     * that today: content ids are per upload, the file was uploaded a moment ago, and a re-import adds
     * no file. The read is kept because what it guards (writing over the user unseen) costs more than
     * one read, should uploads ever reuse an id. An unreadable one counts as existing.
     * ⚠ Best effort: a photo whose content id or caption cannot be read is imported without it.
     */
    private suspend fun captionFromGoogle(path: String, description: String): Boolean {
        val contentId = runCatchingCancellable {
            var files = client.getService<FileService>(FileService.ID).defaultFileSystem.root.files
            // One level at a time, as a folder listing is reached in this tree.
            var prefix = ""
            for (segment in path.substringBeforeLast('/').trimStart('/').split('/').filter { it.isNotEmpty() }) {
                prefix = "$prefix/$segment"
                val level = prefix
                files = files.search<Folder> { this.path equalTo level }.ifEmptyError().files
            }
            files
                .search<File> { this.path equalTo path }
                .select { fields(File.Field.PATH); relations(File.ContentId) }
                .resolve()
                .getOrNull()
                ?.get(File.ContentId)
                ?.get()
        }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return false
        val photos = runCatchingCancellable { client.getService<PhotoService>(PhotoService.ID) }
            .getOrNull() ?: return false
        val existing = runCatchingCancellable {
            photos.photoCaptions
                .search<PhotoCaption> { this.contentId equalTo contentId }
                .select { fields(PhotoCaption.Field.CONTENT_ID) }
                .resolve()
        }.getOrNull() ?: return false
        // ⚠ A failed read counts as a caption that exists: writing over one we could not see is the risk.
        if (existing.fold(onSuccess = { it != null }, onFailure = { true })) return false
        return runCatchingCancellable { photos.setPhotoCaption(contentId, description) is TResult.Success }
            .getOrDefault(false)
    }

    /**
     * The image a sidecar describes — `IMG_1234.jpg.json` and
     * `IMG_1234.jpg.supplemental-metadata.json` both belong to `IMG_1234.jpg`.
     */
    /** The entry's folder inside the archive, `""` at its root. */
    private fun dirOf(entry: String): String = if ('/' in entry) entry.substringBeforeLast('/') else ""

    private fun photoNameOf(sidecarPath: String): String {
        val leaf = sidecarPath.substringAfterLast('/').removeSuffix(".json")
        val supplemental = leaf.indexOf(".supplemental-meta")
        return if (supplemental > 0) leaf.substring(0, supplemental) else leaf
    }
}
