package app.tenshu.ui.map

import android.content.Context
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.intl.Locale
import androidx.compose.ui.unit.Dp
import app.tenshu.basemap.BasemapBounds
import app.tenshu.basemap.labelLanguageFor
import app.tenshu.basemap.mapPalette
import app.tenshu.basemap.photoHeatmapStyleJson
import java.io.File
import org.maplibre.compose.camera.CameraPosition
import org.maplibre.compose.interaction.GestureOptions
import org.maplibre.compose.map.MaplibreMap
import org.maplibre.compose.map.rememberMapState
import org.maplibre.compose.style.StyleLoadState
import org.maplibre.compose.style.BaseStyle
import org.maplibre.spatialk.geojson.Position

/**
 * Android `actual` (`photos-places-map.md` PM-4, §6.4): MapLibre Native with the photo heat map in the
 * style and the one marker ([PhotoMarkerLayer]) as a Compose overlay over it, so a change of [current]
 * recomposes the overlay and never the map (PM-D5).
 *
 * The opening, the user's moves and the stream are [PhotoLiveMap]'s, the same code the desktop runs:
 *  - **Opening:** [regionBundlePath] when it covers the points, else the bundled demo when it does,
 *    else "Map not available" ([AndroidPhotoMapTiles.opening]). ⚠⚠ Never a stream, and never
 *    `buildStreamedPartial`: that prefetches the first camera's tiles, which here is the library's
 *    extent (§5).
 *  - **Moves:** [trackPhotoMapUserMoves] marks a [PhotoMapGestureLatch] on a drag, a pinch, a double
 *    tap or the edge marker's tap, and [ReportPhotoMapUserMoves] reports a camera only once it has
 *    settled somewhere other than where it was before the input. The opening camera never reports.
 *  - **Stream:** after such a move, where the archive drawn has nothing at the view's centre, the
 *    gate asks [streamAfterGesture] ([PhotoStreamGate] bounds how often) and swaps the style's tile URL
 *    to [PhotoMapStreams]. ⚠⚠ The swap keeps the map: `rememberMapState` keeps one state per runtime and
 *    applies a new base style with the camera where the user left it (maplibre-compose 0.20.0, the
 *    same code path as the desktop's).
 *
 * Where there are no tiles it draws [NoBasemapSurface], not the schematic: invented streets under
 * real photo locations would be a false map.
 */
@Composable
actual fun PhotoPlacesBasemap(
    points: List<BasemapCoord>,
    current: BasemapCoord?,
    currentThumbnail: ImageBitmap?,
    modifier: Modifier,
    height: Dp?,
    initialCamera: BasemapCoord?,
    regionBundlePath: String?,
    @Suppress("UNUSED_PARAMETER") installedRegion: RegionStreamSource?, // the desktop's; Android stages instead
    opening: Int,
    onVisibleArea: (PhotoMapArea) -> Unit,
    streamAfterGesture: PhotoMapStreamProvider?,
    onStreaming: (Boolean) -> Unit,
    openOnline: Boolean,
    openOnlineAt: BasemapCoord?,
    onUserTouch: () -> Unit,
    content: @Composable BoxScope.() -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val tiles = remember(context, regionBundlePath) { AndroidPhotoMapTiles(context, regionBundlePath) }
    PhotoLiveMap(
        points = points,
        current = current,
        currentThumbnail = currentThumbnail,
        modifier = modifier,
        height = height,
        initialCamera = initialCamera,
        opening = opening,
        onVisibleArea = onVisibleArea,
        streamAfterGesture = streamAfterGesture,
        onStreaming = onStreaming,
        openOnline = openOnline,
        openOnlineAt = openOnlineAt,
        onUserTouch = onUserTouch,
        tiles = tiles,
        render = { scene, tilesUrl, onFailed, m, c -> AndroidPhotoMap(scene, tilesUrl, onFailed, m, c) },
        content = content,
    )
}

/**
 * The tiles behind the Android photo map. ⚠⚠ [opening] reads only files on this device; [stream] is
 * reached only through [PhotoStreamGate], after a user's move.
 */
