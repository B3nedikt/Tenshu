package app.tenshu.ui.map

import app.tenshu.basemap.BASEMAP_MAX_ZOOM
import androidx.compose.ui.unit.Dp
import app.tenshu.diagnostics.Diagnostics
import app.tenshu.macos.MacLiveMapView

/** Which engine a desktop route surface uses. */
internal enum class DesktopRouteEngine {
    /** MapLibre where it can draw, otherwise the no-map surface. The default (D1). */
    Default,

    /** An inline hero as an `MKMapSnapshotter` image. */
    AppleSnapshot,

    /** A full-screen route as a live `MKMapView`. */
    AppleLiveView,
}

/**
 * The route surface's engine.
 *
 * ⚠⚠ Nothing reaches Apple unless [elected] (D1). A build with no Apple path at all keeps the default,
 * because there is no Apple map to promise. Once the path exists, a failure is the surface's to report
 * as "Map not available": it never quietly moves an elected user to another engine.
 */
internal fun desktopRouteEngine(
    elected: Boolean,
    snapshotAvailable: Boolean,
    liveViewAvailable: Boolean,
    height: Dp?,
): DesktopRouteEngine = when {
    !elected -> DesktopRouteEngine.Default
    height == null && liveViewAvailable -> DesktopRouteEngine.AppleLiveView
    height != null && snapshotAvailable -> DesktopRouteEngine.AppleSnapshot
    else -> DesktopRouteEngine.Default
}

/** A map rectangle in window content points, from the top-left. */
internal data class AppleMapFrame(val x: Double, val y: Double, val width: Double, val height: Double) {
    val isUsable: Boolean get() = width >= 1.0 && height >= 1.0
}

/** What a live map draws. A different one is a different map, not an update. */
internal data class AppleMapScene(val latitudes: List<Double>, val longitudes: List<Double>, val rgb: Int)

/** The native view, as the controller needs it. A fake stands in for it in tests, so none contacts Apple. */
internal interface AppleMapViewPort {
    fun create(
        windowHandle: Long,
        scene: AppleMapScene,
        dark: Boolean,
        hidden: Boolean,
        frame: AppleMapFrame,
    ): Long?

    fun setFrame(id: Long, frame: AppleMapFrame)
    fun setHidden(id: Long, hidden: Boolean)
    fun setDark(id: Long, dark: Boolean)
    fun hasFailed(id: Long): Boolean
    fun destroy(id: Long)
}

/** Everything the surface knows on one pass. */
internal data class AppleMapInputs(
    val elected: Boolean,
    val windowHandle: Long,
    val scene: AppleMapScene,
    val frame: AppleMapFrame?,
    /** Compose has something above this window's content, such as a dialog or a menu. */
    val covered: Boolean,
    val dark: Boolean,
)

/**
 * Owns one native map's life. All of the safety rules live here, where a test can break them:
 *
 * - **No view without a current election.** Creating the view is what contacts Apple, so this is the
 *   consent gate. It is re-checked on every pass rather than trusted from the caller.
 * - **Revoking destroys at once**, as does [tearDown] when the surface leaves.
 * - **Covered means hidden.** A native view draws above all of Compose, so a dialog or menu would
 *   otherwise be invisible and still take input: a hidden control.
 * - **A view that cannot be created is final for this map**, and so is a map that still has not loaded
 *   after its last try ([AppleMapRetry]). It then stays on the no-map surface: never a loop against
 *   Apple, never another engine.
 *
 * Confined to the Compose UI thread.
 */
