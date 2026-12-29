package app.tenshu.ui.map

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import app.tenshu.basemap.BasemapBounds
import app.tenshu.basemap.HeatPoint
import app.tenshu.basemap.binHeatPoints
import app.tenshu.basemap.routeCameraFrame
import app.tenshu.ui.map.resources.Res
import app.tenshu.ui.map.resources.photo_map_current_photo
import app.tenshu.ui.map.resources.photo_map_pan_to_photo
import kotlin.math.roundToInt
import org.jetbrains.compose.resources.stringResource

/**
 * The photo places map's scene (`docs/proposals/photos-places-map.md` PM-1): a heat map of where the
 * library was taken, and **one** circle holding the current photo's thumbnail, which moves to where
 * that photo was taken. When the current photo is outside the visible area the circle parks at the
 * map's edge and points at it; a tap on it pans there.
 *
 * - **Android** — MapLibre Native over the installed region, else the bundled demo, streamed through
 *   Control after a user's move (`photos-places-map.md` §6.4).
 * - **Desktop** — MapLibre through `:ui-map-maplibre` (macOS; Linux once its shells are wired,
 *   `photos-places-map.md` §6.1), the same tile order. "Map not available" with no engine.
 * - **iOS** — ⚠ the honest no-map surface ([NoBasemapSurface]), always: no Compose UI ships on iOS
 *   and the photo map is not built there. Web has its own map stack and cannot reach this.
 *
 * ⚠⚠ **MapLibre only.** This never reaches the Apple Maps election (`appleMapsAllowed`, the desktop
 * `DesktopMapRendererControl`, `MapChoicePrompt`): Apple Maps is confined to the three heroes and the
 * full-screen route (`ios-apple-maps-option.md` D6, threat model A35 / T-MR-05). Do not add it.
 *
 * ⚠⚠ **The camera never moves on its own (PM-D5).** Changing [current] or [currentThumbnail] moves
 * the circle and nothing else: no style rebuild, no tile read, no camera write. The only camera move
 * the scene makes is the user's tap on the edge marker. The opening camera is [initialCamera], or —
 * when null — framed once to [points]' extent as they are when the map first draws.
 *
 * ⚠⚠ **The opening view is never streamed (§5) unless [openOnline].** The map opens on
 * [regionBundlePath], else the bundled demo, else "Map not available" (both require the region to cover
 * the points): never a stream, so opening the map cannot tell a tile host where the library was taken.
 * The one exception is the user's own *Load the map online* switch (`photos-feature-onboarding.md`
 * OB-D8, threat model T-MR-03's consented library-extent case): with it on, an opening that has nothing
 * installed asks [streamAfterGesture] once, for the centre of the library's extent. [streamAfterGesture] is asked for a stream only
 * after the user has moved the map (PM-3 on the desktop, PM-4 on Android, through [PhotoLiveMap]), and
 * only where the opening archive does not cover the view. iOS never asks it.
 *
 * @param points every photo with a coordinate. Binned into heat cells here ([binHeatPoints]); a
 *   change to them redraws the heat map. A change whose extent differs reopens the map on it, unless the
 *   user has touched the map since it opened: then only the heat changes.
 * @param current the current photo's coordinate, or null for no circle (a photo without one).
 * @param currentThumbnail the current photo's thumbnail, or null for a plain dot. ⚠ Supplied by the
 *   caller: the map never reads photo bytes itself.
 * @param height a fixed height, or null (the default) to fill the parent.
 * @param content overlaid above the map and the marker, e.g. [BasemapChrome] `(showPin = false)`
 *   for the attribution chip, which a live map must show.
 * @param installedRegion an installed region read in place through Control, where it is not staged as
 *   [regionBundlePath] (the desktop, `maps-region-delivery.md` §7.2). Installed data like [regionBundlePath]:
 *   its reads never reach the tile host, so it may open the map. Desktop only; Android and iOS ignore it.
 * @param opening the opening generation. A new value reopens the map at its opening camera, on
 *   installed data, with any stream detached: *Show all* (PM-D7).
 * @param onVisibleArea the area on screen, reported each time the user's move of the map settles, and
 *   never before the user has moved it (PM-D7). ⚠⚠ Reporting only: it must not feed a camera (PM-D5).
 *   Desktop and Android; iOS never calls it.
 * @param streamAfterGesture where a stream may come from once the user has moved the map. Desktop and Android.
 * @param onStreaming `true` once a stream is attached (its style is then loading), `false` when an
 *   opening (the first, or [opening]'s next) draws installed data again, or when the map fails to draw
 *   and shows "Map not available". For words over the map that say no region is installed: they must
 *   not stand over streamed tiles. ⚠ Still `true` after a pan off the streamed region, and while
 *   another stream (the whole world) replaces it there (`photos-places-map.md` §6.7). iOS never calls it.
 * @param openOnline the user turned the map online: the opening may stream where nothing installed
 *   draws it. ⚠⚠ Pass the stored switch, never a default of yes. iOS ignores it.
 * @param openOnlineAt where that opening stream looks for its region: a photo a catalog region covers.
 *   Null asks at the centre of the points' extent, which may be over no region. iOS ignores it.
 * @param onUserTouch the user's first input on the map since it opened, before their move settles: from
 *   then on the map holds its view, and a caller must not remount it for new [points].
 */
