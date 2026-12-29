@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package org.tenshu.sdk.ios

import app.tenshu.ingest.backup.MediaType
import app.tenshu.ingest.backup.SyncedFolderController
import app.tenshu.ingest.backup.MediaBucket
import app.tenshu.ingest.backup.MediaItem
import app.tenshu.ingest.backup.MediaSourceProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.withContext
import platform.Foundation.NSDate
import platform.Foundation.NSNumber
import platform.Foundation.NSPredicate
import platform.Foundation.NSSortDescriptor
import platform.Foundation.dateWithTimeIntervalSince1970
import platform.Foundation.dateWithTimeIntervalSinceReferenceDate
import platform.Foundation.numberWithInt
import platform.Foundation.timeIntervalSince1970
import platform.Foundation.timeIntervalSinceReferenceDate
import platform.Photos.PHAsset
import platform.Photos.PHAssetCollection
import platform.Photos.PHAssetCollectionSubtypeAny
import platform.Photos.PHAssetCollectionSubtypeSmartAlbumFavorites
import platform.Photos.PHAssetCollectionSubtypeSmartAlbumPanoramas
import platform.Photos.PHAssetCollectionSubtypeSmartAlbumScreenshots
import platform.Photos.PHAssetCollectionSubtypeSmartAlbumSelfPortraits
import platform.Photos.PHAssetCollectionSubtypeSmartAlbumUserLibrary
import platform.Photos.PHAssetCollectionTypeAlbum
import platform.Photos.PHAssetCollectionTypeSmartAlbum
import platform.Photos.PHAssetMediaTypeImage
import platform.Photos.PHAssetMediaTypeVideo
import platform.Photos.PHFetchOptions

/**
 * iOS PhotoKit [MediaSourceProvider] for the Synced-Folders reframe (ios-drive-parity.md P6b) —
 * the iOS analogue of `AndroidMediaSourceProvider`, plugged into the SHARED, source-generic
 * `SyncedFolderController` (commonMain) with no engine change. It answers the two questions the
 * backup loop asks about the photo library: "what buckets?" and "what's new since the cursor?".
 *
 * **Buckets:** the user's photo library ("All Photos", the `smartAlbumUserLibrary` smart album),
 * plus — only when All Photos is *not* selected — the user's own albums, so the "a new album
 * appeared" prompt has something to diff (see [userLibrarySelected] for why that condition is
 * load-bearing). The per-item **cursor is the asset's exact `creationDate`** ([IosPhotoCursor]) — a
 * monotonic watermark the engine advances as each upload lands (§3.5); `listNewItems` fetches
 * strictly-newer assets oldest-first via a `creationDate > cursor` predicate.
 *
 * **`observeChanges` returns `emptyFlow()` in v1** — the live "new photo → auto-drain" trigger (a
 * `PHPhotoLibraryChangeObserver`) is deferred; the foreground "Back up now" catch-up and the P6a
 * background wake drive drains, which matches the honest "open the app to finish" iOS UX (iOS
 * grants no guaranteed background wake anyway). Enumeration requires photo-library authorization
 * (requested Swift-side); an unauthorized library simply fetches empty.
 */
