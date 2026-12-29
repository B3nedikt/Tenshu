package app.tenshu.ui.map

import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.unit.Dp
import app.tenshu.basemap.BasemapBounds
import app.tenshu.basemap.basemapBoundsFromPmtilesHeader
import app.tenshu.diagnostics.Diagnostics
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.tenshu.core.common.util.runCatchingCancellable

/**
 * Desktop `actual`: MapLibre with [DesktopBasemapScene.Photos], else [NoBasemapSurface] ("Map not
 * available") where there is no engine or no tiles.
 *
 * ⚠⚠ **MapLibre only.** Unlike [OfflineBasemap] and [RouteBasemap] this never asks the desktop
 * renderer election: an elected Apple Maps user still gets MapLibre here, because Apple Maps is
 * confined to the three heroes and the full-screen route (`ios-apple-maps-option.md` D6).
 *
 * ⚠⚠ **The opening view is never streamed** (`photos-places-map.md` §5, PM-3): the map opens on
 * [installedRegion], [regionBundlePath] or the bundled demo through [DesktopPhotoMapTiles.opening], whose
 * stream source is the constant `null`. [installedRegion] is read through the same private
 * `tenshu-region://` scheme as a stream, but over Control's installed-only read: it never reaches the tile
 * host (`maps-region-delivery.md` §7.2). [streamAfterGesture] is asked only by [PhotoLiveMap], after the user has moved
 * the map. The opening, the latch and the stream gate are [PhotoLiveMap]'s, shared with Android.
 *
 * Until the engine has drawn its first complete frame the map says "Loading map…" ([CoveredUntilFirstFrame]),
 * and the Vulkan device probe is answered off the UI thread first (`photos-places-map.md` §6.1b).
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
    installedRegion: RegionStreamSource?,
    opening: Int,
    onVisibleArea: (PhotoMapArea) -> Unit,
    streamAfterGesture: PhotoMapStreamProvider?,
    onStreaming: (Boolean) -> Unit,
    openOnline: Boolean,
    openOnlineAt: BasemapCoord?,
    onUserTouch: () -> Unit,
    content: @Composable BoxScope.() -> Unit,
) {
    val composedAt = remember { System.nanoTime() }
    val live = DesktopLiveBasemaps.current
    val window = LocalBasemapWindow.current
    if (live == null || window == null) {
        NoBasemapSurface(modifier = modifier, height = height, content = content)
        return
    }
    // ⚠⚠ Off the UI thread: the Windows Vulkan device probe loads every installed graphics driver, and froze the
    // window for ~90 ms on a warm PC (`photos-places-map.md` §6.1b). [canPresentIn] then reads its answer.
    val warmMs by produceState<Long?>(null, live) {
        withContext(Dispatchers.IO) { runCatchingCancellable { live.warmUp() } }
        value = elapsedMs(composedAt)
    }
    val warmed = warmMs
    if (warmed == null) {
        NoBasemapSurface(modifier = modifier, height = height, data = BasemapData.Pending, loading = true, content = content)
        return
    }
    if (!live.canPresentIn(window)) {
        NoBasemapSurface(modifier = modifier, height = height, content = content)
        return
    }
    val tiles = remember(live, regionBundlePath, installedRegion) { DesktopPhotoMapTiles(live, regionBundlePath, installedRegion) }
    var reported by remember { mutableStateOf(false) }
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
        render = { scene, tilesUrl, onFailed, m, c ->
            // The same scene object for the same common scene: a new tile URL restyles the mounted map.
            val desktop = remember(scene) {
                DesktopBasemapScene.Photos(scene.heat, scene.initialCamera, scene.marker, scene.events)
            }
            // Per opening (this lambda runs inside its key): a stream attaching later keeps the map, and so this.
            val mountedAt = remember { System.nanoTime() }
            // The opening's own tiles: a stream attaching under the cover must not relabel its timing.
            val openedOn = remember { tilesUrl }
            CoveredUntilFirstFrame(
                onDrawn = {
                    if (!reported) {
                        reported = true
                        reportFirstFrame(elapsedMs(composedAt), warmed, elapsedMs(mountedAt), tiles.kindOf(openedOn))
                    }
                },
                render = { onFirstFrame, covered -> live.Render(desktop, tilesUrl, window, m, onFailed, onFirstFrame, covered) },
                content = c,
            )
        },
        content = content,
    )
}

internal class DesktopPhotoMapTiles(
    private val live: DesktopLiveBasemap,
    private val regionBundlePath: String?,
    private val installedRegion: RegionStreamSource? = null,
) : PhotoMapTiles {

    /** The tile URL [installedRegion] opened on, and the bounds its header declares (null: unknown). */
    @Volatile private var installedUrl: String? = null

    @Volatile private var installedBounds: BasemapBounds? = null

    /**
     * [installedRegion] where it covers [target], else the downloaded file or the bundled demo.
     *
     * ⚠⚠ `streamSource = null` is a constant: the opening camera is the library's extent (§5). [installedRegion]
     * is no stream: its reads are Control's installed-only `readRegionRange`.
     * ⚠ An installed region whose header cannot be read throws, as a staging copy that failed did: the map is
     * then "Map not available", never a reason to stream the opening ([PhotoLiveMap]).
     */
    override suspend fun opening(target: BasemapBounds?): String? {
        val installed = installedRegion
        if (installed != null) {
            runCatchingCancellable { live.prepareAssets() }
            val header = installed.readRange(0L, PMTILES_HEADER_BYTES)
                ?.takeIf { it.size >= PMTILES_HEADER_BYTES }
                ?: throw IllegalStateException("the installed region's header could not be read")
            val bounds = basemapBoundsFromPmtilesHeader(header)
            if (bounds == null || target == null || bounds.intersects(target)) {
                val url = live.streamTilesUrl(installed)
                installedBounds = bounds
                installedUrl = url
                return url
            }
        }
        return resolveLiveTiles(live, streamSource = null, regionBundlePath = regionBundlePath, target = target)
    }

    override fun covers(tilesUrl: String, point: BasemapCoord): Boolean {
        if (tilesUrl == installedUrl) return installedBounds?.intersects(point.asBounds()) ?: true
        val path = tilesUrl.removePrefix(FILE_TILES_PREFIX)
        // ⚠⚠ A stream covers what its header said when [stream] read it, never everywhere: a regional stream
        // must give way to the world when the user moves off it (`photos-places-map.md` §6.7).
        if (path == tilesUrl) return streamHeaders[tilesUrl]?.covers(point.asBounds()) ?: true
        val bounds = pmtilesBounds(File(path)) ?: return true
        return bounds.intersects(point.asBounds())
    }

    /** For the diagnostics line: which kind of tiles [tilesUrl] is. Never a path or a region. */
    fun kindOf(tilesUrl: String): String = when {
        tilesUrl.startsWith(FILE_TILES_PREFIX) -> "file"
        tilesUrl == installedUrl -> "installed"
        else -> "stream"
    }

    override suspend fun stream(source: RegionStreamSource, point: BasemapCoord): String? {
        val header = readStreamHeader(source) ?: throw IllegalStateException("the stream's header could not be read")
        if (!header.covers(point.asBounds())) return null
        return live.streamTilesUrl(source).also { streamHeaders[it] = header }
    }

    /** What each stream [stream] answered declares it covers, by tile URL. */
    private val streamHeaders = java.util.concurrent.ConcurrentHashMap<String, StreamHeader>()

    private companion object {
        const val FILE_TILES_PREFIX = "pmtiles://file://"
    }
}

private fun BasemapCoord.asBounds() = BasemapBounds(latitude, longitude, latitude, longitude)

private fun elapsedMs(since: Long) = (System.nanoTime() - since) / 1_000_000

/**
 * One line per places map in the app's diagnostics log: how long its first complete frame took, so a slow open on
 * someone's PC can be split up without a dev build. ⚠ Never a path, region or coordinate: only the kind of tiles.
 */
private fun reportFirstFrame(totalMs: Long, warmMs: Long, drawMs: Long, source: String) {
    Diagnostics.i(
        tag = "placesmap",
        message = "first map frame after $totalMs ms: device check done at $warmMs ms, $source tiles read and drawn in $drawMs ms",
        code = "places_map_first_frame",
    )
}

