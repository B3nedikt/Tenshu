@file:OptIn(org.maplibre.compose.util.ExperimentalMaplibreComposeApi::class)

package app.tenshu.ui.map.desktop

import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.text.intl.Locale
import app.tenshu.basemap.BasemapBounds
import app.tenshu.basemap.BasemapSource
import app.tenshu.basemap.fileGlyphsUrl
import app.tenshu.basemap.labelLanguageFor
import app.tenshu.basemap.mapPalette
import app.tenshu.basemap.offlineBasemapStyleJson
import app.tenshu.basemap.resolveBasemapSource
import app.tenshu.basemap.routeBasemapStyleJson
import app.tenshu.basemap.routeCameraFrame
import app.tenshu.macos.MacScrollMonitor
import app.tenshu.ui.map.DesktopBasemapScene
import app.tenshu.ui.map.DesktopLiveBasemap
import app.tenshu.ui.map.RegionStreamSource
import app.tenshu.ui.map.desktopBasemapCacheDir
import app.tenshu.ui.map.pmtilesBounds
import java.awt.Window
import java.io.File
import kotlinx.io.files.Path
import org.maplibre.compose.camera.CameraPosition
import org.maplibre.compose.desktop.ProvideMapPresentationHost
import org.maplibre.compose.desktop.rememberAwtComposeMapPresentationHost
import org.maplibre.compose.interaction.MapInteractions
import org.maplibre.compose.map.MapRuntime
import org.maplibre.compose.map.MapUiOptions
import org.maplibre.compose.map.MaplibreMap
import org.maplibre.compose.map.createMapRuntime
import org.maplibre.compose.map.rememberMapState
import org.maplibre.compose.map.StyleLoadState
import org.maplibre.compose.style.BaseStyle
import org.jetbrains.skiko.GraphicsApi
import org.maplibre.spatialk.geojson.Position
import org.tenshu.core.common.storage.DesktopAppPaths

/**
 * MapLibre over device-local PMTiles.
 *
 * ⚠⚠ **Offline is a property of the style, not of the engine.** MapLibre has a working HTTP stack and
 * `rememberMapState` defaults to a remote demo style, so every map here passes our style and the
 * runtime an explicit cache file. Never call the defaulted overloads.
 */