@Composable
expect fun PhotoPlacesBasemap(
    points: List<BasemapCoord>,
    current: BasemapCoord?,
    currentThumbnail: ImageBitmap?,
    modifier: Modifier = Modifier,
    height: Dp? = null,
    initialCamera: BasemapCoord? = null,
    regionBundlePath: String? = null,
    installedRegion: RegionStreamSource? = null,
    opening: Int = 0,
    onVisibleArea: (PhotoMapArea) -> Unit = {},
    streamAfterGesture: PhotoMapStreamProvider? = null,
    onStreaming: (Boolean) -> Unit = {},
    openOnline: Boolean = false,
    openOnlineAt: BasemapCoord? = null,
    onUserTouch: () -> Unit = {},
    content: @Composable BoxScope.() -> Unit = {},
)

/**
 * Where the photo map may stream from once the user has moved it (`photos-places-map.md` §5, PM-3):
 * Control's region stream for the catalog region covering [center], or null for none.
 *
 * ⚠⚠ Asked only after a user gesture, with the centre of the view the user moved to: never with the
 * opening camera, which is the library's extent. An app passes Control's terminus here; it must not
 * start a stream itself.
 */
fun interface PhotoMapStreamProvider {
    suspend fun streamFor(center: BasemapCoord): RegionStreamSource?
}

/** The heat cells for [points], remembered per list. */
@Composable
internal fun rememberHeat(points: List<BasemapCoord>): List<HeatPoint> = remember(points) { binHeatPoints(points) }

/** What the archive must cover: the heat's extent, or the opening camera's point. */
internal fun photoMapTarget(heat: List<HeatPoint>, initialCamera: BasemapCoord?): BasemapBounds? = when {
    heat.isNotEmpty() -> BasemapBounds(
        minLatitude = heat.minOf { it.latitude },
        minLongitude = heat.minOf { it.longitude },
        maxLatitude = heat.maxOf { it.latitude },
        maxLongitude = heat.maxOf { it.longitude },
    )
    initialCamera != null -> BasemapBounds(
        initialCamera.latitude, initialCamera.longitude, initialCamera.latitude, initialCamera.longitude,
    )
    else -> null
}

/**
 * The opening camera: [initialCamera] when given, else the heat's extent fitted to a
 * [widthDp] × [heightDp] surface (zoomed out as far as the whole world), else the world.
 */
fun photoMapOpeningCamera(
    heat: List<HeatPoint>,
    initialCamera: BasemapCoord?,
    widthDp: Double,
    heightDp: Double,
): PhotoMapCamera {
    if (initialCamera != null) {
        return PhotoMapCamera(initialCamera.latitude, initialCamera.longitude, initialCamera.zoom)
    }
    if (heat.isEmpty()) return PhotoMapCamera(0.0, 0.0, WORLD_ZOOM)
    val frame = routeCameraFrame(
        route = heat.map { BasemapCoord(it.latitude, it.longitude) },
        viewportWidthDp = widthDp,
        viewportHeightDp = heightDp,
        minZoom = WORLD_ZOOM,
    )
    return PhotoMapCamera(frame.centerLatitude, frame.centerLongitude, frame.zoom)
}

private const val WORLD_ZOOM = 1.0

/** The circle's diameter on the photo, and at the edge. */
private val ON_MAP_DIAMETER = 56.dp
private val AT_EDGE_DIAMETER = 44.dp
private val DOT_DIAMETER = 16.dp

