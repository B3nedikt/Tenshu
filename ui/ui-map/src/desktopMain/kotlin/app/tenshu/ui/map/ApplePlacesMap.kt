package app.tenshu.ui.map

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.tooling.ComposeToolingApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import app.tenshu.macos.MacLiveMapView
import app.tenshu.macos.MacLiveMapView.PlacesEvent
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * The photos a places map pins, one each, in the caller's order: an index into these is how a click and
 * a thumbnail name a photo. ⚠ Compared by **identity**: a new instance is a new list (a re-read), which
 * re-pins every photo, and moves the camera only under a map the user has not moved.
 */
class ApplePlacesPoints(val latitudes: DoubleArray, val longitudes: DoubleArray, val times: LongArray) {
    init {
        require(latitudes.size == longitudes.size && latitudes.size == times.size) { "one coordinate and one time per photo" }
    }

    val size: Int get() = latitudes.size

    /** South, west, north, east: what the camera frames. Empty for no photos. */
    internal val extent: List<Double> by lazy {
        if (size == 0) emptyList() else listOf(latitudes.min(), longitudes.min(), latitudes.max(), longitudes.max())
    }
}

/** Whether this build can draw [ApplePlacesMap] at all: macOS with the bridge. Loads no native code. */
fun applePlacesMapAvailable(): Boolean = MacLiveMapView.isAvailable()

/**
 * Photos' places map drawn by **Apple Maps** on macOS (`photos-feature-onboarding.md` §21, AP-2): a live
 * `MKMapView` with each photo's thumbnail, grouped by MapKit, and [current] larger and never grouped
 * (AP-D4). A click on a photo is [onOpen]; a click on a group zooms to it.
 *
 * ⚠⚠ **Gated on [enabled], the places map's own *Apple Maps* switch** — never on the hero election
 * (`DesktopMapRendererControl`, `ios-apple-maps-option.md` D1/D9), which stays off by default in Maps,
 * Fit and Timeline. Creating the view is what sends the areas the user looks at to Apple (threat model
 * T-MR-05), so the controller re-reads [enabled] on every pass and destroys the view the moment it is off.
 *
 * ⚠⚠ **The camera moves on its own only for a new [opening]** (the screen opening, *Show all*), never
 * because [current] changed (PM-D5). New [points] with another extent frame the library again only until
 * the user moves the map: from then on a re-read keeps it where they put it.
 * [onVisibleArea] reports only the user's own moves (PM-D7); a fit is never one.
 *
 * Like the route map ([AppleLiveRouteMap]), the native view draws above all of Compose, so it hides
 * while a dialog or menu is open. A map that does not load is made again a few times ([AppleMapRetry]),
 * the surface saying "Loading map…" meanwhile; after the last try it says "Map not available".
 */
@OptIn(ComposeToolingApi::class)
@Composable
fun ApplePlacesMap(
    enabled: Boolean,
    points: ApplePlacesPoints,
    current: Int,
    opening: Int,
    onVisibleArea: (PhotoMapArea) -> Unit,
    onOpen: (Int) -> Unit,
    loadThumbnail: suspend (Int) -> ByteArray?,
    modifier: Modifier = Modifier,
) {
    val window = LocalBasemapWindow.current as? ComposeWindow
    val density = LocalDensity.current.density
    val dark = MaterialTheme.colorScheme.background.let { (0.299 * it.red + 0.587 * it.green + 0.114 * it.blue) < 0.5 }
    val controller = remember {
        ApplePlacesMapController(MacApplePlacesMapPort, onLoadFailure = { reportAppleMapLoadFailure("places", it) })
    }
    var frame by remember { mutableStateOf<AppleMapFrame?>(null) }
    var failed by remember { mutableStateOf(window == null) }
    var retrying by remember { mutableStateOf(false) }
    val covered by remember(window) {
        derivedStateOf { window != null && hasComposeLayerAbove(window.semanticsOwners.size) }
    }
    val area by rememberUpdatedState(onVisibleArea)
    val open by rememberUpdatedState(onOpen)
    val thumbnail by rememberUpdatedState(loadThumbnail)
    val scope = rememberCoroutineScope()
    val loads = remember { Semaphore(THUMBNAIL_LOADS) }

    fun inputs(host: ComposeWindow) = ApplePlacesInputs(
        enabled = enabled,
        windowHandle = host.windowHandle,
        points = points,
        current = current,
        opening = opening,
        frame = frame,
        covered = covered,
        dark = dark,
    )

    if (window != null) {
        val latest by rememberUpdatedState({ inputs(window) })
        SideEffect {
            controller.sync(latest())
            failed = controller.failed
            retrying = controller.retrying
        }
        // The window handle, a native failure and the map's own events all arrive outside composition.
        LaunchedEffect(controller) {
            while (true) {
                delay(EVENT_POLL_MS)
                controller.sync(latest())
                failed = controller.failed
                retrying = controller.retrying
                controller.drain { event ->
                    when (event) {
                        is PlacesEvent.Area -> area(PhotoMapArea(event.south, event.west, event.north, event.east))
                        is PlacesEvent.Open -> open(event.index)
                        is PlacesEvent.Thumbnail -> {
                            val asked = controller.points ?: return@drain
                            scope.launch {
                                val bytes = loads.withPermit { runCatching { thumbnail(event.index) }.getOrNull() }
                                // Empty tells the map the load failed, so the pin asks again when next shown.
                                controller.deliverThumbnail(asked, event.index, bytes ?: ByteArray(0))
                            }
                        }
                    }
                }
            }
        }
    }
    DisposableEffect(controller) {
        onDispose { controller.tearDown() }
    }

    Box(
        modifier.onGloballyPositioned { coordinates ->
            val origin = coordinates.positionInWindow()
            frame = AppleMapFrame(
                x = origin.x.toDouble() / density,
                y = origin.y.toDouble() / density,
                width = coordinates.size.width.toDouble() / density,
                height = coordinates.size.height.toDouble() / density,
            )
        },
    ) {
        NoBasemapSurface(
            modifier = Modifier,
            height = null,
            data = if (failed) BasemapData.NotAvailable else BasemapData.Pending,
            loading = retrying,
        ) {
            // Says "Map not available" once the map has failed for good; nothing while one is on its way.
            BasemapChrome(showPin = false)
        }
    }
}