class MapLibreDesktopBasemap internal constructor(
    private val assetsRoot: () -> File,
) : DesktopLiveBasemap {

    /** The `ServiceLoader` entry point. */
    constructor() : this({ File(DesktopAppPaths.root(), "basemap/assets") })

    private val assets by lazy { BundledBasemapAssets(assetsRoot()) }

    private val streams = RegionStreamResources()

    /** Created on first use and kept: closing it measured no memory saving. */
    private val runtime: MapRuntime? by lazy {
        runCatching {
            val cache = File(desktopBasemapCacheDir(), "maplibre-cache.db")
            cache.parentFile.mkdirs()
            createMapRuntime {
                cacheFile = Path(cache.absolutePath)
                resourceProvider = streams
            }
        }.getOrNull()
    }

    override fun isAvailable(): Boolean =
        System.getProperty("os.name").orEmpty().startsWith("Mac", ignoreCase = true) &&
            System.getProperty("os.arch") == "aarch64" &&
            Runtime.version().feature() >= MINIMUM_JAVA

    /** A non-Metal Skia layer cannot present the engine and reports no style failure, only a blank map. */
    override fun canPresentIn(window: Window): Boolean =
        (window as? ComposeWindow)?.renderApi == GraphicsApi.METAL

    override fun prepareAssets() = assets.ensure()

    override fun streamTilesUrl(source: RegionStreamSource): String = streams.urlFor(source)

    override fun resolveTiles(regionBundlePath: String?, target: BasemapBounds?): String? {
        runCatching { assets.ensure() }
        // ⚠ The installed-region fallback can name a region elsewhere: empty tiles must not get a credit.
        val region = regionBundlePath?.takeIf { path ->
            val file = File(path)
            val bounds = if (file.isFile) pmtilesBounds(file) else null
            file.isFile && (bounds == null || target == null || bounds.intersects(target))
        }
        val demoAvailable = assets.archive.isFile
        return when (
            val source = resolveBasemapSource(
                regionBundlePath = region,
                regionBundleExists = region != null,
                bundledDemoAvailable = demoAvailable,
                demoBounds = if (demoAvailable) assets.archiveBounds() else null,
                target = target,
            )
        ) {
            is BasemapSource.Region -> source.path
            BasemapSource.BundledDemo -> assets.archive.absolutePath
            BasemapSource.Schematic -> null
        }
    }

    @Composable
    override fun Render(
        scene: DesktopBasemapScene,
        tilesUrl: String,
        window: Window,
        modifier: Modifier,
        onFailed: () -> Unit,
        content: @Composable BoxScope.() -> Unit,
    ) {
        val engine = runtime
        if (engine == null) {
            LaunchedEffect(Unit) { onFailed() }
            return
        }
        val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
        val routeColor = MaterialTheme.colorScheme.primary
        val language = labelLanguageFor(Locale.current.language)
        val style = remember(scene, tilesUrl, dark, routeColor, language) {
            val palette = mapPalette(dark = dark)
            val glyphs = fileGlyphsUrl("file://${assets.glyphs.absolutePath}")
            BaseStyle.Json(
                when (scene) {
                    is DesktopBasemapScene.Route -> routeBasemapStyleJson(
                        palette, tilesUrl, scene.route, routeColor.hex(), language, glyphs,
                    )
                    is DesktopBasemapScene.Point -> offlineBasemapStyleJson(palette, tilesUrl, language, glyphs)
                },
            )
        }
        val interactive = (scene as? DesktopBasemapScene.Route)?.interactive == true

        ProvideMapPresentationHost(rememberAwtComposeMapPresentationHost(window)) {
            val pinchAnchor = remember { PinchAnchor() }
            val trackedModifier = if (interactive) modifier.trackPinchAnchor(pinchAnchor, window) else modifier
            BoxWithConstraints(modifier = trackedModifier, contentAlignment = Alignment.Center) {
                val camera = remember(scene, maxWidth, maxHeight) {
                    when (scene) {
                        is DesktopBasemapScene.Route -> {
                            val frame = routeCameraFrame(scene.route, maxWidth.value.toDouble(), maxHeight.value.toDouble())
                            CameraPosition(
                                center = Position(longitude = frame.centerLongitude, latitude = frame.centerLatitude),
                                zoom = frame.zoom,
                            )
                        }
                        is DesktopBasemapScene.Point -> CameraPosition(
                            center = Position(longitude = scene.center.longitude, latitude = scene.center.latitude),
                            zoom = scene.center.zoom,
                        )
                    }
                }
                val state = rememberMapState(runtime = engine, baseStyle = style, initialCameraPosition = camera)
                val load = state.style.loadState
                LaunchedEffect(load) { if (load is StyleLoadState.Failed) onFailed() }
                if (interactive) {
                    val density = LocalDensity.current.density
                    val width by rememberUpdatedState(maxWidth.value.toDouble())
                    val height by rememberUpdatedState(maxHeight.value.toDouble())
                    DisposableEffect(window, state, density) {
                        val pinch = MacPinchGesture.attach(window) { magnification ->
                            val cursor = pinchAnchor.position ?: return@attach
                            val current = state.cameraPosition
                            val next = pinchedCamera(
                                latitude = current.center.latitude,
                                longitude = current.center.longitude,
                                zoom = current.zoom,
                                magnification = magnification,
                                anchorDx = cursor.x / density - width / 2.0,
                                anchorDy = cursor.y / density - height / 2.0,
                                maxZoom = MAX_PINCH_ZOOM,
                            )
                            state.setCameraPosition(
                                current.copy(
                                    center = Position(longitude = next.longitude, latitude = next.latitude),
                                    zoom = next.zoom,
                                ),
                            )
                        }
                        pinchAnchor.windowHandle = (window as? ComposeWindow)?.windowHandle ?: 0L
                        val panBase = PanCameraBase()
                        val trackpad = MacTrackpadPan(
                            windowHandle = { pinchAnchor.windowHandle },
                            dpPerPoint = {
                                (window.graphicsConfiguration?.defaultTransform?.scaleX ?: density.toDouble()) / density
                            },
                            onGestureStart = panBase::reset,
                        ) { dx, dy ->
                            val current = state.cameraPosition
                            val center = panBase.next(
                                latitude = current.center.latitude,
                                longitude = current.center.longitude,
                                zoom = current.zoom,
                                dxDp = dx,
                                dyDp = dy,
                            ) ?: return@MacTrackpadPan
                            state.setCameraPosition(
                                current.copy(center = Position(longitude = center.longitude, latitude = center.latitude)),
                            )
                        }
                        // Null when AppKit cannot be reached: scrolling then stays the library's zoom.
                        val scroll = MacScrollMonitor.add(trackpad)
                        pinchAnchor.trackpad = trackpad.takeIf { scroll != null }
                        onDispose {
                            pinch?.close()
                            pinchAnchor.trackpad = null
                            scroll?.close()
                            trackpad.close()
                        }
                    }
                }
                val interactions = remember(interactive) {
                    if (interactive) {
                        MapInteractions(MapInteractions.Standard) {
                            camera {
                                rotate { enabled = false }
                                pitch { enabled = false }
                            }
                        }
                    } else {
                        MapInteractions.None
                    }
                }
                MaplibreMap(
                    modifier = Modifier.matchParentSize(),
                    state = state,
                    interactions = interactions,
                    uiOptions = if (interactive) MapUiOptions.Standard else MapUiOptions.None,
                    overlay = {},
                )
                content()
            }
        }
    }

    /** Where the cursor is over this map (a pinch reports no position), and who owns its scrolling. */
    private class PinchAnchor {
        var position: Offset? = null

        @Volatile var windowHandle: Long = 0L

        var trackpad: MacTrackpadPan? = null
    }

    private fun Modifier.trackPinchAnchor(anchor: PinchAnchor, window: Window): Modifier = pointerInput(anchor) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                anchor.position = if (event.type == PointerEventType.Exit) null else event.changes.firstOrNull()?.position
                when (event.type) {
                    // A window's native handle can change when it is re-shown.
                    PointerEventType.Enter -> anchor.windowHandle = (window as? ComposeWindow)?.windowHandle ?: 0L
                    PointerEventType.Press -> anchor.trackpad?.interrupt()
                    // Initial pass: the library's scroll-to-zoom sees this consumed and stands down.
                    PointerEventType.Scroll -> if (anchor.trackpad?.claimScroll() == true) {
                        event.changes.forEach { it.consume() }
                    }
                }
            }
        }
    }

    private fun androidx.compose.ui.graphics.Color.hex(): String = "#%06X".format(toArgb() and 0xFFFFFF)

    private companion object {
        /** The engine's binding uses `java.lang.foreign`, final in 22. */
        const val MINIMUM_JAVA = 22

        /** MapLibre's default ceiling, so a pinch reaches as far as scrolling does. */
        const val MAX_PINCH_ZOOM = 22.0
    }
}
