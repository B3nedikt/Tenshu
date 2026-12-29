package app.tenshu.photos.ui.screens.places

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.tenshu.photos.data.PhotosRepository
import app.tenshu.photos.model.Photo
import app.tenshu.photos.ui.screens.collections.CollectionsViewModel
import app.tenshu.photos.ui.screens.common.boundedCall
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.TimeSource

/**
 * The places screen's state (`photos-places-map.md` PM-2).
 *
 * ⚠ [points] is built by a read that found something new and kept as the same instance otherwise:
 * nothing but such a read may hand the map a new list. Scrolling changes [current] alone; the map's
 * visible area changes [items] and [current] (PM-D7).
 */
data class PlacesMapUiState(
    val loading: Boolean = true,
    /** The library read failed or timed out. ⚠⚠ Never shown as an empty map: a failure is not "no locations". */
    val failed: Boolean = false,
    /** Data is still being pulled into this device: a library with no location yet may get some. */
    val syncing: Boolean = false,
    /** Whether anything is being pulled is not known yet: "none" would be a guess. */
    val syncUnknown: Boolean = false,
    /** The list as laid out: day headers and the photographs with a location under them. */
    val items: List<PlacesMapItem> = emptyList(),
    /**
     * The heat map's points: one per photograph with a location in the **whole library**, not only the
     * ones in [area] (PM-D6). ⚠ The heat map draws the library wherever the user looks.
     */
    val points: List<PhotoMapPoint> = emptyList(),
    /**
     * The photographs behind [points], one each, in the same order: the whole library's located photos,
     * whatever [area] shows. For a map that draws each photo's own thumbnail (Apple Maps on iOS, §21);
     * the heat map reads [points] alone. ⚠ Kept as the same instance as long as [points] is.
     */
    val mapPhotos: List<Photo> = emptyList(),
    /** The area the list follows, or `null` for every photograph (*Show all*, and before any move). */
    val area: PlacesMapArea? = null,
    /** How many photographs with a location the library holds, whatever [area] shows. */
    val libraryCount: Int = 0,
    /**
     * The map's opening generation: a new one reopens the map at its opening camera, on installed data,
     * unstreamed (§5). ⚠⚠ *Show all* bumps it and nothing else may: a library that outgrows the map is
     * framed again by the map itself, which alone knows whether the user has already touched it (§6.6).
     */
    val opening: Int = 0,
    /** The photograph the circle sits on, from the list's scroll position (PM-D5). */
    val current: Photo? = null,
) {
    /** The photographs in list order, for the viewer to page through. */
    val photos: List<Photo> get() = items.mapNotNull { (it as? PlacesMapItem.Tile)?.photo }

    /** ⚠ Empty only after a read succeeded, the rule every screen in this app follows. */
    val isEmpty: Boolean get() = !loading && !failed && items.isEmpty()

    /** Nothing with a location yet, and data still arriving: a wait, not an answer. */
    val waitingForSync: Boolean get() = isEmpty && libraryCount == 0 && syncing

    /** Something is on its way: the screen shows a spinner with its sentence. */
    val busy: Boolean get() = loading || waitingForSync || unanswered

    private val unanswered: Boolean get() = isEmpty && libraryCount == 0 && syncUnknown

    /** The list follows the map: [area] is set. */
    val following: Boolean get() = area != null

    /** The sentence shown in place of the list, or `null` when the list has something. */
    val statusText: String?
        get() = when {
            loading -> PlacesMapCopy.LOADING
            failed -> PlacesMapCopy.FAILED
            // ⚠ Nothing in view is not "no photos with a location": the library still has them.
            isEmpty && libraryCount > 0 -> PlacesMapCopy.AREA_EMPTY
            waitingForSync -> PlacesMapCopy.SYNCING
            unanswered -> PlacesMapCopy.LOADING
            isEmpty -> PlacesMapCopy.EMPTY
            else -> null
        }
}

/**
 * The desktop places map (`photos-places-map.md` PM-2): the library's photographs with a location,
 * grouped by day, the heat map's points, and the current photograph.
 *
 * ⚠⚠ **One library read per change, and no new op** (PM-D8): one when the screen opens, then one per
 * settled change of the library while the screen is shown ([followRevision]). [PhotosRepository.allMediaRead] is the
 * paged read Collections uses (`photos-app.md` §39), widened to videos: pages of 500 rows, each a
 * bounded Binder reply, no relation reads. Everything after it is arithmetic in memory.
 *
 * ⚠⚠ **Scrolling never reads** (PM-D5, §5): [onFirstVisibleItem] moves [PlacesMapUiState.current]
 * and nothing else. Whatever draws the map follows that value with the circle, never with the camera.
 *
 * ⚠⚠ **The list follows the map, never the reverse** (PM-D7, PM-D5): [onVisibleArea] narrows the list
 * to what the user put on screen, which changes [PlacesMapUiState.items] and the current photograph,
 * and never [PlacesMapUiState.points] or [PlacesMapUiState.opening]. Only [showAll], a tap, reopens it.
 */
