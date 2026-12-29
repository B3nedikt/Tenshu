package app.tenshu.ui.map

import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Dp
import app.tenshu.basemap.BasemapBounds
import app.tenshu.basemap.HeatPoint
import app.tenshu.ui.theme.spacing
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/*
 * One opening of the photo places map, whatever draws it (`photos-places-map.md` §6.3, §6.4): the
 * opening archive from installed data, the user's moves reported once they settle, and a stream
 * attached after such a move where the opening archive has nothing. The desktop (PM-3) and Android
 * (PM-4) renderers both sit behind [PhotoLiveMap], so the §5 rules are one implementation, tested once.
 */

/** The photo map's one marker: what [PhotoMarkerLayer] draws, updated without touching the scene. */
class PhotoMarker {
    var current: BasemapCoord? by mutableStateOf(null)
    var thumbnail: ImageBitmap? by mutableStateOf(null)
}

/**
 * What a renderer tells the photo map's scene (`photos-places-map.md` PM-3).
 *
 * ⚠⚠ A renderer calls [onUserCamera] only for a camera a [PhotoMapGestureLatch] let through: after the
 * user has dragged, scrolled, pinched or tapped the edge marker, once the move settles. Never for the
 * opening camera, never for a camera the engine settled on by itself. It is the gate on the list
 * following the map and on the stream (§5), so a renderer that cannot tell a user's move apart must
 * never call it.
 */
class PhotoMapEvents {
    /** The user's first input on this map, before their move settles ([PhotoMapGestureLatch.onFirstInput]). */
    var onUserTouch: () -> Unit = {}
    var onUserCamera: (camera: PhotoMapCamera, widthDp: Double, heightDp: Double) -> Unit = { _, _, _ -> }
}

/**
 * What a renderer draws for the photo map: [heat] in the style, [marker] as an overlay, [events] to
 * report the user's moves through.
 *
 * ⚠⚠ Compared by identity, and made once per opening and heat: the current photo lives in [marker]'s
 * snapshot state, so moving the circle never yields a new scene, and so never a new style, tile lookup
 * or camera (PM-D5). A new tile URL for the same scene is a style swap on the mounted map, never a new
 * map: that is what keeps the user's camera when a stream attaches.
 */
class PhotoMapScene(
    val heat: List<HeatPoint>,
    val initialCamera: BasemapCoord?,
    val marker: PhotoMarker,
    val events: PhotoMapEvents,
)

/** Which archive the photo map draws: the seam [PhotoLiveMap] is tested through. */
internal interface PhotoMapTiles {
    /** The opening archive's tile URL: an installed region, else the demo, else null. ⚠⚠ Never a stream. */
    suspend fun opening(target: BasemapBounds?): String?

    /**
     * Whether the archive behind [tilesUrl] has map data at [point]. Unknown counts as yes.
     * ⚠⚠ A stream [stream] answered covers what its header says, never everywhere: the gate asks again
     * only where the drawn archive has nothing, so a stream that "covered" everywhere was never replaced.
     */
    fun covers(tilesUrl: String, point: BasemapCoord): Boolean

    /**
     * [source]'s tile URL when it has map data at [point], else null. Reads the stream's header, and keeps
     * the bounds it declares for [covers]. ⚠ Throws when the header cannot be read: [PhotoStreamGate]
     * counts a read that failed apart from a place the stream does not cover.
     */
    suspend fun stream(source: RegionStreamSource, point: BasemapCoord): String?
}

/** What draws the scene: MapLibre on each platform, a recorder in tests. */
internal typealias PhotoMapRender = @Composable (
    scene: PhotoMapScene,
    tilesUrl: String,
    onFailed: () -> Unit,
    modifier: Modifier,
    content: @Composable BoxScope.() -> Unit,
) -> Unit