internal class AndroidPhotoMapTiles(
    context: Context,
    private val regionBundlePath: String?,
) : PhotoMapTiles {
    private val context = context.applicationContext

    // What the opening archive covers, read once on IO by [opening]: [covers] runs on main.
    @Volatile private var openedBounds: Pair<String, BasemapBounds?>? = null

    override suspend fun opening(target: BasemapBounds?): String? {
        // ⚠ An installed region elsewhere would draw empty tiles under an OSM credit: the desktop's rule.
        val region = regionBundlePath?.takeIf { path ->
            val file = File(path)
            val bounds = if (file.isFile) pmtilesBounds(file) else null
            file.isFile && (bounds == null || target == null || bounds.intersects(target))
        }
        val path = resolveTilePath(context, regionBundlePath = region, target = target) ?: return null
        openedBounds = path to pmtilesBounds(File(path))
        return "$FILE_TILES_PREFIX$path"
    }

    override fun covers(tilesUrl: String, point: BasemapCoord): Boolean {
        val path = tilesUrl.removePrefix(FILE_TILES_PREFIX)
        // ⚠⚠ A stream covers what its header said when [stream] read it, never everywhere: a regional stream
        // must give way to the world when the user moves off it (`photos-places-map.md` §6.7).
        if (path == tilesUrl) return streamHeaders[tilesUrl]?.covers(point.asBounds()) ?: true
        val opened = openedBounds
        val bounds = (if (opened?.first == path) opened.second else null) ?: return true
        return bounds.intersects(point.asBounds())
    }

    /** What each stream [stream] answered declares it covers, by tile URL. */
    private val streamHeaders = java.util.concurrent.ConcurrentHashMap<String, StreamHeader>()

    // ⚠⚠ Equal by the region alone: the map's camera is saved under a key that includes this seam, so
    // an activity recreated on the same layout keeps the user's camera only if the new seam is equal.
    override fun equals(other: Any?): Boolean =
        other is AndroidPhotoMapTiles && other.regionBundlePath == regionBundlePath

    override fun hashCode(): Int = regionBundlePath.hashCode()

    override suspend fun stream(source: RegionStreamSource, point: BasemapCoord): String? {
        val header = readStreamHeader(source) ?: throw IllegalStateException("the stream's header could not be read")
        if (!header.covers(point.asBounds())) return null
        return PhotoMapStreams.urlFor(source).also { streamHeaders[it] = header }
    }

    private companion object {
        const val FILE_TILES_PREFIX = "pmtiles://file://"
    }
}

private fun BasemapCoord.asBounds() = BasemapBounds(latitude, longitude, latitude, longitude)

/** MapLibre Native drawing one [scene] at [tilesUrl]: a new URL restyles this map, it never makes a new one. */
@Composable
private fun AndroidPhotoMap(
    scene: PhotoMapScene,
    tilesUrl: String,
    onFailed: () -> Unit,
    modifier: Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val dark = isSystemInDarkTheme()
    val palette = mapPalette(dark = dark)
    val heatColor = MaterialTheme.colorScheme.primary.hex()
    val labelLanguage = labelLanguageFor(Locale.current.language)
    val style = remember(dark, tilesUrl, scene.heat, heatColor, labelLanguage) {
        BaseStyle.Json(photoHeatmapStyleJson(palette, tilesUrl, scene.heat, heatColor, labelLanguage))
    }
    // ⚠⚠ The photo map's only notion of "the user moved it": the list follows, and a stream may attach,
    // only after this latch has seen a drag, pinch or double tap and the camera then moved.
    val latch = remember { PhotoMapGestureLatch { scene.events.onUserTouch() } }

    BoxWithConstraints(modifier = modifier.trackPhotoMapUserMoves(latch), contentAlignment = Alignment.Center) {
        // ⚠⚠ Keyed on what the caller asked for alone: `initialCameraPosition` is honoured once, and
        // nothing the scene is handed later (points, the current photo, a stream) may produce a new one.
        val camera = remember(scene.initialCamera) {
            val opening = photoMapOpeningCamera(scene.heat, scene.initialCamera, maxWidth.value.toDouble(), maxHeight.value.toDouble())
            CameraPosition(
                center = Position(longitude = opening.centerLongitude, latitude = opening.centerLatitude),
                zoom = opening.zoom,
            )
        }
        val mapState = rememberMapState(
            runtime = remember(context) { PhotoMapRuntime.get(context) },
            baseStyle = style,
            initialCameraPosition = camera,
        )
        val loadState = mapState.style.loadState
        LaunchedEffect(loadState) { if (loadState is StyleLoadState.Failed) onFailed() }

        // Pan and zoom only: the marker projection assumes north-up and flat (PhotoMarkerGeometry).
        val gestures = remember {
            GestureOptions(GestureOptions.Standard) {
                rotate { enabled = false }
                pitch { enabled = false }
            }
        }
        MaplibreMap(
            modifier = Modifier.matchParentSize(),
            state = mapState,
            renderOptions = AndroidMapRenderOptions,
            gestureOptions = gestures,
            overlay = {},
        )
        val readCamera = {
            val c = mapState.cameraPosition
            PhotoMapCamera(c.center.latitude, c.center.longitude, c.zoom)
        }
        // ⚠⚠ Only a camera the latch lets through is reported: never the opening one (§5).
        ReportPhotoMapUserMoves(
            latch = latch,
            camera = readCamera,
            widthDp = maxWidth.value.toDouble(),
            heightDp = maxHeight.value.toDouble(),
            onUserCamera = { moved, w, h -> scene.events.onUserCamera(moved, w, h) },
        )
        // Read-only on the camera; the one write is the user's tap on the edge marker.
        PhotoMarkerLayer(
            current = scene.marker.current,
            thumbnail = scene.marker.thumbnail,
            camera = readCamera,
            onPanTo = { next ->
                // ⚠ The one input that moves the map to a library place by construction: threat model §8.18.
                latch.onUserInput()
                mapState.moveCamera(
                    mapState.cameraPosition.copy(
                        center = Position(longitude = next.centerLongitude, latitude = next.centerLatitude),
                    ).toCameraUpdate(),
                )
            },
        )
        BasemapLoadingOverlay(phase = loadState.toBasemapLoadPhase(), palette = palette)
        content()
    }
}