class PlacesMapViewModel(
    private val repository: PhotosRepository,
    /** Which day an instant falls in. ⚠ The shells pass `PhotoDates::dayStart`; tests a fixed one. */
    private val dayStartOf: (Long) -> Long,
    /** How long the read may take before it is a failure: Collections' bound, for the same read. */
    private val timeoutMs: Long = CollectionsViewModel.REFRESH_TIMEOUT_MS,
    /** Moves when the library may have changed ([PhotosRepository.mediaRevision]). `null`: one read per open. */
    private val revision: StateFlow<Long>? = null,
    /** Whether data is being pulled into this device, smoothed as the *Syncing* capsule is. `null`: unknown. */
    private val syncing: Flow<Boolean>? = null,
    /** Where a pass over the whole library runs; `null`, tests: where it is called. */
    private val workDispatcher: CoroutineDispatcher? = null,
) : ViewModel() {

    private val _state = MutableStateFlow(PlacesMapUiState(syncUnknown = syncing != null))
    val state: StateFlow<PlacesMapUiState> = _state.asStateFlow()

    private var inFlight = false

    /** One library read at a time, whoever asks. */
    private val reading = Mutex()

    /** [revision] as it stood when the last read that succeeded began; `null` before one has. */
    private var readAt: Long? = null

    /** How long the last read took: what [followRevision] spaces the next ones by. */
    private var lastReadMs = 0L

    /** The list's first visible row, held so a read landing after a scroll keeps the circle there. */
    private var firstVisible = 0

    /** Every photograph with a location, newest first, from the last read. */
    private var located: List<Photo> = emptyList()

    // ⚠⚠ AFTER every field above: on K/N `viewModelScope` is `Main.immediate`, so the first read can
    // run inside the constructor (`photos-ios.md` §8.16).
    init {
        load()
        followWhileShown()
    }

    /** Read again after a failure. ⚠ Single-flight: a second tap while reading is ignored. */
    fun retry() = load()

    /**
     * The user moved the map and it now shows [area]: the list narrows to the photographs inside it.
     *
     * ⚠⚠ The map calls this only after a user's move. It changes the list and the circle, never the
     * points or the opening, so it cannot move the camera (PM-D5).
     */
    fun onVisibleArea(area: PlacesMapArea) {
        _state.update { latest -> if (latest.area == area) latest else latest.relisted(area) }
    }

    /**
     * *Show all* (PM-D7): the whole library in the list, and the map back at its opening camera,
     * on installed data, with any stream detached.
     */
    fun showAll() {
        _state.update { latest -> latest.relisted(null).copy(opening = latest.opening + 1) }
    }

    private fun PlacesMapUiState.relisted(area: PlacesMapArea?): PlacesMapUiState {
        val items = placesMapItems(placesInArea(located, area), dayStartOf)
        // ⚠ Same `points`, same `opening`: a new list is not a new map.
        return copy(area = area, items = items, current = currentPhotoAt(items, firstVisible))
    }

    /**
     * The list scrolled: [index] is its first visible row, in [PlacesMapUiState.items]' indexing.
     *
     * ⚠⚠ Moves the current photograph and nothing else. No read, no camera: PM-D5.
     */
    fun onFirstVisibleItem(index: Int) {
        firstVisible = index
        _state.update { latest ->
            val current = currentPhotoAt(latest.items, index)
            if (current == latest.current) latest else latest.copy(current = current)
        }
    }

    private fun load() {
        _state.update { it.copy(loading = true, failed = false) }
        if (inFlight) return
        inFlight = true
        viewModelScope.launch {
            try {
                reading.withLock { read() }
            } finally {
                inFlight = false
            }
        }
    }

    /**
     * Follows the library and the sync while the screen is shown: while something collects [state], and
     * [CollectionsViewModel.UNFOLLOW_AFTER_MS] beyond, so a turned phone is not a new start.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun followWhileShown() {
        if (revision == null && syncing == null) return
        viewModelScope.launch {
            _state.subscriptionCount.map { it > 0 }
                .distinctUntilChanged()
                .transformLatest { shown ->
                    if (!shown) delay(CollectionsViewModel.UNFOLLOW_AFTER_MS)
                    emit(shown)
                }
                .distinctUntilChanged()
                .collectLatest { shown ->
                    if (shown) coroutineScope {
                        revision?.let { launch { followRevision(it) } }
                        syncing?.let { launch { followSyncing(it) } }
                    }
                }
        }
    }

    /**
     * Reads the library again whenever it is newer than the last read. ⚠ At most one read per
     * [CollectionsViewModel.FOLLOW_SPACING_MIN_MS], fewer where a read is slow: a first sync changes the
     * library for minutes, and every read takes Control's time from it. What arrives in between is one
     * read, never none: the revision is compared, not counted.
     */
    private suspend fun followRevision(revision: StateFlow<Long>) {
        revision.collect {
            while (true) {
                val read = reading.withLock { if (readAt == revision.value) null else read() } ?: break
                delay(
                    if (!read) CollectionsViewModel.FOLLOW_SPACING_MAX_MS
                    else (lastReadMs * CollectionsViewModel.FOLLOW_SPACING_WALKS)
                        .coerceIn(CollectionsViewModel.FOLLOW_SPACING_MIN_MS, CollectionsViewModel.FOLLOW_SPACING_MAX_MS),
                )
            }
        }
    }

    /**
     * ⚠⚠ "Nothing is syncing" is believed only once it has lasted [SYNC_OVER_MS] and, where the map has
     * nothing, only after a read that succeeded: the smoothed signal starts at "no" whatever is going on,
     * and an empty map must be known empty before it says so.
     */
    private suspend fun followSyncing(syncing: Flow<Boolean>) {
        syncing.distinctUntilChanged()
            .catch { println("PlacesMapViewModel -> the sync signal ended: $it"); emit(false) }
            .collectLatest { now ->
                if (!now) {
                    delay(SYNC_OVER_MS)
                    while (_state.value.libraryCount == 0 && !reading.withLock { read() }) {
                        delay(CollectionsViewModel.FOLLOW_SPACING_MAX_MS)
                    }
                }
                _state.update { it.copy(syncing = now, syncUnknown = false) }
            }
    }

    /**
     * One read of the library into the state; `false` when it failed. ⚠ Call under [reading]. A failure
     * is shown only where there is nothing better: a map already drawn keeps its photographs.
     */
    private suspend fun read(): Boolean {
        // ⚠ Noted before the read: a change during it is owed another.
        val at = revision?.value
        val started = TimeSource.Monotonic.markNow()
        // ⚠ Detached, over a local: an abandoned read must not hold this view model.
        val repo = repository
        // ⚠ Wrapped: `null` from the read (a page failed, and a partial library is not the
        // library, §36) and `null` from the bound (it timed out) are both failures, said once.
        val library = boundedCall(timeoutMs) { LibraryRead(repo.allMediaRead()) }?.photos
        lastReadMs = started.elapsedNow().inWholeMilliseconds
        if (library == null) {
            println("PlacesMapViewModel -> library read failed or timed out (${timeoutMs}ms bound)")
            _state.update { if (it.loading) it.copy(loading = false, failed = true) else it }
            return false
        }
        val known = located
        // ⚠ The same photographs keep the same points: a new instance is a map drawn again.
        val photos = onWork { placesMapPhotos(library).takeIf { it != known } }
        readAt = at
        if (photos == null) {
            _state.update { if (it.loading || it.failed) it.copy(loading = false, failed = false) else it }
            return true
        }
        val points = onWork { placesMapPoints(photos) }
        val area = _state.value.area
        val listed = onWork { placesMapItems(placesInArea(photos, area), dayStartOf) }
        located = photos
        _state.update { latest ->
            // ⚠ A read keeps the area the user is looking at, moved while it ran or not.
            val items = if (latest.area == area) listed else placesMapItems(placesInArea(photos, latest.area), dayStartOf)
            latest.copy(
                loading = false,
                failed = false,
                items = items,
                points = points,
                mapPhotos = photos,
                libraryCount = photos.size,
                current = currentPhotoAt(items, firstVisible),
            )
        }
        return true
    }

    private suspend fun <T> onWork(block: () -> T): T =
        if (workDispatcher == null) block() else withContext(workDispatcher) { block() }

    private class LibraryRead(val photos: List<Photo>?)

    internal companion object {
        /** Longer than the smoothed sync signal takes to say "yes" (`SyncActivityTiming.showAfterMs`). */
        const val SYNC_OVER_MS = 1_500L
    }
}
