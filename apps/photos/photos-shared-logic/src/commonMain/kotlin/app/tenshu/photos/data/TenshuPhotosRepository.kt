package app.tenshu.photos.data

import androidx.paging.PagingData
import app.tenshu.ingest.IndexedContent
import app.tenshu.ingest.RealmContentReads
import app.tenshu.ingest.backup.TenshuBackupPreferences
import app.tenshu.photos.data.TenshuPhotosRepository.Companion.DEFAULT_PAGE_SIZE
import app.tenshu.photos.model.FaceGroup
import app.tenshu.photos.model.FaceRejection
import app.tenshu.photos.model.FaceRegion
import app.tenshu.photos.model.GroupFace
import app.tenshu.photos.model.NamingOutcome
import app.tenshu.photos.model.PeopleStatus
import app.tenshu.photos.model.Photo
import app.tenshu.photos.model.PhotoDetails
import app.tenshu.photos.model.PhotoLabel
import app.tenshu.photos.model.PhotoPlace
import app.tenshu.photos.model.photosTakenAt
import app.tenshu.photos.model.placeAreas
import app.tenshu.photos.model.PlaceArea
import app.tenshu.photos.model.PlacePhotos
import app.tenshu.photos.model.MAX_COUNTRY_AREAS
import app.tenshu.photos.model.MAX_PLACE_AREAS
import app.tenshu.photos.model.PLACE_PAGE_BUDGET
import app.tenshu.photos.model.CountryPhotos
import app.tenshu.photos.model.countryAreas
import app.tenshu.photos.model.photosTakenIn
import app.tenshu.photos.model.SemanticSearchStatus
import app.tenshu.photos.model.TextSearchStatus
import app.tenshu.photos.model.photoPlaceOrNull
import app.tenshu.reachability.ControlReachability
import app.tenshu.reachability.UnreachableReason
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.tenshu.core.collection.list.changes
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import org.tenshu.core.Data
import org.tenshu.core.TResult
import org.tenshu.core.collection.list.Selector
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.count
import org.tenshu.core.collection.list.drop
import org.tenshu.core.collection.list.fields
import org.tenshu.core.collection.list.filter
import org.tenshu.core.collection.list.getAll
import org.tenshu.core.collection.list.relations
import org.tenshu.core.collection.list.search
import org.tenshu.core.collection.list.select
import org.tenshu.core.collection.list.sortByDescending
import org.tenshu.core.collection.list.take
import org.tenshu.core.collection.list.toList
import org.tenshu.core.collection.list.traverse
import org.tenshu.core.common.TenshuClient
import org.tenshu.storage.InsufficientStorageError
import org.tenshu.core.common.util.bestEffort
import org.tenshu.core.common.util.runCatchingCancellable
import org.tenshu.core.contains
import org.tenshu.core.core.ListBuilder
import org.tenshu.core.entity.Entity
import org.tenshu.core.entity.get
import org.tenshu.core.equalTo
import org.tenshu.core.file.CameraMake
import org.tenshu.core.file.CameraModel
import org.tenshu.core.file.CaptureLatE7
import org.tenshu.core.file.captureLatE7
import org.tenshu.core.file.captureLngE7
import org.tenshu.core.file.CaptureLngE7
import org.tenshu.core.file.Category
import org.tenshu.core.file.ContentHash
import org.tenshu.core.file.ContentId
import org.tenshu.core.file.CreatedAt
import org.tenshu.core.file.Data
import org.tenshu.photo.clearPhotoCaption
import org.tenshu.photo.setPhotoCaption
import org.tenshu.photo.PhotoCaption
import app.tenshu.photos.model.UserCaption
import org.tenshu.preference.client.setForDevice
import org.tenshu.preference.client.readOnceForDeviceOrNull
import org.tenshu.preference.client.preferenceService
import app.tenshu.photos.settings.PhotosPreferences
import app.tenshu.ingest.DeviceIdentity
import org.tenshu.core.file.ExtractedTextCodec
import org.tenshu.core.file.TextLayer
import org.tenshu.core.file.DurationMs
import org.tenshu.core.file.File
import org.tenshu.core.file.FileCategory
import org.tenshu.core.file.Folder
import org.tenshu.core.file.GetStoredThumbnail
import org.tenshu.core.file.MediaMetadata
import org.tenshu.core.file.Orientation
import org.tenshu.core.file.PixelHeight
import org.tenshu.core.file.PixelWidth
import org.tenshu.core.TByteArray
import org.tenshu.core.relation.Property
import org.tenshu.core.file.Preview
import org.tenshu.core.file.Size
import org.tenshu.core.file.EDIT_RENDITIONS_ROOT
import org.tenshu.core.file.TRASH_ROOT
import org.tenshu.core.file.Thumbnail
import org.tenshu.core.file.ThumbnailLarge
import org.tenshu.core.file.ThumbnailXLarge
import org.tenshu.core.file.ThumbnailXXLarge
import org.tenshu.core.file.ViewerPreview
import org.tenshu.core.file.ThumbnailMotion
import app.tenshu.photos.ui.screens.feed.MotionTrace
import kotlin.time.TimeSource
import org.tenshu.core.file.isMedia
import org.tenshu.core.file.isTrashedPath
import org.tenshu.core.file.createdAt
import org.tenshu.core.file.fileCategoryForName
import org.tenshu.core.file.files
import org.tenshu.core.file.category
import org.tenshu.core.file.contentId
import org.tenshu.core.oneOf
import org.tenshu.core.file.name
import org.tenshu.core.file.notTrashed
import org.tenshu.core.file.path
import org.tenshu.core.file.readMediaMetadata
import org.tenshu.core.file.system.AlreadyExistsError
import org.tenshu.core.file.system.createFolder
import org.tenshu.core.file.system.deleteFile
import org.tenshu.core.file.system.ensureThumbnailClass
import org.tenshu.core.file.system.hasLocalData
import org.tenshu.core.file.system.moveFile
import org.tenshu.core.fold
import org.tenshu.core.getOrNull
import org.tenshu.core.messageOrNull
import org.tenshu.core.ifEmptyError
import org.tenshu.core.inRange
import org.tenshu.core.paging.keysetPagingSource
import org.tenshu.core.paging.seekablePagingConfig
import org.tenshu.core.place.Place
import org.tenshu.core.place.city
import org.tenshu.core.place.label
import org.tenshu.core.place.latE7
import org.tenshu.core.place.lngE7
import org.tenshu.core.place.placeId
import org.tenshu.core.relation.eager
import org.tenshu.core.resolve
import org.tenshu.file.client.asksForHeroByName
import org.tenshu.file.client.fileService
import org.tenshu.sync.client.syncService
import org.tenshu.sync.openStreamingContent
import org.tenshu.inference.FaceGroupsUnavailable
import org.tenshu.inference.renamePerson
import org.tenshu.contact.Person
import org.tenshu.contact.client.contactService
import org.tenshu.contact.displayName
import org.tenshu.inference.INDEX_MARKER_LABEL
import org.tenshu.inference.MediaLabel
import org.tenshu.inference.SemanticSearchUnavailable
import org.tenshu.inference.client.inferenceService
import org.tenshu.inference.capability
import org.tenshu.inference.confidencePerMille
import org.tenshu.inference.filePath
import org.tenshu.inference.label
import org.tenshu.inference.faceGroups
import org.tenshu.inference.nameFaceGroup
import org.tenshu.inference.namePetGroup
import org.tenshu.inference.peopleIndexChanges
import org.tenshu.inference.petGroups
import org.tenshu.inference.petGroupingCandidates
import org.tenshu.inference.rejectPetGrouping
import org.tenshu.inference.faceSuggestionRejections
import org.tenshu.inference.rejectFaceSuggestion
import org.tenshu.inference.photosLike
import org.tenshu.inference.ContentSearchUnavailable
import org.tenshu.inference.filesContaining
import org.tenshu.photo.Album
import org.tenshu.photo.AlbumEntry
import app.tenshu.photos.edit.EditRecipe
import app.tenshu.photos.edit.EditRecipeCodec
import org.tenshu.photo.PhotoEdit
import org.tenshu.photo.PhotoFlags
import org.tenshu.photo.clearPhotoEdit
import org.tenshu.photo.recipe
import org.tenshu.photo.redacted
import org.tenshu.photo.renditionPath
import org.tenshu.photo.setPhotoEdit
import org.tenshu.photo.PhotoService
import org.tenshu.photo.TrashedPhoto
import org.tenshu.photo.addToAlbum
import org.tenshu.photo.albumId
import org.tenshu.photo.clearTrashedPhoto
import org.tenshu.photo.client.photoService
import org.tenshu.photo.contentId
import org.tenshu.photo.text
import org.tenshu.photo.coverContentId
import org.tenshu.photo.createdAt
import org.tenshu.photo.deleteAlbum
import org.tenshu.photo.favourite
import org.tenshu.photo.filePath
import org.tenshu.photo.hidden
import org.tenshu.photo.name
import org.tenshu.photo.originalPath
import org.tenshu.photo.position
import org.tenshu.photo.recordTrashedPhoto
import org.tenshu.photo.removeFromAlbum
import org.tenshu.photo.saveAlbum
import org.tenshu.photo.setPhotoFlags
import org.tenshu.photo.trashPath
import org.tenshu.photo.trashedAt
import org.tenshu.place.client.placeService

/**
 * The Photos feed, read from the **Control** proxy's `:file-service` over IPC
 * (`photos-app.md` §9.1 — the shape `PhotosFeedChainTest` pins).
 *
 * ⚠⚠ **Not `photosCapturedBetween`.** That op and its sibling `photosNear` exist for Timeline and
 * Mia, and their own KDocs are explicit about the trade they made: an O(files-in-realm) scan
 * returning three scalars, with no paging and no index. A feed pages continuously, so it needs the
 * chain — which can express the window, the ordering and the bound, and which streams.
 *
 * ⚠ The page is still a full-tree walk (`traverse()`), and what one costs at 20 000 photos is an
 * open device measurement, not something a unit test can answer. Until it is run,
 * [DEFAULT_PAGE_SIZE] is a guess made on the safe side.
 */
