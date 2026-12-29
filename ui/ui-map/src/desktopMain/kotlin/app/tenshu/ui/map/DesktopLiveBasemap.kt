package app.tenshu.ui.map

import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.Dp
import app.tenshu.basemap.BasemapBounds
import app.tenshu.basemap.HeatPoint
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

    /**
     * The photo places map (`photos-places-map.md` PM-1): [heat] in the style, [marker] as an overlay.
     * Always pannable and zoomable, north-up.
     *
     * ⚠⚠ [marker] and [events] are compared by identity: the current photo lives in the marker's
     * snapshot state, *outside* this scene's equality, so moving the circle never yields a new scene —
     * and so never a new style, tile lookup or camera (PM-D5).
     */
    data class Photos(
        val heat: List<HeatPoint>,
        val initialCamera: BasemapCoord?,
        val marker: PhotoMarker,
        val events: PhotoMapEvents = PhotoMapEvents(),
    ) : DesktopBasemapScene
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

    /**
     * Answers ahead of time what [canPresentIn] would otherwise work out on the UI thread, such as the Windows
     * Vulkan device probe, which loads every installed graphics driver. Blocking: call it off the UI thread.
     * After it, [canPresentIn] is a field read. Nothing is drawn and no map data is read.
     */
    fun warmUp() {}

    /** Unpacks what every map needs, such as the label glyphs. Blocking. */
    fun prepareAssets()

    /** The local `.pmtiles` for this view, or null when no map data covers it. Blocking. */
    fun resolveTiles(regionBundlePath: String?, target: BasemapBounds?): String?

    /** A tile URL the engine reads from [source] on demand, one byte range at a time. */
    fun streamTilesUrl(source: RegionStreamSource): String

    /**
     * Draws [scene]. [content] already carries the OSM credit. A load failure calls [onFailed].
     *
     * [onFirstFrame] is called once per mount, when the engine has drawn its first complete frame (every tile
     * in view read), or has been drawing for a while without one ([MAP_FIRST_FRAME_GRACE_MS]). Until then the
     * caller covers the map with [MapLoading]: before it the engine shows nothing, or its background colour.
     * ⚠ A new [tilesUrl] for a mounted map (a stream attaching) is no new mount and calls nothing.
     */
    @Composable
    fun Render(
        scene: DesktopBasemapScene,
        tilesUrl: String,
        window: Window,
        modifier: Modifier,
        onFailed: () -> Unit,
        onFirstFrame: () -> Unit,
        content: @Composable BoxScope.() -> Unit,
    )
}

/** The AWT window a live map presents into. Each map-bearing desktop shell provides its own. */
val LocalBasemapWindow = staticCompositionLocalOf<Window?> { null }

internal object DesktopLiveBasemaps {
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
        // ⚠ The extent, not the heat: new points in the same area restyle the map but must not reopen
        // it (a reopened map is a new camera). Never the marker.
        is DesktopBasemapScene.Photos -> target ?: Unit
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
            loading = !resolved,
        ) {
            noMapOverlay()
            content()
        }
        return
    }

    CoveredUntilFirstFrame(
        render = { onFirstFrame, covered ->
            live.Render(
                scene = scene,
                tilesUrl = path,
                window = window,
                modifier = modifier
                    .basemapSurfaceSize(height)
                    .clip(RoundedCornerShape(MaterialTheme.spacing.m)),
                onFailed = { failed = true },
                onFirstFrame = onFirstFrame,
                content = covered,
            )
        },
    ) { OsmDataContent(content) }
}

/**
 * A live map that says it is loading until it has drawn (`photos-places-map.md` §6.1b): [render] draws the map
 * and calls its `onFirstFrame` ([DesktopLiveBasemap.Render]); until then [MapLoading] covers the map, under
 * [content], so the words and offers a caller draws over the map are there while it loads. [onDrawn] is called
 * once, with the first frame.
 *
 * ⚠ The state lives as long as this call does: a caller that remounts the map for new tiles drops it with the
 * map, and one that restyles the mounted map (a stream attaching) keeps it, so a restyle shows no cover.
 */
@Composable
internal fun CoveredUntilFirstFrame(
    onDrawn: () -> Unit = {},
    render: @Composable (onFirstFrame: () -> Unit, content: @Composable BoxScope.() -> Unit) -> Unit,
    content: @Composable BoxScope.() -> Unit,
) {
    var drawn by remember { mutableStateOf(false) }
    val reportDrawn by rememberUpdatedState(onDrawn)
    render(
        {
            if (!drawn) {
                drawn = true
                reportDrawn()
            }
        },
    ) {
        if (!drawn) MapLoading()
        CompositionLocalProvider(LocalLiveMapDrawn provides drawn) { content() }
    }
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
 * This app's private, reclaimable map cache.
 *
 * ⚠⚠ Never under [DesktopAppPaths.root]: on a packaged Mac that is the shared App Group, and the tiles an
 * app fetched are a coarse record of where its user looked (A35). `user.home` is the app's own
 * container under the App Sandbox. On Linux it is the XDG cache. On Windows it is `%LOCALAPPDATA%`, never
 * the shared `~\.tenshu`: a packaged (MSIX) app's writes there are redirected into its own package, so no
 * other app reads them and uninstalling removes them. An explicit data-root override keeps dev and test
 * runs contained.
 */
fun desktopBasemapCacheDir(): File = basemapCacheDir(
    app = DesktopMapRendererControl.appId(),
    override = System.getProperty(DesktopAppPaths.DIR_PROPERTY) ?: System.getenv(DesktopAppPaths.DIR_ENV),
    os = System.getProperty("os.name").orEmpty(),
    home = System.getProperty("user.home"),
    xdgCacheHome = System.getenv("XDG_CACHE_HOME"),
    localAppData = System.getenv("LOCALAPPDATA"),
)

internal fun basemapCacheDir(
    app: String,
    override: String?,
    os: String,
    home: String,
    xdgCacheHome: String?,
    localAppData: String? = null,
): File = when {
    override != null -> File(override, "caches/$app/basemap")
    os.startsWith("Linux", ignoreCase = true) ->
        // XDG: a relative value is invalid and must be ignored.
        File(xdgCacheHome?.takeIf { it.startsWith("/") } ?: "$home/.cache", "app.tenshu.$app/basemap")
    os.startsWith("Windows", ignoreCase = true) ->
        File(File(localAppData?.takeIf { it.isNotBlank() } ?: File(home, "AppData/Local").path, "Tenshu"), "app.tenshu.$app/basemap")
    else -> File(home, "Library/Caches/app.tenshu.$app/basemap")
}

