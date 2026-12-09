package app.tenshu.ui.map.desktop

import app.tenshu.macos.MacScrollMonitor
import javax.swing.SwingUtilities
import kotlin.math.abs
import kotlin.math.pow

/** Where one AppKit scroll event goes. */
internal enum class ScrollRoute {
    /** Leave it to AWT, so MapLibre's scroll-to-zoom handles it. */
    Library,

    /** Let it reach Compose, holding its deltas until the map claims the gesture. */
    Await,

    /** Let it reach Compose. If it lands on the map it is dropped: it began before this map. */
    Tail,

    /** The map owns this gesture: pan by its deltas and keep it from AWT. */
    Pan,
}

/** What a scroll landing on the map in Compose means. */
internal enum class ScrollClaim {
    /** Not a trackpad gesture: the library zooms. */
    None,

    /** The first event of a gesture: it is the map's now, and its held deltas apply. */
    Started,

    /** Already the map's, or a stale tail: consume it and do nothing else. */
    Consume,
}

/**
 * Decides per gesture, not per event, so a gesture never changes meaning halfway through.
 *
 * ⚠⚠ The signal is **precise deltas plus a scroll or momentum phase**. A notched wheel has neither, and
 * a smooth high-resolution mouse has precise deltas without a phase, so both keep zooming. A Magic Mouse
 * reports phases like a trackpad and cannot be told apart, so Command or Option at the start of a
 * gesture keeps the library's zoom for any device.
 *
 * ⚠⚠ AppKit cannot see what Compose draws over the map, so a gesture is only the map's once Compose
 * delivers its first event there ([claim]). A scrollable popup over the map keeps its own scrolling.
 */
internal class TrackpadScrollRouter {
    private enum class Mode { Idle, Awaiting, Panning, Tail, Library }

    private var mode = Mode.Idle

    fun route(hasPreciseDeltas: Boolean, phase: Long, momentumPhase: Long, zoomModifier: Boolean): ScrollRoute {
        if (!hasPreciseDeltas || (phase == PHASE_NONE && momentumPhase == PHASE_NONE)) {
            mode = Mode.Idle
            return ScrollRoute.Library
        }
        if (startsGesture(phase)) {
            mode = if (zoomModifier) Mode.Library else Mode.Awaiting
        } else if (mode == Mode.Idle) {
            mode = if (zoomModifier) Mode.Library else Mode.Tail
        }
        return when (mode) {
            Mode.Awaiting -> ScrollRoute.Await
            Mode.Panning -> ScrollRoute.Pan
            Mode.Tail -> ScrollRoute.Tail
            Mode.Idle, Mode.Library -> ScrollRoute.Library
        }
    }

    fun claim(): ScrollClaim = when (mode) {
        Mode.Awaiting -> {
            mode = Mode.Panning
            ScrollClaim.Started
        }
        Mode.Panning, Mode.Tail -> ScrollClaim.Consume
        Mode.Idle, Mode.Library -> ScrollClaim.None
    }

    /** A press takes the camera: what is left of this gesture, momentum included, moves nothing. */
    fun interrupt() {
        if (mode == Mode.Panning || mode == Mode.Awaiting) mode = Mode.Tail
    }

    companion object {
        private const val PHASE_NONE = 0L
        private const val PHASE_BEGAN = 1L
        private const val PHASE_MAY_BEGIN = 32L

        fun startsGesture(phase: Long) = phase and (PHASE_BEGAN or PHASE_MAY_BEGIN) != 0L
    }
}

internal data class PannedCenter(val latitude: Double, val longitude: Double)

/**
 * The centre after content moves by [dxDp], [dyDp] at this zoom, or null if any input is unusable.
 * Longitude wraps at the antimeridian and latitude stops at the Web Mercator limit.
 */
internal fun pannedCenter(
    latitude: Double,
    longitude: Double,
    zoom: Double,
    dxDp: Double,
    dyDp: Double,
): PannedCenter? {
    if (!latitude.isFinite() || !longitude.isFinite()) return null
    if (!dxDp.isFinite() || !dyDp.isFinite()) return null
    // Covers a non-finite zoom too: it makes the world NaN, infinite or zero.
    val world = WORLD_DP * 2.0.pow(zoom)
    if (!world.isFinite() || world <= 0.0) return null
    return PannedCenter(
        latitude = latitudeOf(mercatorY(latitude) - dyDp / world),
        longitude = longitudeOf(mercatorX(longitude) - dxDp / world),
    )
}