/**
 * Attaches a stream to one opening of the photo map, only when asked, and replaces it only with another
 * archive (`photos-places-map.md` §6.7, §6.8).
 *
 * ⚠⚠ Asked only from [PhotoMapEvents.onUserCamera], which a renderer calls only after a user gesture,
 * and for an opening with nothing installed once the user turned the map online (OB-D8). The caller asks
 * only where the archive the map draws has nothing at the view's centre ([PhotoMapTiles.covers]).
 *
 * A map draws one archive at a time (`photos-places-map.md` §2), so each attach is a style swap on the
 * mounted map. A move off the attached stream asks again, so the whole-world region replaces a regional
 * stream in the same opening; once the world draws, [PhotoMapTiles.covers] holds everywhere and nothing
 * more is asked.
 *
 * What bounds it, per opening:
 *  - **Streams read from the tile host:** at most [MAX_STREAMS_PER_OPENING] different ones attach, so with
 *    no whole-world region regional streams cannot follow the user across a continent. ⚠⚠ Only those count.
 *    A region downloaded to this device ([RegionStreamSource.onDevice]) is read from disk, and a stream
 *    attached earlier in the opening is one the bound already paid for (it is attached again without a
 *    second header read): neither is counted, and the bound itself refuses neither. ⚠ A stream refused
 *    past the bound counts as a place with no region (below), so [MAX_FAILED_ATTEMPTS] such refusals in a
 *    row end the opening's attaching for every stream, these two kinds included.
 *  - **Attempts that attach nothing:** at most [MAX_FAILED_ATTEMPTS] places with no region to attach, and,
 *    counted apart, as many reads that failed (Control or the catalog not answering, a header that could
 *    not be read). A user panning over open sea does not repeat the catalog read on every move, and a
 *    network failure does not spend what open sea is allowed. ⚠ An attach clears both counts.
 *
 * ⚠⚠ One attempt at a time, and the user may move while it runs ([userAt]). When it is done the gate
 * looks at where the user is then: back where the archive drawn has map data, the stream it found is
 * dropped unattached (it would draw nothing there); off the stream it found, it asks again there.
 */
internal class PhotoStreamGate(
    private val provider: () -> PhotoMapStreamProvider?,
    private val tiles: PhotoMapTiles,
) {
    private var busy = false
    private var latest: BasemapCoord? = null
    private var placesWithNoRegion = 0
    private var failedReads = 0
    private var hostStreams = 0
    private var attachedUrl: String? = null

    /** Every stream attached in this opening, by region and size: its tile URL. */
    private val attachedBefore = mutableMapOf<String, String>()

    private val spent: Boolean
        get() = placesWithNoRegion >= MAX_FAILED_ATTEMPTS || failedReads >= MAX_FAILED_ATTEMPTS

    /** Where the user settled the map, whatever draws there: what an attempt in flight looks at when it is done. */
    fun userAt(center: BasemapCoord) {
        latest = center
    }

    /**
     * The tile URL of the stream to draw now, asked for [center] while the map draws [drawn] (null: nothing).
     * Null: nothing (new) to attach, an attempt in flight (it answers for [center] when it is done), or
     * this opening's failed attempts spent.
     */
    suspend fun attach(center: BasemapCoord, drawn: String? = null): String? {
        latest = center
        if (busy || spent) return null
        val source = provider() ?: return null
        busy = true
        try {
            var at = center
            var shown = drawn
            var swapped: String? = null
            while (true) {
                val found = find(source, at)
                val now = latest ?: at
                val userMoved = now != at
                val shownDrawsThere = userMoved && shown?.let { tiles.covers(it, now) } == true
                if (found == null) {
                    if (!userMoved || shownDrawsThere || spent) return swapped
                } else {
                    if (shownDrawsThere) return swapped
                    commit(found)
                    swapped = found.url
                    shown = found.url
                    if (!userMoved || tiles.covers(found.url, now)) return swapped
                }
                at = now
            }
        } finally {
            busy = false
        }
    }

    private class Found(val url: String, val key: String, val readsTileHost: Boolean)

    /** A stream with map data at [at] that is not the one attached, or null, counted as what kind of nothing it was. */
    private suspend fun find(source: PhotoMapStreamProvider, at: BasemapCoord): Found? {
        val stream = try {
            source.streamFor(at)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failedReads++
            return null
        }
        if (stream == null) {
            placesWithNoRegion++
            return null
        }
        val key = "${stream.id}/${stream.totalSize}"
        val before = attachedBefore[key]
        if (before != null && before != attachedUrl && tiles.covers(before, at)) return Found(before, key, readsTileHost = false)
        val newFromTileHost = before == null && !stream.onDevice
        if (newFromTileHost && hostStreams >= MAX_STREAMS_PER_OPENING) {
            placesWithNoRegion++
            return null
        }
        val url = try {
            tiles.stream(stream, at)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failedReads++
            return null
        }
        if (url == null || url == attachedUrl) {
            placesWithNoRegion++
            return null
        }
        return Found(url, key, newFromTileHost)
    }

    private fun commit(found: Found) {
        if (found.readsTileHost) hostStreams++
        attachedBefore[found.key] = found.url
        attachedUrl = found.url
        placesWithNoRegion = 0
        failedReads = 0
    }

    companion object {
        /** Of each kind: places with no region to attach, and reads that failed. */
        const val MAX_FAILED_ATTEMPTS = 3

        /** A regional stream, a second, then the world: more than one opening ever needs with `global` published. */
        const val MAX_STREAMS_PER_OPENING = 3
    }
}