class IosMediaSourceProvider(
    /**
     * Whether the user is backing up "All Photos".
     *
     * ⚠ **The one place iOS is not Android.** An Android bucket is a directory, so a
     * photo lives in exactly one; an iOS album is a *view*, so an asset in an album is
     * ALSO in the user library. Offering albums alongside a selected All Photos would
     * upload every album member twice — once to `/Backup/<device>/All Photos`, once to
     * `/Backup/<device>/<Album>` — and the §3.5 dedup backstop would not catch it,
     * because it dedups per destination path and these are different paths.
     *
     * So albums are enumerated only once All Photos is deselected, i.e. exactly when
     * they stop being redundant. Defaults to `true` (albums hidden) so any caller that
     * does not wire this up keeps today's single-bucket behaviour.
     */
    private val userLibrarySelected: suspend () -> Boolean = { true },
    /**
     * Whether photo access is **limited** right now. PhotoKit then shows no album, only the
     * photos the user allowed, and the one bucket is [PhotoBackupSurface.ALLOWED_PHOTOS_BUCKET_ID].
     */
    private val limitedAccess: () -> Boolean = { false },
) : MediaSourceProvider {

    private companion object {
        /** Smart albums worth offering: real user intent, not just a media-type view.
         *  Deliberately NOT "Recents" (that is the user library) nor the media-type
         *  albums (Videos, Live Photos), which slice rather than curate. */
        val CURATED_SMART_ALBUMS = listOf(
            PHAssetCollectionSubtypeSmartAlbumScreenshots,
            PHAssetCollectionSubtypeSmartAlbumFavorites,
            PHAssetCollectionSubtypeSmartAlbumSelfPortraits,
            PHAssetCollectionSubtypeSmartAlbumPanoramas,
        )
    }

    /** The default bucket id — the user photo library smart album. */
    private val userLibraryBucketId = PhotoBackupSurface.USER_LIBRARY_BUCKET_ID

    override suspend fun listBuckets(includeVideo: Boolean): List<MediaBucket> {
        val allPhotosSelected = userLibrarySelected()
        val limited = limitedAccess()
        return withContext(Dispatchers.Default) {
            val library = userLibraryCollection() ?: return@withContext emptyList()
            if (limited) {
                // Same folder as All Photos, so a photo already there is skipped by its path.
                return@withContext listOf(
                    MediaBucket(
                        id = PhotoBackupSurface.ALLOWED_PHOTOS_BUCKET_ID,
                        displayName = "All Photos",
                        itemCount = countIn(library, includeVideo),
                    )
                )
            }
            val userLibrary = MediaBucket(
                id = userLibraryBucketId,
                displayName = "All Photos",
                itemCount = countIn(library, includeVideo),
            )
            // Albums are redundant while All Photos is selected — and worse than
            // redundant, they would double-upload. See [userLibrarySelected].
            if (allPhotosSelected) listOf(userLibrary) else listOf(userLibrary) + userAlbums(includeVideo)
        }
    }

    /**
     * The user's albums, **unconditionally** — the settings picker has to show them even
     * while All Photos is selected, which is exactly the case [listBuckets] hides them in.
     * That split is deliberate: the engine sees the guarded view (so it can never
     * double-upload), the picker sees the whole truth (so the user can switch).
     */
    suspend fun listAlbums(includeVideo: Boolean = false): List<MediaBucket> =
        withContext(Dispatchers.Default) { userAlbums(includeVideo) }

    /**
     * The albums offered as backup targets: the user's hand-made albums, plus a small
     * curated set of smart albums.
     *
     * ⚠ An earlier revision excluded smart albums outright, reasoning that they overlap
     * the user library. That reasoning was wrong: in album mode the library is
     * deselected, so *that* overlap is moot — and the overlap that does remain
     * (album-vs-album) applies just as much to hand-made albums, since a photo can sit
     * in two of those too. Excluding smart albums bought no safety and removed the
     * albums most people actually have: plenty of libraries contain zero user albums
     * but always contain Screenshots and Favourites.
     *
     * "Recents" is still excluded — it *is* the user library under another name, so
     * offering it would reintroduce the real overlap the mode split exists to prevent.
     */
    private fun userAlbums(includeVideo: Boolean): List<MediaBucket> {
        val albums = ArrayList<MediaBucket>()
        collect(PHAssetCollectionTypeAlbum, PHAssetCollectionSubtypeAny, includeVideo, albums)
        for (subtype in CURATED_SMART_ALBUMS) {
            collect(PHAssetCollectionTypeSmartAlbum, subtype, includeVideo, albums)
        }
        return albums
    }

    private fun collect(
        type: platform.Photos.PHAssetCollectionType,
        subtype: platform.Photos.PHAssetCollectionSubtype,
        includeVideo: Boolean,
        into: MutableList<MediaBucket>,
    ) {
        val result = PHAssetCollection.fetchAssetCollectionsWithType(type, subtype, options = null)
        for (index in 0 until result.count.toInt()) {
            val collection = result.objectAtIndex(index.toULong()) as? PHAssetCollection ?: continue
            val count = countIn(collection, includeVideo)
            // Empty albums are dropped: nothing to back up, and they would only pad the
            // picker. They reappear as soon as they hold something.
            if (count == 0) continue
            into += MediaBucket(
                id = collection.localIdentifier,
                displayName = collection.localizedTitle ?: collection.localIdentifier,
                itemCount = count,
            )
        }
    }

    private fun countIn(collection: PHAssetCollection, includeVideo: Boolean): Int =
        PHAsset.fetchAssetsInAssetCollection(
            collection,
            options = fetchOptions(null, if (includeVideo) Media.IMAGES_AND_VIDEOS else Media.IMAGES),
        ).count.toInt()

    override fun observeChanges(watched: Set<String>): Flow<Unit> = emptyFlow()

    override suspend fun listNewItems(
        bucketId: String,
        sinceCursor: String?,
        includeVideo: Boolean,
    ): List<MediaItem> = itemsNewerThan(bucketId, sinceCursor, if (includeVideo) Media.IMAGES_AND_VIDEOS else Media.IMAGES)

    override suspend fun listNewVideos(bucketId: String, sinceCursor: String?): List<MediaItem> =
        itemsNewerThan(bucketId, sinceCursor, Media.VIDEOS)

    private suspend fun itemsNewerThan(
        bucketId: String,
        sinceCursor: String?,
        media: Media,
    ): List<MediaItem> = withContext(Dispatchers.Default) {
        val collection = collectionFor(bucketId) ?: return@withContext emptyList()
        val result = PHAsset.fetchAssetsInAssetCollection(
            collection,
            options = fetchOptions(sinceCursor, media),
        )
        val assets = ArrayList<PHAsset>(result.count.toInt())
        for (index in 0 until result.count.toInt()) {
            (result.objectAtIndex(index.toULong()) as? PHAsset)?.let(assets::add)
        }
        // The fetch is coarse (`>=` the watermark's date); [IosPhotoCursor.newerThan] orders by
        // (date, id) and drops what the watermark has already passed, ties included.
        val byId = assets.associateBy { it.localIdentifier }
        IosPhotoCursor.newerThan(
            assets.map { IosPhotoCursor.Row(IosPhotoCursor.secondsOf(it.creationDate), it.localIdentifier) },
            sinceCursor,
        ).map { row ->
            val asset = byId.getValue(row.id)
            val video = asset.mediaType == PHAssetMediaTypeVideo
            val original = IosPhotoLibrary.originalResource(asset)
            MediaItem(
                uri = IosPhotoLibrary.uriFor(asset.localIdentifier),
                fileName = IosPhotoLibrary.originalFileName(asset, original),
                addedAtMillis = (asset.creationDate?.timeIntervalSince1970 ?: 0.0).times(1000.0).toLong(),
                cursor = IosPhotoCursor.encode(row),
                type = if (video) MediaType.VIDEO else MediaType.IMAGE,
                // ⚠ Videos only: the size is what keeps one larger than an upload takes from
                // being exported ([IosPhotoLibrary.MAX_EXPORT_BYTES]). A photo is not sized,
                // so the content skip reads photos one at a time.
                sizeBytes = if (video) original?.let(IosPhotoLibrary::sizeOf) else null,
            )
        }
    }

    /** Resolve a bucket id back to its collection: the user-library sentinel, else a
     *  PhotoKit `localIdentifier` for one of the user's albums. */
    private fun collectionFor(bucketId: String): PHAssetCollection? =
        if (bucketId == userLibraryBucketId || bucketId == PhotoBackupSurface.ALLOWED_PHOTOS_BUCKET_ID) {
            userLibraryCollection()
        } else {
            PHAssetCollection.fetchAssetCollectionsWithLocalIdentifiers(
                listOf(bucketId),
                options = null,
            ).firstObject() as? PHAssetCollection
        }

    private fun userLibraryCollection(): PHAssetCollection? =
        PHAssetCollection.fetchAssetCollectionsWithType(
            PHAssetCollectionTypeSmartAlbum,
            PHAssetCollectionSubtypeSmartAlbumUserLibrary,
            options = null,
        ).firstObject() as? PHAssetCollection

    /** Which media types a fetch takes. */
    internal enum class Media { IMAGES, IMAGES_AND_VIDEOS, VIDEOS }

    /** A fetch bound by "strictly newer than [sinceCursor]" + the image/video media-type filter,
     *  sorted oldest-first so the cursor advances monotonically. */
    private fun fetchOptions(sinceCursor: String?, media: Media): PHFetchOptions =
        PHFetchOptions().apply {
            sortDescriptors = listOf(
                NSSortDescriptor.sortDescriptorWithKey("creationDate", ascending = true),
            )
            predicate = buildPredicate(sinceCursor, media)
        }

    internal fun buildPredicate(sinceCursor: String?, includeVideo: Boolean): NSPredicate =
        buildPredicate(sinceCursor, if (includeVideo) Media.IMAGES_AND_VIDEOS else Media.IMAGES)

    internal fun buildPredicate(sinceCursor: String?, media: Media): NSPredicate {
        val image = NSNumber.numberWithInt(PHAssetMediaTypeImage.toInt())
        val video = NSNumber.numberWithInt(PHAssetMediaTypeVideo.toInt())
        val mediaClause = if (media == Media.IMAGES_AND_VIDEOS) {
            "(mediaType == %@ OR mediaType == %@)"
        } else {
            "mediaType == %@"
        }
        val mediaArgs: List<Any> = when (media) {
            Media.IMAGES -> listOf(image)
            Media.IMAGES_AND_VIDEOS -> listOf(image, video)
            Media.VIDEOS -> listOf(video)
        }
        val watermark = sinceCursor?.let(IosPhotoCursor::decode)
        return if (watermark != null) {
            // `>=` when the watermark names its asset: a tie on the date is settled by the id, in
            // [IosPhotoCursor.newerThan], never by the fetch.
            val op = if (watermark.afterId != null) ">=" else ">"
            NSPredicate.predicateWithFormat(
                "creationDate $op %@ AND $mediaClause",
                argumentArray = listOf(NSDate.dateWithTimeIntervalSinceReferenceDate(watermark.seconds)) + mediaArgs,
            )
        } else {
            NSPredicate.predicateWithFormat(mediaClause, argumentArray = mediaArgs)
        }
    }
}