/**
 * Accumulates one gesture's centre.
 *
 * ⚠⚠ `MapState.cameraPosition` is overwritten by the engine's viewport reports, which trail our writes.
 * Reading it for every delta loses movement (measured: 19 of 200 dp in a burst), so a gesture builds on
 * what it last wrote. A zoom change means something else moved the camera, so it re-reads.
 */
internal class PanCameraBase {
    private var lastLatitude = 0.0
    private var lastLongitude = 0.0
    private var lastZoom = Double.NaN

    fun next(latitude: Double, longitude: Double, zoom: Double, dxDp: Double, dyDp: Double): PannedCenter? {
        val continues = abs(zoom - lastZoom) < ZOOM_EPSILON
        val center = pannedCenter(
            latitude = if (continues) lastLatitude else latitude,
            longitude = if (continues) lastLongitude else longitude,
            zoom = zoom,
            dxDp = dxDp,
            dyDp = dyDp,
        ) ?: return null
        lastLatitude = center.latitude
        lastLongitude = center.longitude
        lastZoom = zoom
        return center
    }

    fun reset() {
        lastZoom = Double.NaN
    }

    private companion object {
        const val ZOOM_EPSILON = 1e-6
    }
}

/**
 * One map's trackpad panning. [onScroll] runs on the AppKit thread; [claimScroll], [interrupt],
 * [onGestureStart] and [onPan] on the AWT thread. Deltas are merged so a slow frame cannot queue a
 * backlog.
 */
internal class MacTrackpadPan(
    private val windowHandle: () -> Long,
    private val dpPerPoint: () -> Double,
    private val post: (Runnable) -> Unit = SwingUtilities::invokeLater,
    private val onGestureStart: () -> Unit = {},
    private val onPan: (dxDp: Double, dyDp: Double) -> Unit,
) : MacScrollMonitor.Listener, AutoCloseable {
    private val lock = Any()
    private val router = TrackpadScrollRouter()
    private var heldX = 0.0
    private var heldY = 0.0
    private var pendingX = 0.0
    private var pendingY = 0.0
    private var scheduled = false

    @Volatile private var closed = false

    override fun onScroll(sample: MacScrollMonitor.Sample): Boolean {
        val window = windowHandle()
        if (closed || window == 0L || sample.windowHandle != window) return false
        val scale = dpPerPoint()
        var schedule = false
        val route = synchronized(lock) {
            val route = router.route(
                hasPreciseDeltas = sample.hasPreciseDeltas,
                phase = sample.phase,
                momentumPhase = sample.momentumPhase,
                zoomModifier = sample.commandOrOption,
            )
            if (TrackpadScrollRouter.startsGesture(sample.phase)) {
                heldX = 0.0
                heldY = 0.0
            }
            when (route) {
                ScrollRoute.Await -> {
                    heldX += sample.deltaX * scale
                    heldY += sample.deltaY * scale
                }
                ScrollRoute.Pan -> if (sample.deltaX != 0.0 || sample.deltaY != 0.0) {
                    pendingX += sample.deltaX * scale
                    pendingY += sample.deltaY * scale
                    schedule = !scheduled
                    scheduled = true
                }
                ScrollRoute.Library, ScrollRoute.Tail -> Unit
            }
            route
        }
        if (schedule) post(Runnable(::drain))
        return route == ScrollRoute.Pan
    }

    /** A scroll reached the map in Compose. True when the library must not also zoom from it. */
    fun claimScroll(): Boolean {
        if (closed) return false
        var dx = 0.0
        var dy = 0.0
        val claim = synchronized(lock) {
            router.claim().also {
                if (it == ScrollClaim.Started) {
                    dx = heldX
                    dy = heldY
                    heldX = 0.0
                    heldY = 0.0
                }
            }
        }
        if (claim == ScrollClaim.Started) onGestureStart()
        if (dx != 0.0 || dy != 0.0) onPan(dx, dy)
        return claim != ScrollClaim.None
    }

    /** The user pressed on the map, so a coasting gesture stops here. */
    fun interrupt() {
        synchronized(lock) {
            router.interrupt()
            pendingX = 0.0
            pendingY = 0.0
        }
    }

    private fun drain() {
        val (dx, dy) = synchronized(lock) {
            val total = pendingX to pendingY
            pendingX = 0.0
            pendingY = 0.0
            scheduled = false
            total
        }
        if (!closed && (dx != 0.0 || dy != 0.0)) onPan(dx, dy)
    }

    override fun close() {
        closed = true
    }
}