/**
 * The live photo map, given an engine: the opening on installed data, the visible area reported after
 * the user moves the map, and a stream attached after that move where the opening archive has nothing.
 * With [openOnline], an opening with nothing installed streams the library's view instead (OB-D8).
 *
 * ⚠⚠ Keyed on [opening] and the extent: *Show all*, or a library whose extent changed under a map the
 * user has not touched, starts again from the opening camera with no stream. The stream switch itself keeps the map mounted (the same
 * [PhotoMapScene] is handed to [render] with a new URL), so the engine keeps the user's camera and only
 * its style changes: the stream's first tiles are the ones the user moved to, never the opening camera's.
 */
@Composable
internal fun PhotoLiveMap(
    points: List<BasemapCoord>,
    current: BasemapCoord?,
    currentThumbnail: ImageBitmap?,
    modifier: Modifier,
    height: Dp?,
    initialCamera: BasemapCoord?,
    opening: Int,
    onVisibleArea: (PhotoMapArea) -> Unit,
    streamAfterGesture: PhotoMapStreamProvider?,
    onStreaming: (Boolean) -> Unit = {},
    openOnline: Boolean = false,
    openOnlineAt: BasemapCoord? = null,
    onUserTouch: () -> Unit = {},
    tiles: PhotoMapTiles,
    render: PhotoMapRender,
    content: @Composable BoxScope.() -> Unit,
) {
    val heat = rememberHeat(points)
    val extent = remember(heat, initialCamera) { photoMapTarget(heat, initialCamera) }
    // ⚠⚠ Held from the user's first touch until the next [opening]: photos that arrive then redraw the heat
    // map under the user's camera, wherever they were taken, and never take that camera away (PM-D5).
    // ⚠ Both saved: coming back from another screen restores the user's camera, which this must not undo.
    var moved by rememberSaveable(opening) { mutableStateOf(false) }
    var openedOn by rememberSaveable(opening, stateSaver = BoundsSaver) { mutableStateOf(extent) }
    val target = if (moved) openedOn else extent
    SideEffect { if (!moved) openedOn = extent }
    val marker = remember { PhotoMarker() }
    // The marker's state, not the scene: the scene stays the same, so nothing but the overlay recomposes.
    SideEffect {
        marker.current = current
        marker.thumbnail = currentThumbnail
    }
    val reportArea by rememberUpdatedState(onVisibleArea)
    val provider by rememberUpdatedState(streamAfterGesture)
    val reportStreaming by rememberUpdatedState(onStreaming)
    val reportTouch by rememberUpdatedState(onUserTouch)

    // ⚠ The extent, not the heat: new points in the same area restyle the map but must not reopen it.
    // ⚠ The online switch too: turning it on over a blank map reopens it, streamed.
    key(opening, target, tiles, openOnline, openOnlineAt) {
        var resolved by remember { mutableStateOf(false) }
        var tilesUrl by remember { mutableStateOf<String?>(null) }
        var failed by remember { mutableStateOf(false) }
        val gate = remember { PhotoStreamGate({ provider }, tiles) }
        LaunchedEffect(Unit) {
            // A new opening draws installed data, whatever the last one streamed.
            reportStreaming(false)
            // ⚠ A failed stage (a full disk, a copy that would not rename) is "Map not available", never a crash.
            var stageFailed = false
            val installed = withContext(Dispatchers.IO) {
                try {
                    tiles.opening(target)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    stageFailed = true
                    null
                }
            }
            // ⚠⚠ The opening view streams only where the user turned the map online (OB-D8, the consented
            // library-extent case of T-MR-03), and only where nothing is installed for it: an installed
            // region that failed to stage is "Map not available", never a reason to fetch. Off, this is
            // §5's rule unchanged: the opening is never streamed.
            // ⚠ [openOnlineAt] where the caller knows a covered point: the extent's centre of a library
            // spread over far areas may be over no region at all (photos-feature-onboarding.md §18.2).
            val centre = openOnlineAt
                ?: target?.let { BasemapCoord((it.minLatitude + it.maxLatitude) / 2, (it.minLongitude + it.maxLongitude) / 2) }
            // ⚠⚠ "Nothing installed" means nothing that draws [centre], not a null opening: with no region
            // downloaded Android opens the bundled demo extract (a few towns), which drew a blank map over
            // a library it does not cover and kept it from streaming (found on a phone, 2026-12-19).
            // ⚠ With no [openOnlineAt] the point is only the extent's centre, which may lie outside the very
            // region the photos are in: an installed opening then draws, as before, and is never streamed past.
            val drawsCentre = installed != null && (openOnlineAt == null || tiles.covers(installed, openOnlineAt))
            val streamed = if (!drawsCentre && !stageFailed && openOnline && centre != null) gate.attach(centre) else null
            tilesUrl = streamed ?: installed
            if (streamed != null) reportStreaming(true)
            resolved = true
        }
        val events = remember { PhotoMapEvents() }
        val scope = rememberCoroutineScope()
        SideEffect {
            events.onUserTouch = {
                moved = true
                reportTouch()
            }
            events.onUserCamera = { camera, widthDp, heightDp ->
                reportArea(photoMapVisibleArea(camera, widthDp, heightDp))
                val center = BasemapCoord(camera.centerLatitude, camera.centerLongitude, camera.zoom)
                // ⚠ Every settled move, covered or not: an attempt in flight answers for where the user is by then.
                gate.userAt(center)
                val now = tilesUrl
                // ⚠⚠ The archive drawn now, a stream included: a move off a regional stream asks again, so the
                // whole-world region replaces it in this opening (§6.7). The gate bounds how often.
                if (now != null && !tiles.covers(now, center)) {
                    scope.launch {
                        gate.attach(center, drawn = now)?.let {
                            tilesUrl = it
                            reportStreaming(true)
                        }
                    }
                }
            }
        }

        val url = tilesUrl
        val scene = remember(heat, initialCamera) { PhotoMapScene(heat, initialCamera, marker, events) }
        if (!resolved || url == null || failed) {
            NoBasemapSurface(
                modifier = modifier,
                height = height,
                data = if (resolved) BasemapData.NotAvailable else BasemapData.Pending,
                loading = !resolved,
                content = content,
            )
        } else {
            render(
                scene,
                url,
                {
                    failed = true
                    // ⚠ "Map not available" is not streamed tiles: words over it may speak again.
                    reportStreaming(false)
                },
                modifier.basemapSurfaceSize(height).clip(RoundedCornerShape(MaterialTheme.spacing.m)),
            ) { OsmDataContent(content) }
        }
    }
}