/** Everything the places map knows on one pass. */
internal data class ApplePlacesInputs(
    /** The places map's *Apple Maps* switch, as stored now. */
    val enabled: Boolean,
    val windowHandle: Long,
    val points: ApplePlacesPoints,
    /** The highlighted photo's index in [points], or -1. */
    val current: Int,
    val opening: Int,
    val frame: AppleMapFrame?,
    val covered: Boolean,
    val dark: Boolean,
)

/** The native places map, as the controller needs it. A fake stands in for it in tests, so none contacts Apple. */
internal interface ApplePlacesMapPort {
    fun create(windowHandle: Long, points: ApplePlacesPoints, dark: Boolean, hidden: Boolean, frame: AppleMapFrame): Long?
    fun setPoints(id: Long, points: ApplePlacesPoints)
    fun setCurrent(id: Long, index: Int)
    fun setThumbnail(id: Long, index: Int, bytes: ByteArray)
    fun fit(id: Long)
    fun nextEvent(id: Long): PlacesEvent?
    fun setFrame(id: Long, frame: AppleMapFrame)
    fun setHidden(id: Long, hidden: Boolean)
    fun setDark(id: Long, dark: Boolean)
    fun hasFailed(id: Long): Boolean
    fun destroy(id: Long)
}

/**
 * Owns one native places map's life, with the route map's safety rules ([AppleLiveMapController]) and
 * the places map's camera rule:
 *
 * - **No view without the switch on**, re-read on every pass; off destroys it at once.
 * - **Covered means hidden.** A map that does not load is removed and made again, a bounded number of
 *   times ([AppleMapRetry]); a view that cannot be created, or the last try failing, is final for this map.
 * - **Only a new opening fits.** Creating the view fits it (the opening); after that only a change of
 *   [ApplePlacesInputs.opening] does, and new points only while the user has not moved the map (PM-D5).
 *
 * Confined to the Compose UI thread.
 */