/**
 * The photo-library watermark: an asset's **exact** `creationDate`, plus its `localIdentifier`.
 *
 * ⚠⚠ It was once epoch-millis, truncated, under a `creationDate > cursor` predicate. A real
 * `creationDate` carries sub-millisecond digits, so the newest backed-up asset sat a fraction of a
 * millisecond *after* its own cursor and every drain offered it again: the run's total grew by it
 * each time, and the cursor write that followed was a synced preference write, so a push, whose
 * sync-health change re-triggered the drain. On a 14-photo library that was "Uploading 828 of 828"
 * and over a thousand `POST /sync/push` in two minutes with nothing to back up
 * (`ios-drive-parity.md` §31).
 *
 * The date is `timeIntervalSinceReferenceDate` — the double `NSDate` stores — written with Kotlin's
 * round-tripping `Double.toString`, so decoding gives back the identical date.
 *
 * ⚠⚠ The id is what makes an exact date safe. Photos' *Duplicate* and edited copies keep the
 * original's `creationDate` to the bit, so a date alone under `>` would skip the second of a pair
 * for good once the first advanced the cursor and the second failed (the cursor freezes there).
 * Order is (date, id) everywhere, and the watermark passes an asset only by both.
 *
 * ⚠ A legacy millisecond cursor (digits only) still decodes, to `> that instant` as it always
 * meant: the newest asset is offered once more, and the cursor written after it is the new kind.
 */
