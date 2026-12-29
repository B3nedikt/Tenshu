@file:OptIn(org.maplibre.compose.ExperimentalMaplibreComposeApi::class)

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
import app.tenshu.basemap.photoHeatmapStyleJson
import app.tenshu.basemap.resolveBasemapSource
import app.tenshu.basemap.routeBasemapStyleJson
import app.tenshu.basemap.routeCameraFrame
import app.tenshu.macos.MacScrollMonitor
import app.tenshu.ui.map.DesktopBasemapScene
import app.tenshu.ui.map.DesktopLiveBasemap
import app.tenshu.ui.map.PhotoMapCamera
import app.tenshu.ui.map.PhotoMapGestureLatch
import app.tenshu.ui.map.ReportPhotoMapUserMoves
import app.tenshu.ui.map.trackPhotoMapUserMoves
import app.tenshu.ui.map.PhotoMarkerLayer
import app.tenshu.ui.map.photoMapOpeningCamera
import app.tenshu.ui.map.RegionStreamSource
import app.tenshu.ui.map.desktopBasemapCacheDir
import app.tenshu.ui.map.pmtilesBounds
import java.awt.Window
import java.io.File
import kotlinx.io.files.Path
import org.maplibre.compose.camera.CameraPosition
import org.maplibre.compose.interaction.GestureOptions
import kotlinx.coroutines.flow.mapNotNull
import org.maplibre.compose.map.MapEvent
import org.maplibre.compose.map.MapRuntime
import org.maplibre.compose.map.RenderStats
import app.tenshu.ui.map.MapFrameSignal
import app.tenshu.ui.map.awaitFirstMapFrame
import org.maplibre.compose.map.MaplibreMap
import org.maplibre.compose.map.ProvideDesktopMapPresentationHost
import org.maplibre.compose.map.RenderBackend
import org.maplibre.compose.map.RenderOptions
import org.maplibre.compose.map.createMapRuntime
import org.maplibre.compose.map.rememberDesktopAwtMapPresentationHost
import org.maplibre.compose.map.rememberMapState
import org.maplibre.compose.style.BaseStyle
import org.maplibre.compose.style.StyleLoadState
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

    /** The backend the window presents with ([MapLibreDesktopHost.renderBackend]); 0.22 picks per map. */
    private val desktopRenderOptions by lazy {
        val backend = MapLibreDesktopHost.current().renderBackend()
        if (backend == null) RenderOptions.Standard else RenderOptions(RenderOptions.Standard) { renderBackend = backend }
    }

    /** Created on first use and kept: closing it measured no memory saving. */
    private val runtime: MapRuntime? by lazy {
        runCatching {
            // A packaged app names its staged engine library; a dev run extracts it from the runtime jar.
            StagedMapLibreNative.load()
            val cache = File(desktopBasemapCacheDir(), "maplibre-cache.db")
            cache.parentFile.mkdirs()
            createMapRuntime {
                cacheFile = Path(cache.absolutePath)
                resourceProvider = streams
            }
        }.getOrNull()
    }

    override fun isAvailable(): Boolean = MapLibreDesktopHost.current().rendersHere()

    /**
     * The window can present the map, and on Windows there is a Vulkan device to draw it with: without one the
     * engine fails silently into an empty map ([WindowsVulkanProbe]).
     */
    override fun canPresentIn(window: Window): Boolean {
        val host = MapLibreDesktopHost.current()
        return host.presentsInto((window as? ComposeWindow)?.renderApi) &&
            (host.renderBackend() != RenderBackend.Vulkan || WindowsVulkanProbe.hasDevice)
    }

    /** The Vulkan probe, answered once off the UI thread so [canPresentIn] only reads it. */
    override fun warmUp() {
        if (MapLibreDesktopHost.current().renderBackend() == RenderBackend.Vulkan) WindowsVulkanProbe.hasDevice
    }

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
        onFirstFrame: () -> Unit,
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
                    is DesktopBasemapScene.Photos -> photoHeatmapStyleJson(
                        palette, tilesUrl, scene.heat, routeColor.hex(), language, glyphs,
                    )
                },
            )
        }
        val interactive = when (scene) {
            is DesktopBasemapScene.Route -> scene.interactive
            is DesktopBasemapScene.Point -> false
            is DesktopBasemapScene.Photos -> true
        }
        // ⚠⚠ The photo map's opening camera is keyed on what the caller asked for, never on its heat or
        // the window size: a resize or a restyle must not re-frame it (PM-D5).
        val cameraKey: Any = if (scene is DesktopBasemapScene.Photos) scene.initialCamera ?: Unit else scene

        ProvideDesktopMapPresentationHost(rememberDesktopAwtMapPresentationHost(window)) {
            val pinchAnchor = remember { PinchAnchor() }
            // ⚠⚠ The photo map's only notion of "the user moved it" (`photos-places-map.md` PM-3): the list
            // follows, and a stream may attach, only after this latch has seen a drag, scroll or pinch.
            val latch = remember { PhotoMapGestureLatch { (scene as? DesktopBasemapScene.Photos)?.events?.onUserTouch?.invoke() } }
            val pinchTracked = if (interactive) modifier.trackPinchAnchor(pinchAnchor, window) else modifier
            val trackedModifier = if (scene is DesktopBasemapScene.Photos) pinchTracked.trackPhotoMapUserMoves(latch) else pinchTracked
            BoxWithConstraints(modifier = trackedModifier, contentAlignment = Alignment.Center) {
                val camera = remember(cameraKey, if (scene is DesktopBasemapScene.Photos) Unit else maxWidth to maxHeight) {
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
                        is DesktopBasemapScene.Photos -> {
                            val opening = photoMapOpeningCamera(
                                scene.heat, scene.initialCamera, maxWidth.value.toDouble(), maxHeight.value.toDouble(),
                            )
                            CameraPosition(
                                center = Position(longitude = opening.centerLongitude, latitude = opening.centerLatitude),
                                zoom = opening.zoom,
                            )
                        }
                    }
                }
                val state = rememberMapState(runtime = engine, baseStyle = style, initialCameraPosition = camera)
                val load = state.style.loadState
                LaunchedEffect(load) { if (load is StyleLoadState.Failed) onFailed() }
                // ⚠ Subscribed as the map is composed: the engine's events are not replayed, and its first frame
                // comes hundreds of milliseconds after this effect starts.
                val firstFrame by rememberUpdatedState(onFirstFrame)
                LaunchedEffect(state) {
                    awaitFirstMapFrame(state.events.mapNotNull { it.frameSignal() })
                    firstFrame()
                }
                if (interactive) {
                    val density = LocalDensity.current.density
                    val width by rememberUpdatedState(maxWidth.value.toDouble())
                    val height by rememberUpdatedState(maxHeight.value.toDouble())
                    DisposableEffect(window, state, density) {
                        val pinch = MacPinchGesture.attach(window) { magnification ->
                            val cursor = pinchAnchor.position ?: return@attach
                            latch.onUserInput()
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
                            state.moveCamera(
                                current.copy(
                                    center = Position(longitude = next.longitude, latitude = next.latitude),
                                    zoom = next.zoom,
                                ).toCameraUpdate(),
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
                            latch.onUserInput()
                            val current = state.cameraPosition
                            val center = panBase.next(
                                latitude = current.center.latitude,
                                longitude = current.center.longitude,
                                zoom = current.zoom,
                                dxDp = dx,
                                dyDp = dy,
                            ) ?: return@MacTrackpadPan
                            state.moveCamera(
                                current.copy(center = Position(longitude = center.longitude, latitude = center.latitude))
                                    .toCameraUpdate(),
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
                // ⚠⚠ Since 0.22 camera gestures are `gestureOptions` alone; `MapInteractions` only reports clicks.
                val gestures = remember(interactive) {
                    if (interactive) {
                        GestureOptions(GestureOptions.Standard) {
                            rotate { enabled = false }
                            pitch { enabled = false }
                        }
                    } else {
                        GestureOptions.None
                    }
                }
                MaplibreMap(
                    modifier = Modifier.matchParentSize(),
                    state = state,
                    renderOptions = desktopRenderOptions,
                    gestureOptions = gestures,
                    overlay = {},
                )
                if (scene is DesktopBasemapScene.Photos) {
                    // ⚠⚠ Only a camera the latch lets through is reported: never the opening one (§5).
                    ReportPhotoMapUserMoves(
                        latch = latch,
                        camera = {
                            val c = state.cameraPosition
                            PhotoMapCamera(c.center.latitude, c.center.longitude, c.zoom)
                        },
                        widthDp = maxWidth.value.toDouble(),
                        heightDp = maxHeight.value.toDouble(),
                        onUserCamera = { moved, w, h -> scene.events.onUserCamera(moved, w, h) },
                    )
                    // Read-only on the camera; the one write is the user's tap on the edge marker.
                    PhotoMarkerLayer(
                        current = scene.marker.current,
                        thumbnail = scene.marker.thumbnail,
                        camera = {
                            val c = state.cameraPosition
                            PhotoMapCamera(c.center.latitude, c.center.longitude, c.zoom)
                        },
                        onPanTo = { next ->
                            latch.onUserInput()
                            state.moveCamera(
                                state.cameraPosition.copy(
                                    center = Position(longitude = next.centerLongitude, latitude = next.centerLatitude),
                                ).toCameraUpdate(),
                            )
                        },
                    )
                }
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

    /** What [awaitFirstMapFrame] reads from the engine's events; null for any other event. */
    private fun MapEvent.frameSignal(): MapFrameSignal? = when (this) {
        is MapEvent.FrameRendered ->
            if (stats.mode == RenderStats.Mode.Full) MapFrameSignal.Full else MapFrameSignal.Partial
        is MapEvent.Idle -> MapFrameSignal.Idle
        else -> null
    }

    private fun androidx.compose.ui.graphics.Color.hex(): String = "#%06X".format(toArgb() and 0xFFFFFF)

    private companion object {
        /** MapLibre's default ceiling, so a pinch reaches as far as scrolling does. */
        const val MAX_PINCH_ZOOM = 22.0
    }
}
