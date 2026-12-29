package app.tenshu.ui.map

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.tan

/*
 * The pure geometry behind the photo places map's one marker (`photos-places-map.md` PM-1, PM-D5).
 *
 * ⚠⚠ Everything here reads the camera and **never writes it**. The marker follows the current photo;
 * the camera stays where the user put it. When the photo is off-screen the marker parks at the
 * map's edge and points at it ([PhotoMarkerPlacement.AtEdge]); only the user's tap on it pans.
 *
 * Projected here rather than through the engine's own projection so the one formula is shared by
 * both renderers and is testable without a map surface. It holds because the photo map is north-up
 * and flat: rotate and pitch are disabled on it (`PhotoPlacesBasemap`). Unlock either and this lies.
 */

/** Where the map's camera is: its centre and zoom. North-up, no pitch. */
data class PhotoMapCamera(
    val centerLatitude: Double,
    val centerLongitude: Double,
    val zoom: Double,
)

/** A point on the map surface in dp, from its top-left corner. */
data class MapScreenPoint(val x: Double, val y: Double)

/** Where the current photo's marker is drawn. */
sealed interface PhotoMarkerPlacement {
    /** The photo is inside the visible area: the marker sits on it. */
    data class OnMap(val x: Double, val y: Double) : PhotoMarkerPlacement

    /**
     * The photo is off-screen: the marker sits at ([x], [y]) on the map's edge, pointing along
     * [bearingDegrees] — clockwise from straight up the screen, in `[0, 360)` — towards it.
     */
    data class AtEdge(val x: Double, val y: Double, val bearingDegrees: Double) : PhotoMarkerPlacement
}

/**
 * MapLibre's world is this many dp across at zoom 0. The same constant `routeCameraFrame` fits to
 * (`:basemap-core`'s `MAPLIBRE_TILE_SIZE_DP`, internal there); the two must agree or the marker and
 * the map disagree by a factor of two.
 */
internal const val PHOTO_MAP_TILE_SIZE_DP = 512.0

private const val MAX_MERCATOR_LATITUDE = 85.051129

/** Web Mercator y of [latitude] as a fraction of the world height, `0` = north edge, `1` = south. */
private fun mercatorY(latitude: Double): Double {
    val radians = latitude.coerceIn(-MAX_MERCATOR_LATITUDE, MAX_MERCATOR_LATITUDE) * PI / 180.0
    return 0.5 - ln(tan(PI / 4.0 + radians / 2.0)) / (2.0 * PI)
}

/**
 * Pure: where ([latitude], [longitude]) falls on a [widthDp] × [heightDp] map whose camera is
 * [camera]. Points off the surface come back with coordinates outside `[0, width] × [0, height]`.
 *
 * Longitude takes the **shorter way round**: a photo in Fiji seen from a camera over Samoa lies a
 * little east, not most of the world west.
 */
fun projectToMap(
    latitude: Double,
    longitude: Double,
    camera: PhotoMapCamera,
    widthDp: Double,
    heightDp: Double,
): MapScreenPoint {
    val world = PHOTO_MAP_TILE_SIZE_DP * 2.0.pow(camera.zoom)
    var dx = (longitude - camera.centerLongitude) / 360.0 * world
    // Wrap to the nearer copy of the world.
    dx = ((dx % world) + world * 1.5) % world - world / 2.0
    val dy = (mercatorY(latitude) - mercatorY(camera.centerLatitude)) * world
    return MapScreenPoint(widthDp / 2.0 + dx, heightDp / 2.0 + dy)
}

/**
 * Pure: how to draw the marker for a photo projected to [point] on a [widthDp] × [heightDp] map.
 *
 * Inside the surface (edges included) it is [PhotoMarkerPlacement.OnMap] at the point. Outside, it
 * is [PhotoMarkerPlacement.AtEdge]: the point where the line from the map's centre towards the photo
 * leaves a rectangle [insetDp] inside the surface — so the whole edge marker stays visible — and the
 * bearing of that line. A surface narrower than twice the inset centres the marker on that axis.
 *
 * Null when there is nothing to place: a non-finite point, or an empty surface.
 */
fun photoMarkerPlacement(
    point: MapScreenPoint,
    widthDp: Double,
    heightDp: Double,
    insetDp: Double,
): PhotoMarkerPlacement? {
    if (!point.x.isFinite() || !point.y.isFinite() || widthDp <= 0.0 || heightDp <= 0.0) return null
    if (point.x in 0.0..widthDp && point.y in 0.0..heightDp) return PhotoMarkerPlacement.OnMap(point.x, point.y)

    val cx = widthDp / 2.0
    val cy = heightDp / 2.0
    val dx = point.x - cx
    val dy = point.y - cy
    val halfW = (cx - insetDp).coerceAtLeast(0.0)
    val halfH = (cy - insetDp).coerceAtLeast(0.0)
    // The fraction of the centre→photo line at which it meets the inset rectangle. The photo is
    // outside the surface, so this is < 1 on whichever axis binds.
    val tx = if (dx == 0.0) Double.POSITIVE_INFINITY else halfW / abs(dx)
    val ty = if (dy == 0.0) Double.POSITIVE_INFINITY else halfH / abs(dy)
    val t = min(tx, ty)
    return PhotoMarkerPlacement.AtEdge(
        x = cx + dx * t,
        y = cy + dy * t,
        bearingDegrees = screenBearingDegrees(dx, dy),
    )
}

/** Pure: the direction of ([dx], [dy]) in degrees clockwise from screen-up, in `[0, 360)`. */
fun screenBearingDegrees(dx: Double, dy: Double): Double {
    // Screen y grows downwards, so "up" is -dy.
    val degrees = atan2(dx, -dy) * 180.0 / PI
    return if (degrees < 0.0) degrees + 360.0 else if (degrees >= 360.0) degrees - 360.0 else degrees
}

/**
 * Pure: the camera a tap on the edge marker pans to — the photo at the centre, at the zoom the user
 * chose. The only camera move the photo map makes, and only on that tap (PM-D5).
 */
fun panToPhoto(camera: PhotoMapCamera, latitude: Double, longitude: Double): PhotoMapCamera =
    camera.copy(centerLatitude = latitude, centerLongitude = longitude)