private val BoundsSaver = listSaver<BasemapBounds?, Double>(
    save = { b -> if (b == null) emptyList() else listOf(b.minLatitude, b.minLongitude, b.maxLatitude, b.maxLongitude) },
    restore = { if (it.isEmpty()) null else BasemapBounds(it[0], it[1], it[2], it[3]) },
)

/** How long the photo map's camera must rest before a user's move is reported. */
const val PHOTO_MAP_SETTLE_MS = 300L

/**
 * Marks [latch] when the user moves the map with a pointer: a drag (a move while pressed, which a
 * pinch's fingers are too), a scroll, or a second press soon after the first (the engine's double-tap
 * or double-click zoom). ⚠ A single tap or click is not a move. The initial pass, so it sees what the
 * map's own gesture handling then consumes. ⚠ A renderer seam (each platform's renderer applies it to
 * the box around its map), not an app API.
 *
 * ⚠⚠ Marking is not reporting: [PhotoMapGestureLatch] still refuses a camera equal to the one before
 * the input, so a tap's jitter cannot report, or stream, the opening view.
 */
fun Modifier.trackPhotoMapUserMoves(latch: PhotoMapGestureLatch): Modifier = pointerInput(latch) {
    awaitPointerEventScope {
        var pressed = false
        var lastPress = Long.MIN_VALUE
        // Where each pointer went down. ⚠⚠ A move counts only past the touch slop: a finger's tap on a
        // phone almost always carries a few pixels of movement, which is not a move of the map.
        val downAt = mutableMapOf<PointerId, Offset>()
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            when (event.type) {
                PointerEventType.Press -> {
                    val at = event.changes.firstOrNull()?.uptimeMillis ?: 0L
                    if (lastPress != Long.MIN_VALUE && at - lastPress <= viewConfiguration.doubleTapTimeoutMillis) {
                        latch.onUserInput()
                    }
                    lastPress = at
                    pressed = true
                    event.changes.filter { it.pressed }.forEach { downAt.getOrPut(it.id) { it.position } }
                }
                // A pinch lifts one finger first: still pressed while any pointer is down.
                PointerEventType.Release -> {
                    event.changes.filter { !it.pressed }.forEach { downAt.remove(it.id) }
                    pressed = event.changes.any { it.pressed }
                }
                PointerEventType.Move -> if (pressed) {
                    val slop = viewConfiguration.touchSlop
                    val travelled = event.changes.any { change ->
                        val from = downAt[change.id]
                        from != null && (change.position - from).getDistance() > slop
                    }
                    if (travelled) latch.onUserInput()
                }
                PointerEventType.Scroll -> latch.onUserInput()
            }
        }
    }
}

