package app.tenshu.photos.ui.screens.viewer

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.tenshu.photos.data.AlbumSummary
import app.tenshu.photos.data.ExifReadResult
import app.tenshu.photos.ui.screens.feed.MotionTrace
import app.tenshu.photos.data.PhotosRepository
import app.tenshu.photos.export.SaveToDevice
import app.tenshu.photos.model.Photo
import app.tenshu.photos.model.PhotoDetails
import app.tenshu.photos.model.PhotoPlace
import app.tenshu.photos.model.nearestPlace
import app.tenshu.photos.model.UserCaption
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import org.tenshu.sync.StreamingContentHandle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.tenshu.core.common.util.runCatchingCancellable

/**
 * What the viewer knows that is not a picture (`photos-app.md` S3, `photos-viewer-about-screen.md`).
 *
 * ⚠⚠ **No bytes.** The viewer is a pager (`photos-app.md` §21) over the same list the grid showed,
 * and each page loads and holds its own hero — the `PhotoTile` rule, for the same reason: a view
 * model holding the bitmaps would keep every photograph the user has swiped past alive for as long
 * as the viewer is open, and a swipe through a day of photographs is hundreds of megabytes. The
 * pager composes a bounded window and drops the rest; a view model has no such window.
 *
 * [photo] is the one **currently on screen**, which after a swipe is not the one the user tapped.
 */
data class PhotoViewerUiState(
    val photo: Photo,
    /**
     * What the file says about itself. ⚠ `null` until the sheet's read lands, and it may stay
     * `null` — a row written before the metadata fields existed carries none, and the bytes the
     * values would be read from are not held by the proxy.
     */
    val details: PhotoDetails? = null,
    /**
     * How the photograph was taken, parsed on this device.
     *
     * ⚠ `null` means *not read yet*; [ExifReadResult.NotOnDevice] means read and answered. The
     * panel renders those differently — the first is a wait, the second is a fact — which is why
     * this is not simply a nullable [org.tenshu.core.file.MediaMetadata].
     */
    val exif: ExifReadResult? = null,
    /**
     * The caption another device published for this photo, read only once [exif] said the original
     * is not here (`photos-embedded-captions.md` CAP-D3 step 1). `null` while unread, and for none.
     */
    val syncedCaption: String? = null,
    /**
     * The caption the user wrote (CAP-5a), read with the sheet. `null` while unread. ⚠ It wins over
     * the file's wherever it exists (CAP-D6), and [UserCaption.Unreadable] offers no editing.
     */
    val userCaption: UserCaption? = null,
    /**
     * The albums this photograph is in. ⚠ `null` while unread, empty once read and it is in
     * none — the section is omitted for both, but only the second is a fact.
     */
    val albums: List<AlbumSummary>? = null,
    /**
     * Whether the About sheet is open.
     *
     * ⚠⚠ While it is, the pager is **locked**. A sheet describing one photograph above a pager
     * showing another is §21.4's stale-metadata bug wearing a bigger hat, and every field on this
     * state would be describing the wrong picture at once.
     */
    val infoOpen: Boolean = false,
    /**
     * Whether the photo on screen is favourited — `null` while the read is in flight.
     *
     * ⚠⚠ Paired with [canFavourite], never conflated with it: a file predating content addressing
     * has no `contentId`, the flag ops refuse it, and the star must be **disabled** rather than
     * drawn hollow and failing on tap. That is the rule the feed's long-press already follows.
     */
    val favourite: Boolean? = null,
    /** Whether the flag can be written at all — false for a photo with no `contentId`. */
    val canFavourite: Boolean = false,
    /**
     * Where this photograph was taken, when a **named** `Place` claims its coordinate (D2).
     *
     * ⚠ `null` for most photographs, and that is not a failure — see `nearestPlace`. The subtitle
     * omits the line rather than inventing one.
     */
    val place: PhotoPlace? = null,
    /**
     * Whether the chrome is showing (§3.1b).
     *
     * ⚠⚠ **One flag for our chrome *and* the OS bars.** Restoring one without the other makes
     * `WindowInsets.safeDrawing` describe bars that are not there, and the back arrow drifts into
     * the space they vacated (`photos-app.md` §21.6b).
     */
    val chromeVisible: Boolean = true,
    /**
     * A write the viewer started — the star, Add to Album, Trash — is still running.
     *
     * ⚠⚠ The shells disable the star and the menu on it, and the view model drops a second write
     * while it is `true`. Two writes racing each other end in whichever finishes LAST, which need not
     * be the user's latest choice: two quick star taps could leave the store `true` under a hollow
     * star. And a dropped write never calls back, so a choice made in that window
     * would vanish without a word if the chrome still offered it.
     *
     * ⚠ On the state rather than beside it, so both shells read it from the one place they already
     * observe.
     */
    val writing: Boolean = false,
    /**
     * A copy into the device's library is in flight ([PhotoViewerViewModel.saveToDevice]). ⚠ Apart
     * from [writing], which it also raises: a save fetches the whole file, so it can run for as
     * long as a download does and the shells draw progress for it.
     */
    val saving: Boolean = false,
    /** *Show captions* (CAP-D5): this device's switch, off until read. */
    val captionsShown: Boolean = false,
    /**
     * The caption drawn over the photo on screen while [captionsShown]. ⚠ `null` while it reads, for a
     * photo with none, and with the switch off; never another page's, since it is cleared with the page.
     */
    val pageCaption: String? = null,
    /** Whether this device can play a video at all ([ViewerVideoSupport.canPlay]). No play button where it cannot. */
    val canPlayVideo: Boolean = false,
    /** The video being played or prepared; `null` until Play is pressed, and again once the page changes. */
    val video: ViewerVideo? = null,
) {
    /**
     * Whether a video is using the foot of the page, where the viewer's bottom bar sits. ⚠ Not for
     * a failed one: that page still needs its Bin and its Share.
     */
    val videoCoversBar: Boolean get() = video != null && video.phase != ViewerVideoPhase.FAILED

    val path: String get() = photo.path
}

