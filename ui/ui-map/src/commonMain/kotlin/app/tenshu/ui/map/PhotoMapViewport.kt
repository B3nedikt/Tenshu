package app.tenshu.ui.map

import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.tan

/*
 * What the photo places map reports back to its caller (`photos-places-map.md` PM-3, PM-D7): the area
 * the user has put on screen, and only once the user has moved the map.
 *
 * ⚠⚠ Reporting only. Nothing here moves a camera, and nothing a caller does with a report may feed back
 * into one (PM-D5): the list follows the map, the map never follows the list.
 */

/**
 * The visible part of the photo map, in degrees. A rectangle in latitude, and in longitude a span
 * **from [west] eastwards to [east]**.
 *
 * ⚠⚠ When the view crosses the antimeridian, [west] is greater than [east] (a view over Fiji is
 * `west = 175, east = -175`). Test longitudes with [containsLongitude], never `in west..east`.
 * A view as wide as the world is `west = -180, east = 180`.
 */
data class PhotoMapArea(
    val south: Double,
    val west: Double,
    val north: Double,
    val east: Double,
) {
    /** Whether [longitude] lies in the span from [west] eastwards to [east], across 180° if need be. */
    fun containsLongitude(longitude: Double): Boolean =
        if (west <= east) longitude in west..east else longitude >= west || longitude <= east

    fun contains(latitude: Double, longitude: Double): Boolean =
        latitude in south..north && containsLongitude(longitude)
}

private const val MAX_MERCATOR_LATITUDE = 85.051129

private fun mercatorY(latitude: Double): Double {
    val radians = latitude.coerceIn(-MAX_MERCATOR_LATITUDE, MAX_MERCATOR_LATITUDE) * PI / 180.0
    return 0.5 - ln(tan(PI / 4.0 + radians / 2.0)) / (2.0 * PI)
}

/** The inverse of [mercatorY]: the latitude at world fraction [y], `0` = north edge, `1` = south. */
private fun latitudeAt(y: Double): Double {
    val n = PI * (1.0 - 2.0 * y.coerceIn(0.0, 1.0))
    return atan((exp(n) - exp(-n)) / 2.0) * 180.0 / PI
}

/** [longitude] wrapped into `(-180, 180]`. */
private fun wrapLongitude(longitude: Double): Double {
    val wrapped = ((longitude + 180.0) % 360.0 + 360.0) % 360.0 - 180.0
    return if (wrapped == -180.0) 180.0 else wrapped
}

/**
 * Pure: the area a [widthDp] × [heightDp] map shows with its camera at [camera], in the same
 * projection [projectToMap] uses (north-up, flat, 512 dp per tile at zoom 0).
 *
 * Latitudes are clamped to the Web Mercator square. Longitudes are wrapped into `(-180, 180]`, so a
 * view across the antimeridian comes back with `west > east`; a view as wide as the world, or wider,
 * is `-180..180`.
 */
fun photoMapVisibleArea(camera: PhotoMapCamera, widthDp: Double, heightDp: Double): PhotoMapArea {
    val world = PHOTO_MAP_TILE_SIZE_DP * 2.0.pow(camera.zoom)
    val centreY = mercatorY(camera.centerLatitude)
    val north = latitudeAt(centreY - heightDp / 2.0 / world)
    val south = latitudeAt(centreY + heightDp / 2.0 / world)
    if (widthDp >= world) return PhotoMapArea(south, -180.0, north, 180.0)
    val halfSpan = widthDp / 2.0 / world * 360.0
    var west = wrapLongitude(camera.centerLongitude - halfSpan)
    val east = wrapLongitude(camera.centerLongitude + halfSpan)
    // A west edge exactly on the antimeridian starts the span there, not at its far end.
    if (west == 180.0) west = -180.0
    return PhotoMapArea(south, west, north, east)
}

/**
 * Tells a user's move of the photo map from everything else that changes its camera.
 *
 * The renderer calls [onUserInput] when the user drags, scrolls, pinches or taps the edge marker,
 * [onCameraSeen] the moment the camera changes, and [onCamera] once it has settled. A camera counts,
 * and comes back to be reported, only once the user has acted since this latch was made **and** it
 * differs from the last camera seen before that: the opening camera, and anything the engine does to
 * a camera on its own while loading, never count.
 *
 * ⚠⚠ Input alone is not a move. A click with sub-threshold jitter, or a double click on the chrome,
 * marks the latch without moving the map; the opening camera, still settling, must not then be
 * reported, or the stream would be asked for where the library is (found in review).
 *
 * ⚠⚠ This is the gate on streaming as well as on the list (§5): the photo map attaches a stream source
 * only after a camera this latch let through. Make a new one whenever the map reopens at its opening
 * camera.
 */
class PhotoMapGestureLatch(
    /** Told once, at the first input: before any move has settled, so nothing else moves the map mid-gesture. */
    private val onFirstInput: () -> Unit = {},
) {
    private var acted = false
    private var beforeInput: PhotoMapCamera? = null
    private var reported: PhotoMapCamera? = null

    /** The user moved the map, or is about to: a drag, a scroll, a pinch, the edge marker's tap. */
    fun onUserInput() {
        if (acted) return
        acted = true
        onFirstInput()
    }

    /** The camera has just changed to [camera], before it settles. */
    fun onCameraSeen(camera: PhotoMapCamera) {
        if (!acted) beforeInput = camera
    }

    /** The camera has settled at [camera]. Returns it when it is a user's move to report, else null. */
    fun onCamera(camera: PhotoMapCamera): PhotoMapCamera? {
        if (!acted || camera.sameAs(reported)) return null
        if (reported == null && camera.sameAs(beforeInput)) return null
        reported = camera
        return camera
    }

    private companion object {
        // ⚠ A camera the engine hands back (clamped, or through native and back) may differ from the one
        // it was given by float error. Far below anything a user's move does: ~1 cm, a thousandth of a zoom.
        const val SAME_DEGREES = 1e-7
        const val SAME_ZOOM = 1e-3

        fun PhotoMapCamera.sameAs(other: PhotoMapCamera?): Boolean = other != null &&
            kotlin.math.abs(centerLatitude - other.centerLatitude) < SAME_DEGREES &&
            kotlin.math.abs(centerLongitude - other.centerLongitude) < SAME_DEGREES &&
            kotlin.math.abs(zoom - other.zoom) < SAME_ZOOM
    }
}