internal object IosPhotoCursor {
    private const val PREFIX = "ref:"
    private const val ID_SEPARATOR = '|'

    /**
     * Where an undated asset sorts: before every real date. ⚠ Not `0.0`, which is 2001-01-01 — an
     * undated asset there would move the watermark past every scan and import dated 1970–2001.
     */
    const val UNDATED_SECONDS = -1.0e12

    /** One fetched asset, as the watermark orders it. */
    data class Row(val seconds: Double, val id: String)

    /** What a cursor says has been passed. [afterId] is `null` for a legacy cursor (date only). */
    data class Watermark(val seconds: Double, val afterId: String?)

    fun secondsOf(created: NSDate?): Double = created?.timeIntervalSinceReferenceDate ?: UNDATED_SECONDS

    fun encode(row: Row): String = "$PREFIX${row.seconds}$ID_SEPARATOR${row.id}"

    /** The watermark a cursor names, or `null` for one this provider never wrote (read as "no cursor"). */
    fun decode(cursor: String): Watermark? {
        if (cursor.startsWith(PREFIX)) {
            val body = cursor.removePrefix(PREFIX)
            val cut = body.indexOf(ID_SEPARATOR)
            if (cut < 0) return body.toDoubleOrNull()?.let { Watermark(it, afterId = null) }
            val seconds = body.substring(0, cut).toDoubleOrNull() ?: return null
            return Watermark(seconds, afterId = body.substring(cut + 1))
        }
        val legacyMillis = cursor.toLongOrNull() ?: return null
        // The same instant `> legacyMillis` always named, expressed against the reference date.
        val legacy = NSDate.dateWithTimeIntervalSince1970(legacyMillis / 1000.0)
        return Watermark(legacy.timeIntervalSinceReferenceDate, afterId = null)
    }

    /**
     * [rows] oldest-first by (date, id), minus everything [cursor] has passed. The fetch only bounds
     * by date; this is the authority, so the fetch may over-include and never under-include.
     */
    fun newerThan(rows: List<Row>, cursor: String?): List<Row> {
        val sorted = rows.sortedWith(compareBy<Row>({ it.seconds }, { it.id }))
        val mark = cursor?.let(::decode) ?: return sorted
        return sorted.filter { row ->
            when {
                row.seconds > mark.seconds -> true
                row.seconds < mark.seconds -> false
                else -> mark.afterId != null && row.id > mark.afterId
            }
        }
    }
}