/**
 * Reports each camera the user settles the map on, and nothing else: every camera change goes to
 * [latch] as seen, and once it has rested [PHOTO_MAP_SETTLE_MS] the latch decides whether it was the
 * user's. ⚠ A renderer seam, like [trackPhotoMapUserMoves].
 *
 * [camera] is read in a snapshot flow, so a renderer whose camera position is snapshot state (MapLibre
 * Compose's is) reports as the map moves. ⚠⚠ Read only: nothing here writes a camera.
 */
@Composable
fun ReportPhotoMapUserMoves(
    latch: PhotoMapGestureLatch,
    camera: () -> PhotoMapCamera,
    widthDp: Double,
    heightDp: Double,
    onUserCamera: (camera: PhotoMapCamera, widthDp: Double, heightDp: Double) -> Unit,
) {
    val read by rememberUpdatedState(camera)
    val width by rememberUpdatedState(widthDp)
    val height by rememberUpdatedState(heightDp)
    val report by rememberUpdatedState(onUserCamera)
    LaunchedEffect(latch) {
        snapshotFlow { read() }.collectLatest { c ->
            latch.onCameraSeen(c)
            delay(PHOTO_MAP_SETTLE_MS)
            val moved = latch.onCamera(c)
            if (moved != null) report(moved, width, height)
        }
    }
}