class TenshuPhotosRepository(
    private val client: TenshuClient,
    /**
     * The app's reachability engine, **read from and never written to**. Failures are classified
     * from `proxyConnected` by [pageReadFailure] and its siblings; successes say nothing, because
     * the executor classifies the round trip and `answered` wakes the probe.
     * `ControlReachability.markReachable`/`markUnreachable` carry why neither is a repository's
     * call to make.
     */
    // ⚠ Required, never defaulted (ADR 0025 §8.6): `null` only where no engine exists (tests), stated there.
    private val reachability: ControlReachability?,
    /**
     * Where a new album's id gets its uniqueness. ⚠ A parameter because this module has no clock
     * dependency of its own and a test must be able to make an id predictable.
     */
    private val clockMs: () -> Long = { 0L },
    /**
     * Where the library watch keeps its observers ([libraryWatch]) — `null`, the default, and there is
     * no watch: the Compose shells pass none and follow [libraryChanges] while the tab is shown instead.
     */
    private val watchScope: CoroutineScope? = null,
    /** How an edited copy is uploaded (ED-1) — inline, except on Android ([EditedCopyUpload]). */
    private val copyUpload: EditedCopyUpload = InlineEditedCopyUpload,
    /**
     * Where an edited copy's upload runs on once the copy is on the device (`photos-editing.md`
     * §9.6). The upload op returns only after Control has pushed the bytes to the relay — a slow or
     * absent network held the editor's spinner for 55 s — so with a scope the save returns as soon
     * as the copy's row can be read, and the op finishes here. ⚠ Must outlive the editor (the app's
     * scope, never a view model's). `null`, the default: the save waits for the op, as before.
     */
    private val copyUploadScope: CoroutineScope? = null,
    /**
     * Monotonic milliseconds, for the clip mint-on-view backoff ([mintMotionClipOnView]). ⚠ Not
     * [clockMs], which production leaves at its `0` default; a test passes its own.
     */
    private val monotonicMs: () -> Long = TimeSource.Monotonic.markNow().let { start -> { start.elapsedNow().inWholeMilliseconds } },
    /** How a picked photo is read ([addPhotos]). `null`, the default, where the platform adds photos in Drive: every add fails. */
    private val pickedPhotos: PickedPhotoSource? = null,
    /**
     * This device's folder name under the backup root. ⚠ The backup's own label, never another
     * spelling: a second one files picked photos in a sibling of the folder backup writes to.
     */
    private val deviceLabel: suspend () -> String? = TenshuBackupPreferences(client).let { backup -> { backup.deviceLabel() } },
) : PhotosRepository {

    // ── what Collections reads, as chains (`photos-ios.md` §8.22.3) ─────────────────────────────────
    //
    // ⚠⚠ ONE definition each, used by the read AND by the watch on it ([libraryWatch]): the watch
    // observes exactly what the read reads, so a field the read selects cannot change unobserved.
    // ⚠ Why not the bare lists: a `File` observed bare diffs by its path alone, so a change in
    // place signals nothing (`drive-sorted-folder-paging.md` §3 B5). Whether these five lists share
    // that is NOT established — `RealRepositoryReadTest` passes with albums and flags observed bare
    // — and observing the read's own projection is what makes the answer not matter.

    private fun albumRows() = client.photoService.albums
        .select {
            fields(
                Album.Field.ALBUM_ID,
                Album.Field.NAME,
                Album.Field.CREATED_AT,
                Album.Field.COVER_CONTENT_ID,
            )
        }

    private fun placeRows() = client.placeService.places
        .select {
            fields(
                Place.Fields.PLACE_ID,
                Place.Fields.LABEL,
                Place.Fields.CITY,
                Place.Fields.LAT_E7,
                Place.Fields.LNG_E7,
            )
        }

    private fun entryRows() = client.photoService.albumEntries
        .select {
            fields(
                AlbumEntry.Field.ALBUM_ID,
                AlbumEntry.Field.CONTENT_ID,
                AlbumEntry.Field.FILE_PATH,
                AlbumEntry.Field.POSITION,
            )
        }

    private fun flagRows() = client.photoService.photoFlags
        .select {
            fields(
                PhotoFlags.Field.CONTENT_ID,
                PhotoFlags.Field.FAVOURITE,
                PhotoFlags.Field.HIDDEN,
            )
        }

    /** ⚠ No `recipe`: the index needs the rendition only, and a recipe can be kilobytes of ink. */
    private fun editRows() = client.photoService.photoEdits
        .select {
            fields(
                PhotoEdit.Field.CONTENT_ID,
                PhotoEdit.Field.RENDITION_PATH,
                PhotoEdit.Field.REDACTED,
            )
        }

    private fun labelRows() = client.inferenceService.labels
        .select {
            fields(
                MediaLabel.Fields.FILE_PATH,
                MediaLabel.Fields.LABEL,
                MediaLabel.Fields.CONFIDENCE_PER_MILLE,
                // ⚠⚠ Needed to tell a person's NAME from a model's TAG.
                // Unselected, every name typed into People also becomes a Things card.
                MediaLabel.Fields.CAPABILITY,
            )
        }

    private val watch = MutableLibraryWatch()

    /** How many of [watchedLists] have a live observer, and how many collected feeds do. */
    private val listsObserved = MutableStateFlow(0)
    private val feedsObserved = MutableStateFlow(0)
    private val watchStarted = MutableStateFlow(false)

    /**
     * Whether what the Collections tab reads has changed (`photos-ios.md` §8.22.3).
     *
     * Two kinds of source, because they cost differently:
     * - **The albums, their entries, the flags, the places, the labels** — small lists, each observed
     *   with a signal-only stream of its own, started on the first call and kept for the process.
     * - **The files** — NOT observed again. The feed already observes the whole tree, a second
     *   signal-only stream would re-evaluate it per change (`tech-debt.md`), and two observers of one
     *   chain share a stream id. The feed's own reload signal is taken instead ([feedPaging]).
     *
     * ⚠⚠ So [LibraryWatch.watching] needs a COLLECTED feed. With none — Collections opened before the
     * Library was ever built — it is false, and the tab re-reads on every return as it always did.
     * The promise is therefore exact: **Collections is never staler than the Library's own grid.**
     * ⚠ A file changed in place (same path) signals nothing to either; nothing Collections draws
     * from a file changes in place today.
     * ⚠ `faceGroups` has no list to observe — the clusters are this device's. What moves them here is
     * the indexer, which writes a marker label per file it indexes, and labels are observed.
     * ⚠⚠ **The edits are observed too** — by the edit index's own observer ([startEditWatch]), which
     * ticks the watch after it has re-read the index. An edit changes which photos may supply a
     * person's avatar (`photos-editing.md` §12.13), so a watch blind to edits would keep an avatar cut
     * from an original the user has since redacted.
     *
     * `null` without a [watchScope]: nowhere to keep the observers, so nothing is promised.
     */
    /**
     * Control's *People & pets* revision (`peopleIndexChanges`), as changes: the first value of a
     * subscription is its baseline, and every value unlike the last is a change. ⚠⚠ Compared, not
     * counted: a Control restart starts the counter again from 0 and the stream resubscribes, so the
     * first value after it differs and is walked for — a restart may have lost a change.
     */
    override fun peopleIndexChanges(): Flow<Unit> = client.inferenceService.peopleIndexChanges().asRevisionChanges()

    /** What Collections reads besides the files, each through the projection its read uses. */
    private fun watchedLists() = listOf(albumRows(), entryRows(), flagRows(), placeRows(), labelRows())

    /**
     * The lists of [watchedLists], observed for as long as this is collected, and [watch]'s own ticks
     * for the files and the edits: those come from the feed's observer and the edit index's, which run
     * anyway, so the whole tree is not observed twice.
     *
     * ⚠ Each list's first tick is its subscribe — or that subscribe failing, so that the tick of the
     * retry that lands counts as the change it may stand for. ⚠ One list that cannot be observed must
     * not silence the others.
     */
    override fun libraryChanges(): Flow<Unit> = merge(
        watch.revision.drop(1).map { },
        *watchedLists().map { list ->
            list.changes(emitOnSubscribe = true, emitOnFailedSubscribe = true).drop(1)
                .catch { e -> println("TenshuPhotosRepository -> a library change observer ended: $e") }
        }.toTypedArray(),
    )

    override fun mediaRevision(): kotlinx.coroutines.flow.StateFlow<Long> = watch.revision

    override fun libraryWatch(): LibraryWatch? {
        val scope = watchScope ?: return null
        if (watchStarted.compareAndSet(expect = false, update = true)) {
            val lists = watchedLists()
            lists.forEach { list -> scope.launch { observe(list) } }
            startEditWatch()
            scope.launch {
                try {
                    combine(listsObserved, feedsObserved, editWatchLive) { observed, feeds, edits ->
                        observed == lists.size && feeds > 0 && edits
                    }
                        .collect { watch.setWatching(it) }
                } finally {
                    // ⚠⚠ The scope is gone (a teardown) and the observers with it: a view model still
                    // holding this repository must not go on believing a watch nobody keeps.
                    watch.setWatching(false)
                }
            }
        }
        return watch
    }

    /**
     * One list's changes into the watch. ⚠ The first tick is the subscribe confirmation — from then
     * on a change cannot be missed — and every later one is a change, a re-subscribe after a failure
     * included (`changes()` ticks then, because arbitrary changes were missed while it was down).
     *
     * ⚠⚠ A throw is caught HERE: [watchScope] has no handler, and an uncaught
     * exception on Kotlin/Native ends the process. The list is then simply unobserved — `watching`
     * goes false and stays false, the safe direction: every return walks.
     */
    private suspend fun <T : Data> observe(list: TList<T>) {
        var live = false
        try {
            list.changes(emitOnSubscribe = true).collect {
                if (live) {
                    watch.changed()
                } else {
                    live = true
                    listsObserved.update { it + 1 }
                }
            }
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (e: Throwable) {
            println("TenshuPhotosRepository -> a library watch observer ended, the watch stops vouching: $e")
        } finally {
            if (live) listsObserved.update { it - 1 }
        }
    }

    // ── the edit index (`photos-editing.md` §12.5) ─────────────────────────────────────────────

    /** One photo's edit as a reader needs it: where its picture is. */
    private data class EditRef(val renditionPath: String, val redacted: Boolean)

    /**
     * Every `PhotoEdit`, by the original's `contentId` — what every [Photo] this class maps reads its
     * [Photo.renditionPath] from. `null` until first read.
     *
     * ⚠⚠ **Loaded before anything is mapped** ([edits]): a page mapped against an index not yet read
     * shows every edited photo's original — un-redacted — until the next reload (§12.5).
     * ⚠ Kept current by observing the list where there is a scope to observe in ([editWatchScope]);
     * without one it is re-read by every read that maps, which is what tests get.
     */
    private val editIndex = MutableStateFlow<Map<String, EditRef>?>(null)
    private val editWatchLive = MutableStateFlow(false)
    private val editWatchStarted = MutableStateFlow(false)
    private val editWatchScope: CoroutineScope? get() = watchScope ?: copyUploadScope

    private suspend fun readEditIndex(): Map<String, EditRef>? =
        runCatchingCancellable { editRows().getAll() }
            .getOrNull()
            ?.fold(
                onSuccess = { rows ->
                    rows.toList().associate { row ->
                        row.contentId.get() to EditRef(row.renditionPath.get(), row.redacted.get())
                    }
                },
                onFailure = { null },
            )

    /**
     * The edit index, read now unless an observer keeps it current — `null` when it cannot be known.
     *
     * ⚠⚠ **Fails closed.** A failed read answers the last index known, and with none, `null`: every
     * caller then fails its own read (or waits) rather than mapping rows without it, which would show
     * every edited photo's original — un-redacted (§12.4). The two reads usually fail together; when
     * only this one does, the library says it could not load rather than showing what an edit hides.
     */
    private suspend fun edits(): Map<String, EditRef>? {
        startEditWatch()
        if (editWatchLive.value) editIndex.value?.let { return it }
        return readEditIndex()?.also { editIndex.value = it } ?: editIndex.value
    }

    /** The rendition the feed should show for [contentId], from the index as it stands. */
    private fun renditionFor(contentId: String): String? =
        if (contentId.isEmpty()) null else editIndex.value?.get(contentId)?.renditionPath

    private fun startEditWatch() {
        val scope = editWatchScope ?: return
        if (!editWatchStarted.compareAndSet(expect = false, update = true)) return
        scope.launch {
            try {
                // ⚠ The first tick is the subscribe; each later one re-reads the (short) list.
                client.photoService.photoEdits.changes(emitOnSubscribe = true).collect {
                    val index = readEditIndex()
                    if (index == null) {
                        // ⚠⚠ Not live: an index known to be stale must not be served as current —
                        // [edits] then re-reads per mapping, and the watch stops vouching. The flip
                        // moves the revision itself, so whoever read before is not told it is clean.
                        editWatchLive.value = false
                        return@collect
                    }
                    editIndex.value = index
                    editWatchLive.value = true
                    // ⚠⚠ After the index, never before: the Collections walk this wakes maps its
                    // photos against the index, and a person's avatar may come only from a photo
                    // mapped as unedited (`photos-editing.md` §12.13).
                    watch.changed()
                }
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                throw e
            } catch (e: Throwable) {
                // ⚠ Caught here for [observe]'s reason (an uncaught throw ends a K/N process). The
                // index then falls back to a read per mapping read.
                println("TenshuPhotosRepository -> the edit index observer ended: $e")
            } finally {
                editWatchLive.value = false
                editWatchStarted.value = false
            }
        }
    }

    override fun controlReachable(): Flow<Boolean?> = reachability?.state ?: flowOf(true)

    override fun controlUnreachableReason(): kotlinx.coroutines.flow.StateFlow<UnreachableReason?> =
        reachability?.reason ?: app.tenshu.reachability.NO_UNREACHABLE_REASON

    override fun recheckControl() {
        reachability?.recheck()
    }

    /**
     * The feed as a `PagingData` stream (`core-keyset-paging.md` K-4).
     *
     * ⚠⚠ The cursor arithmetic belongs to `:core-paging`, not to this app — [feedWindow] states
     * the window and nothing here counts ties, guards an in-flight load or merges on resume. Every
     * one of those was a defect while Photos owned it (`core-keyset-paging.md` §6.3).
     *
     * ⚠⚠ **Placeholders and jumping are ON**. The scrubber's track is the whole library
     * rather than the loaded window, and a long drag re-anchors in one read instead of walking
     * every page down to it. Both come from the same triple — `seekablePagingConfig()` plus a
     * [feedTotal] — which `:core-paging` refuses to accept half of.
     */
    override fun feedPaging(pageSize: Int, readContext: kotlin.coroutines.CoroutineContext): Flow<PagingData<Photo>> {
        // ⚠ The feed's change observer doubles as the file signal of [libraryWatch] and [libraryChanges]:
        // its first reload is "observing from here", every later one is "the files changed".
        var observing = false
        val onReload: () -> Unit = {
            if (observing) {
                watch.changed()
            } else {
                observing = true
                feedsObserved.update { it + 1 }
            }
        }
        // ⚠⚠ The edit index first (§12.5): the mapper reads it, and a first page mapped before it
        // loaded would show every edited photo's original until the next reload.
        val pages = client.fileService.defaultFileSystem.root
            .files
            .traverse()
            .keysetPagingSource(
                mapper = { row -> row.toPhotoOrNull() },
                // ⚠ Read off the PROJECTED row, not off the mapped `Photo`: `toPhotoOrNull` is
                // partial (a row with no capture time is dropped), and a page it empties still has
                // to advance the cursor or the pager stalls on one window forever.
                cursorOf = { row -> row.get(File.CreatedAt)?.get() ?: 0L },
                pagingConfig = seekablePagingConfig(pageSize = pageSize),
                totalCount = { feedTotal() },
                window = { list, before -> list.feedWindow(before) },
                projection = { window -> window.select { feedRowProjection() } },
                readContext = readContext,
                onReload = onReload,
            )
            .onCompletion {
                if (observing) {
                    observing = false
                    feedsObserved.update { it - 1 }
                }
            }
        return flow {
            // ⚠⚠ Fails closed: until the index is known the feed waits (it shows loading), rather
            // than mapping every edited photo as its original.
            var waitMs = 250L
            while (edits() == null) {
                kotlinx.coroutines.delay(waitMs)
                waitMs = (waitMs * 2).coerceAtMost(5_000L)
            }
            emitAll(pages)
        }
    }

    /**
     * How many photographs the feed holds — the length of the scrubber's track.
     *
     * ⚠⚠ Counted over [feedMembers] — the *pages'* own predicate — not over the content index and
     * not over a looser filter. A total that disagrees with the rows renders, under placeholders,
     * as tiles that never fill.
     *
     * ⚠ "Has a capture time" is part of that predicate rather than a client-side afterthought:
     * `inRangeLogic` treats an absent value as no match. That is what lets this be a count instead
     * of a count-then-filter.
     *
     * ⚠ Ends in `count().resolve()` so **one integer** crosses the wire (`core/Resolve.kt`). Reading
     * the rows to count them costs a path per photograph over a 1 MB Binder transaction, which is
     * a ceiling as well as a cost.
     *
     * ⚠⚠ **`null`, never 0.** `:core-paging` caches the first non-null answer as the list's length,
     * so a 0 says *the library is empty* and collapses the scrubber's track, where `null` says
     * *no placeholders this generation* — the honest answer to a count that did not come back.
     *
     * ⚠ A Control that lacks `resolve` answers `null` here, and the announce does **not** fence it:
     * adding an operation bumps no schema version, so the session is admitted and the call fails at
     * *dispatch* instead. A device reading of `null` means rebuild the PROXY, not this app.
     */
    internal suspend fun feedTotal(): Int? {
        return client.fileService.defaultFileSystem.root
            .files
            .traverse()
            .feedMembers()
            .count()
            .resolve()
            .getOrNull()
            ?.get()
            ?.toInt()
    }

    /**
     * Every capture time in the feed, newest first.
     *
     * ⚠⚠ Read over [feedWindow] for the reason [feedTotal] is counted over [feedMembers]: pills
     * built from a looser filter land where the feed has no photographs.
     *
     * ⚠⚠ **Ordered by the chain, not here.** `feedYearMarks` deliberately does not sort, so an
     * unordered list produces visibly wrong marks rather than silently wrong ones — which makes
     * [feedWindow]'s `sortByDescending` load-bearing.
     *
     * ⚠ `null`, never empty — both draw no pills, and only the caller can tell "no photographs"
     * from "the read did not come back". Same op-skew caveat as [feedTotal].
     */
    override suspend fun feedCaptureTimes(): List<Long>? {
        return client.fileService.defaultFileSystem.root
            .files
            .traverse()
            .feedWindow(null)
            .select { relations(File.CreatedAt) }
            .getAll()
            .getOrNull()
            // ⚠ `toList()` first: the terminal answers a `TList`, not a Kotlin collection.
            ?.toList()
            ?.mapNotNull { row -> row.get(File.CreatedAt)?.get() }
    }

    /**
     * The feed's window: every image in the realm captured at or before [beforeMs], newest first.
     *
     * ⚠⚠ **Inclusive of [beforeMs]**, which is what `:core-paging`'s keyset cursor requires — an
     * exclusive bound silently loses every photograph sharing the boundary millisecond, so a burst
     * or a bulk import simply vanishes from the feed. The rows the previous page already served at
     * that millisecond come back at the head of this window and the pager's skip drops them.
     *
     * ⚠⚠ `inRange` is half-open (`start <= v < end`), so the inclusive bound is [exclusiveEndFor]'s
     * `+ 1` and not the parameter as given. Pinned by
     * `theFeedWindowIncludesItsCursor_soTiedPhotographsSurviveAPageBoundary`.
     *
     * ⚠ Shared by [feedPaging] and [feedPage] rather than written twice, and `MockPhotosRepository`
     * has to agree with it — the two diverging by one `<` has cost photographs before.
     */
    private fun TList<File>.feedWindow(beforeMs: Long?): TList<File> = this
        // ⚠ Separate filter steps because separate steps are an **and**; the one place this feed
        // needs an *or* — image or video — is inside `isMedia()`, over the `oneOf` predicate.
        .filter<File> { isMedia() }
        .filter<File> { createdAt.inRange(0L, exclusiveEndFor(beforeMs)) }
        // ⚠⚠ The trash is a realm folder, so `traverse()` walks it like any other. Excluded
        // IN the chain, because filtering client-side after the page would hand the pager a short
        // page and end the feed.
        .filter<File> { notTrashed() }
        .sortByDescending(File.CreatedAt)

    /**
     * The feed's membership test on its own — every predicate, no ordering.
     *
     * ⚠ Split out of [feedWindow] so [feedTotal] can count without sorting — the ordering is what
     * a *page* needs, and it is a third of the count's cost. ⚠⚠ One function rather than two copies
     * of the predicate: a count that filtered differently from the rows renders, under
     * placeholders, as tiles that never fill.
     */
    private fun TList<File>.feedMembers(beforeMs: Long? = null): TList<File> = this
        .filter<File> { isMedia() }
        .filter<File> { createdAt.inRange(0L, exclusiveEndFor(beforeMs)) }
        .filter<File> { notTrashed() }

    /**
     * The half-open end that makes [feedWindow] closed at [beforeMs].
     *
     * ⚠ `inRange` is `start <= v < end`, so asking for "captured at or before the cursor" means
     * passing `cursor + 1`. Doing the arithmetic here rather than at the call site keeps the one
     * place that has to know about the half-open bound next to the reason it exists.
     *
     * ⚠⚠ `Long.MAX_VALUE` is the "from the head" sentinel and must NOT be widened — `+ 1` overflows
     * to `Long.MIN_VALUE` and the window would match nothing at all, turning the first page of the
     * feed empty. No real capture time is `Long.MAX_VALUE`, so leaving it exclusive loses nothing.
     */
    private fun exclusiveEndFor(beforeMs: Long?): Long {
        val cursor = beforeMs ?: Long.MAX_VALUE
        return if (cursor == Long.MAX_VALUE) cursor else cursor + 1
    }

    /**
     * What a feed row needs, as one projection — shared so a row cannot mean two things.
     *
     * ⚠ `fields(PATH)` is not optional: the streaming terminal derives each row's DataId from the
     * path, so omitting it fails with "Field tenshu/file/path not found in caller".
     */
    private fun ListBuilder<Selector<File>>.feedRowProjection() {
        fields(File.Field.PATH)
        // ⚠ `ContentId` is not decoration: it is the key every album write uses, and a feed row
        // without it can be shown but not filed.
        relations(
            File.CreatedAt,
            File.Category,
            File.ContentId,
            // M1: the tile's duration badge. Cheap — a scalar already on the row, and the read is
            // the same one the feed was making.
            File.DurationMs,
            // The Places section groups on these, in one pass over the feed rather than one
            // `photosNear` scan per place.
            File.CaptureLatE7,
            File.CaptureLngE7,
            // §16: the tile's crop decides which thumbnail class fills it, and that is the photo's
            // aspect ratio. Two scalars, the same weight as the coordinates above.
            File.PixelWidth,
            File.PixelHeight,
        )
    }

    /**
     * [feedRowProjection] less what an images-only read already knows: no `Category` (every row is
     * an image) and no `DurationMs` (a still has none). ⚠ Fewer properties is fewer bytes per row,
     * and bytes are what size a library page (§39) — `toPhotoOrNull` reads the two as absent, which
     * is exactly what they are on an image.
     */
    private fun ListBuilder<Selector<File>>.libraryRowProjection() {
        fields(File.Field.PATH)
        relations(
            File.CreatedAt,
            File.ContentId,
            File.CaptureLatE7,
            File.CaptureLngE7,
            File.PixelWidth,
            File.PixelHeight,
        )
    }

    override suspend fun feedPage(beforeMs: Long, skip: Int, pageSize: Int): PhotoPageResult {
        if (pageSize <= 0) return PhotoPageResult.Page(emptyList(), hasMore = false)
        edits() ?: return pageReadFailure(client.proxyConnected.value, "could not read photo edits")

        return client.fileService.defaultFileSystem.root
            .files
            .traverse()                                              // every file in the realm
            .feedWindow(beforeMs)                                    // the keyset window
            // ⚠⚠ The tie cursor. `inRange` above is INCLUSIVE of `beforeMs` — deliberately, so
            // photographs sharing the boundary millisecond are not lost — which means the rows
            // the caller already holds at that millisecond come back at the head of this page.
            // Dropping exactly those is what lets the cursor move.
            //
            // ⚠ Relies on the sort being STABLE, so the same tied rows come back in the same
            // order — which `sortByDescending` guarantees on both of its paths.
            // ⚠ This page is a fused thin walk only while [feedWindow]'s predicates stay fusable —
            // `filter`'s KDoc says what that means.
            .drop(skip)
            .take(pageSize)
            .select { feedRowProjection() }
            .getAll()
            .fold(
                onSuccess = { rows ->
                    val photos = rows.toList().mapNotNull { it.toPhotoOrNull() }
                    PhotoPageResult.Page(photos, hasMore = photos.size >= pageSize)
                },
                onFailure = { error ->
                    // ⚠⚠ **This arm is the dead-transport path** — the executor folds an
                    // unreachable proxy into a typed `TResult.Failure` rather than throwing,
                    // so there is nothing left for a `catch` to do. It classifies rather than
                    // reporting an outage; see [pageReadFailure].
                    pageReadFailure(
                        proxyConnected = client.proxyConnected.value,
                        detail = error.toString(),
                    )
                },
            )
    }

    /**
     * ⚠ Two reads, not one projection of both, and the order matters — the recipe
     * `TenshuFilesRepository.getPreview` established for `SyncStrategy.OnDemand`: read
     * `eager(File.Preview(w, h))`, and on a null *pull* the content-plane thumbnail into the local
     * cache and ask again. `File.Preview` will not fetch on its own.
     *
     * ⚠⚠ **Except above `LARGE`, where a device without the original asks for the hero rung by name
     * first.** Pulling only on a null read left it unreachable: the grid has already pulled `LARGE`
     * for the same photograph, so `GetPreview` answers a 1024 px request with that 256 px class —
     * its best *local* answer, never null — and nothing ever asked for `XLARGE`. Every viewer page
     * was an upscale while the hero rung sat on the content plane (`drive-synced-thumbnails.md` §16).
     *
     * ⚠ Where the rule lives, and its two cases, are [asksForHeroByName].
     *
     * ⚠ When that ask comes back empty the answer is `File.Preview`'s best local class, marked
     * [PhotoPreview.standIn] so nothing caches it as the answer to a hero-sized request.
     */
    override suspend fun preview(path: String, width: Int, height: Int): PhotoPreview? {
        val wantsHero = asksForHeroByName(maxOf(width, height), path) { holdsOriginal(it) }
        // ⚠ Empty bytes are no answer (`photos-app.md` §36) — they fall through to the next read,
        // exactly as `null` does, instead of becoming a blank image.
        if (wantsHero) {
            heroThumbnail(path)?.takeIf { it.isNotEmpty() }?.let { return PhotoPreview(it) }
        }
        val bytes = readPreview(path, width, height)?.takeIf { it.isNotEmpty() } ?: run {
            cacheThumbnails(path)
            readPreview(path, width, height)?.takeIf { it.isNotEmpty() }
        } ?: return null
        return PhotoPreview(bytes, standIn = wantsHero)
    }

    /**
     * §4.5 of `drive-xxlarge-thumbnail-rung.md` — **the best picture of this photograph, as soon as
     * possible**, as a stream rather than one answer:
     *
     * 1. the best **local** answer at once, marked [PhotoPreview.standIn] when a larger rung is
     *    still wanted, so nothing remembers it as the answer to a hero-sized request;
     * 2. the named rung — `XXLARGE`, falling back to `XLARGE` — pulled and emitted after it lands.
     *
     * ⚠⚠ **An upgrade identical to what is already on screen is not emitted.** Step 1 can itself be
     * served the local `XXLARGE`, and it returns bare bytes, so the flow cannot tell which class
     * answered; step 2's local-first select would then hand back the very same blob and the UI would
     * decode 8–16 MiB twice for one picture. The bytes are compared before emitting.
     *
     * ⚠⚠ **Step 1 is [File.ViewerPreview], not `File.Preview`** — D-17. On the device holding the
     * original that is the difference between its own photograph re-rendered at the size asked for
     * and the 2048 px rung stretched up to it; on every other device the two are identical, which is
     * why there is no `HasLocalData` probe here (`File.ViewerPreview`'s KDoc).
     *
     * ⚠ Mint-on-view — §4.5's step 3, for a photograph no device ever minted a rung for — runs
     * last, once [mayMint] licenses it (step 3 in the body).
     */
    override fun viewerPreview(
        path: String,
        requestPx: Int,
        mayMint: Flow<Unit>,
    ): Flow<PhotoPreview> = flow {
        val wantsRung = asksForHeroByName(requestPx, path) { holdsOriginal(it) }

        // ⚠⚠ **At or below the hero rung there is nothing to be progressive about**, and being
        // progressive there is actively wrong: the class that answers a 1024 px request *is* the
        // class this would pull, and `covering` serves the **smallest** class that covers a
        // request. So a device holding `XXLARGE` but not `XLARGE` would draw its 2048 px copy, pull
        // `XLARGE`, and then correctly prefer the 1024 px class that had just arrived — a visible
        // redraw to a softer picture, plus a relay fetch, to end up where one read would have. Pull
        // first and answer once, as the one-shot `preview()` does.
        if (wantsRung && requestPx <= GetStoredThumbnail.XLARGE_PX) {
            pullHeroRung(path, requestPx)
            val answer = readViewerPreview(path, requestPx)
                ?: run {
                    cacheThumbnails(path)
                    readViewerPreview(path, requestPx)
                }
            // ⚠ Not a stand-in: the rung it was waiting for has already been asked for.
            answer?.let { emit(PhotoPreview(it)) }
            return@flow
        }

        val local = readViewerPreview(path, requestPx)
            ?: run {
                cacheThumbnails(path)
                readViewerPreview(path, requestPx)
            }
        local?.let { emit(PhotoPreview(it, standIn = wantsRung)) }

        if (!wantsRung) return@flow
        pullHeroRung(path, requestPx)

        // ⚠⚠ **Ask the ladder again; never emit the pulled blob directly.** The pull makes a class
        // *reachable*; which class should be drawn is `StoredThumbnailLadder`'s decision, and it is
        // the only thing that can answer it — this layer gets bare bytes and cannot tell a 1024 px
        // class from a 2048 px one. ⚠ Above the hero rung the two agree: the class pulled here is
        // the largest that exists, so the re-read can only equal it or better it.
        val pulled = readViewerPreview(path, requestPx)
        var shown = local
        if (pulled != null && (shown == null || !shown.contentEquals(pulled))) {
            shown = pulled
            emit(PhotoPreview(pulled))
        }

        // ⚠⚠ **Step 3 — mint on view, and it belongs *in this flow*.** A parallel path writing into
        // its own UI state breaks three ways at once: on a device holding the original it replaces
        // a render at the requested size with the smaller stored rung; it re-decodes bytes this
        // flow has already drawn, because the comparison below never sees them; and when steps 1–2
        // produced nothing — mint-on-view's *own* headline case — its result is unreachable and the
        // page keeps saying the photograph is not downloaded. One emission channel, one comparison,
        // one ordering.
        //
        // ⚠ The wait is the caller's: `mayMint` emits when the page has been settled long enough to
        // count as looked at (D-18). Nothing is spent before it does, and a collector that never
        // emits — a neighbour composed ahead, the default — mints nothing.
        //
        // ⚠⚠ **A licence that completes without emitting means "never", and it is the only way this
        // flow reaches its `Absent` verdict.** The default `emptyFlow()` completes at once; the
        // viewer's completes after its single emission. A licence that stayed open after emitting
        // would suspend this collector for ever and the page would spin instead of resolving —
        // which is why the viewer's ends in `take(1)` rather than relying on `firstOrNull` alone.
        // ⚠ A page that never settles never resolves here, deliberately: it is off-screen, and the
        // pager settles every page the user actually lands on.
        mayMint.firstOrNull() ?: return@flow
        ensureViewerRung(path)

        // ⚠⚠ Re-read rather than draw what the mint returned, for the reason step 2 does — and here
        // it matters more: this device now **holds the original**, so the ladder may render at the
        // full requested size, which beats the 2048 px rung the mint just wrote.
        val afterMint = readViewerPreview(path, requestPx) ?: return@flow
        if (shown != null && shown.contentEquals(afterMint)) return@flow
        emit(PhotoPreview(afterMint))
    }

    override suspend fun ensureViewerRung(path: String, userRequested: Boolean): ByteArray? =
        client.fileService.defaultFileSystem
            .ensureThumbnailClass(
                path = path,
                thumbnailClass = GetStoredThumbnail.CLASS_XXLARGE,
                userRequested = userRequested,
            )
            .getOrNull()
            ?.get()

    /** O(1), no payload read. ⚠ A failed probe reads as *not held*, which only costs a pull. */
    override suspend fun holdsOriginal(path: String): Boolean =
        client.fileService.defaultFileSystem.hasLocalData(path).getOrNull()?.get() == true

    /**
     * The hero class itself: selecting the relation answers from the local copy when there is one
     * and pulls it otherwise, as [motionClip] does for its class. `null` when no device ever minted
     * one (an upload the backfill has not reached) or the fetch failed — the caller
     * then falls back to the best class `File.Preview` has.
     */
    private suspend fun heroThumbnail(path: String): ByteArray? = namedRung(path, File.ThumbnailXLarge)

    /**
     * Names the rung the **viewer** wants — `XXLARGE` first, `XLARGE` behind it (§4.4) — for its
     * side effect only: the class lands locally and the ladder picks it up on the next read.
     *
     * ⚠⚠ `XXLARGE` only above [GetStoredThumbnail.XLARGE_PX]. It is ~0.5 MB on the wire, so naming it
     * for anything tile-sized is §14.2's trap at three times the cost — "never a grid tile, never a
     * feed row". The viewer's own floor is the hero rung ([heroPreviewRequestPx]), so in practice the
     * fallback arm is for a request that landed exactly on it.
     *
     * ⚠ The fallback is not a failure path: an older photograph, on a realm no device has
     * backfilled, has an `XLARGE` and no `XXLARGE`. ⚠⚠ But it is also not a *preference* — what
     * gets drawn afterwards is whatever the ladder then considers best, which is why this returns
     * nothing at all.
     */
    private suspend fun pullHeroRung(path: String, requestPx: Int) {
        if (requestPx > GetStoredThumbnail.XLARGE_PX) {
            namedRung(path, File.ThumbnailXXLarge)?.let { return }
        }
        namedRung(path, File.ThumbnailXLarge)
    }

    /**
     * Selecting the relation answers from the local copy when there is one and pulls it otherwise,
     * as [motionClip] does for its class. `null` when no device ever minted one (an upload the
     * backfill has not reached) **or** the fetch failed — the caller keeps whatever it already had.
     *
     * ⚠⚠ Those two cases are deliberately not distinguished here, and mint-on-view is where that is
     * not good enough: minting a rung locally on the strength of a *failed read* would turn a flaky
     * relay into a 6–18 MB original download and a duplicate mint (§4.5). That needs the typed
     * channel, not `getOrNull()`.
     */
    private suspend fun namedRung(path: String, property: Property.Dynamic<TByteArray>): ByteArray? =
        client.fileService.defaultFileSystem.root
            .files
            .navigateTo(path.substringBeforeLast('/'))
            .search<File> { this.path equalTo path }
            .select { relations(property) }
            .resolve()
            .getOrNull()
            ?.get(property)
            ?.getOrNull()
            // ⚠ Empty bytes are no answer (`photos-app.md` §36) — every read path, the viewer's included.
            ?.takeIf { it.isNotEmpty() }

    /** [readPreview]'s twin on D-17's property — the viewer's read (`File.ViewerPreview`). */
    private suspend fun readViewerPreview(path: String, requestPx: Int): ByteArray? =
        client.fileService.defaultFileSystem.root
            .files
            .navigateTo(path.substringBeforeLast('/'))
            .search<File> { this.path equalTo path }
            .select { relations(eager(File.ViewerPreview(width = requestPx, height = requestPx))) }
            .resolve()
            .getOrNull()
            ?.get(File.ViewerPreview)
            ?.getOrNull()
            // ⚠ Empty bytes are no answer (`photos-app.md` §36) — every read path, the viewer's included.
            ?.takeIf { it.isNotEmpty() }

    /**
     * ⚠ One read, not the pull-then-read pair [preview] needs: `File.ThumbnailMotion` is the blob
     * itself, not a resolver over classes, so selecting the relation both pulls the OnDemand blob
     * into the local cache and answers with it — the same select `cacheThumbnails` issues for the
     * stills, whose values it discards.
     */
    override suspend fun motionClip(path: String): ByteArray? =
        storedMotionClip(path)
            ?.also { MotionTrace.line { "clip read: ${MotionTrace.name(path)} stored (${it.size} B)" } }
            ?: mintMotionClipOnView(path)

    private suspend fun storedMotionClip(path: String): ByteArray? {
        val read = client.fileService.defaultFileSystem.root
            .files
            .navigateTo(path.substringBeforeLast('/'))
            .search<File> { this.path equalTo path }
            .select { relations(File.ThumbnailMotion) }
            .resolve()
        val row = read.getOrNull()
        if (row == null) {
            // ⚠ Told apart in the motion log: a failed read (Control unreachable, a schema fence) is not
            // "no clip", and the mint-on-view gate below treats both alike.
            MotionTrace.line { "clip read: ${MotionTrace.name(path)} stored read " + read.describeMiss() }
            return null
        }
        val value = row.get(File.ThumbnailMotion)
        val bytes = value?.getOrNull()?.takeIf { it.isNotEmpty() }
        if (bytes == null) {
            MotionTrace.line { "clip read: ${MotionTrace.name(path)} no stored clip (" + ((value as? TResult<*>)?.describeMiss() ?: value?.let { it::class.simpleName } ?: "no value") + ")" }
        }
        return bytes
    }

    /** A read that answered nothing, for the motion log: the failure's message, or an empty success. */
    private fun TResult<*>.describeMiss(): String =
        (this as? TResult.Failure<*>)?.let { "failed: " + (it.error.messageOrNull() ?: it.error.schema.id.get()) }
            ?: "answered nothing"

    /**
     * ⚠⚠ **Mint on view for a clip** (`photos-video-support.md` §17.6). A video uploaded before its
     * device could mint the class — every video uploaded from Windows before §17 — otherwise waits for
     * the thumbnail backfill, which on desktop first runs 20 minutes after Control starts and then once
     * a day, and on a phone only idle and charging. The rotation skipped such a tile for ever in the
     * meantime, which read as "Windows cannot play clips".
     *
     * ⚠ Only for a video **this device holds** ([holdsOriginal]): the proxy op never fetches an original
     * for a clip either.
     *
     * ⚠⚠ **A no is asked again after [MOTION_MINT_RETRY_MS], never memoised for the session.** The
     * rotation asks on every turn it misses, so a path that just answered nothing is not asked again
     * inside the window. But most no's are *not now* — Control unreachable, offline, quota, metered, a
     * render that failed (`Render.Failed`), a source over the on-view size cap — and a desktop session
     * lasts days, so a session-long memo hid the clip until a restart. ⚠ Over today's wire a recorded
     * decline and a not-now are the same empty answer, so both back off; a decline re-asked costs
     * Control one stat (its gate 2, ahead of every network call), never a render. A clip that was
     * minted needs no memo at all: the next ask finds it stored.
     *
     * Keyed by path: the content id is not read at this call site.
     */
    private suspend fun mintMotionClipOnView(path: String): ByteArray? {
        val name = MotionTrace.name(path)
        val now = monotonicMs()
        if (motionMintBackoff.waiting(path, now)) return null.also { MotionTrace.line { "clip read: $name none stored, mint asked recently" } }
        if (!holdsOriginal(path)) return null.also { MotionTrace.line { "clip read: $name none stored, original not on this device" } }
        // ⚠ Claimed before the ask, so the rotation and its prefetch never both ask for one path.
        if (!motionMintBackoff.claim(path, now, MOTION_MINT_RETRY_MS)) return null
        val asked = client.fileService.defaultFileSystem
            .ensureThumbnailClass(path = path, thumbnailClass = GetStoredThumbnail.CLASS_MOTION, userRequested = false)
        val minted = asked
            .getOrNull()
            ?.get()
            ?.takeIf { it.isNotEmpty() }
        if (minted != null) motionMintBackoff.release(path)
        // ⚠ "answered nothing" is Control's own no. Its motion.log names a render's outcome; a gate before
        // the render (already declined, the relay not confirming absence, quota, metered) leaves no line there.
        MotionTrace.line { "clip read: $name mint on view " + if (minted != null) "answered ${minted.size} B" else asked.describeMiss() }
        return minted
    }

    /** When [mintMotionClipOnView] may ask for each path again. ⚠ Concurrent: the rotation and its prefetch. */
    private val motionMintBackoff = ConcurrentBackoff()

    private suspend fun readPreview(path: String, width: Int, height: Int): ByteArray? =
        client.fileService.defaultFileSystem.root
            .files
            .navigateTo(path.substringBeforeLast('/'))
            .search<File> { this.path equalTo path }
            // `eager(...)` is load-bearing: `File.Preview` is deferred by default, and without the
            // override every tile in the grid resolves to null.
            .select { relations(eager(File.Preview(width = width, height = height))) }
            .resolve()
            .getOrNull()
            ?.get(File.Preview)
            ?.getOrNull()
            // ⚠ Empty bytes are no answer (`photos-app.md` §36) — every read path, the viewer's included.
            ?.takeIf { it.isNotEmpty() }

    /**
     * Fetch the thumbnail blobs into the local cache. The values are discarded: the point is the
     * side effect (`retention-quota-model.md` tier 3 — losing them is a re-download, not data loss).
     *
     * ⚠⚠ **This and [heroThumbnail] are the only things that ask for a rung.** Every class is
     * `Syncable(OnDemand)` and `GetPreview` resolves them *locally* without fetching, so a rung no
     * caller names never reaches a device that did not upload the photo
     * (`drive-synced-thumbnails.md` §14). The hero rung is not pulled here: [preview] asks for it
     * first whenever the request could use it.
     */
    private suspend fun cacheThumbnails(path: String) {
        client.fileService.defaultFileSystem.root
            .files
            .navigateTo(path.substringBeforeLast('/'))
            .search<File> { this.path equalTo path }
            .select { relations(File.Thumbnail, File.ThumbnailLarge) }
            .resolve()
    }


    // ── albums ───────────────────────────────────────────────────────────────────────────────

    override suspend fun albums(): AlbumsResult = albumSummaries(withCoverShapes = true)

    /**
     * ⚠ [withCoverShapes] reads each cover's pixel size (§16) — one fused walk over the covers'
     * content ids (§39). The viewer's About panel lists albums by name and must not pay for it.
     */
    private suspend fun albumSummaries(withCoverShapes: Boolean): AlbumsResult {
        val albums = albumRows()
            .getAll()
            .fold(onSuccess = { it.toList() }, onFailure = { null })
            ?: return albumsReadFailure(client.proxyConnected.value, "could not read albums")

        val entries = allEntries()
            ?: return albumsReadFailure(client.proxyConnected.value, "could not read album entries")
        // ⚠ The cover's shape, for its card's thumbnail class (§16) — ONE fused walk over the covers'
        // content ids, never a read per album and never the shared index (§39: the index is the
        // whole realm in one transaction). A failed walk only costs the cards their shape: they
        // guess 4:3.
        val shapes = if (withCoverShapes) coverShapes(albums, entries) else null
        val edits = edits()
            ?: return albumsReadFailure(client.proxyConnected.value, "could not read photo edits")

        return AlbumsResult.Albums(
            albums.map { album ->
                val id = album.albumId.get()
                val mine = entries.filter { it.albumId == id }.sortedBy { it.position }
                val coverId = album.coverContentId.get().takeIf { it.isNotEmpty() }
                // The chosen cover, else the first photo — the fallback [Album.coverContentId]
                // documents, resolved here rather than stored.
                val cover = mine.firstOrNull { it.contentId == coverId } ?: mine.firstOrNull()
                val coverShape = cover?.let { shapes?.get(it.contentId) }
                AlbumSummary(
                    albumId = id,
                    name = album.name.get(),
                    createdAtMs = album.createdAt.get(),
                    photoCount = mine.size,
                    // ED-3: an edited cover draws its rendition (§12.4).
                    coverPath = cover?.let { edits[it.contentId]?.renditionPath ?: it.filePath },
                    coverPixelWidth = coverShape?.pixelWidth,
                    coverPixelHeight = coverShape?.pixelHeight,
                    coverContentId = cover?.contentId?.takeIf { it.isNotEmpty() },
                )
            }.sortedByDescending { it.createdAtMs }
        )
    }

    /**
     * The covers' photographs by content id — the cover each card will draw (the chosen one, else
     * the album's first entry), read [CONTENT_ID_CHUNK] content ids per walk. `null` when a walk
     * failed.
     */
    private suspend fun coverShapes(albums: List<Entity<Album>>, entries: List<Entry>): Map<String, Photo>? {
        val coverIds = albums.mapNotNull { album ->
            val id = album.albumId.get()
            val mine = entries.filter { it.albumId == id }
            val chosen = album.coverContentId.get().takeIf { it.isNotEmpty() }
            (mine.firstOrNull { it.contentId == chosen } ?: mine.minByOrNull { it.position })?.contentId
        }.filter { it.isNotEmpty() }.distinct()
        if (coverIds.isEmpty()) return emptyMap()
        return coverIds.chunked(CONTENT_ID_CHUNK)
            .flatMap { ids -> readLibrary(imagesOnly = false) { filter<File> { contentId oneOf ids } } ?: return null }
            .associateBy { it.contentId }
    }

    override suspend fun albumPhotos(albumId: String): PhotoPageResult {
        edits() ?: return pageReadFailure(client.proxyConnected.value, "could not read photo edits")
        val entries = (allEntries()
            ?: return pageReadFailure(client.proxyConnected.value, "could not read album entries"))
            .filter { it.albumId == albumId }
            .sortedBy { it.position }

        // ⚠ An entry whose file cannot be resolved is dropped, not rendered as a gap: a photo
        // deleted in Drive leaves its entry behind, and an album shows what exists.
        return PhotoPageResult.Page(entries.mapNotNull { photoFor(it) }, hasMore = false)
    }

    /**
     * ⚠ Two reads that already exist, filtered — no new op. The entries give the album ids this
     * content belongs to; [albums] turns them into rows with a name, a count and a cover, which is
     * exactly what the About sheet renders and what the Albums tab already renders elsewhere.
     *
     * ⚠⚠ Short-circuits on an empty [contentId] rather than reading anything. Membership is keyed
     * on that id, so a file predating content addressing is in no album by construction — and
     * spending two realm reads to be told so on every sheet open would be paying for a certainty.
     */
    override suspend fun albumsFor(contentId: String): List<AlbumSummary> {
        if (contentId.isEmpty()) return emptyList()
        val ids = (allEntries() ?: return emptyList())
            .filter { it.contentId == contentId }
            .map { it.albumId }
            .toSet()
        if (ids.isEmpty()) return emptyList()
        return when (val all = albumSummaries(withCoverShapes = false)) {
            is AlbumsResult.Albums -> all.albums.filter { it.albumId in ids }
            // ⚠ The sheet's album row is decoration on a panel about one photograph; a failed
            // read here omits the section rather than turning the whole panel into an error.
            else -> emptyList()
        }
    }

    override suspend fun createAlbum(name: String): String? {
        val albumId = mintAlbumId(clockMs(), name)
        return if (write { it.saveAlbum(albumId, name) }) albumId else null
    }

    /**
     * ⚠⚠ `SaveAlbum` REPLACES the row, so the rename must carry the album's chosen cover: without
     * it the default `""` is written and every rename resets the cover to the first entry. ⚠ A row
     * that cannot be read is a refusal, never a rename with the cover guessed.
     */
    override suspend fun renameAlbum(albumId: String, name: String): Boolean {
        val cover = client.photoService.albums
            .select { fields(Album.Field.ALBUM_ID, Album.Field.COVER_CONTENT_ID) }
            .getAll()
            .fold(onSuccess = { it.toList() }, onFailure = { null })
            ?.firstOrNull { it.albumId.get() == albumId }
            ?.coverContentId?.get()
            ?: return false
        return write { it.saveAlbum(albumId, name, cover) }
    }

    override suspend fun deleteAlbum(albumId: String): Boolean =
        write { it.deleteAlbum(albumId) }

    override suspend fun addToAlbum(albumId: String, photo: Photo): Boolean {
        // ⚠ Refused here as well as in the op: a UI that offered the action and then failed would
        // be worse than one that never offered it, and the caller needs the answer before the tap.
        if (photo.contentId.isEmpty()) return false
        return write { it.addToAlbum(albumId, photo.contentId, photo.path) }
    }

    override suspend fun removeFromAlbum(albumId: String, contentId: String): Boolean =
        write { it.removeFromAlbum(albumId, contentId) }

    override suspend fun favourites(): PhotoPageResult {
        edits() ?: return pageReadFailure(client.proxyConnected.value, "could not read photo edits")
        val flagged = allFlags()
            ?: return pageReadFailure(client.proxyConnected.value, "could not read flags")
        val favouriteIds = flagged.filter { it.second }.map { it.first }.toSet()
        if (favouriteIds.isEmpty()) return PhotoPageResult.Page(emptyList(), hasMore = false)

        // ⚠⚠ §39: one fused walk over the favourites' content ids, not the shared index. The index
        // is the whole realm in one transaction (seconds, and no answer at all past ~1 MB); this
        // reads only the rows it returns.
        val matches = favouriteIds.toList()
            .chunked(CONTENT_ID_CHUNK)
            .flatMap { ids ->
                readLibrary(imagesOnly = true) { filter<File> { contentId oneOf ids } }
                    // ⚠ A failed walk is a failed read, not "no favourites".
                    ?: return PhotoPageResult.Failed("the library could not be read")
            }
            .distinctBy { it.path }
            .sortedByDescending { it.capturedAtMs }
        return PhotoPageResult.Page(matches, hasMore = false)
    }

    override suspend fun isFavourite(contentId: String): Boolean =
        allFlags()?.any { it.first == contentId && it.second } == true

    override suspend fun setFavourite(contentId: String, favourite: Boolean): Boolean {
        if (contentId.isEmpty()) return false
        // ⚠ Both flags are written together (one row), so `hidden` is read back and passed through
        // rather than defaulted — defaulting it would silently un-hide a photo on every favourite.
        val hidden = allFlagRows()?.firstOrNull { it.contentId.get() == contentId }?.hidden?.get()
            ?: false
        return write { it.setPhotoFlags(contentId, favourite, hidden) }
    }


    override suspend fun places(): List<PhotoPlace> = placesRead().orEmpty()

    override suspend fun placesRead(): List<PhotoPlace>? {
        return placeRows()
            .getAll()
            .fold(
                onSuccess = { rows ->
                    rows.toList().mapNotNull { place ->
                        // ⚠ The accessors are nullable *by declaration*, so absence arrives
                        // as a null rather than as a `SIGSEGV` no `catch` could intercept — see
                        // the accessor block in `Place.kt` for why this type in particular.
                        // ⚠ Which absences are fatal stays a per-field judgement, in
                        // `photoPlaceOrNull`, where it is testable without a store.
                        photoPlaceOrNull(
                            placeId = place.placeId?.get(),
                            label = place.label?.get(),
                            city = place.city?.get(),
                            latE7 = place.latE7?.get(),
                            lngE7 = place.lngE7?.get(),
                        )
                    }
                },
                // ⚠ `null`, not empty: a failed read is not a library with no places (§36).
                onFailure = { null },
            )
    }


    // ── trash ────────────────────────────────────────────────────────────────────────────────

    override suspend fun trash(photo: Photo): Boolean {
        if (photo.contentId.isEmpty()) return false
        // ⚠⚠ **`/Trash` has to exist before anything can be moved into it** — `moveFile` answers
        // `notFound` without a folder to hang the destination on, and nothing else in the codebase
        // creates this one.
        if (!ensureTrashFolder()) return false
        val trashPath = trashPathFor(photo.contentId, photo.name)
        val moved = client.fileService.defaultFileSystem
            .moveFile(photo.path, trashPath)
            .let { it is TResult.Success }
        if (!moved) return false

        // ⚠ Recorded AFTER the move: a record with no file is harmless (the restore finds nothing
        // and clears it), while a file in the trash with no record is still recoverable by hand
        // from Drive. The reverse order gets both wrong.
        return write { it.recordTrashedPhoto(photo.contentId, photo.path, trashPath) }
    }

    override suspend fun restore(contentId: String): Boolean {
        val record = trashRecords()?.firstOrNull { it.contentId == contentId } ?: return false
        val restored = client.fileService.defaultFileSystem
            .moveFile(record.trashPath, record.originalPath)
            .let { it is TResult.Success }
        if (!restored) return false
        return write { it.clearTrashedPhoto(contentId) }
    }

    override suspend fun deleteForever(contentId: String): Boolean {
        val record = trashRecords()?.firstOrNull { it.contentId == contentId } ?: return false
        val deleted = client.fileService.defaultFileSystem
            .deleteFile(record.trashPath)
            .let { it is TResult.Success }
        // ⚠ Clear the record even when the delete failed to find the file: a record pointing at
        // nothing is what makes the Trash screen show a row that cannot be acted on.
        write { it.clearTrashedPhoto(contentId) }
        if (deleted) dropEdit(contentId)
        return deleted
    }

    /**
     * Make sure `/Trash` exists, creating it if it does not.
     *
     * ⚠⚠ **An "already exists" answer is success, not failure**, and it is matched on the error's
     * TYPE rather than its message — a diagnostic string is not a contract, and pinning behaviour
     * to one is how a rename becomes a production-only regression. It also has to be handled rather
     * than avoided with a look-first check: two photographs trashed at once would both look, both
     * create, and one would lose.
     *
     * ⚠ Called on every trash rather than once at startup. It is one cheap op against a folder that
     * exists after the first time, and a "did we create it yet" flag would be wrong the moment a
     * user deleted the folder from Drive — which they can, because it is an ordinary realm folder.
     */
    private suspend fun ensureTrashFolder(): Boolean = ensureFolder(TRASH_ROOT)

    /** [ensureTrashFolder] for any folder — also [EDIT_RENDITIONS_ROOT] (ED-3), under the trash. */
    private suspend fun ensureFolder(path: String): Boolean {
        return when (val result = client.fileService.defaultFileSystem.createFolder(path)) {
            is TResult.Success<*> -> true
            is TResult.Failure<*> -> result.error is AlreadyExistsError
            else -> false
        }
    }

    // ── duplicates ───────────────────────────────────────────────────────────────────────────

    /**
     * ⚠ The realm's *files*, not the feed, and the media filter is applied to the groups: reading
     * the feed instead would miss a photo that is a duplicate of a file Drive uploaded.
     *
     * ⚠⚠ In byte-bounded replies ([RealmContentReads.duplicateScan], §40) — never the whole realm in
     * one. That read (the shared content index, §20) was ~640 bytes a file in ONE Binder
     * transaction, so a realm past ~1,600 files got no answer and this screen said *could not look*.
     */
    override suspend fun duplicates(): DuplicatesResult {
        edits() ?: return duplicatesReadFailure(client.proxyConnected.value, "could not read photo edits")
        val scan = RealmContentReads.duplicateScan(client)
            // ⚠ A failed read is "could not look", never "no duplicates".
            ?: return duplicatesReadFailure(
                proxyConnected = client.proxyConnected.value,
                detail = "the library's content could not be read",
            )
        val groups = scan.groups.map { group ->
            DuplicateGroup(
                contentHash = group.first().contentHash,
                photos = group.map { it.toPhoto() },
                sizeBytes = group.first().sizeBytes,
            )
        }
        return DuplicatesResult.Groups(groups, filesScanned = scan.filesScanned)
    }

    override suspend fun deletePermanently(photo: Photo): Boolean {
        val deleted = client.fileService.defaultFileSystem
            .deleteFile(photo.path)
            .let { it is TResult.Success }
        // ED-3: an edited photo's rendition and row go with it (§12.6).
        if (deleted) dropEdit(photo.contentId)
        return deleted
    }

    /**
     * ⚠ A search by path, like [details] — one row. A trashed copy's path is `/Trash/…`, so it is not
     * found at the path it had. Absent hash, absent row and a failed read are all `false`.
     *
     * ⚠⚠ A read that THROWS is `false` as well — unlike the reads around it, which let
     * a throw through as the programming error it usually is. This answer gates a permanent delete,
     * and its contract is "`true` only on positive evidence": a typed error from a dropped connection
     * is "could not look", never something to carry past the caller's lock.
     * ⚠ `runCatchingCancellable`, never `runCatching` — a cancelled caller stops here, it is not told NO.
     */
    override suspend fun holdsContent(path: String, contentHash: String): Boolean {
        if (contentHash.isEmpty()) return false
        val held = runCatchingCancellable {
            client.fileService.defaultFileSystem.root
                .files
                .navigateTo(path.substringBeforeLast('/'))
                .search<File> { this.path equalTo path }
                .select {
                    fields(File.Field.PATH)
                    relations(File.ContentHash)
                }
                .resolve()
                .getOrNull()
                ?.get(File.ContentHash)
                ?.get()
        }.getOrElse {
            println("TenshuPhotosRepository -> holdsContent could not look: $it")
            null
        }
        return held == contentHash
    }

    private fun IndexedContent.toPhoto(): Photo = Photo(
        path = path,
        capturedAtMs = createdAtMs,
        isVideo = isVideo,
        contentId = contentId,
        // ⚠ Same reason as the coordinates below: the index answers "same bytes?" and carries no
        // duration, so a duplicate group's video tile shows the bare glyph until the viewer re-reads
        // it through the feed's projection.
        durationMs = null,
        // ⚠ The index does not project capture coordinates: it exists to answer "same bytes?", and
        // a duplicate group's tiles never show a place chip. A viewer opened from here re-reads the
        // photo through the feed's projection like any other.
        latE7 = null,
        lngE7 = null,
        contentHash = contentHash,
        // §16: the tile's thumbnail class follows the photo's shape, and the index carries it.
        pixelWidth = pixelWidth,
        pixelHeight = pixelHeight,
        renditionPath = renditionFor(contentId),
    )

    override suspend fun trashed(): TrashResult {
        edits() ?: return trashReadFailure(client.proxyConnected.value, "could not read photo edits")
        val records = trashRecords()
            ?: return trashReadFailure(client.proxyConnected.value, "could not read the trash")
        val photos = byPaths(records.map { it.trashPath })
        return TrashResult.Items(
            records
                .sortedByDescending { it.trashedAtMs }
                .mapNotNull { record ->
                    // ⚠ A record whose file is gone is dropped rather than shown: the row would
                    // offer a restore that cannot work.
                    photos[record.trashPath]?.let { photo ->
                        TrashedItem(
                            contentId = record.contentId,
                            photo = photo,
                            originalPath = record.originalPath,
                            trashedAtMs = record.trashedAtMs,
                        )
                    }
                }
        )
    }

    private data class TrashRecord(
        val contentId: String,
        val originalPath: String,
        val trashPath: String,
        val trashedAtMs: Long,
    )

    private suspend fun trashRecords(): List<TrashRecord>? =
        client.photoService.trashedPhotos
            .select {
                fields(
                    TrashedPhoto.Field.CONTENT_ID,
                    TrashedPhoto.Field.ORIGINAL_PATH,
                    TrashedPhoto.Field.TRASH_PATH,
                    TrashedPhoto.Field.TRASHED_AT,
                )
            }
            .getAll()
            .fold(
                onSuccess = { rows ->
                    rows.toList().map { record ->
                        TrashRecord(
                            contentId = record.contentId.get(),
                            originalPath = record.originalPath.get(),
                            trashPath = record.trashPath.get(),
                            trashedAtMs = record.trashedAt.get(),
                        )
                    }
                },
                onFailure = { null },
            )

    // ── shared helpers ───────────────────────────────────────────────────────────────────────

    /** One album entry, flattened — the fields the app needs without carrying an `Entity` around. */
    private data class Entry(
        val albumId: String,
        val contentId: String,
        val filePath: String,
        val position: Long,
    )

    private suspend fun allEntries(): List<Entry>? =
        entryRows()
            .getAll()
            .fold(
                onSuccess = { rows ->
                    rows.toList().map { row ->
                        Entry(
                            albumId = row.albumId.get(),
                            contentId = row.contentId.get(),
                            filePath = row.filePath.get(),
                            position = row.position.get(),
                        )
                    }
                },
                onFailure = { null },
            )

    private suspend fun allFlagRows(): List<Entity<PhotoFlags>>? =
        flagRows()
            .getAll()
            .fold(
                onSuccess = { rows -> rows.toList() },
                onFailure = { null },
            )

    private suspend fun allFlags(): List<Pair<String, Boolean>>? =
        allFlagRows()?.map { it.contentId.get() to it.favourite.get() }

    /**
     * Resolve one entry to a [Photo] — **path first, content id as the fallback**.
     *
     * ⚠⚠ This is the self-healing half of `AlbumEntry`'s hint. The path resolves through the same
     * cheap `navigateTo` + `search` every other read uses; when it misses (the user moved the
     * photo in Drive) the content id still identifies the file, so the album finds it with one
     * realm walk and re-adds it — which rewrites the hint, so the walk happens once per move
     * rather than once per read.
     */
    private suspend fun photoFor(entry: Entry): Photo? {
        byPath(entry.filePath)?.let { return it }

        val moved = findByContentId(entry.contentId) ?: return null
        // Heal the hint. A failure here is not fatal: the album still shows the photo, and the
        // next read pays for the walk again.
        //
        // ⚠ **The one deliberate swallow in this file**: [write] can throw, and a failed
        // *optimisation* must not take the read that triggered it with it. It absorbs a genuinely
        // optional write, never a programming error dressed as a read failure.
        bestEffort("Photos -> healing an album membership hint") {
            write { it.addToAlbum(entry.albumId, entry.contentId, moved.path) }
        }
        return moved
    }

    override suspend fun allPhotos(): List<Photo> = allPhotosRead().orEmpty()

    /**
     * Every photograph in the library, newest first — what Collections' years, places, things and
     * people are built from (`photos-app.md` §39).
     *
     * ⚠⚠ **Its own read, not the shared content index.** The index is a whole-realm *stream*: one
     * emission carrying every file in the realm, all nine of its properties, in one Binder
     * transaction. Measured on a phone with 1,401 photographs it took ~6 s and was **995 KB** — a
     * whisker under Binder's ~1 MB ceiling, which every library a little larger goes over, and then
     * the read does not come back at all. This read asks only for images, only for the fields a
     * card needs, and in pages of [LIBRARY_PAGE_SIZE] — each page one fused thin walk in Control
     * (`core-ordered-window-fusion.md` §9), each reply a bounded transaction.
     *
     * ⚠ What it answers, against the index read it replaced: the same photographs, newest first, but
     * **with** the ones that have no content hash (files uploaded before the hash was stamped — the
     * index cannot key them, the feed shows them) and **without** the ones that have no capture
     * time (the feed drops them too; the index filed them under 1970).
     *
     * `null` when any page failed — a partial library is not the library (§36).
     */
    override suspend fun allPhotosRead(): List<Photo>? = readLibrary(imagesOnly = true)

    /**
     * [allPhotosRead] with `isMedia()` for its one category predicate and the feed's projection,
     * which adds `Category` and `DurationMs` (a video tile's badge) to each row.
     */
    override suspend fun allMediaRead(): List<Photo>? = readLibrary(imagesOnly = false)

    /**
     * Every photograph the feed's window holds that [narrow] keeps, newest first, read in keyset
     * pages of [pageSize] — the feed's own cursor, so ties at a page boundary are neither lost nor
     * repeated.
     *
     * ⚠⚠ [narrow] must stay a fusable predicate (`Filter`'s KDoc): it runs ahead of the sort, and a
     * predicate the fusion cannot read turns every page back into a whole-realm materialisation.
     *
     * `null` when any page failed part way.
     */
    private suspend fun readLibrary(
        imagesOnly: Boolean,
        pageSize: Int = LIBRARY_PAGE_SIZE,
        /**
         * Asked after each page with everything read so far; `true` ends the read there. ⚠ Newest
         * first, so a caller that wants the newest N stops as soon as it holds them.
         */
        enough: (List<Photo>) -> Boolean = { false },
        narrow: TList<File>.() -> TList<File> = { this },
    ): List<Photo>? {
        val all = mutableListOf<Photo>()
        var cursor = Long.MAX_VALUE
        edits() ?: return null
        var skip = 0
        while (true) {
            val rows = client.fileService.defaultFileSystem.root
                .files
                .traverse()
                // ⚠ [feedMembers]' predicates, with the media test narrowed to images when that is
                // the question — ONE category predicate, not `isMedia()` and then `Image` again: a
                // dynamic predicate is the dearest thing a fused walk evaluates per row (§39).
                .filter<File> { if (imagesOnly) category equalTo FileCategory.Image else isMedia() }
                .filter<File> { createdAt.inRange(0L, exclusiveEndFor(cursor)) }
                .filter<File> { notTrashed() }
                .narrow()
                .sortByDescending(File.CreatedAt)
                .drop(skip)
                .take(pageSize)
                .select { if (imagesOnly) libraryRowProjection() else feedRowProjection() }
                .getAll()
                .getOrNull()
                ?.toList()
                ?: return null
            // ⚠ Paged on the ROWS, not on the mapped photographs: `toPhotoOrNull` is partial, and a
            // short mapped page must not end the read while rows remain (the window already requires
            // a capture time, so today the two counts agree).
            val photos = rows.mapNotNull { it.toPhotoOrNull() }
            all += photos
            // ⚠ Asked on every page, the last short one included, so a caller counting pages counts them all.
            val stop = enough(all)
            if (rows.size < pageSize || stop) break
            val last = photos.lastOrNull()?.capturedAtMs ?: break
            // ⚠⚠ The tie skip is the difference between terminating and not. The window is
            // inclusive of `cursor`, so a page whose rows ALL share one capture time leaves the
            // cursor where it was — without the skip this would append the same rows for ever. It
            // counts every row already held at the boundary, across pages.
            skip = all.count { it.capturedAtMs == last }
            cursor = last
        }
        return all
    }

    /**
     * Every `MediaLabel` row, unfiltered but for the sentinel (`inference-service.md` §12).
     *
     * ⚠⚠ **One read, not one per label.** The label vocabulary is open-ended, so a read per label
     * would be an unbounded number of full-realm walks per Collections refresh — the exact cost
     * §20 removed. The join back to a [Photo] happens against the caller's own shared-index read.
     *
     * ⚠⚠ The [INDEX_MARKER_LABEL] sentinel is dropped **here**, at the only place that reads every
     * label: it is written for every indexed file whether or not the model had an opinion, so a
     * caller that forgot would get one collection containing the user's entire library.
     *
     * ⚠ Empty on failure, like every other read in this class that cannot tell the caller anything
     * useful about *why*. Nothing on this path asks a model a question, so an empty answer is
     * "nothing has been labelled" and never a refusal — the distinction `searchSemantic` carries a
     * status for.
     */
    override suspend fun allLabels(): List<PhotoLabel> = allLabelsRead().orEmpty()

    // ⚠ `null` when the read failed — not "nothing has been labelled" (§36).
    override suspend fun allLabelsRead(): List<PhotoLabel>? {
        return labelRows()
            .getAll()
            .getOrNull()
            ?.toList()
            ?.mapNotNull { entity ->
                val label = entity.label.get()
                if (label == INDEX_MARKER_LABEL) return@mapNotNull null
                PhotoLabel(
                    path = entity.filePath.get(),
                    label = label,
                    // ⚠ Stored as a Long — the DSL's `int` field is 64-bit on the wire.
                    confidencePerMille = entity.confidencePerMille.get().toInt(),
                    capability = entity.capability.get(),
                )
            }
    }

    /**
     * `faceGroups` over the wire, grouped by the id the proxy minted.
     *
     * ⚠⚠ The same `when`/`else` shape as [searchSemantic] and for the same reasons: `TResult` is
     * not a closed hierarchy, and a `FaceGroupsUnavailable` must reach the screen as a *reason*
     * rather than as an empty list. `UNCALIBRATED` in particular would otherwise render as a
     * library containing nobody.
     *
     * ⚠ Rows arrive one per **face**, so two faces of different people in one photograph produce
     * two rows with the same path under different ids. Grouping by id — never by path — is what
     * keeps both people's copy of that photograph.
     */
    override suspend fun faceGroups(limit: Int): Pair<List<FaceGroup>, PeopleStatus> =
        groups { client.inferenceService.faceGroups(limit) }

    /**
     * Pets PT-3d: [faceGroups]' read over `petGroups` — the same rows, the same refusal, so the same code.
     * ⚠ An older Control without the op answers a failure, which reads as `Failed`: no pets, People intact.
     */
    override suspend fun petGroups(limit: Int): Pair<List<FaceGroup>, PeopleStatus> =
        groups { client.inferenceService.petGroups(limit) }

    /** Pets PT-5a: [petGroups]' read over `petGroupingCandidates` — one group per card, its anchor first. */
    override suspend fun petGroupingCandidates(limit: Int): Pair<List<FaceGroup>, PeopleStatus> =
        groups { client.inferenceService.petGroupingCandidates(limit) }

    /**
     * Pets PT-5a's No: two paths and eight thousandths per pair, the unit `GroupedFace` arrived in.
     * ⚠ One call — a card makes at most `RejectPetGrouping.MAX_PAIRS` pairs.
     */
    override suspend fun rejectPetGrouping(pairs: List<Pair<GroupFace, GroupFace>>): Boolean {
        if (pairs.isEmpty() || pairs.size > org.tenshu.inference.RejectPetGrouping.MAX_PAIRS) return false
        val ends = pairs.flatMap { (a, b) -> listOf(a, b) }
        val boxes = ends.flatMap { face ->
            listOf(face.region.left, face.region.top, face.region.right, face.region.bottom)
                .map { (it * 1000f).roundToInt().coerceIn(0, 1000) }
        }
        return when (val result = client.inferenceService.rejectPetGrouping(ends.map { it.path }, boxes)) {
            is TResult.Success -> result.value != null
            else -> false
        }
    }

    private suspend fun groups(
        read: suspend () -> TResult<org.tenshu.core.collection.list.TList<org.tenshu.inference.GroupedFace>>,
    ): Pair<List<FaceGroup>, PeopleStatus> {
        edits() ?: return emptyList<FaceGroup>() to PeopleStatus.Failed
        return when (val result = read()) {
            is TResult.Success -> {
                val groups = result.value?.toList()
                    ?.groupBy { it.groupId.get() }
                    ?.map { (groupId, rows) ->
                        // ⚠ `distinct()`: one person photographed twice in one frame is one
                        // photograph to a grid, and a duplicate path would render a duplicate tile.
                        FaceGroup(
                            groupId = groupId,
                            filePaths = rows.map { it.filePath.get() }.distinct(),
                            // The box and the photo's face count, per face.
                            faces = rows.map { row ->
                                GroupFace(
                                    path = row.filePath.get(),
                                    faceIndex = row.faceIndex.get().toInt(),
                                    region = FaceRegion(
                                        left = row.boxLeftPerMille.get() / 1000f,
                                        top = row.boxTopPerMille.get() / 1000f,
                                        right = row.boxRightPerMille.get() / 1000f,
                                        bottom = row.boxBottomPerMille.get() / 1000f,
                                    ),
                                    facesInPhoto = row.facesInPhoto.get().toInt(),
                                )
                            },
                        )
                    }
                    .orEmpty()
                groups to PeopleStatus.Available
            }

            else -> {
                val error = (result as? TResult.Failure<*>)?.error
                val status = (error as? FaceGroupsUnavailable)
                    ?.let { PeopleStatus.Unavailable(it.reason.get()) }
                    ?: PeopleStatus.Failed
                emptyList<FaceGroup>() to status
            }
        }
    }

    /**
     * The one write in this feature, and the only part of it that syncs (A40).
     *
     * ⚠⚠ Reports refusal rather than swallowing it. A name the user typed that silently did not
     * save is worse than an error: they will believe the person is named, see the name vanish on
     * the next refresh, and have nothing to report. The proxy refuses only for want of consent
     * today, which is a window a stale screen can genuinely be in.
     */
    /** IN-6 F6c name suggestions. ⚠ Any failure is `null` — see [PhotosRepository.faceSuggestionRejections]. */
    override suspend fun faceSuggestionRejections(): List<FaceRejection>? =
        when (val result = client.inferenceService.faceSuggestionRejections()) {
            is TResult.Success -> result.value?.toList().orEmpty().map { row ->
                FaceRejection(
                    path = row.filePath.get(),
                    name = row.name.get(),
                    region = FaceRegion(
                        left = row.boxLeftPerMille.get() / 1000f,
                        top = row.boxTopPerMille.get() / 1000f,
                        right = row.boxRightPerMille.get() / 1000f,
                        bottom = row.boxBottomPerMille.get() / 1000f,
                    ),
                )
            }
            else -> null
        }

    /**
     * The device-local "No". ⚠ One call: a suggestion carries at most `MAX_REJECTED_FACES` faces, so
     * no chunking is owed. ⚠ The box crosses as per-mille, the unit `GroupedFace` arrived in.
     */
    override suspend fun rejectNameSuggestion(name: String, faces: List<GroupFace>): Boolean {
        if (name.isBlank() || faces.isEmpty()) return false
        val boxes = faces.flatMap { face ->
            listOf(face.region.left, face.region.top, face.region.right, face.region.bottom)
                .map { (it * 1000f).roundToInt().coerceIn(0, 1000) }
        }
        return when (val result = client.inferenceService.rejectFaceSuggestion(name, faces.map { it.path }, boxes)) {
            is TResult.Success -> result.value != null
            else -> false
        }
    }

    override suspend fun editedContentIds(): Set<String>? = edits()?.keys

    override suspend fun nameFaceGroup(filePaths: List<String>, name: String): NamingOutcome =
        nameInChunks(filePaths, name) { chunk, typed -> client.inferenceService.nameFaceGroup(chunk, typed) }

    /** Pets PT-3d: [nameFaceGroup]'s chunking and verdicts over `namePetGroup` (A40's second realm write). */
    override suspend fun namePetGroup(filePaths: List<String>, name: String): NamingOutcome =
        nameInChunks(filePaths, name) { chunk, typed -> client.inferenceService.namePetGroup(chunk, typed) }

    override suspend fun renamePerson(from: String, to: String): NamingOutcome =
        when (val result = client.inferenceService.renamePerson(from, to)) {
            // ⚠ The op answers how many photographs still carry the old name: 0 is done.
            is TResult.Success -> if ((result.value?.get() ?: 0L) == 0L) NamingOutcome.Saved else NamingOutcome.PartiallySaved
            else -> {
                val error = (result as? TResult.Failure<*>)?.error
                if (error is FaceGroupsUnavailable && error.reason.get() == FaceGroupsUnavailable.Reasons.NO_CONSENT) {
                    NamingOutcome.NoConsent
                } else {
                    NamingOutcome.Failed
                }
            }
        }

    override suspend fun contactNames(): List<String>? =
        when (val read = client.contactService.persons.select { fields(Person.Field.DISPLAY_NAME) }.getAll()) {
            is TResult.Success -> read.value?.toList().orEmpty().map { it.displayName.get() }
            else -> null
        }

    private suspend fun nameInChunks(
        filePaths: List<String>,
        name: String,
        write: suspend (List<String>, String) -> TResult<org.tenshu.core.number.TInteger>,
    ): NamingOutcome {
        // ⚠⚠ **Chunked, because one Binder transaction is ~1 MB** (the ceiling this class
        // documents for listings). A heavily photographed person can hold tens of thousands of
        // paths, and an unbounded list would make exactly the people most worth naming the ones
        // that CANNOT be named — failing at the transaction layer, where the message explains
        // nothing.
        // ⚠⚠ Refused here rather than sent and failed at the transport. The name is repeated
        // in EVERY call, so one sufficiently large pasted name makes every chunk over-budget and
        // every call fail below the typed-error layer, where nothing can explain it. The dialog
        // caps the field too; this is the backstop for a caller that is not the dialog.
        if (name.length * 4 + WIRE_ENTRY_OVERHEAD * 2 > NAME_CALL_BYTE_BUDGET) {
            return NamingOutcome.Failed
        }

        var savedAny = false
        chunkWithinTransaction(filePaths, name).forEach { chunk ->
            when (val result = write(chunk, name)) {
                is TResult.Success -> {
                    // ⚠⚠ Compared to the CHUNK, not to zero. The proxy deliberately returns a
                    // short count when its own write tore, so "it returned a positive number" would
                    // call 1-of-100 a success — clearing the retry and telling the user it is done
                    // while 99 photographs stay unnamed.
                    val wrote = result.value?.get() ?: 0L
                    if (wrote < chunk.size) {
                        return if (savedAny || wrote > 0L) {
                            NamingOutcome.PartiallySaved
                        } else {
                            NamingOutcome.Failed
                        }
                    }
                    savedAny = true
                }
                else -> {
                    // ⚠⚠ A partial save is reported AS a partial save. Stopping here is
                    // right — pressing on past a refusal writes more of what was just refused —
                    // but the rows already written are durable and synced, so calling this a plain
                    // failure would send the user to retype a name that is half applied.
                    if (savedAny) return NamingOutcome.PartiallySaved
                    val error = (result as? TResult.Failure<*>)?.error
                    return if (
                        error is FaceGroupsUnavailable &&
                        error.reason.get() == FaceGroupsUnavailable.Reasons.NO_CONSENT
                    ) {
                        NamingOutcome.NoConsent
                    } else {
                        NamingOutcome.Failed
                    }
                }
            }
        }
        return NamingOutcome.Saved
    }

    /**
     * Split [filePaths] into calls that each fit inside one Binder transaction.
     *
     * ⚠⚠ **By BYTES, not by count**, and a fixed count was the first attempt at this: paths
     * have no length bound and neither does a pasted [name], so 500 deeply nested paths — or one
     * enormous name repeated in every call — still serialises past the ~1 MB ceiling. The request
     * is valid and fails before it reaches the proxy, where no typed error can explain it.
     *
     * ⚠ A deliberately crude upper bound on encoded size: 4 bytes per char is UTF-8's maximum,
     * plus per-entry framing. Over-estimating costs an extra round trip on a once-per-person act;
     * under-estimating costs a person who cannot be named at all.
     */
    private fun chunkWithinTransaction(filePaths: List<String>, name: String): List<List<String>> {
        val fixed = name.length * 4 + WIRE_ENTRY_OVERHEAD
        val chunks = mutableListOf<List<String>>()
        var current = mutableListOf<String>()
        var used = fixed
        filePaths.forEach { path ->
            val cost = path.length * 4 + WIRE_ENTRY_OVERHEAD
            // ⚠ `current.isNotEmpty()`: a single path bigger than the whole budget still goes
            // out on its own rather than becoming an empty chunk that silently drops it. That one
            // call may fail at the transport — a path that long is pathological — but dropping
            // the photograph without a word is worse, and the NAME, which is the part a user can
            // actually make enormous, is bounded before we get here.
            if (current.isNotEmpty() && used + cost > NAME_CALL_BYTE_BUDGET) {
                chunks += current
                current = mutableListOf()
                used = fixed
            }
            current += path
            used += cost
        }
        if (current.isNotEmpty()) chunks += current
        return chunks
    }

    // ── search (S2) ──────────────────────────────────────────────────────────────────────────

    /**
     * ⚠ Drive's `searchFiles` chain, narrowed to photographs: the same
     * `name.contains(ignoreCase = true)` predicate, plus the category and trash filters every read
     * path in this app carries. `ignoreCase` is an explicit opt-in — `contains` defaults to
     * case-sensitive like Kotlin's.
     */
    override suspend fun searchByName(query: String): List<Photo> = searchByNameRead(query).orEmpty()

    // ⚠ `null` when the walk failed — not "nothing matched" (`photos-ios.md` §8.19).
    override suspend fun searchByNameRead(query: String): List<Photo>? {
        edits() ?: return null
        val needle = query.trim()
        if (needle.isEmpty()) return emptyList()
        return client.fileService.defaultFileSystem.root
            .files
            .traverse()
            .filter<File> { name.contains(needle, ignoreCase = true) }
            .filter<File> { isMedia() }
            .filter<File> { notTrashed() }
            .take(SEARCH_LIMIT)
            .select {
                fields(File.Field.PATH)
                relations(
                    File.CreatedAt, File.Category, File.ContentId, File.DurationMs,
                    File.PixelWidth, File.PixelHeight,
                )
            }
            .getAll()
            .getOrNull()
            ?.toList()
            ?.mapNotNull { it.toPhotoOrNull() }
    }

    /**
     * ⚠⚠ Two reads, and it cannot be one. `MediaLabel` rows live in `:inference-service` and carry
     * a *path*, not a reference — deliberately, so `:file-service` never learns what a model is
     * (the `PhotosNear` posture). So the labels are read first and their paths resolved second,
     * which is a join this app performs, exactly like the Places section's `Place` join.
     *
     * ⚠ Still empty on almost every device, though `MediaIndexer` writes a `MediaLabel` per tag on
     * its scheduled idle+charging pass. What keeps the table empty is the model: no catalog key ⇒
     * `NO_CATALOG` ⇒ no model ⇒ every pass is a no-op. The return stays an empty list rather than a
     * status all the same — an absent *index* is a real "nothing matched", unlike an absent
     * *model*, which `searchSemantic` reports as a refusal.
     */
    override suspend fun searchByLabel(query: String): List<Pair<Photo, String>> =
        searchByLabelRead(query).orEmpty()

    // ⚠ `null` when the label rows could not be read — not "nothing is tagged" (`photos-ios.md` §8.19).
    override suspend fun searchByLabelRead(query: String): List<Pair<Photo, String>>? {
        edits() ?: return null
        val needle = query.trim()
        if (needle.isEmpty()) return emptyList()
        val rows = client.inferenceService.labels
            .select {
                fields(MediaLabel.Fields.FILE_PATH, MediaLabel.Fields.LABEL)
            }
            .getAll()
            .getOrNull()
            ?.toList()
            ?.map { entity -> entity.filePath.get() to entity.label.get() }
            ?: return null

        return citableLabelMatches(rows, needle, SEARCH_LIMIT)
            .mapNotNull { (path, label) -> citablePhotoAt(path)?.let { it to label } }
    }

    /**
     * ⚠⚠ The refusal is the point. `photosLike` throws `SemanticSearchUnavailable` rather than
     * answering empty, and this keeps the two apart all the way to the screen: a `Failure` carrying
     * that error becomes [SemanticSearchStatus.Unavailable] with its raw reason, and anything else
     * becomes [SemanticSearchStatus.Failed]. Collapsing either into an empty list would render
     * "no model on this device" as "nothing matched".
     */
    override suspend fun searchSemantic(
        query: String,
        limit: Int,
    ): Pair<List<Photo>, SemanticSearchStatus> {
        edits() ?: return emptyList<Photo>() to SemanticSearchStatus.Failed
        val text = query.trim()
        if (text.isEmpty()) return emptyList<Photo>() to SemanticSearchStatus.Available
        // ⚠ A `when`, not `fold`: resolving each hit's path is a suspending read and `fold`'s
        // lambdas are not suspend. The ranked paths come out of the result first, then get
        // resolved — which also keeps the op's ordering, which `mapNotNull` preserves.
        return when (val result = client.inferenceService.photosLike(text, limit)) {
            is TResult.Success -> {
                val paths = result.value?.toList()
                    ?.map { it.filePath.get() }
                    .orEmpty()
                // ⚠ A path whose file has since moved or been trashed is dropped rather than
                // shown as a row that opens nothing.
                paths.mapNotNull { citablePhotoAt(it) } to SemanticSearchStatus.Available
            }

            // ⚠ `else`, not `is TResult.Failure`: `TResult` is an interface rather than a
            // sealed hierarchy the compiler can close, and anything that is not a success is
            // a failure to a caller.
            else -> {
                val error = (result as? TResult.Failure<*>)?.error
                val status = (error as? SemanticSearchUnavailable)
                    ?.let { SemanticSearchStatus.Unavailable(it.reason.get()) }
                    ?: SemanticSearchStatus.Failed
                emptyList<Photo>() to status
            }
        }
    }

    /**
     * ⚠⚠ Over the content-search index (`filesContaining`), which holds every document's words, so
     * the hits are narrowed to photos HERE: by name first ([photoTextCandidates]), so a library full
     * of matching PDFs costs no row read, then by the row, so a trashed or vanished file is dropped.
     * ⚠ The op's own page is the whole budget: what it spends on documents is not asked for again.
     */
    override suspend fun searchText(query: String, limit: Int): Pair<List<Pair<Photo, String>>, TextSearchStatus> {
        // ⚠⚠ The edit index, fail-closed, because it is what [textHitsShown] drops redacted photos by.
        val edits = edits() ?: return emptyList<Pair<Photo, String>>() to TextSearchStatus.Failed
        val text = query.trim()
        // ⚠ Not asked for a query the index refuses as too short: nothing could match, and a refusal
        // per keystroke ("do", on the way to "dog") is not news. ⚠ Said as that refusal, never as
        // `Available`: nothing was looked through, so it must not count as looking.
        if (!searchableByWords(text)) {
            return emptyList<Pair<Photo, String>>() to TextSearchStatus.Unavailable(ContentSearchUnavailable.Reasons.QUERY_TOO_SHORT)
        }
        return when (val result = client.inferenceService.filesContaining(text, TEXT_ASK_LIMIT)) {
            is TResult.Success -> {
                val matches = result.value?.toList().orEmpty().map { it.filePath.get() to it.snippet.get() }
                textHitsShown(
                    candidates = photoTextCandidates(matches),
                    limit = limit,
                    resolve = { citablePhotoAt(it) },
                    redacted = { contentId -> edits[contentId]?.redacted == true },
                ) to TextSearchStatus.Available
            }

            else -> {
                val error = (result as? TResult.Failure<*>)?.error
                val status = (error as? ContentSearchUnavailable)
                    ?.let { TextSearchStatus.Unavailable(it.reason.get()) }
                    ?: TextSearchStatus.Failed
                emptyList<Pair<Photo, String>>() to status
            }
        }
    }

    /**
     * ⚠⚠ Both reads narrowed in the proxy, never whole:
     * - **the captions**, one `contains` per query word and at most [CAPTION_ASK_LIMIT] rows. A
     *   caption is up to 2,000 characters and a Takeout import writes thousands, so every row in one
     *   reply would near the ~1 MB Binder ceiling, past which the read never comes back.
     * - **the photos**, by the matched content ids in chunks ([CONTENT_ID_CHUNK]), as favourites are
     *   read: a caption has no path, and a whole-library walk per keystroke would outlive the search
     *   that asked (a repository call is not cancelled with it).
     * [userCaptionHits] runs again here only to mark the words for the badge.
     */
    override suspend fun searchUserCaptions(query: String, limit: Int): List<Pair<Photo, String>>? {
        val words = query.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return emptyList()
        val captions = runCatchingCancellable {
            var rows = client.photoService.photoCaptions
            for (word in words) rows = rows.filter<PhotoCaption> { text.contains(word, ignoreCase = true) }
            rows.take(CAPTION_ASK_LIMIT)
                .select { fields(PhotoCaption.Field.CONTENT_ID, PhotoCaption.Field.TEXT) }
                .getAll()
        }.getOrNull()?.fold(
            onSuccess = { rows -> rows.toList().associate { it.contentId.get() to it.text.get() } },
            onFailure = { null },
        ) ?: return null
        val matched = userCaptionHits(captions, query)
        if (matched.isEmpty()) return emptyList()
        return matched.keys.toList()
            .chunked(CONTENT_ID_CHUNK)
            .flatMap { ids ->
                readLibrary(imagesOnly = false) { filter<File> { contentId oneOf ids } }
                    // ⚠ A failed walk is "could not look", not "no caption matched".
                    ?: return null
            }
            .distinctBy { it.path }
            .sortedByDescending { it.capturedAtMs }
            .take(limit)
            .map { it to matched.getValue(it.contentId) }
    }

    /**
     * ⚠⚠ Never the whole library: one read per area around the matched places ([placeAreas]), each
     * narrowed in the proxy by its coordinate box (two `inRange` predicates on stored values, so the
     * walk stays fused, `Filter`'s KDoc), and each stopping at the page that holds [limit] photos
     * taken at a matched place, and all of them within [PLACE_PAGE_BUDGET] pages. Collections'
     * whole-library read (`photos-app.md` §39) is per refresh; this is per keystroke.
     *
     * ⚠ Images and videos, as the caption source reads: a video taken at a place is found too.
     */
    override suspend fun photosAtPlaces(
        matched: List<PhotoPlace>,
        all: List<PhotoPlace>,
        limit: Int,
    ): PlacePhotos? = photosAtPlaces(matched, all, limit, LIBRARY_PAGE_SIZE, PLACE_PAGE_BUDGET)

    /**
     * [photosAtPlaces] with its page size and page budget open to a test. ⚠⚠ At most [pageBudget]
     * pages across every area; an area stops at the page holding more than [limit] hits. Either stop,
     * or an area left unread, makes the answer incomplete, which the list says.
     */
    internal suspend fun photosAtPlaces(
        matched: List<PhotoPlace>,
        all: List<PhotoPlace>,
        limit: Int,
        pageSize: Int,
        pageBudget: Int,
    ): PlacePhotos? {
        if (matched.isEmpty() || limit <= 0) return PlacePhotos(emptyList(), complete = true)
        val read = hitsInAreas(placeAreas(matched, maxAreas = Int.MAX_VALUE), limit, pageSize, pageBudget) { photos ->
            photosTakenAt(photos, matched, all)
        } ?: return null // ⚠ A failed walk is "could not look", not "nothing taken there".
        return PlacePhotos(read.first, read.second)
    }

    /**
     * ⚠⚠ Never the whole library, by [photosAtPlaces]' rule: one read per box around the countries'
     * land ([countryAreas]), narrowed in the proxy, within the same [PLACE_PAGE_BUDGET]. A large
     * country the user lives in is a box over most of the library, and the budget is what keeps that
     * to a few pages per search; the list then says it may be cut.
     *
     * ⚠ Images and videos, as the place source reads.
     */
    override suspend fun photosInCountries(
        codes: Set<String>,
        lookup: org.tenshu.country.CountryLookup,
        limit: Int,
    ): CountryPhotos? = photosInCountries(codes, lookup, limit, LIBRARY_PAGE_SIZE, PLACE_PAGE_BUDGET)

    /** [photosInCountries] with its page size and page budget open to a test. */
    internal suspend fun photosInCountries(
        codes: Set<String>,
        lookup: org.tenshu.country.CountryLookup,
        limit: Int,
        pageSize: Int,
        pageBudget: Int,
    ): CountryPhotos? {
        if (codes.isEmpty() || limit <= 0) return CountryPhotos(emptyList(), complete = true)
        val areas = countryAreas(codes.flatMap { lookup.boundsOf(org.tenshu.country.CountryCode(it)) })
        val read = hitsInAreas(areas, limit, pageSize, pageBudget, maxAreas = MAX_COUNTRY_AREAS) { photos ->
            photosTakenIn(photos, codes, lookup)
        }
            ?: return null
        return CountryPhotos(read.first, read.second)
    }

    /**
     * ⚠⚠ Never the whole library, by [photosAtPlaces]' rule: one read per box the online lookup gave
     * (`photos-feature-onboarding.md` §19.1 step 4), narrowed in the proxy, within the same
     * [PLACE_PAGE_BUDGET]. The box only narrows the read; it is also the whole answer, since the
     * geocoder's area is the claim.
     */
    override suspend fun photosInBoxes(areas: List<PlaceArea>, limit: Int): app.tenshu.photos.model.AreaPhotos? {
        if (areas.isEmpty() || limit <= 0) return app.tenshu.photos.model.AreaPhotos(emptyList(), complete = true)
        val read = hitsInAreas(areas, limit, LIBRARY_PAGE_SIZE, PLACE_PAGE_BUDGET) { photos ->
            photos.filter { p -> areas.any { p in it } }.map { it to Unit }
        } ?: return null
        return app.tenshu.photos.model.AreaPhotos(read.first.map { it.first }, read.second)
    }

    /**
     * The search sources' bounded read over [areas] (PS-1, PS-2): the photos [match] keeps, newest
     * first, up to [limit], and whether that is all of them. ⚠⚠ At most [pageBudget] full pages' worth of
     * photos across every area (one more page at worst), and at most [maxAreas] areas; an area stops at
     * the page holding more than [limit] hits. Either stop, or an area left unread, makes the answer
     * incomplete, which the list says.
     *
     * ⚠ The budget counts PHOTOS read, not reads: an island with three photos costs three, so a country
     * of many parts (the United States, Portugal) is read whole when it is small, rather than always
     * cut at its fifth part. `null` when a page failed.
     */
    private suspend fun <T> hitsInAreas(
        areas: List<PlaceArea>,
        limit: Int,
        pageSize: Int,
        pageBudget: Int,
        maxAreas: Int = MAX_PLACE_AREAS,
        match: (List<Photo>) -> List<Pair<Photo, T>>,
    ): Pair<List<Pair<Photo, T>>, Boolean>? {
        var complete = areas.size <= maxAreas
        var rowsLeft = pageBudget.toLong() * pageSize
        val found = mutableListOf<Pair<Photo, T>>()
        for (area in areas.take(maxAreas)) {
            if (rowsLeft <= 0) { complete = false; break }
            // ⚠ Counted page by page over the new rows only: a photo's match does not depend on the
            // rest, so re-running the whole match after every page would be quadratic for nothing.
            var seen = 0
            var hits = 0
            var stopped = false
            val inside = photosInArea(area, pageSize) { read ->
                val fresh = read.size - seen
                hits += match(read.subList(seen, read.size)).size
                seen = read.size
                rowsLeft -= fresh
                // ⚠ A short page is the area's last: the read ends there whatever this answers.
                (fresh >= pageSize && (hits > limit || rowsLeft <= 0)).also { stopped = it }
            } ?: return null
            if (stopped) complete = false
            found += match(inside)
        }
        val merged = found.distinctBy { it.first.path }.sortedByDescending { it.first.capturedAtMs }
        return merged.take(limit) to (complete && merged.size <= limit)
    }

    /**
     * The photos (and videos) taken inside [area], newest first, read until [enough]. ⚠⚠ The box is
     * applied in the PROXY: only the photos inside it cross the wire. `null` when a page failed.
     */
    internal suspend fun photosInArea(
        area: PlaceArea,
        pageSize: Int = LIBRARY_PAGE_SIZE,
        enough: (List<Photo>) -> Boolean = { false },
    ): List<Photo>? =
        readLibrary(
            imagesOnly = false,
            pageSize = pageSize,
            enough = enough,
            narrow = {
                filter<File> { captureLatE7.inRange(area.minLatE7, area.endLatE7) }
                    .filter<File> { captureLngE7.inRange(area.minLngE7, area.endLngE7) }
            },
        )

    // ── metadata ─────────────────────────────────────────────────────────────────────────────

    /**
     * ⚠⚠ **Two reads, and their order is the whole design.** `hasLocalData` is O(1) and reads no
     * payload (its own KDoc says so); `File.Data` on a file this device does not hold triggers a
     * content-plane fetch of the **entire original**, because there is no ranged read — megabytes
     * pulled to reach a couple of hundred bytes of EXIF. Asking the free question first is what
     * makes this panel affordable; swapping these two lines makes it spend a user's mobile data
     * without asking (`photos-viewer-about-screen.md` §7.3).
     */
    override suspend fun photographicSettings(path: String): ExifReadResult {
        val local = client.fileService.defaultFileSystem
            .hasLocalData(path)
            .getOrNull()
            ?.get()
        return when (local) {
            // ⚠ `null` is "the probe failed", which is a different statement from "the bytes are
            // elsewhere" — and only one of the two is something the user can act on.
            null -> exifReadFailure(
                proxyConnected = client.proxyConnected.value,
                detail = "presence probe returned nothing for $path",
            )
            false -> ExifReadResult.NotOnDevice
            true -> {
                val bytes = client.fileService.defaultFileSystem.root
                    .files
                    .navigateTo(path.substringBeforeLast('/'))
                    .search<File> { this.path equalTo path }
                    .select { relations(File.Data) }
                    .resolve()
                    .getOrNull()
                    // ⚠ `getOrNull`, not `get`: graceful on a SharedMemory cache miss — the recipe
                    // `TenshuFilesRepository.getRemoteFile` established.
                    ?.get(File.Data)
                    ?.getOrNull()
                // ⚠ The probe said yes and the read still came back empty: a race with an evict, or
                // a cache miss. "Not here" is the truthful answer, not a failure.
                if (bytes == null) ExifReadResult.NotOnDevice
                else ExifReadResult.Read(readMediaMetadata(bytes))
            }
        }
    }

    /**
     * ⚠⚠ Projected through `resolve()`, a materialising terminal: `File.TextLayer` is OnDemand, and
     * only a client projection through such a terminal fetches it (`Syncable.kt`). A proxy-side read
     * would see only what is already local, which on a device without the original is nothing.
     *
     * ⚠ An image's layer slot holds its caption and nothing else (`photos-embedded-captions.md` §9):
     * blank where a reader found none, withdrawn where *Search inside documents* was switched off
     * realm-wide. Both read as no caption.
     */
    override suspend fun syncedCaption(path: String): String? {
        val bytes = client.fileService.defaultFileSystem.root
            .files
            .navigateTo(path.substringBeforeLast('/'))
            .search<File> { this.path equalTo path }
            .select { relations(File.TextLayer) }
            .resolve()
            .getOrNull()
            ?.get(File.TextLayer)
            ?.getOrNull()
            ?: return null
        val layer = ExtractedTextCodec.decode(bytes) ?: return null
        if (layer.withdrawn) return null
        return layer.text.trim().takeIf { it.isNotEmpty() }
    }

    /** ⚠ Resolved once, on first use: the switch is read when a viewer opens, not at startup. */
    private val deviceIdentity by lazy { DeviceIdentity(client) }

    /**
     * ⚠ The declared default (**off**) while this device's identity has not resolved, and when the
     * proxy cannot be reached: the viewer is the app's most used screen, and a throw here would end it.
     */
    override suspend fun showsCaptionsInViewer(): Boolean {
        val id = deviceIdentity.awaitOrNull() ?: return PhotosPreferences.ShowCaptionsInViewer.default
        return client.preferenceService.readOnceForDeviceOrNull(PhotosPreferences.ShowCaptionsInViewer, id)
            ?: PhotosPreferences.ShowCaptionsInViewer.default
    }

    /** ⚠ Never throws, for the same reason: an unstored switch still switches this viewer. */
    override suspend fun setShowsCaptionsInViewer(shown: Boolean) {
        val id = deviceIdentity.awaitOrNull() ?: return
        runCatchingCancellable { client.preferenceService.setForDevice(PhotosPreferences.ShowCaptionsInViewer, shown, id) }
    }

    /** ⚠ A keyed search for one row: the whole relation would carry every caption in one reply. */
    override suspend fun userCaption(contentId: String): UserCaption {
        if (contentId.isEmpty()) return UserCaption.None
        val read = runCatchingCancellable {
            client.photoService.photoCaptions
                .search<PhotoCaption> { this.contentId equalTo contentId }
                .select { fields(PhotoCaption.Field.CONTENT_ID, PhotoCaption.Field.TEXT) }
                .resolve()
        }.getOrElse { return UserCaption.Unreadable }
        return read.fold(
            onSuccess = { row -> row?.text?.get()?.trim()?.takeIf { it.isNotEmpty() }?.let(UserCaption::Written) ?: UserCaption.None },
            onFailure = { UserCaption.Unreadable },
        )
    }

    /** ⚠ Blank clears, with a tombstone ([clearPhotoCaption]): "no caption" is the absence of a row. */
    override suspend fun setUserCaption(contentId: String, text: String): Boolean {
        if (contentId.isEmpty()) return false
        val trimmed = text.trim()
        return runCatchingCancellable {
            if (trimmed.isEmpty()) write { it.clearPhotoCaption(contentId) }
            else write { it.setPhotoCaption(contentId, trimmed) }
        }.getOrDefault(false)
    }

    // ── editing (`photos-editing.md` ED-1) ───────────────────────────────────────────────────

    /**
     * ⚠ `relations(File.Data)` with no presence probe, unlike [photographicSettings]: an editor
     * cannot work without the whole file, so fetching it is the point. The OnDemand materialiser
     * pulls it over the content plane when this device does not hold it (`getRemoteFile`'s recipe).
     */
    override suspend fun originalBytes(path: String): ByteArray? =
        runCatchingCancellable {
            client.fileService.defaultFileSystem.root
                .files
                .navigateTo(path.substringBeforeLast('/'))
                .search<File> { this.path equalTo path }
                .select { relations(File.Data) }
                .resolve()
                .getOrNull()
                // ⚠ `getOrNull`, not `get`: graceful on a SharedMemory cache miss.
                ?.get(File.Data)
                ?.getOrNull()
        }.getOrNull()

    override suspend fun openOriginalStream(path: String): org.tenshu.sync.StreamingContentHandle? =
        runCatchingCancellable {
            client.syncService.openStreamingContent(entityType = File.ID, entityKey = path, propertyId = File.Data.id)
        }.getOrNull()

    /**
     * ⚠⚠ An upload, which **refuses** an existing name ([AlreadyExistsError]) — never
     * `replaceFile`. A refusal moves on to the next candidate name; any other failure ends the save,
     * because retrying a quota or transport refusal under a new name would only fail again.
     */
    override suspend fun saveEditedCopy(original: Photo, rendered: ByteArray): Photo? {
        if (rendered.isEmpty()) return null
        val hasPlace = original.latE7 != null && original.lngE7 != null
        val latE7 = original.latE7.takeIf { hasPlace }
        val lngE7 = original.lngE7.takeIf { hasPlace }
        for (candidate in editedCopyNames(original.path)) {
            // ⚠⚠ Checked first, and not only left to the op's refusal: the early return below takes
            // ANY row at this path as the copy, so a name already in use must never get that far.
            // ⚠ Fails closed: a read that cannot tell waits for the op, as a save without a scope does.
            val atPath = if (copyUploadScope == null) RowAt.UNKNOWN else rowAt(candidate)
            if (atPath == RowAt.PRESENT) continue
            val upload: suspend () -> TResult<Data?> = {
                copyUpload.upload(
                    client = client,
                    folder = candidate.substringBeforeLast('/').ifEmpty { "/" },
                    fileName = candidate.substringAfterLast('/'),
                    bytes = rendered,
                    // The capture time, so the copy sits beside the original in the feed.
                    capturedAtMs = original.capturedAtMs,
                    // ⚠ Both or neither — half a coordinate is a wrong one.
                    latE7 = latE7,
                    lngE7 = lngE7,
                )
            }
            val outcome = if (copyUploadScope == null || atPath != RowAt.ABSENT) {
                CopyOutcome.Finished(upload())
            } else {
                awaitCopyOnDevice(candidate, copyUploadScope.async { upload() })
            }
            val result = when (outcome) {
                is CopyOutcome.OnDevice -> return outcome.photo.copy(latE7 = latE7, lngE7 = lngE7)
                is CopyOutcome.Finished -> outcome.result
                CopyOutcome.Abandoned -> return null
            }
            when (result) {
                is TResult.Success<*> -> {
                    val read = byPath(candidate)
                    // ⚠ The listing's read may lag the write; the copy is still what was written.
                    return (read ?: Photo(candidate, original.capturedAtMs, isVideo = false))
                        .copy(latE7 = latE7, lngE7 = lngE7)
                }
                is TResult.Failure<*> -> if (result.error !is AlreadyExistsError) return null
                else -> return null
            }
        }
        return null
    }

    private sealed interface CopyOutcome {
        /** The copy's row is readable; the upload op is still pushing its bytes to the relay. */
        data class OnDevice(val photo: Photo) : CopyOutcome
        data class Finished(val result: TResult<Data?>) : CopyOutcome
        /** The upload's scope was torn down before either: the save failed, and says so. */
        data object Abandoned : CopyOutcome
    }

    /**
     * One add at a time. ⚠⚠ Two screens offer *Add Photos*, and each run reads what the realm holds
     * once, before its first write: two runs side by side would each miss what the other wrote, and
     * the same photo would be stored twice.
     */
    private val addPhotosLock = Mutex()

    /**
     * How many added photos may still be on their way to the relay before the next one is read.
     * ⚠ The upload op holds a photo's bytes until its push ends, so an unbounded run of 50 keeps 50
     * files in memory on a slow network.
     */
    private val addUploadsInFlight = Semaphore(MAX_ADD_UPLOADS_IN_FLIGHT)

    override suspend fun addPhotos(picked: List<PickedPhoto>, onProgress: (done: Int) -> Unit): AddPhotosResult =
        addPhotosLock.withLock { addPhotosLocked(picked, onProgress) }

    private suspend fun addPhotosLocked(picked: List<PickedPhoto>, onProgress: (done: Int) -> Unit): AddPhotosResult {
        val nothing = AddPhotosResult.allFailed(picked.size)
        if (picked.isEmpty()) return nothing
        val source = pickedPhotos ?: return nothing
        val label = runCatchingCancellable { deviceLabel() }.getOrNull() ?: return nothing
        val folder = addedPhotosFolder(label)
        if (!ensureFolderChain(folder)) return nothing
        // ⚠ Asked once, before the first write. A realm that cannot say what it holds is a failure:
        // uploading anyway is how one photo becomes two.
        val held = (RealmContentReads.everyContentHash(client) ?: return nothing).toMutableSet()

        val outcomes = ArrayList<AddPhotoOutcome>(picked.size)
        for (photo in picked) {
            outcomes += addOne(source, folder, photo, held)
            onProgress(outcomes.size)
        }
        return AddPhotosResult(outcomes)
    }

    private suspend fun addOne(
        source: PickedPhotoSource,
        folder: String,
        photo: PickedPhoto,
        held: MutableSet<String>,
    ): AddPhotoOutcome {
        val hash = runCatchingCancellable { source.contentHash(photo.uri) }.getOrNull()
            ?.takeIf { it.isNotEmpty() } ?: return AddPhotoOutcome.FAILED
        if (hash in held) return AddPhotoOutcome.ALREADY_IN_LIBRARY
        // ⚠ A name the folder already has belongs to a DIFFERENT photo here (the same one was caught
        // by its hash above), so it is kept under a numbered name, never skipped and never replaced.
        for (attempt in 1..MAX_NAME_ATTEMPTS) {
            val name = if (attempt == 1) photo.fileName else numberedFileName(photo.fileName, attempt)
            val path = "$folder/$name"
            // ⚠ Asked before the upload: only a path that was empty can be told "the row is here now".
            val atPath = if (copyUploadScope == null) RowAt.UNKNOWN else rowAt(path)
            if (atPath == RowAt.PRESENT) continue
            val upload: suspend () -> TResult<Data?> = {
                source.upload(client, folder, name, photo.uri, photo.capturedAtMs)
            }
            // ⚠ The upload op answers only after it has tried to push the bytes to the relay, and
            // adding a photo must not wait on a network. The photo is added once its row can be
            // read; the push is the content drain's from there (`awaitCopyOnDevice`).
            val outcome = runCatchingCancellable {
                if (copyUploadScope == null || atPath != RowAt.ABSENT) {
                    CopyOutcome.Finished(upload())
                } else {
                    // ⚠ Waited for, but not for ever: a push that never ends must not end the run.
                    val permit = withTimeoutOrNull(ADD_UPLOAD_PERMIT_WAIT_MS) { addUploadsInFlight.acquire() } != null
                    awaitCopyOnDevice(
                        path,
                        copyUploadScope.async {
                            try {
                                upload()
                            } finally {
                                if (permit) addUploadsInFlight.release()
                            }
                        },
                    )
                }
            }.getOrNull() ?: return AddPhotoOutcome.FAILED
            val result = when (outcome) {
                is CopyOutcome.OnDevice -> {
                    held += hash
                    return AddPhotoOutcome.ADDED
                }
                is CopyOutcome.Finished -> outcome.result
                CopyOutcome.Abandoned -> return AddPhotoOutcome.FAILED
            }
            when {
                result is TResult.Success<*> -> {
                    held += hash
                    return AddPhotoOutcome.ADDED
                }
                result is TResult.Failure<*> && result.error is AlreadyExistsError -> continue
                result is TResult.Failure<*> && result.error is InsufficientStorageError -> return AddPhotoOutcome.NO_ROOM
                else -> return AddPhotoOutcome.FAILED
            }
        }
        return AddPhotoOutcome.FAILED
    }

    /** Every folder on the way to [path] exists afterwards, or `false`. */
    private suspend fun ensureFolderChain(path: String): Boolean {
        var current = ""
        for (segment in path.split("/").filter { it.isNotBlank() }) {
            current = "$current/$segment"
            val created = runCatchingCancellable {
                client.fileService.defaultFileSystem.createFolder(current)
            }.getOrNull() ?: return false
            if (created is TResult.Failure<*> && created.error !is AlreadyExistsError) return false
        }
        return true
    }

    private enum class RowAt { PRESENT, ABSENT, UNKNOWN }

    /** Whether a row is at [path] — ⚠ [RowAt.UNKNOWN] when the read fails, never "absent". */
    private suspend fun rowAt(path: String): RowAt {
        val read = runCatchingCancellable {
            client.fileService.defaultFileSystem.root
                .files
                .navigateTo(path.substringBeforeLast('/'))
                .search<File> { this.path equalTo path }
                .select { fields(File.Field.PATH) }
                .resolve()
        }.getOrNull()
        return when (read) {
            is TResult.Success<*> -> if (read.value == null) RowAt.ABSENT else RowAt.PRESENT
            else -> RowAt.UNKNOWN
        }
    }

    /**
     * Whichever comes first: the [upload] op's answer, or the copy's row at [path].
     *
     * Why the row is enough: `UploadFile` writes the bytes, then saves the row and journals the
     * content push in one `NonCancellable` span, and only then sends the bytes to the relay inline.
     * What it waits on after the row is the network; a push that fails or never finishes stays
     * journalled and the content drain retries it, as for any new file. ⚠ The row is readable a
     * moment before its journal entry is written (`photos-editing.md` §9.6 says how long).
     * ⚠ A refusal ([AlreadyExistsError], quota) comes back before any row is written, so it is
     * always seen as [CopyOutcome.Finished].
     * ⚠ The caller's cancellation does not stop the upload: an abandoned save still makes its copy.
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun awaitCopyOnDevice(path: String, upload: Deferred<TResult<Data?>>): CopyOutcome {
        while (true) {
            withTimeoutOrNull(COPY_ROW_POLL_MS) { upload.join() }
            if (upload.isCompleted) {
                return when (val failure = upload.getCompletionExceptionOrNull()) {
                    null -> CopyOutcome.Finished(upload.getCompleted())
                    // ⚠ Not this coroutine's cancellation — the scope's. Rethrown, the editor's
                    // spinner would never stop.
                    is kotlinx.coroutines.CancellationException -> CopyOutcome.Abandoned
                        .also { println("PhotoEditor -> the upload of $path was cancelled with its scope") }
                    else -> throw failure
                }
            }
            byPath(path)?.let { photo ->
                // Not awaited by anyone now: what it ends with is for the log only.
                upload.invokeOnCompletion { cause ->
                    val failure = cause ?: (upload.getCompletionResultOrNull() as? TResult.Failure<*>)?.error
                    if (failure != null) println("PhotoEditor -> copy $path is on the device; its upload op ended with $failure")
                }
                return CopyOutcome.OnDevice(photo)
            }
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun Deferred<TResult<Data?>>.getCompletionResultOrNull(): TResult<Data?>? =
        runCatching { getCompleted() }.getOrNull()

    // ── the non-destructive edit (`photos-editing.md` ED-3, §12) ─────────────────────────────

    /** One stored edit, whole — what a save rolls back to and a revert deletes. */
    private data class EditRow(
        val recipe: String,
        val renditionPath: String,
        val redacted: Boolean,
    )

    /**
     * The edit stored for [contentId]: `Result.success(null)` for none, a failure when the read
     * could not tell — ⚠ never "none", because a save would then roll back onto nothing and a revert
     * would leave the rendition behind.
     */
    private suspend fun editRow(contentId: String): Result<EditRow?> {
        // ⚠ A keyed search, never the whole list with its recipes: a recipe can be kilobytes of ink,
        // and every edit's in one Binder reply is a ceiling as well as a cost.
        val read = runCatchingCancellable {
            client.photoService.photoEdits
                .search<PhotoEdit> { this.contentId equalTo contentId }
                .select {
                    fields(
                        PhotoEdit.Field.CONTENT_ID,
                        PhotoEdit.Field.RECIPE,
                        PhotoEdit.Field.RENDITION_PATH,
                        PhotoEdit.Field.REDACTED,
                    )
                }
                .resolve()
        }.getOrElse { return Result.failure(it) }
        return read.fold(
            onSuccess = { row ->
                Result.success(row?.let { EditRow(it.recipe.get(), it.renditionPath.get(), it.redacted.get()) })
            },
            onFailure = { Result.failure(IllegalStateException("could not read the photo's edit: $it")) },
        )
    }

    override suspend fun photoEdit(contentId: String): StoredEdit? {
        if (contentId.isEmpty()) return null
        val row = editRow(contentId).getOrThrow() ?: return null
        val recipe = (EditRecipeCodec.decode(row.recipe) as? EditRecipeCodec.Decoded.Recipe)?.recipe
        return StoredEdit(recipe = recipe, renditionPath = row.renditionPath, redacted = row.redacted)
    }

    /**
     * ⚠⚠ **The order is the design** (`photos-editing.md` §12.4): the row first — so a peer that has
     * the rendition's file has already seen the row that claims it, and never maps it as a stranger —
     * then the rendition's upload, then the superseded rendition's delete. A failed upload puts the
     * row back as it was, so a refused save leaves the photo exactly as before.
     *
     * ⚠ The rendition is uploaded like a *Save as copy* ([copyUpload], with §9.6's early return), so
     * its thumbnails are minted here, on the device that has the bytes, by the upload itself.
     */
    override suspend fun saveEdit(original: Photo, recipe: EditRecipe, rendered: ByteArray): Photo? {
        if (original.contentId.isEmpty() || rendered.isEmpty()) return null
        // ⚠ Nothing to show is nothing to store: an identity recipe saved is a revert (ED-D11).
        if (recipe.isIdentity) return revertEdit(original)
        val contentId = original.contentId
        val previous = editRow(contentId).getOrElse {
            println("PhotoEditor -> save refused, the current edit could not be read: $it")
            return null
        }
        if (!ensureFolder(TRASH_ROOT) || !ensureFolder(EDIT_RENDITIONS_ROOT)) return null
        val encoded = EditRecipeCodec.encode(recipe)
        val redacted = recipe.markup.hasRedactions

        repeat(MAX_RENDITION_ATTEMPTS) {
            // ⚠⚠ Never a name used before (`newRenditionStamp`): the preview caches are keyed by path.
            val path = editRenditionPathFor(contentId, newRenditionStamp(kotlin.time.Clock.System.now().toEpochMilliseconds()))
            if (path == previous?.renditionPath) return@repeat
            // ⚠ Fails closed, as the copy's check does: a read that cannot tell is not "free".
            when (rowAt(path)) {
                RowAt.PRESENT -> return@repeat
                RowAt.UNKNOWN -> return null
                RowAt.ABSENT -> Unit
            }
            if (!write { it.setPhotoEdit(contentId, encoded, path, redacted) }) return null
            editIndex.update { (it ?: emptyMap()) + (contentId to EditRef(path, redacted)) }

            when (val uploaded = uploadRendition(path, rendered, original.capturedAtMs)) {
                RenditionUpload.Stored -> {
                    previous?.let { old ->
                        bestEffort("Photos -> deleting a superseded edit's rendition") {
                            client.fileService.defaultFileSystem.deleteFile(old.renditionPath)
                        }
                    }
                    return original.copy(renditionPath = path)
                }
                is RenditionUpload.Refused -> {
                    restoreEdit(contentId, previous)
                    // ⚠ An upload abandoned with its scope may have written its file before it was
                    // cancelled; the name is ours alone (a fresh stamp), so it is removed rather than
                    // left as an orphan that counts against storage. Never when the name was taken —
                    // that file is someone else's.
                    if (!uploaded.nameTaken) bestEffort("Photos -> removing a refused save's rendition") {
                        client.fileService.defaultFileSystem.deleteFile(path)
                    }
                    // A name taken by a race moves on; anything else (quota, transport) would only
                    // fail again under another name.
                    if (!uploaded.nameTaken) return null
                }
            }
        }
        return null
    }

    private sealed interface RenditionUpload {
        data object Stored : RenditionUpload
        data class Refused(val nameTaken: Boolean) : RenditionUpload
    }

    private suspend fun uploadRendition(path: String, bytes: ByteArray, capturedAtMs: Long): RenditionUpload {
        val upload: suspend () -> TResult<Data?> = {
            copyUpload.upload(
                client = client,
                folder = EDIT_RENDITIONS_ROOT,
                fileName = path.substringAfterLast('/'),
                bytes = bytes,
                capturedAtMs = capturedAtMs,
                // ⚠ No place: a rendition is never read as a photograph, so nothing reads it there.
                latE7 = null,
                lngE7 = null,
            )
        }
        val outcome = if (copyUploadScope == null) {
            CopyOutcome.Finished(upload())
        } else {
            awaitCopyOnDevice(path, copyUploadScope.async { upload() })
        }
        return when (outcome) {
            is CopyOutcome.OnDevice -> RenditionUpload.Stored
            CopyOutcome.Abandoned -> RenditionUpload.Refused(nameTaken = false)
            is CopyOutcome.Finished -> when (val result = outcome.result) {
                is TResult.Success<*> -> RenditionUpload.Stored
                is TResult.Failure<*> -> RenditionUpload.Refused(nameTaken = result.error is AlreadyExistsError)
                    .also { println("PhotoEditor -> the rendition upload of $path was refused: ${result.error}") }
                else -> RenditionUpload.Refused(nameTaken = false)
            }
        }
    }

    /** Puts [contentId]'s edit back to [previous] after a failed save — or clears it, if there was none. */
    private suspend fun restoreEdit(contentId: String, previous: EditRow?) {
        val restored = if (previous == null) {
            write { it.clearPhotoEdit(contentId) }
        } else {
            write { it.setPhotoEdit(contentId, previous.recipe, previous.renditionPath, previous.redacted) }
        }
        if (!restored) println("PhotoEditor -> a failed save's row could not be put back for $contentId")
        editIndex.update { index ->
            val rest = index.orEmpty() - contentId
            if (previous == null) rest else rest + (contentId to EditRef(previous.renditionPath, previous.redacted))
        }
    }

    /**
     * ⚠ The row first, then the file (§12.4): the photo shows its original the moment the row is
     * gone, and a crash between leaves an orphaned rendition (§12.6) — never a photo pointing at
     * nothing.
     */
    override suspend fun revertEdit(photo: Photo): Photo? {
        if (photo.contentId.isEmpty()) return null
        val row = editRow(photo.contentId).getOrElse { return null }
            ?: return photo.copy(renditionPath = null)
        if (!write { it.clearPhotoEdit(photo.contentId) }) return null
        editIndex.update { it.orEmpty() - photo.contentId }
        bestEffort("Photos -> deleting a reverted edit's rendition") {
            client.fileService.defaultFileSystem.deleteFile(row.renditionPath)
        }
        return photo.copy(renditionPath = null)
    }

    /**
     * The photo with [contentId] is gone for good: its edit goes with it. ⚠ Best effort — the
     * delete it follows already happened.
     *
     * ⚠⚠ **Unless another live file still holds [contentId].** Copies share a content id (`File`'s
     * KDoc), so deleting a duplicate must not take the edit of the copy the user kept; a read that
     * cannot tell keeps the edit too — an orphaned row is recoverable, a lost edit is not.
     */
    private suspend fun dropEdit(contentId: String) {
        if (contentId.isEmpty()) return
        val stillHeld = readLibrary(imagesOnly = false) { filter<File> { this.contentId oneOf listOf(contentId) } }
        if (stillHeld == null || stillHeld.isNotEmpty()) return
        val row = editRow(contentId).getOrNull() ?: return
        if (write { it.clearPhotoEdit(contentId) }) editIndex.update { it.orEmpty() - contentId }
        bestEffort("Photos -> deleting a deleted photo's rendition") {
            client.fileService.defaultFileSystem.deleteFile(row.renditionPath)
        }
    }

    /**
     * ⚠ A **search**, not a traverse: the info sheet is opened on one known path, and walking the
     * realm to answer a question about a single row is the cost this app has spent twice already
     * (§12.4, §13.5). `navigateTo` descends folder by folder so the search matches inside the
     * right one.
     */
    override suspend fun details(path: String): PhotoDetails? {
        return client.fileService.defaultFileSystem.root
            .files
            .navigateTo(path.substringBeforeLast('/'))
            .search<File> { this.path equalTo path }
            .select {
                fields(File.Field.PATH)
                relations(
                    File.CreatedAt,
                    File.Size,
                    File.PixelWidth,
                    File.PixelHeight,
                    File.Orientation,
                    File.CameraMake,
                    File.CameraModel,
                    File.DurationMs,
                )
            }
            .resolve()
            .getOrNull()
            ?.let { entity ->
                PhotoDetails(
                    path = path,
                    capturedAtMs = entity.get(File.CreatedAt)?.get(),
                    sizeBytes = entity.get(File.Size)?.get(),
                    media = MediaMetadata(
                        // ⚠ The coordinate is deliberately not read here. The sheet shows a place
                        // *name*, which is a separate join and not a number the row carries.
                        pixelWidth = entity.get(File.PixelWidth)?.get()?.toInt(),
                        pixelHeight = entity.get(File.PixelHeight)?.get()?.toInt(),
                        orientation = entity.get(File.Orientation)?.get()?.toInt(),
                        cameraMake = entity.get(File.CameraMake)?.get(),
                        cameraModel = entity.get(File.CameraModel)?.get(),
                        durationMs = entity.get(File.DurationMs)?.get(),
                    ),
                )
            }
    }

    /**
     * The photograph a search hit may CITE at [path], or `null` — the join every model-backed source
     * goes through (`media-processing-pipeline-sweep.md` F12, `photos-ios.md` §8.19).
     *
     * ⚠⚠ Two ways a stored path is not a photograph to show, and both are `null` here:
     * - **no live `File` row** — `MediaLabel` rows and vectors outlive their file (nothing deletes
     *   them), so a deleted or moved photograph's row is still read;
     * - **a trash path** — a trashed photograph HAS a live row, at `/Trash/…`. Nothing keys a label
     *   there today; D14's move hook would, for typed names, and this is the filter that must
     *   already be in place when it does.
     *
     * ⚠ What this cannot see: a path whose file was REPLACED, and a row a read failed on — which
     * is dropped like a dead one, the safe direction for a citation.
     */
    internal suspend fun citablePhotoAt(path: String): Photo? =
        if (isTrashedPath(path)) null else byPath(path)

    /**
     * The photographs at [paths], read as ONE listing per parent folder rather than one read per
     * path — the trash is a single folder, so its screen costs one call however full it is
     * (`timeline-home-load-performance.md` §12). A folder whose listing fails falls back to
     * [byPath] for its paths, so a failed listing never hides a row a point read would have found.
     */
    private suspend fun byPaths(paths: Collection<String>): Map<String, Photo> {
        val found = mutableMapOf<String, Photo>()
        for ((folder, wanted) in paths.toSet().groupBy { it.substringBeforeLast('/') }) {
            val listed = client.fileService.defaultFileSystem.root
                .files
                .navigateTo(folder)
                .select {
                    fields(File.Field.PATH)
                    relations(
                        File.CreatedAt, File.Category, File.ContentId, File.DurationMs,
                        File.PixelWidth, File.PixelHeight,
                    )
                }
                .getAll()
                .fold(onSuccess = { rows -> rows.toList() }, onFailure = { null })
            if (listed == null) {
                wanted.forEach { path -> byPath(path)?.let { found[path] = it } }
                continue
            }
            val want = wanted.toSet()
            listed.forEach { row ->
                val photo = row.toPhotoOrNull() ?: return@forEach
                if (photo.path in want) found[photo.path] = photo
            }
        }
        return found
    }

    private suspend fun byPath(path: String): Photo? =
        client.fileService.defaultFileSystem.root
            .files
            .navigateTo(path.substringBeforeLast('/'))
            .search<File> { this.path equalTo path }
            .select {
                fields(File.Field.PATH)
                relations(
                    File.CreatedAt, File.Category, File.ContentId, File.DurationMs,
                    File.PixelWidth, File.PixelHeight,
                )
            }
            .resolve()
            .getOrNull()
            ?.toPhotoOrNull()

    private suspend fun findByContentId(contentId: String): Photo? {
        if (contentId.isEmpty()) return null
        var cursor = Long.MAX_VALUE
        var seenAtCursor = 0
        while (true) {
            val page = feedPage(cursor, seenAtCursor, DEFAULT_PAGE_SIZE)
            val photos = (page as? PhotoPageResult.Page)?.photos ?: return null
            photos.firstOrNull { it.contentId == contentId }?.let { return it }
            if (photos.size < DEFAULT_PAGE_SIZE) return null
            val next = photos.last().capturedAtMs
            // ⚠⚠ Same termination hazard as `collectFeedThePreIndexWay`, and worse to debug: a
            // page entirely within one millisecond would spin here forever without ever finding
            // the photograph. ⚠ Accumulated across pages, because consecutive pages can both end
            // inside the same tie run.
            seenAtCursor = if (next == cursor) seenAtCursor + photos.size else
                photos.count { it.capturedAtMs == next }
            cursor = next
        }
    }

    /** Runs a write op and folds its result to a plain boolean the UI can act on. */
    private suspend fun write(block: suspend (PhotoService) -> TResult<Data?>): Boolean {
        return block(client.photoService).fold(onSuccess = { true }, onFailure = { false })
    }

    /**
     * ⚠ A row with no `File.CreatedAt` is **dropped**, not read as epoch zero — the call
     * `PhotosCapturedBetween` makes, for the same reason: absent is not 1970, and treating it as
     * such files every timestamp-less image at the very bottom of the feed forever.
     */
    private fun Entity<File>.toPhotoOrNull(): Photo? {
        val capturedAt = get(File.CreatedAt)?.get() ?: return null
        return Photo(
            path = this.path.get(),
            capturedAtMs = capturedAt,
            // The category predicate already kept videos out of this read; the flag is here for
            // the day the feed asks for both (S1 shows video too) and costs nothing now.
            isVideo = get(File.Category) == FileCategory.Video,
            durationMs = get(File.DurationMs)?.get(),
            contentId = get(File.ContentId)?.get().orEmpty(),
            latE7 = get(File.CaptureLatE7)?.get(),
            lngE7 = get(File.CaptureLngE7)?.get(),
            pixelWidth = get(File.PixelWidth)?.get()?.toInt(),
            pixelHeight = get(File.PixelHeight)?.get()?.toInt(),
            renditionPath = renditionFor(get(File.ContentId)?.get().orEmpty()),
        )
    }

    companion object {
        /** How many fresh rendition names a save tries before it gives up (a name clash is a race). */
        private const val MAX_RENDITION_ATTEMPTS = 5

        /** How often an edited copy's save looks for the copy's row while the upload op runs. */
        private const val COPY_ROW_POLL_MS = 100L

        /**
         * ⚠ A guess, and knowingly so — see the class KDoc. Small enough that a cold page on a
         * large realm cannot block a paint for long, large enough to fill more than one screen of
         * a phone grid so the user rarely waits mid-scroll.
         */
        const val DEFAULT_PAGE_SIZE = 60

        /** How many names [addPhotos] tries for one photo before it gives up on it. */
        private const val MAX_NAME_ATTEMPTS = 20

        /** See [addUploadsInFlight]. */
        private const val MAX_ADD_UPLOADS_IN_FLIGHT = 3

        /** How long [addPhotos] waits for one of those uploads to end before it goes on regardless. */
        private const val ADD_UPLOAD_PERMIT_WAIT_MS = 20_000L

        /**
         * ⚠ A cap, not a page. Search has no keyset cursor — `contains` gives no ordering to page
         * on — so the honest shape is a bounded first look rather than a pretence of completeness.
         * The screen says when it is showing a capped list.
         */
        const val SEARCH_LIMIT = 60

        /**
         * Rows per page of a whole-library read ([allPhotosRead], §39).
         *
         * ⚠⚠ Sized by BYTES, not by speed. A library row is ~430 bytes on the wire (measured on the
         * emulator: 216 KB per 500-row page; `WholeLibraryReadBenchmarkTest` on the JVM), and a page
         * is one Binder transaction with a ~1 MB ceiling shared with whatever else is in flight — so
         * 500 rows sits near the quarter-of-Binder budget [NAME_CALL_BYTE_BUDGET] keeps for the same
         * reason. Bigger pages mean fewer walks (each page is one O(realm) thin walk in Control);
         * revisit only with a byte measurement in hand.
         */
        const val LIBRARY_PAGE_SIZE = 500

        /**
         * Content ids per `oneOf` predicate. ⚠ `oneOf` scans its candidates linearly per row, so a
         * walk costs rows × ids; chunking keeps a favourites list of thousands from becoming one
         * walk of millions of comparisons.
         */
        const val CONTENT_ID_CHUNK = 200

        /**
         * The most caption rows one caption search reads (CAP-6): 60 × 2,000 characters stays far
         * under the Binder ceiling, and twice the 30 shown leaves room for trashed photos.
         */
        const val CAPTION_ASK_LIMIT = 60

        /**
         * The encoded-size budget for one `nameFaceGroup` call.
         *
         * ⚠ A quarter of Binder's ~1 MB, because the ceiling is per TRANSACTION and shared with
         * whatever else is in flight on that thread — a budget that only just fits in an empty
         * transaction is one that fails under load, which is the worst time to find out.
         */
        const val NAME_CALL_BYTE_BUDGET = 256 * 1024

        /** Rough per-entry wire framing, added to every path and to the name. */
        const val WIRE_ENTRY_OVERHEAD = 64

        /**
         * Paths per `nameFaceGroup` call.
         *
         * ⚠⚠ **A Binder transaction is ~1 MB for the whole call**, shared with every other
         * argument, and a path can be long. Unbounded, the people most worth naming — the ones
         * with thousands of photographs — would be exactly the ones that *cannot* be named,
         * failing at the transaction layer where the message explains nothing.
         *
         * ⚠ 500 keeps a chunk far under the ceiling with room that does not need re-deriving when
         * paths get longer. Naming is a once-per-person act, so extra round trips cost nothing a
         * user can perceive.
         */
        const val NAME_PATHS_PER_CALL = 500
    }
}

/**
 * Walk down to [parentPath] one folder at a time, so a `search` for the file itself matches inside
 * the right folder rather than against the root array.
 *
 * ⚠ The **third** copy — `TenshuFilesRepository` and `TimelineProjectionRepository` each carry a
 * private one. Lifting it into `:file-service-client` beside the chain accessors is the follow-up.
 */
private fun TList<File>.navigateTo(parentPath: String): TList<File> {
    val parent = parentPath.ifEmpty { "/" }
    if (parent == "/") return this
    var list = this
    var prefix = ""
    for (segment in parent.trimStart('/').split('/')) {
        prefix = "$prefix/$segment"
        val level = prefix
        list = list.search<Folder> { path equalTo level }.ifEmptyError().files
    }
    return list
}

/**
 * How a **folded** read failure becomes a result — one per result family (`ADR 0025`), split from
 * the reads so the decision is testable without a live `TenshuClient`
 * (`ReadFailureClassificationTest`).
 *
 * ⚠⚠ [proxyConnected] `false` is authoritative: no call crosses a dead channel, so a read that
 * failed while it was down failed *because* of that. `true` proves nothing — a connected proxy
 * still refuses every read on a schema mismatch — so it stays a genuine failure and the shell's
 * reason supplies the words.
 *
 * ⚠ [detail] is diagnostic and never reaches the screen. Classifying on its **text** is what this
 * exists to avoid.
 */
internal fun pageReadFailure(proxyConnected: Boolean, detail: String): PhotoPageResult =
    if (proxyConnected) PhotoPageResult.Failed(detail) else PhotoPageResult.Unreachable

/** @see pageReadFailure */
internal fun albumsReadFailure(proxyConnected: Boolean, detail: String): AlbumsResult =
    if (proxyConnected) AlbumsResult.Failed(detail) else AlbumsResult.Unreachable

/** @see pageReadFailure */
internal fun trashReadFailure(proxyConnected: Boolean, detail: String): TrashResult =
    if (proxyConnected) TrashResult.Failed(detail) else TrashResult.Unreachable

/** @see pageReadFailure */
internal fun duplicatesReadFailure(proxyConnected: Boolean, detail: String): DuplicatesResult =
    if (proxyConnected) DuplicatesResult.Failed(detail) else DuplicatesResult.Unreachable

/** @see pageReadFailure */
internal fun exifReadFailure(proxyConnected: Boolean, detail: String): ExifReadResult =
    if (proxyConnected) ExifReadResult.Failed(detail) else ExifReadResult.Unreachable

/**
 * The id a new album gets — the clock plus the name's hash, not a UUID.
 *
 * ⚠ This module has no random source and no clock dependency of its own, and an album id only has
 * to be unique among one user's albums. A collision would merge two albums the user made in the
 * same millisecond with the same name, which is the same album.
 *
 * ⚠⚠ Pure so it can be tested without a running Control — that test is what catches a defect
 * giving *every* album one byte-identical id. Assert that two ids differ.
 */
internal fun mintAlbumId(clockMs: Long, name: String): String =
    "album-$clockMs-${name.hashCode().toUInt().toString(16)}"

/**
 * Which `MediaLabel` rows — `(filePath, label)` — answer a label search for [needle], one per file, at
 * most [limit] (`photos-app.md` S2 source 2).
 *
 * ⚠⚠ The index-pass sentinel is on EVERY indexed file, and this is a `contains`: without the
 * exclusion a search for "ind" returns the user's whole library captioned `__indexed`.
 * ⚠⚠ A row at a trash path is dropped BEFORE the cap: counted first, sixty trashed rows would
 * fill the cap and hide every live match behind them.
 * ⚠ One row per file: a photo tagged both "dog" and "dogs" is still one photograph, and the first wins.
 */
internal fun citableLabelMatches(
    rows: List<Pair<String, String>>,
    needle: String,
    limit: Int,
): List<Pair<String, String>> = rows
    .filter { (path, label) ->
        label != INDEX_MARKER_LABEL && label.contains(needle, ignoreCase = true) && !isTrashedPath(path)
    }
    .distinctBy { it.first }
    .take(limit)

/**
 * Where a trashed photo moves to.
 *
 * ⚠ Prefixed with the content id, so two photos called `IMG_0001.jpg` trashed from different
 * folders cannot collide — and the prefix is the same id the record is keyed on, so the two halves
 * stay legible to a human reading `/Trash` in Drive.
 *
 * ⚠⚠ Pure for the same reason as [mintAlbumId], which has the same failure mode: every trashed
 * photo targeting one identical path is a collision on the *second* trash.
 */
internal fun trashPathFor(contentId: String, name: String): String = "$TRASH_ROOT/$contentId-$name"

/**
 * A revision counter as changes: the first value is the baseline, every value unlike the last is one
 * change ([TenshuPhotosRepository.peopleIndexChanges]). ⚠ Compared, never counted — a restarted
 * Control's counter starts again from 0, and lower is still different.
 */
internal fun Flow<Long>.asRevisionChanges(): Flow<Unit> = flow {
    var last: Long? = null
    collect { value ->
        if (last != null && value != last) emit(Unit)
        last = value
    }
}

/**
 * How long a clip mint-on-view that answered nothing waits before it is asked again
 * (`photos-video-support.md` §17.6): long enough that the rotation's turns do not re-ask, short enough
 * that a not-now (offline, metered, Control restarting) is retried within one sitting.
 */
internal const val MOTION_MINT_RETRY_MS: Long = 5L * 60 * 1000

/**
 * Per-key "not before" times several coroutines claim: [claim] answers whether this call may ask now,
 * once per window. Copy-on-write over an atomic reference — it holds a session's worth of video paths
 * at most.
 */
@OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
private class ConcurrentBackoff {
    private val notBefore = kotlin.concurrent.atomics.AtomicReference(emptyMap<String, Long>())

    fun waiting(key: String, nowMs: Long): Boolean = (notBefore.load()[key] ?: Long.MIN_VALUE) > nowMs

    fun claim(key: String, nowMs: Long, backoffMs: Long): Boolean {
        while (true) {
            val before = notBefore.load()
            if ((before[key] ?: Long.MIN_VALUE) > nowMs) return false
            if (notBefore.compareAndSet(before, before + (key to nowMs + backoffMs))) return true
        }
    }

    fun release(key: String) {
        while (true) {
            val before = notBefore.load()
            if (key !in before || notBefore.compareAndSet(before, before - key)) return
        }
    }
}

/** How many `filesContaining` hits Photos asks for: the op's own most, since documents share the page. */
internal const val TEXT_ASK_LIMIT = 100

/** What can hold a caption or text in its pixels: the images the document pass reads (`OcrImages.EXTENSIONS`). */
private val TEXT_PHOTO_EXTENSIONS = setOf("jpg", "jpeg", "png", "heic", "heif")

/**
 * The content-search hits that can be photos, by name, one per path, in rank order. ⚠ One per path:
 * the proxy pages its results, and a pass writing between two pages can return a file twice.
 */
internal fun photoTextCandidates(matches: List<Pair<String, String>>): List<Pair<String, String>> =
    matches
        .filter { (path, _) -> path.substringAfterLast('/').substringAfterLast('.', "").lowercase() in TEXT_PHOTO_EXTENSIONS }
        .distinctBy { it.first }

/** Whether some word of [query] is long enough for the index to match on its own (`MIN_TERM_CHARS`, in code points). */
internal fun searchableByWords(query: String): Boolean =
    query.trim().split(Regex("\\s+")).any { word ->
        var count = 0
        var i = 0
        while (i < word.length) {
            if (word[i].isHighSurrogate() && i + 1 < word.length && word[i + 1].isLowSurrogate()) i++
            count++
            i++
        }
        count >= ContentSearchUnavailable.Reasons.MIN_TERM_CHARS
    }

/**
 * The text hits a search shows: each candidate resolved to its photo, in rank order, up to [limit].
 *
 * ⚠ Resolved one at a time and only until [limit] are found: each is a row read, and the op's page can
 * hold a hundred photos for a list that shows thirty.
 *
 * ⚠⚠ **A photo whose edit redacts is never a text hit** ([redacted], by its original's content id).
 * The index holds the ORIGINAL's words, read out of its pixels, so finding it by a word the user
 * blacked out, or quoting that word under the redacted tile, would show what the edit hides
 * (`photos-editing.md` §12.4). Its caption goes with it: the index cannot say which words matched.
 */
internal suspend fun textHitsShown(
    candidates: List<Pair<String, String>>,
    limit: Int,
    resolve: suspend (String) -> Photo?,
    redacted: (String) -> Boolean,
): List<Pair<Photo, String>> {
    val shown = ArrayList<Pair<Photo, String>>()
    for ((path, snippet) in candidates) {
        if (shown.size >= limit) break
        val photo = resolve(path) ?: continue
        if (redacted(photo.contentId)) continue
        shown += photo to snippet
    }
    return shown
}