/**
 * Follows the pager: which photograph is on screen, and everything about it that is not pixels.
 *
 * ⚠ One instance per viewer session, **not** one per photo. The hero bytes moved into the pages
 * (see [PhotoViewerUiState]), so what is left is a cursor and a few small reads — and a view model
 * per page would mean one retained in the store for every photograph swiped past.
 */
class PhotoViewerViewModel(
    private val repository: PhotosRepository,
    /** The photo the user tapped. A seed only — the pager reports the real one on its first frame. */
    photo: Photo,
    private val videoSupport: ViewerVideoSupport = ViewerVideoSupport(),
    /** *Save to device* (`photos-app.md` §45). `null` where the shell has no library to save into. */
    private val saveToDevice: SaveToDevice? = null,
) : ViewModel() {

    private val _state = MutableStateFlow(PhotoViewerUiState(photo = photo, canPlayVideo = videoSupport.canPlay))
    val state: StateFlow<PhotoViewerUiState> = _state.asStateFlow()

    /**
     * Every named place in the realm, read **once per viewer session**.
     *
     * ⚠⚠ Once, not per page. `groupPhotosByPlace` makes the same argument for the Places section
     * and it holds harder here: a read per swipe would put an IPC round trip on the app's most
     * repeated gesture to answer something that is pure arithmetic once the list is in hand.
     */
    private var places: List<PhotoPlace> = emptyList()

    /**
     * The in-flight per-photo read.
     *
     * ⚠⚠ Cancelled on the next swipe. During a fast flick a dozen reads start and eleven of their
     * answers are about photographs no longer on screen — one landing late would light the star for
     * the wrong picture, which is §21.4's stale-metadata bug in a second field.
     */
    private var perPhotoJob: Job? = null

    /**
     * Each page's caption once read, for this viewer session: `null` values are answers too ("none").
     * ⚠ So swiping back to a photo reads nothing again.
     */
    private val captions = mutableMapOf<String, String?>()

    /** ⚠ Cancelled on the next swipe, like [perPhotoJob]: a fling must not read every page it passes. */
    private var captionJob: Job? = null

    /** Opens the stream and, where the player needs a file, copies it. Cancelled by [stopVideo]. */
    private var videoJob: Job? = null

    /** The open stream a streaming player reads from. Closed by [stopVideo]. */
    private var videoStream: StreamingContentHandle? = null

    /** The private file a player plays from. Atomic: written on the copy's context, taken by [stopVideo]. */
    private val videoFile = MutableStateFlow<String?>(null)

    /** Outlives `viewModelScope`, to close a stream after the view model is cleared. */
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * The stored switch's read. ⚠⚠ Cancelled by [toggleCaptions]: it can take seconds (it waits for
     * this device's identity), and landing after the user chose would overrule them.
     */
    private var captionSwitchRead: Job? = null

    init {
        loadPerPhoto(photo)
        captionSwitchRead = viewModelScope.launch {
            if (!repository.showsCaptionsInViewer()) return@launch
            _state.value = _state.value.copy(captionsShown = true)
            loadPageCaption()
        }
        viewModelScope.launch {
            places = repository.places()
            // ⚠ The pager may have moved while this was in flight — resolve against what is current,
            // never against the seed.
            _state.value = _state.value.copy(place = placeOf(_state.value.photo))
        }
    }

    /**
     * The pager moved to another photograph.
     *
     * ⚠⚠ Clears [PhotoViewerUiState.details] and [PhotoViewerUiState.favourite] in the same
     * emission as it moves the photo. The sheet takes the name from one field and the camera from
     * another, so a value that outlives its photograph by even one frame prints one picture's
     * dimensions under another's name — an assertion neither row makes.
     */
    fun onPhotoShown(photo: Photo) {
        val current = _state.value
        if (current.photo.path == photo.path) {
            // ⚠ The same photograph, re-mapped — an edit saved or reverted (ED-3) changes its
            // rendition and nothing the sheet shows, so no re-read.
            if (current.photo != photo) _state.value = current.copy(photo = photo)
            return
        }
        // ⚠ A video belongs to its page: leaving the page stops it and frees what it held.
        stopVideo()
        _state.value = current.copy(
            video = null,
            photo = photo,
            details = null,
            // ⚠⚠ Cleared with the same emission, for the same reason as `details`. This one is
            // worse if it lingers: the previous photograph's aperture under this one's name is a
            // claim about a picture that was never taken that way.
            exif = null,
            // ⚠ With [exif], for the same reason: another photograph's caption under this one.
            syncedCaption = null,
            userCaption = null,
            pageCaption = captions[photo.path].takeIf { current.captionsShown },
            albums = null,
            favourite = null,
            // ⚠ Arithmetic, not a read — [places] is already in hand, so this one field is allowed
            // to be correct immediately rather than arriving a frame later.
            place = placeOf(photo),
        )
        loadPerPhoto(photo)
        loadPageCaption()
        // ⚠ Re-read only for a sheet that is open. Swiping with it closed must stay as cheap as
        // swiping was before the sheet existed — and the EXIF read is the most expensive of all of
        // them, since it reads the file's bytes.
        if (current.infoOpen) {
            loadUserCaption(photo)
            loadDetails(photo.path)
            loadExif(photo.path)
            loadAlbums(photo)
        }
    }

    /**
     * Show or hide the info sheet, reading the file's metadata the first time it is opened.
     *
     * ⚠ Lazy on purpose. The sheet is opened on a minority of the photos anyone looks at, and the
     * read is a search of the realm for one row — paying it on every viewer open would make the
     * most-used screen in the app slower for a panel most people never see.
     */
    fun toggleInfo() = setInfoOpen(!_state.value.infoOpen)

    /**
     * Set the panel's state directly.
     *
     * ⚠⚠ **Idempotent on purpose, and that is why `toggleInfo` is not the only way in.** The
     * panel is a scroll position on the page rather than an overlay (§11), so the *user* can
     * open it by dragging, and the screen has to report that back. A toggle cannot express "it is
     * open now" — reporting an already-open panel would close it — so the two-way binding needs a
     * setter, and re-reporting the state it is already in has to do nothing at all.
     */
    fun setInfoOpen(open: Boolean) {
        if (_state.value.infoOpen == open) return
        val opening = open
        _state.value = _state.value.copy(infoOpen = opening)
        // ⚠ An open sheet forces the chrome back (§3.1b): a sheet dragged up over hidden chrome and
        // then dismissed would leave the user on a bare photograph with no way out.
        if (opening) _state.value = _state.value.copy(chromeVisible = true)
        if (!opening) return
        // ⚠ Each guarded on its own value, not on one shared "already loaded" flag: they are two
        // reads of very different cost and either can land, or fail, without the other.
        // ⚠ Every time the sheet opens, not once: a caption a peer wrote meanwhile must be the one the
        // editor opens over, or a save would replace it unseen. The last answer stays shown while it reads.
        loadUserCaption(_state.value.photo)
        if (_state.value.details == null) loadDetails(_state.value.path)
        if (_state.value.exif == null) loadExif(_state.value.path)
        // ⚠ The original elsewhere and no caption yet: the last fetch was dropped or came back empty.
        else if (_state.value.exif == ExifReadResult.NotOnDevice && _state.value.syncedCaption == null) {
            loadSyncedCaption(_state.value.path)
        }
        if (_state.value.albums == null) loadAlbums(_state.value.photo)
    }

    /**
     * *Show captions* / *Hide captions* (CAP-D5): flips it for this viewer at once, and stores it for
     * the next one on this device.
     */
    fun toggleCaptions() {
        captionSwitchRead?.cancel()
        val shown = !_state.value.captionsShown
        _state.value = _state.value.copy(captionsShown = shown, pageCaption = if (shown) captions[_state.value.path] else null)
        if (shown) loadPageCaption() else captionJob?.cancel()
        viewModelScope.launch { repository.setShowsCaptionsInViewer(shown) }
    }

    /**
     * Read the caption of the photo on screen, for [PhotoViewerUiState.pageCaption].
     *
     * ⚠⚠ Only once the pager has rested on it for [CAPTION_SETTLE_MS]: with the original here this
     * reads the file, and a fling past twenty photos must not read twenty files. ⚠ The page on screen
     * only, never ahead (CAP-D5), and each answer kept for the session ([captions]).
     *
     * The same order as the About sheet (CAP-D3): the file's own read where the original is here, the
     * published caption where it is not. ⚠ Nothing for a video: no reader gives one a caption.
     */
    private fun loadPageCaption() {
        captionJob?.cancel()
        val now = _state.value
        val path = now.path
        if (!now.captionsShown || now.photo.isVideo || path in captions) return
        val contentId = now.photo.contentId
        captionJob = viewModelScope.launch {
            delay(CAPTION_SETTLE_MS)
            // ⚠ The user's own first (CAP-D6): a row read, cheaper than the file, and it wins.
            val written = if (contentId.isEmpty()) null else repository.userCaption(contentId)
            val caption = if (written is UserCaption.Written) written.text else when (val exif = repository.photographicSettings(path)) {
                is ExifReadResult.Read -> exif.media.description?.trim()?.takeIf { it.isNotEmpty() }
                ExifReadResult.NotOnDevice -> repository.syncedCaption(path)
                // ⚠ Not kept: a failed read is not an answer, and the next visit may succeed.
                else -> return@launch
            }
            // ⚠ Not kept when the user's own could not be read: the file's then stands in for this visit
            // only, or it would hide the user's for the rest of the session (CAP-D6).
            if (written != UserCaption.Unreadable) captions[path] = caption
            val later = _state.value
            if (later.path == path && later.captionsShown) _state.value = later.copy(pageCaption = caption)
        }
    }

    /**
     * Play the video on screen (`photos-video-support.md` §18). Nothing is fetched before this: a
     * video is opened because the user asked, never because the pager passed it.
     *
     * ⚠ Where the player streams ([ViewerVideoSupport.streams]) the open stream is the source and
     * playback starts at once. Elsewhere the whole file is copied to a private file first, in
     * bounded reads, with [ViewerVideo.bytesRead] as its progress.
     */
    fun playVideo() {
        val now = _state.value
        val photo = now.photo
        if (!photo.isVideo || !now.canPlayVideo) return
        // A failed video may be tried again; one that is loading or playing is left alone.
        if (now.video != null && now.video.phase != ViewerVideoPhase.FAILED) return
        _state.value = now.copy(video = ViewerVideo(photo.path, ViewerVideoPhase.LOADING))
        videoJob = viewModelScope.launch {
            val ready = prepareVideo(photo)
            // ⚠ A stopped play writes nothing: [prepareVideo] ends in a close that cannot be
            // cancelled, so it can return normally after [stopVideo], and by then the same page may
            // already be loading a newer play.
            ensureActive()
            val later = _state.value
            if (later.video?.path == photo.path) {
                if (ready == null) MotionTrace.line { "viewer video not prepared: ${photo.path.substringAfterLast('/')}" }
                _state.value = later.copy(video = ready ?: ViewerVideo(photo.path, ViewerVideoPhase.FAILED))
            }
        }
    }

    /** Stop the video and free its stream and its private file. Idempotent. */
    fun stopVideo() {
        videoJob?.cancel()
        videoJob = null
        videoStream?.let { stream -> cleanupScope.launch { stream.close() } }
        videoStream = null
        videoFile.getAndUpdate { null }?.let { videoSupport.files?.delete(it) }
        val now = _state.value
        if (now.video != null) _state.value = now.copy(video = null)
    }

    override fun onCleared() = stopVideo()

    private suspend fun prepareVideo(photo: Photo): ViewerVideo? {
        // ⚠ Not cancellable while it opens: a cancellation landing as the reply arrives would lose the
        // only reference to a session Control is holding open, and nothing else ever closes it.
        val stream = withContext(NonCancellable) {
            runCatchingCancellable { repository.openOriginalStream(photo.path) }.getOrNull()
        } ?: return null
        if (!currentCoroutineContext().isActive) {
            withContext(NonCancellable) { stream.close() }
            currentCoroutineContext().ensureActive()
        }
        if (videoSupport.streams) {
            videoStream = stream
            return ViewerVideo(photo.path, ViewerVideoPhase.READY, stream = stream)
        }
        try {
            val local = copyToPrivateFile(photo, stream) ?: return null
            return ViewerVideo(photo.path, ViewerVideoPhase.READY, localPath = local)
        } finally {
            withContext(NonCancellable) { stream.close() }
        }
    }

    /** The whole of [stream] in a private file, or `null`. A failure or a cancellation leaves no file behind. */
    private suspend fun copyToPrivateFile(photo: Photo, stream: StreamingContentHandle): String? {
        val files = videoSupport.files ?: return null
        _state.update { it.withVideoProgress(photo.path, bytesRead = 0L, totalBytes = stream.totalSize) }
        return withContext(videoSupport.ioContext) {
            val file = files.create(photo.name) ?: return@withContext null
            var complete = false
            try {
                complete = stream.copyTo(file) { read ->
                    // ⚠ A stopped copy reports nothing more: the page may be loading a newer play.
                    if (isActive) _state.update { it.withVideoProgress(photo.path, bytesRead = read, totalBytes = stream.totalSize) }
                } && file.close()
                if (!complete) return@withContext null
                // ⚠ Recorded here, not by the caller: `withContext` throws on a cancelled job even after
                // this block finished, and a path known only to the caller would never be deleted.
                videoFile.value = file.path
                // ⚠ [stopVideo] cancels before it takes the path, so a stop that found none is seen here.
                if (!isActive) videoFile.getAndUpdate { null }?.let(files::delete)
                file.path
            } finally {
                if (!complete) {
                    file.close()
                    files.delete(file.path)
                }
            }
        }
    }

    /** A tap on the photograph. ⚠ Toggles our chrome and the OS bars together — never one alone. */
    fun toggleChrome() {
        _state.value = _state.value.copy(chromeVisible = !_state.value.chromeVisible)
    }

    /**
     * Favourite or un-favourite the photograph on screen.
     *
     * ⚠⚠ Optimistic, and it **reverts on refusal**. The op returns `false` for a row it will not
     * write, and a star that stayed filled over a flag that was never stored is the worst of the
     * three possible outcomes — the user believes a thing that is not true, and the Favourites album
     * will disagree with the viewer next time they look.
     */
    fun toggleFavourite() {
        val current = _state.value
        // ⚠⚠ Not while the flag is UNKNOWN (`null`, the read in flight): treating it as "not
        // favourited" would write `true` over a photograph that already is one — a tap meant to
        // remove it would do nothing — and the late read would then overwrite the optimistic value.
        // The shells disable the star until [PhotoViewerUiState.favourite] is known.
        // ⚠ Nor while another write runs ([PhotoViewerUiState.writing]): two star writes in flight end
        // in whichever finishes last, not in the latest tap.
        if (!current.canFavourite || current.favourite == null || current.writing) return
        val target = !(current.favourite ?: false)
        val photo = current.photo
        pendingFavourite = photo.path
        _state.value = current.copy(favourite = target, writing = true)
        viewModelScope.launch {
            val ok = try {
                repository.setFavourite(photo.contentId, target)
            } finally {
                pendingFavourite = null
                _state.value = _state.value.copy(writing = false)
            }
            val now = _state.value
            // ⚠ Only if the pager is on that photograph: a user who swiped on has moved, and writing
            // a star they can no longer see would corrupt the one they can.
            // ⚠⚠ On success TOO, not only on refusal: a swipe away and back while the
            // write runs clears the optimistic star and reads the flag again — a read that could
            // return the OLD value — so the write's own answer is the one that stands.
            if (now.photo.path == photo.path) {
                _state.value = now.copy(favourite = if (ok) target else !target)
            }
        }
    }


    /**
     * Move the photograph on screen to the trash. [onDone] reports whether it HAPPENED.
     *
     * ⚠⚠ The caller closes the viewer only on `true`. A viewer that closes on a failed trash tells
     * the user the photograph has gone (`TrashViewModel.trash`). Staying put is the honest answer
     * to a refusal.
     *
     * ⚠ The photograph is the one on screen WHEN ASKED — never the seed, never a later swipe's.
     * ⚠ Single-flight, the bulk actions' rule: a second tap while the first runs would
     * move the same file twice and report the second, failed move over the first one's success.
     */
    fun trash(onDone: (Boolean) -> Unit) {
        write(onDone) { repository.trash(it) }
    }

    /**
     * Add [photo] to [albumId]; [onDone] reports whether it happened.
     *
     * ⚠⚠ The photograph is PASSED, not read off the state, unlike [trash]: the album is picked in a
     * sheet, and the photograph on screen can change while it is open — a live refresh deleting it
     * retargets the viewer to a neighbour — so the caller captures the one whose menu opened the
     * sheet. Reading the state at pick time would silently file the neighbour.
     */
    fun addToAlbum(albumId: String, photo: Photo, onDone: (Boolean) -> Unit) {
        write(onDone, photo) { repository.addToAlbum(albumId, it) }
    }

    /**
     * *Revert to original* (ED-3): forget the edit of the photograph on screen. [onDone] gets the
     * photo as it now reads — no rendition — or `null` when nothing changed.
     *
     * ⚠ The shells ask first: the edit's recipe goes with the row, so a revert cannot be undone.
     */
    fun revertEdit(onDone: (Photo?) -> Unit) {
        val current = _state.value
        if (current.writing || !current.photo.isEdited) return
        _state.value = current.copy(writing = true)
        val photo = current.photo
        viewModelScope.launch {
            val reverted = try {
                runCatchingCancellable { repository.revertEdit(photo) }.getOrNull()
            } finally {
                _state.value = _state.value.copy(writing = false)
            }
            if (reverted != null && _state.value.photo.path == photo.path) {
                _state.value = _state.value.copy(photo = reverted)
            }
            onDone(reverted)
        }
    }

    /** Whether [saveToDevice] can do anything here. ⚠ The shells offer no menu entry without it. */
    val canSaveToDevice: Boolean get() = saveToDevice?.available == true

    /**
     * Copy the photograph on screen WHEN ASKED into the device's library; [onDone] reports whether
     * it got there. ⚠ Single-flight with the other writes: [PhotoViewerUiState.writing] is up
     * for as long as the file is being fetched, and [PhotoViewerUiState.saving] says why.
     */
    fun saveToDevice(onDone: (Boolean) -> Unit) {
        val save = saveToDevice?.takeIf { it.available } ?: return
        write(onDone) { photo ->
            _state.value = _state.value.copy(saving = true)
            try {
                save.save(photo)
            } finally {
                _state.value = _state.value.copy(saving = false)
            }
        }
    }

    private fun write(onDone: (Boolean) -> Unit, target: Photo? = null, one: suspend (Photo) -> Boolean) {
        if (_state.value.writing) return
        _state.value = _state.value.copy(writing = true)
        val photo = target ?: _state.value.photo
        viewModelScope.launch {
            val ok = try {
                one(photo)
            } finally {
                _state.value = _state.value.copy(writing = false)
            }
            onDone(ok)
        }
    }

    private fun placeOf(photo: Photo): PhotoPlace? =
        nearestPlace(photo.latE7, photo.lngE7, places)

    /**
     * The path whose favourite write is in flight, or `null`. ⚠ A read of that photograph's flag that
     * lands meanwhile is ignored — it may predate the write — and the write's answer is applied
     * instead ([toggleFavourite]).
     */
    private var pendingFavourite: String? = null

    private fun loadPerPhoto(photo: Photo) {
        perPhotoJob?.cancel()
        val canFavourite = photo.contentId.isNotEmpty()
        _state.value = _state.value.copy(canFavourite = canFavourite)
        if (!canFavourite) {
            // ⚠ Not "not favourited" — unfavouritable. The star renders disabled off [canFavourite],
            // and leaving this null keeps the two statements apart.
            return
        }
        perPhotoJob = viewModelScope.launch {
            val favourite = repository.isFavourite(photo.contentId)
            val now = _state.value
            if (now.photo.path == photo.path && pendingFavourite != photo.path) {
                _state.value = now.copy(favourite = favourite)
            }
        }
    }

    /**
     * ⚠⚠ The expensive one. It reads the file's own bytes, so it is fired **only** for an open
     * sheet — never on a viewer open, and never on a swipe past a closed panel. The repository
     * refuses before spending anything when the device does not hold the original.
     */
    private fun loadExif(path: String) {
        viewModelScope.launch {
            val result = repository.photographicSettings(path)
            val now = _state.value
            // ⚠ Only while the sheet is still open AND still on this photo — the same two guards
            // `loadDetails` uses, and for the same reason.
            if (now.infoOpen && now.path == path) _state.value = now.copy(exif = result) else return@launch
            if (result == ExifReadResult.NotOnDevice) loadSyncedCaption(path)
        }
    }

    /**
     * The caption another device published, for a photo whose original is not here (CAP-D3 step 1).
     *
     * ⚠ Only where the file's own read could not run: where the original is here, its read is the
     * answer, current and free. ⚠ Not for a video: no reader publishes a layer for one, so the fetch
     * could only come back empty. ⚠⚠ Its own read, re-asked when the sheet opens again without it
     * ([setInfoOpen]): one closed before the fetch landed, or a fetch that failed, must not leave the
     * photo captionless until the user swipes away and back.
     */
    private fun loadSyncedCaption(path: String) {
        if (_state.value.photo.isVideo) return
        viewModelScope.launch {
            val caption = repository.syncedCaption(path) ?: return@launch
            val later = _state.value
            if (later.infoOpen && later.path == path) _state.value = later.copy(syncedCaption = caption)
        }
    }

    /** The user's caption, for an open sheet; the same two guards as [loadAlbums]. */
    private fun loadUserCaption(photo: Photo) {
        viewModelScope.launch {
            val caption = repository.userCaption(photo.contentId)
            val now = _state.value
            if (now.infoOpen && now.path == photo.path) _state.value = now.copy(userCaption = caption)
        }
    }

    /**
     * Save [text] as the user's caption for [photo] (CAP-5a); blank removes it. ⚠ [photo] is the one the
     * editor was opened for, not whichever is on screen when Save is pressed: the pager can move under
     * a modal editor (a peer's delete, the feed shifting). ⚠ Never
     * into the file (CAP-D1). [onDone] says whether it landed, so the shell can say when it did not.
     */
    fun saveCaption(photo: Photo, text: String, onDone: (Boolean) -> Unit) {
        // ⚠ Said, not dropped: [write] ignores a second write while one runs, and a caption the user
        // typed must not vanish without a word.
        if (_state.value.writing) return onDone(false)
        write(onDone, target = photo) { photo ->
            val ok = repository.setUserCaption(photo.contentId, text)
            if (ok) {
                val trimmed = text.trim()
                val written = if (trimmed.isEmpty()) UserCaption.None else UserCaption.Written(trimmed)
                // ⚠ The overlay's answer for this page is stale now: drop it, and the next read asks again.
                captions.remove(photo.path)
                val now = _state.value
                if (now.path == photo.path) {
                    _state.value = now.copy(userCaption = written)
                    if (now.captionsShown) {
                        if (written is UserCaption.Written) {
                            captions[photo.path] = written.text
                            _state.value = _state.value.copy(pageCaption = written.text)
                        } else {
                            _state.value = _state.value.copy(pageCaption = null)
                            loadPageCaption()
                        }
                    }
                }
            }
            ok
        }
    }

    private fun loadAlbums(photo: Photo) {
        viewModelScope.launch {
            val albums = repository.albumsFor(photo.contentId)
            val now = _state.value
            if (now.infoOpen && now.path == photo.path) _state.value = now.copy(albums = albums)
        }
    }

    private fun loadDetails(path: String) {
        viewModelScope.launch {
            val details = repository.details(path)
            val now = _state.value
            // ⚠ Only while the sheet is still open AND still on this photo: a user who closed it,
            // or swiped past, has moved on, and re-rendering behind them is worse than dropping
            // the answer.
            if (now.infoOpen && now.path == path) _state.value = now.copy(details = details)
        }
    }
}

/** The copy's progress, only while [path]'s video is still loading: a late report never brings a stopped video back. */
private fun PhotoViewerUiState.withVideoProgress(path: String, bytesRead: Long, totalBytes: Long): PhotoViewerUiState {
    val loading = video?.takeIf { it.path == path && it.phase == ViewerVideoPhase.LOADING } ?: return this
    return copy(video = loading.copy(bytesRead = bytesRead, totalBytes = totalBytes))
}

/**
 * How long the pager must rest on a page before its caption is read (CAP-D5). ⚠ Long enough that a
 * fling reads nothing on the pages it passes, short enough that the caption arrives with the photo.
 */
internal const val CAPTION_SETTLE_MS = 300L
