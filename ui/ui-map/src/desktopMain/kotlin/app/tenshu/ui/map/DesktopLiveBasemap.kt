package app.tenshu.ui.map

import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.Dp
import app.tenshu.basemap.BasemapBounds
import app.tenshu.basemap.basemapBoundsFromPmtilesHeader
import app.tenshu.ui.theme.spacing
import java.awt.Window
import java.io.File
import java.util.ServiceLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.tenshu.core.common.storage.DesktopAppPaths
import org.tenshu.core.common.util.runCatchingCancellable

/** What a live desktop map is asked to draw. */
sealed interface DesktopBasemapScene {
    data class Route(val route: List<BasemapCoord>, val interactive: Boolean) : DesktopBasemapScene
    data class Point(val center: BasemapCoord) : DesktopBasemapScene
}

/**
 * The live desktop renderer, implemented by `:ui-map-maplibre` and found through [ServiceLoader].
 *
 * ⚠⚠ It is a separate module because MapLibre's JVM artifact is Java 25 bytecode and this module
 * targets 17. Discovery also makes the engine lazy: nothing of MapLibre loads until a map is first
 * composed, which is the condition the memory cost was accepted on (`desktop-basemap-renderer.md` D2).
 */
interface DesktopLiveBasemap {
    fun isAvailable(): Boolean

    /** Whether this window's graphics backend can present the engine's frames. */
    fun canPresentIn(window: Window): Boolean

    /** Unpacks what every map needs, such as the label glyphs. Blocking. */
    fun prepareAssets()

    /** The local `.pmtiles` for this view, or null when no map data covers it. Blocking. */
    fun resolveTiles(regionBundlePath: String?, target: BasemapBounds?): String?

    /** A tile URL the engine reads from [source] on demand, one byte range at a time. */
    fun streamTilesUrl(source: RegionStreamSource): String

    /** Draws [scene]. [content] already carries the OSM credit. A load failure calls [onFailed]. */
    @Composable
    fun Render(
        scene: DesktopBasemapScene,
        tilesUrl: String,
        window: Window,
        modifier: Modifier,
        onFailed: () -> Unit,
        content: @Composable BoxScope.() -> Unit,
    )
}

/** The AWT window a live map presents into. Each map-bearing desktop shell provides its own. */
val LocalBasemapWindow = staticCompositionLocalOf<Window?> { null }

private object DesktopLiveBasemaps {
    /** ⚠ `LinkageError` too: a JVM older than the artifact must fall back, not crash the screen. */
    val current: DesktopLiveBasemap? by lazy {
        runCatching {
            ServiceLoader.load(DesktopLiveBasemap::class.java, DesktopLiveBasemap::class.java.classLoader)
                .firstOrNull()
                ?.takeIf { it.isAvailable() }
        }.getOrNull()
    }
}

/**
 * The live map where one can be drawn, otherwise [NoBasemapSurface]. [noMapOverlay] is what the
 * plain surface draws in the map's place, such as the route line.
 */
@Composable
internal fun LiveOrNoBasemap(
    scene: DesktopBasemapScene,
    target: BasemapBounds?,
    regionBundlePath: String?,
    streamSource: RegionStreamSource?,
    modifier: Modifier,
    height: Dp?,
    noMapOverlay: @Composable BoxScope.() -> Unit,
    content: @Composable BoxScope.() -> Unit,
) {
    val live = DesktopLiveBasemaps.current
    val window = LocalBasemapWindow.current
    if (live == null || window == null || !live.canPresentIn(window)) {
        NoBasemapSurface(modifier = modifier, height = height) {
            noMapOverlay()
            content()
        }
        return
    }

    val streamId = streamSource?.id
    // ⚠ The geometry, not its bounding box: a different route with the same bounds needs other tiles.
    val geometry: Any = when (scene) {
        is DesktopBasemapScene.Route -> scene.route
        is DesktopBasemapScene.Point -> scene.center
    }
    var resolved by remember(regionBundlePath, streamId, geometry) { mutableStateOf(false) }
    var tilesPath by remember(regionBundlePath, streamId, geometry) { mutableStateOf<String?>(null) }
    var failed by remember(regionBundlePath, streamId, geometry) { mutableStateOf(false) }
    LaunchedEffect(live, regionBundlePath, streamId, geometry) {
        tilesPath = withContext(Dispatchers.IO) {
            resolveLiveTiles(live, streamSource, regionBundlePath, target)
        }
        resolved = true
    }

    val path = tilesPath
    if (!resolved || path == null || failed) {
        NoBasemapSurface(
            modifier = modifier,
            height = height,
            data = if (resolved) BasemapData.NotAvailable else BasemapData.Pending,
        ) {
            noMapOverlay()
            content()
        }
        return
    }

    live.Render(
        scene = scene,
        tilesUrl = path,
        window = window,
        modifier = modifier
            .basemapSurfaceSize(height)
            .clip(RoundedCornerShape(MaterialTheme.spacing.m)),
        onFailed = { failed = true },
    ) { OsmDataContent(content) }
}

/**
 * The tile URL for this view: streamed, then downloaded, then the bundled demo.
 *
 * ⚠⚠ Assets are prepared first and separately. The streamed path never reaches [DesktopLiveBasemap.resolveTiles],
 * and a failed extraction (a full disk) must not hide a region that can still draw.
 */
internal suspend fun resolveLiveTiles(
    live: DesktopLiveBasemap,
    streamSource: RegionStreamSource?,
    regionBundlePath: String?,
    target: BasemapBounds?,
): String? {
    runCatchingCancellable { live.prepareAssets() }
    if (streamSource != null && runCatchingCancellable { streamCovers(streamSource, target) }.getOrDefault(false)) {
        return live.streamTilesUrl(streamSource)
    }
    val path = runCatchingCancellable { live.resolveTiles(regionBundlePath, target) }.getOrNull()
    return path?.let { "pmtiles://file://$it" }
}

/**
 * Whether [source] can draw [target].
 *
 * ⚠⚠ The catalog falls back to its *first* region when none covers the point, so without this check
 * a route outside every region would draw empty tiles under an OpenStreetMap credit.
 */
internal suspend fun streamCovers(source: RegionStreamSource, target: BasemapBounds?): Boolean {
    val header = source.readRange(0L, PMTILES_HEADER_BYTES) ?: return false
    val bounds = basemapBoundsFromPmtilesHeader(header)
    return bounds == null || target == null || bounds.intersects(target)
}

/** The bounding box a `.pmtiles` header declares, or null when it cannot be read. */
fun pmtilesBounds(file: File): BasemapBounds? = runCatching {
    file.inputStream().use { basemapBoundsFromPmtilesHeader(it.readNBytes(PMTILES_HEADER_BYTES)) }
}.getOrNull()

/**
 * This app's private, reclaimable map cache.
 *
 * ⚠⚠ Never under [DesktopAppPaths.root]: on a packaged Mac that is the shared App Group, and the tiles an
 * app fetched are a coarse record of where its user looked (A35). `user.home` is the app's own
 * container under the App Sandbox. An explicit data-root override keeps dev and test runs contained.
 */
fun desktopBasemapCacheDir(): File {
    val app = DesktopMapRendererControl.appId()
    val override = System.getProperty(DesktopAppPaths.DIR_PROPERTY) ?: System.getenv(DesktopAppPaths.DIR_ENV)
    return if (override != null) {
        File(override, "caches/$app/basemap")
    } else {
        File(System.getProperty("user.home"), "Library/Caches/app.tenshu.$app/basemap")
    }
}

private const val PMTILES_HEADER_BYTES = 127
