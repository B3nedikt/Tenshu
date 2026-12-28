package app.tenshu.photos.data

import app.tenshu.ingest.backup.backupDestinationFolder
import org.tenshu.core.Data
import org.tenshu.core.TResult
import org.tenshu.core.common.TenshuClient

/**
 * A photo the user picked in the system picker, staged where this app can read it
 * (`photos-ios-standalone-library.md` §5).
 *
 * [capturedAtMs] is when it was taken, as the platform read it from the file's own metadata. For a
 * file that carries none (a screenshot) it is the best date the platform has for it, or `null`, and
 * the photo is then dated now. ⚠ Never the pick's moment for a photo that says when it was taken:
 * it would sort to the top of a feed it does not belong at the top of.
 */
data class PickedPhoto(
    val uri: String,
    val fileName: String,
    val capturedAtMs: Long?,
)

/** What became of one [PickedPhoto]. */
enum class AddPhotoOutcome {
    ADDED,

    /** The realm already holds these bytes, here or anywhere else: nothing was written. */
    ALREADY_IN_LIBRARY,

    /** The realm has no room for it. */
    NO_ROOM,

    /** It could not be read, or the write was refused. */
    FAILED,
}

/** One outcome per picked photo, in the order they were picked. */
data class AddPhotosResult(val outcomes: List<AddPhotoOutcome>) {
    val added: Int get() = outcomes.count { it == AddPhotoOutcome.ADDED }
    val alreadyInLibrary: Int get() = outcomes.count { it == AddPhotoOutcome.ALREADY_IN_LIBRARY }
    val noRoom: Int get() = outcomes.count { it == AddPhotoOutcome.NO_ROOM }
    val failed: Int get() = outcomes.count { it == AddPhotoOutcome.FAILED }

    companion object {
        /** Nothing was written: the library could not be reached at all. */
        fun allFailed(count: Int) = AddPhotosResult(List(count) { AddPhotoOutcome.FAILED })
    }
}

/**
 * How a picked photo's bytes are read on this platform: hashed before the upload it may avoid, and
 * uploaded by reference so the read happens inside the operation.
 *
 * ⚠ A seam because only iOS has an implementation (`IosPickedPhotoSource`): Android and desktop add
 * photos in Drive, and bind none.
 */
interface PickedPhotoSource {
    /**
     * The hash `File.contentHash` would carry for the file at [uri] (`foldContentHash`), or `null`
     * when it cannot be read. ⚠ Never a made-up value: an unreadable file must not read as held.
     */
    suspend fun contentHash(uri: String): String?

    /** Upload the file at [uri] as a NEW file [fileName] in [folder]. */
    suspend fun upload(
        client: TenshuClient,
        folder: String,
        fileName: String,
        uri: String,
        capturedAtMs: Long?,
    ): TResult<Data?>
}

/** The bucket picked photos are filed under, beside this device's backup buckets. */
const val ADDED_PHOTOS_BUCKET = "Added in Photos"

/**
 * Where picked photos go: `/Backup/<device>/Added in Photos`.
 *
 * ⚠⚠ Inside the backup tree and under the backup's own device label, so that when Drive is
 * installed, or another device joins, they already sit where this device's backup lives, and so
 * that photo reads rank them as photographs (`CapturedPhoto.backedUp`).
 */
fun addedPhotosFolder(deviceLabel: String): String = backupDestinationFolder(deviceLabel, ADDED_PHOTOS_BUCKET)

/**
 * [fileName] with a counter before its extension: `IMG_0042.HEIC`, 2 → `IMG_0042 (2).HEIC`. For a
 * different photo that carries a name the folder already has.
 */
fun numberedFileName(fileName: String, n: Int): String {
    val dot = fileName.lastIndexOf('.')
    return if (dot <= 0) "$fileName ($n)" else "${fileName.substring(0, dot)} ($n)${fileName.substring(dot)}"
}
