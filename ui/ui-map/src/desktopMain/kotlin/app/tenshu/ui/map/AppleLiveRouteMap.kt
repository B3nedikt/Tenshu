package app.tenshu.ui.map

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.tooling.ComposeToolingApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import kotlinx.coroutines.delay

/**
 * The elected **full-screen** Apple map: a live `MKMapView` over this surface's bounds, with native pan,
 * scroll, pinch and Apple's own logo and Legal link (`ios-apple-maps-option.md` §8.6).
 *
 * ⚠⚠ Composing this does not by itself contact Apple. [AppleLiveMapController] creates the view, and it
 * re-reads the election on every pass.
 *
 * ⚠⚠ **A native view draws above all of Compose.** Dialogs, menus and tooltips live in Compose layers
 * of the same window, and each layer registers its own semantics owner, so more than one owner means
 * something is open above the content and the view is hidden until it closes. Without a [ComposeWindow]
 * that cannot be observed, so no view is made and the surface says no map is available.
 * ⚠ Anything drawn over this surface in the *same* layer is invisible to that check. The shells keep
 * their banners in the column above the screen, and a wall replaces the screen.
 *
 * The plain surface underneath shows the route while the view loads, while it is hidden, and for good
 * if it fails. It never hands over to another engine.
 */
@OptIn(ComposeToolingApi::class)
@Composable
internal fun AppleLiveRouteMap(
    route: List<BasemapCoord>,
    modifier: Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val window = LocalBasemapWindow.current as? ComposeWindow
    val density = LocalDensity.current.density
    val colors = MaterialTheme.colorScheme
    val rgb = colors.primary.toArgb() and 0xFFFFFF
    val dark = colors.background.isDarkSurface()
    val scene = remember(route, rgb) {
        AppleMapScene(route.map { it.latitude }, route.map { it.longitude }, rgb)
    }
    val controller = remember {
        AppleLiveMapController(MacAppleMapViewPort, onLoadFailure = { reportAppleMapLoadFailure("route", it) })
    }
    var frame by remember { mutableStateOf<AppleMapFrame?>(null) }
    var failed by remember { mutableStateOf(window == null) }
    var retrying by remember { mutableStateOf(false) }
    val covered by remember(window) {
        derivedStateOf { window != null && hasComposeLayerAbove(window.semanticsOwners.size) }
    }

    fun inputs(host: ComposeWindow) = AppleMapInputs(
        elected = DesktopMapRendererControl.usesAppleMaps,
        windowHandle = host.windowHandle,
        scene = scene,
        frame = frame,
        covered = covered,
        dark = dark,
    )

    if (window != null) {
        val latest by rememberUpdatedState({ inputs(window) })
        SideEffect {
            controller.sync(latest())
            failed = controller.failed
            retrying = controller.retrying
        }
        // The window handle and a native failure both arrive outside composition.
        LaunchedEffect(controller) {
            while (!controller.failed) {
                delay(STATUS_POLL_MS)
                controller.sync(latest())
                failed = controller.failed
                retrying = controller.retrying
            }
        }
    }
    DisposableEffect(controller) {
        onDispose { controller.tearDown() }
    }

    Box(
        modifier.basemapSurfaceSize(null).onGloballyPositioned { coordinates ->
            val origin = coordinates.positionInWindow()
            frame = AppleMapFrame(
                x = origin.x.toDouble() / density,
                y = origin.y.toDouble() / density,
                width = coordinates.size.width.toDouble() / density,
                height = coordinates.size.height.toDouble() / density,
            )
        },
    ) {
        NoBasemapSurface(
            modifier = Modifier,
            height = null,
            data = if (failed) BasemapData.NotAvailable else BasemapData.Pending,
            loading = retrying,
        ) {
            RoutePolyline(route)
            content()
        }
    }
}

/** The window's own content is one semantics owner. Each open dialog, menu or tooltip adds one. */
internal fun hasComposeLayerAbove(semanticsOwnerCount: Int): Boolean = semanticsOwnerCount > 1

private fun androidx.compose.ui.graphics.Color.isDarkSurface(): Boolean =
    (0.299 * red + 0.587 * green + 0.114 * blue) < 0.5

private const val STATUS_POLL_MS = 250L