internal class AppleLiveMapController(
    private val port: AppleMapViewPort,
    nowMs: () -> Long = ::monotonicMs,
    private val onLoadFailure: (final: Boolean) -> Unit = {},
) {

    private var id: Long? = null
    private var scene: AppleMapScene? = null
    private var appliedFrame: AppleMapFrame? = null
    private var appliedHidden = false
    private var appliedDark = false
    private val retry = AppleMapRetry(nowMs)

    var failed: Boolean = false
        private set

    /** A map that did not load has been removed and another is still to come. */
    val retrying: Boolean get() = retry.waiting

    val hasView: Boolean get() = id != null

    fun sync(inputs: AppleMapInputs) {
        if (!inputs.elected) {
            tearDown()
            return
        }
        val current = id
        if (current != null && scene != inputs.scene) {
            tearDown()
            failed = false
            retry.reset()
        } else if (current != null && port.hasFailed(current)) {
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
            val created = port.create(inputs.windowHandle, inputs.scene, inputs.dark, hidden, frame)
            if (created == null) {
                failed = true
                return
            }
            id = created
            retry.created()
            scene = inputs.scene
            appliedFrame = frame
            appliedHidden = hidden
            appliedDark = inputs.dark
            return
        }

        // Hide before moving and show after, so a covered map never flashes at its new place.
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
        if (!hidden && appliedHidden) {
            port.setHidden(existing, false)
            appliedHidden = false
        }
    }

    /** Removes the view now. Safe to call twice. */
    fun tearDown() {
        id?.let(port::destroy)
        id = null
        scene = null
        appliedFrame = null
    }
}

/**
 * When a native map whose first load failed is made again.
 *
 * MapKit reports a load failure for causes that pass by themselves: its tile configuration being
 * refreshed (the first map after days without one), a network that is just coming up. A view made after
 * that draws, which is why closing and reopening the screen used to help. So a load failure gets one
 * more view per entry of [DELAYS_MS], each later than the last, and only the failure after the last one
 * is final. ⚠⚠ Bounded on purpose: never a loop against Apple.
 */
internal class AppleMapRetry(private val nowMs: () -> Long) {
    private var failures = 0
    private var notBefore: Long? = null

    /** A failed view has been removed and another is still to come. */
    val waiting: Boolean get() = notBefore != null

    /** Records a load failure. `false` when no further view will be made. */
    fun failed(): Boolean {
        val delay = DELAYS_MS.getOrNull(failures++)
        notBefore = delay?.let { nowMs() + it }
        return delay != null
    }

    /** Whether a view may be made now: always, except while waiting out a failure. */
    fun due(): Boolean = notBefore?.let { nowMs() >= it } ?: true

    fun created() {
        notBefore = null
    }

    /** A different map: its failures are its own. */
    fun reset() {
        failures = 0
        notBefore = null
    }

    companion object {
        /** A blip, a slow start, and a tile configuration refresh, which was seen to take half a minute. */
        val DELAYS_MS = listOf(3_000L, 15_000L, 60_000L)
    }
}

internal fun monotonicMs(): Long = System.nanoTime() / 1_000_000

/**
 * One line in the app's diagnostics log per native map that did not load, so a map that stayed away can be
 * told from one that was never made. ⚠ Never a coordinate or a place: only which map and what follows.
 */
internal fun reportAppleMapLoadFailure(map: String, final: Boolean) {
    Diagnostics.w(
        tag = "applemap",
        message = "the $map map did not load: " + if (final) "no further try, the screen says so" else "another view follows",
        code = "apple_map_load_failed",
    )
}

/** The real view, through the signed bridge in `:macos-helpers`. */
internal object MacAppleMapViewPort : AppleMapViewPort {
    override fun create(
        windowHandle: Long,
        scene: AppleMapScene,
        dark: Boolean,
        hidden: Boolean,
        frame: AppleMapFrame,
    ): Long? = MacLiveMapView.create(
        windowHandle = windowHandle,
        latitudes = scene.latitudes.toDoubleArray(),
        longitudes = scene.longitudes.toDoubleArray(),
        rgb = scene.rgb,
        dark = dark,
        hidden = hidden,
        x = frame.x,
        y = frame.y,
        width = frame.width,
        height = frame.height,
        maxZoom = BASEMAP_MAX_ZOOM,
    )

    override fun setFrame(id: Long, frame: AppleMapFrame) =
        MacLiveMapView.setFrame(id, frame.x, frame.y, frame.width, frame.height)

    override fun setHidden(id: Long, hidden: Boolean) = MacLiveMapView.setHidden(id, hidden)

    override fun setDark(id: Long, dark: Boolean) = MacLiveMapView.setDark(id, dark)

    override fun hasFailed(id: Long): Boolean = MacLiveMapView.status(id) == MacLiveMapView.Status.Failed

    override fun destroy(id: Long) = MacLiveMapView.destroy(id)
}
