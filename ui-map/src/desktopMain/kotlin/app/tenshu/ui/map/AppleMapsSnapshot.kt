package app.tenshu.ui.map

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import app.tenshu.macos.MacMapSnapshotter
import app.tenshu.ui.theme.spacing
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.ceil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import org.jetbrains.skia.Image as SkiaImage

/**
 * The **elected** desktop renderer: an Apple basemap fetched as a PNG by `map-snapshot-helper` and
 * drawn as an ordinary Compose `Image` (AM-5; §6.5's "pull the pixels, draw them ourselves").
 *
 * ⚠⚠ Composing this means egress to Apple. Both callers gate on
 * [DesktopMapRendererControl.usesAppleMaps] **and** [MacMapSnapshotter.isAvailable] before they get
 * here; nothing in this file re-checks, so do not call it from anywhere that has not.
 *
 * ⚠⚠ The caller's chrome runs through [AppleMapsDataContent], so [BasemapChrome]'s chip reads
 * "© Apple Maps · Legal" and opens the acknowledgements page MapKit's own Legal link opens. Whatever MapKit draws into the pixels is left
 * unobscured as well (§6.4); the chip sits in the bottom-start corner MapKit does not use.
 *
 * Until the snapshot arrives the route sits on a plain [BasemapData.Pending] surface, and if the
 * helper yields nothing it stays there reading "Map not available". ⚠ The route must be drawn in
 * both states: inside a successful snapshot it is part of the image, so here nothing else draws it.
 */
@Composable
internal fun AppleMapsSnapshot(
    modifier: Modifier,
    height: Dp?,
    center: BasemapCoord?,
    route: List<BasemapCoord>,
    colorHex: String,
    content: @Composable BoxScope.() -> Unit,
) {
    val shape = RoundedCornerShape(MaterialTheme.spacing.m)
    val dark = MaterialTheme.colorScheme.background.luminanceIsDark()
    val density = LocalDensity.current
    val surfaceHeight = height ?: DEFAULT_SNAPSHOT_HEIGHT

    var bitmap by remember(center, route, dark, colorHex) { mutableStateOf<ImageBitmap?>(null) }
    var failed by remember(center, route, dark, colorHex) { mutableStateOf(false) }

    BoxWithConstraints(modifier = modifier.basemapSurfaceSize(height), contentAlignment = Alignment.Center) {
        val requestWidth = snapshotRequestWidth(maxWidth)

        // ⚠ Keyed on a width bucket, and delayed, so a window drag does not fetch from Apple per frame.
        LaunchedEffect(center, route, dark, colorHex, requestWidth) {
            delay(SNAPSHOT_SETTLE_MS)
            val widthPx = with(density) { requestWidth.roundToPx() }
            val heightPx = with(density) { surfaceHeight.roundToPx() }
            val running = AtomicReference<Process?>(null)
            val png = coroutineScope {
                val fetch = async(Dispatchers.IO) {
                    MacMapSnapshotter.snapshot(
                        centerLatitude = center?.latitude ?: 0.0,
                        centerLongitude = center?.longitude ?: 0.0,
                        zoom = center?.zoom ?: 14.5,
                        width = widthPx,
                        height = heightPx,
                        dark = dark,
                        route = route.map { it.latitude to it.longitude },
                        colorHex = colorHex,
                        onProcessStarted = { process ->
                            running.set(process)
                            if (!isActive) process.destroyForcibly()
                        },
                    )
                }
                // ⚠⚠ Revoking must stop the helper now (T-MR-05). Its blocked read ignores cancellation.
                try {
                    fetch.await()
                } finally {
                    running.get()?.destroyForcibly()
                }
            }
            png?.let { runCatching { SkiaImage.makeFromEncoded(it).toComposeImageBitmap() }.getOrNull() }
                ?.let { bitmap = it }
            failed = bitmap == null
        }

        val image = bitmap
        if (image == null) {
            AppleMapsPlaceholder(height = height, route = route, failed = failed, content = content)
        } else {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(surfaceHeight)
                    .clip(shape)
                    .background(MaterialTheme.colorScheme.surfaceContainerLow),
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    bitmap = image,
                    // ⚠ Null: the map IS the decoration here, and the caller's own screen names the
                    // place or trip this illustrates. A generic "map" label would be read on every hero.
                    contentDescription = null,
                    // ⚠ Fit, never Crop: the route was framed into this exact image, and cropping cuts
                    // off its ends along with whatever MapKit drew in the corners.
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.matchParentSize(),
                )
                AppleMapsDataContent(content)
            }
        }
    }
}

/** The surface before a snapshot arrives, or after it failed. ⚠ Nothing else draws the route here. */
@Composable
internal fun AppleMapsPlaceholder(
    height: Dp?,
    route: List<BasemapCoord>,
    failed: Boolean,
    content: @Composable BoxScope.() -> Unit,
) {
    NoBasemapSurface(
        modifier = Modifier,
        height = height,
        data = if (failed) BasemapData.NotAvailable else BasemapData.Pending,
    ) {
        RoutePolyline(route)
        content()
    }
}

/** Whether a hero may ask Apple: the election, the helper, and an inline surface (D1, D6). */
internal fun appleMapsAllowed(elected: Boolean, helperAvailable: Boolean, height: Dp?): Boolean =
    elected && helperAvailable && height != null

/** The surface width rounded up to a 100 dp bucket, so a resize rarely needs a new fetch. */
internal fun snapshotRequestWidth(surfaceWidth: Dp): Dp {
    val width = if (surfaceWidth == Dp.Infinity) MAX_SNAPSHOT_WIDTH.value else surfaceWidth.value
    return Dp((ceil(width / SNAPSHOT_WIDTH_STEP) * SNAPSHOT_WIDTH_STEP).coerceIn(SNAPSHOT_WIDTH_STEP, MAX_SNAPSHOT_WIDTH.value))
}

private const val SNAPSHOT_WIDTH_STEP = 100f
private const val SNAPSHOT_SETTLE_MS = 250L
private val MAX_SNAPSHOT_WIDTH = Dp(2000f)
private val DEFAULT_SNAPSHOT_HEIGHT = Dp(200f)

/** Whether this background reads as dark — the desktop stand-in for `isSystemInDarkTheme()`. */
private fun androidx.compose.ui.graphics.Color.luminanceIsDark(): Boolean =
    (0.299 * red + 0.587 * green + 0.114 * blue) < 0.5