internal class ApplePlacesMapController(
    private val port: ApplePlacesMapPort,
    nowMs: () -> Long = ::monotonicMs,
    private val onLoadFailure: (final: Boolean) -> Unit = {},
) {

    private var id: Long? = null
    private var appliedCurrent = -1
    private var appliedOpening = 0
    private var appliedFrame: AppleMapFrame? = null
    private var appliedHidden = false
    private var appliedDark = false
    /** Counts the lists handed over, as the native map does: 0 at creation, one more per new list. */
    private var generation = 0
    private val retry = AppleMapRetry(nowMs)

    /** The points the view pins now; a thumbnail asked for under other points is not delivered. */
    var points: ApplePlacesPoints? = null
        private set

    var failed: Boolean = false
        private set

    /** A map that did not load has been removed and another is still to come. */
    val retrying: Boolean get() = retry.waiting

    val hasView: Boolean get() = id != null

    fun sync(inputs: ApplePlacesInputs) {
        if (!inputs.enabled) {
            tearDown()
            return
        }
        val current = id
        if (current != null && port.hasFailed(current)) {
            tearDown()
            failed = !retry.failed()
            onLoadFailure(failed)
            return
        }
        if (failed || !retry.due()) return

        val frame = inputs.frame?.takeIf { it.isUsable }
        val hidden = inputs.covered || frame == null
        val existing = id
        if (existing == null) {
            if (frame == null || inputs.windowHandle == 0L) return
            val created = port.create(inputs.windowHandle, inputs.points, inputs.dark, hidden, frame)
            if (created == null) {
                failed = true
                return
            }
            // ⚠ Creating it fits the library: that is this opening, so the same opening must not fit again.
            id = created
            retry.created()
            points = inputs.points
            generation = 0
            appliedOpening = inputs.opening
            appliedFrame = frame
            appliedHidden = hidden
            appliedDark = inputs.dark
            appliedCurrent = -1
            if (inputs.current >= 0) {
                port.setCurrent(created, inputs.current)
                appliedCurrent = inputs.current
            }
            return
        }

        if (hidden && !appliedHidden) {
            port.setHidden(existing, true)
            appliedHidden = true
        }
        if (frame != null && frame != appliedFrame) {
            port.setFrame(existing, frame)
            appliedFrame = frame
        }
        if (inputs.dark != appliedDark) {
            port.setDark(existing, inputs.dark)
            appliedDark = inputs.dark
        }
        if (inputs.points !== points) {
            // A re-read: the pins change. The native side drops the current pin with them.
            port.setPoints(existing, inputs.points)
            // ⚠ Placing the view again frames the library only while the user has not moved the map: the
            // native side knows, and reports a move only once it is over.
            if (inputs.points.extent != points?.extent) appliedFrame?.let { port.setFrame(existing, it) }
            points = inputs.points
            generation++
            appliedCurrent = -1
        }
        if (inputs.current != appliedCurrent) {
            port.setCurrent(existing, inputs.current)
            appliedCurrent = inputs.current
        }
        if (inputs.opening != appliedOpening) {
            port.fit(existing)
            appliedOpening = inputs.opening
        }
        if (!hidden && appliedHidden) {
            port.setHidden(existing, false)
            appliedHidden = false
        }
    }

    /**
     * Hands every waiting event to [handle], except an open or a thumbnail raised under an older list: its
     * index would name another photo now (the new list is sent before the native side has it).
     */
    fun drain(handle: (PlacesEvent) -> Unit) {
        val current = id ?: return
        repeat(MAX_EVENTS_PER_DRAIN) {
            val event = port.nextEvent(current) ?: return
            val stale = when (event) {
                is PlacesEvent.Open -> event.generation != generation
                is PlacesEvent.Thumbnail -> event.generation != generation
                is PlacesEvent.Area -> false
            }
            if (!stale) handle(event)
        }
    }

    /** A thumbnail that landed: shown only if the view still pins the points it was asked for under. */
    fun deliverThumbnail(askedUnder: ApplePlacesPoints, index: Int, bytes: ByteArray) {
        val current = id ?: return
        if (askedUnder !== points) return
        port.setThumbnail(current, index, bytes)
    }

    /** Removes the view now. Safe to call twice. */
    fun tearDown() {
        id?.let(port::destroy)
        id = null
        points = null
        appliedFrame = null
        appliedCurrent = -1
    }

    private companion object {
        /** A flood of thumbnail asks is read over several passes, so one pass never holds the UI thread long. */
        const val MAX_EVENTS_PER_DRAIN = 64
    }
}

/** The real view, through the signed bridge in `:macos-helpers`. */
internal object MacApplePlacesMapPort : ApplePlacesMapPort {
    override fun create(windowHandle: Long, points: ApplePlacesPoints, dark: Boolean, hidden: Boolean, frame: AppleMapFrame): Long? =
        MacLiveMapView.createPlaces(
            windowHandle = windowHandle,
            latitudes = points.latitudes,
            longitudes = points.longitudes,
            times = points.times,
            dark = dark,
            hidden = hidden,
            x = frame.x,
            y = frame.y,
            width = frame.width,
            height = frame.height,
        )

    override fun setPoints(id: Long, points: ApplePlacesPoints) =
        MacLiveMapView.setPlacesPoints(id, points.latitudes, points.longitudes, points.times)

    override fun setCurrent(id: Long, index: Int) = MacLiveMapView.setPlacesCurrent(id, index)

    override fun setThumbnail(id: Long, index: Int, bytes: ByteArray) = MacLiveMapView.setPlacesThumbnail(id, index, bytes)

    override fun fit(id: Long) = MacLiveMapView.fitPlaces(id)

    override fun nextEvent(id: Long): PlacesEvent? = MacLiveMapView.nextPlacesEvent(id)

    override fun setFrame(id: Long, frame: AppleMapFrame) =
        MacLiveMapView.setFrame(id, frame.x, frame.y, frame.width, frame.height)

    override fun setHidden(id: Long, hidden: Boolean) = MacLiveMapView.setHidden(id, hidden)

    override fun setDark(id: Long, dark: Boolean) = MacLiveMapView.setDark(id, dark)

    override fun hasFailed(id: Long): Boolean = MacLiveMapView.status(id) == MacLiveMapView.Status.Failed

    override fun destroy(id: Long) = MacLiveMapView.destroy(id)
}

/** How often the map's clicks, moves and thumbnail asks are read: short enough that a click feels at once. */
private const val EVENT_POLL_MS = 50L

/** Thumbnails read from Control at once: a group of pins coming into view asks for many. */
private const val THUMBNAIL_LOADS = 4