/** How far inside the surface the edge marker's centre stays: its radius, its arrow and a margin. */
private val EDGE_INSET = AT_EDGE_DIAMETER / 2 + 14.dp

/**
 * The one marker, drawn over a live map by each renderer. ⚠ A renderer seam (`:ui-map-maplibre`
 * calls it), not an app API: apps use [PhotoPlacesBasemap].
 *
 * [camera] is read during composition, so a renderer that backs it with snapshot state (MapLibre
 * Compose's camera position is) re-places the marker as the user pans. It is only ever read:
 * [onPanTo] is called solely from the edge marker's tap.
 */
@Composable
fun BoxScope.PhotoMarkerLayer(
    current: BasemapCoord?,
    thumbnail: ImageBitmap?,
    camera: () -> PhotoMapCamera,
    onPanTo: (PhotoMapCamera) -> Unit,
) {
    if (current == null) return
    BoxWithConstraints(Modifier.matchParentSize()) {
        val width = maxWidth.value.toDouble()
        val height = maxHeight.value.toDouble()
        val cam = camera()
        val placement = photoMarkerPlacement(
            point = projectToMap(current.latitude, current.longitude, cam, width, height),
            widthDp = width,
            heightDp = height,
            insetDp = EDGE_INSET.value.toDouble(),
        ) ?: return@BoxWithConstraints
        when (placement) {
            is PhotoMarkerPlacement.OnMap -> {
                val diameter = if (thumbnail == null) DOT_DIAMETER else ON_MAP_DIAMETER
                val label = stringResource(Res.string.photo_map_current_photo)
                PhotoCircle(
                    thumbnail = thumbnail,
                    diameter = diameter,
                    modifier = Modifier
                        .centredAt(placement.x, placement.y, diameter)
                        .semantics { contentDescription = label },
                )
            }
            is PhotoMarkerPlacement.AtEdge -> {
                val label = stringResource(Res.string.photo_map_pan_to_photo)
                val arrowColor = MaterialTheme.colorScheme.primary
                // ⚠ The box is sized, not only offset: unsized it takes the circle's size, so the
                // arrow is drawn under the thumbnail and the marker lands off its placement.
                Box(
                    Modifier
                        .centredAt(placement.x, placement.y, EDGE_INSET * 2)
                        .size(EDGE_INSET * 2)
                        .semantics {
                            contentDescription = label
                            role = Role.Button
                        }
                        .clickable { onPanTo(panToPhoto(cam, current.latitude, current.longitude)) },
                ) {
                    // The arrow: a small triangle outside the circle, rotated towards the photo.
                    Canvas(Modifier.matchParentSize().rotate(placement.bearingDegrees.toFloat())) {
                        val tipY = 0f
                        val baseY = (EDGE_INSET - AT_EDGE_DIAMETER / 2).toPx() + 2.dp.toPx()
                        val half = 7.dp.toPx()
                        val cx = size.width / 2f
                        drawPath(
                            Path().apply {
                                moveTo(cx, tipY + 2.dp.toPx())
                                lineTo(cx - half, baseY)
                                lineTo(cx + half, baseY)
                                close()
                            },
                            color = arrowColor,
                        )
                    }
                    PhotoCircle(
                        thumbnail = thumbnail,
                        diameter = if (thumbnail == null) DOT_DIAMETER else AT_EDGE_DIAMETER,
                        modifier = Modifier.align(Alignment.Center),
                    )
                }
            }
        }
    }
}

/** A white-ringed circle: the thumbnail cropped to it, or a plain primary dot without one. */
@Composable
private fun PhotoCircle(thumbnail: ImageBitmap?, diameter: Dp, modifier: Modifier) {
    val ring = if (thumbnail == null) 2.dp else 3.dp
    val base = modifier
        .size(diameter)
        .shadow(4.dp, CircleShape)
        .clip(CircleShape)
        .border(ring, Color.White, CircleShape)
    if (thumbnail == null) {
        val dot = MaterialTheme.colorScheme.primary
        Box(base.drawBehind { drawCircle(dot) })
    } else {
        Image(
            bitmap = thumbnail,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = base,
        )
    }
}

/** Offsets a [diameter]-sized child so its centre lands on ([x], [y]) dp. */
private fun Modifier.centredAt(x: Double, y: Double, diameter: Dp): Modifier = offset {
    val half = diameter.toPx() / 2f
    IntOffset((x.toFloat() * density - half).roundToInt(), (y.toFloat() * density - half).roundToInt())
}
