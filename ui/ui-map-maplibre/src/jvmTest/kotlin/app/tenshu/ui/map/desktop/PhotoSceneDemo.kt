package app.tenshu.ui.map.desktop

import app.tenshu.ui.map.PhotoMapStreamProvider
import app.tenshu.ui.map.PhotoMapArea
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import app.tenshu.ui.map.BasemapChrome
import app.tenshu.ui.map.BasemapCoord
import app.tenshu.ui.map.LocalBasemapWindow
import app.tenshu.ui.map.PhotoPlacesBasemap
import app.tenshu.ui.theme.TenshuTheme
import kotlin.random.Random

/*
 * A look at the photo places map scene (`photos-places-map.md` PM-1) on a real desktop:
 *
 *     ./gradlew :ui-map-maplibre:runPhotoSceneDemo
 *
 * The map on the left draws a heat map of ~400 fake photos over the bundled Firenze demo, with the
 * camera opened on the centre at zoom 13. Scroll the list on the right: the circle follows the photo
 * at the top of the list, and the camera must NOT move (PM-D5). A few photos were "taken" in Pisa and
 * Rome, off the demo's tiles and off-screen: for those the circle parks at the map's edge, pointing
 * at them, and a click on it pans there. One photo has no coordinate: no circle at all.
 *
 * PM-3: once you drag, scroll or pinch the map, the list narrows to the photos in view ("Show all"
 * widens it and reopens the map). Moving off the demo's tiles asks for a stream; the demo has none
 * to give, so each ask is only logged under the list: there must be none before you move the map,
 * none for a click that does not move it, and at most three per opening.
 *
 * No Control, relay or user data: fake coordinates, generated thumbnails, a throwaway data dir.
 * Needs a GPU-backed window (Skiko refuses llvmpipe/virgl): macOS Apple Silicon, Linux with a GPU, or
 * Windows x64 with a Vulkan driver.
 */

private data class DemoPhoto(val title: String, val coord: BasemapCoord?, val thumbnail: ImageBitmap)

private val FIRENZE_PLACES = listOf(
    "Duomo" to BasemapCoord(43.7731, 11.2560),
    "Ponte Vecchio" to BasemapCoord(43.7680, 11.2531),
    "Piazzale Michelangelo" to BasemapCoord(43.7629, 11.2650),
    "Santa Croce" to BasemapCoord(43.7686, 11.2622),
    "Boboli" to BasemapCoord(43.7625, 11.2480),
    "Santa Maria Novella" to BasemapCoord(43.7764, 11.2486),
)

private fun demoPhotos(): List<DemoPhoto> {
    val random = Random(7)
    val photos = mutableListOf<DemoPhoto>()
    var n = 0
    fun add(title: String, coord: BasemapCoord?, hue: Float) {
        photos += DemoPhoto("#${++n} $title", coord, swatch(hue, random))
    }
    FIRENZE_PLACES.forEachIndexed { i, (name, at) ->
        // Each place gets a burst of photos within ~150 m, as a walk through the town would.
        repeat(20 + random.nextInt(60)) {
            val jitter = BasemapCoord(
                at.latitude + (random.nextDouble() - 0.5) * 0.003,
                at.longitude + (random.nextDouble() - 0.5) * 0.004,
            )
            add(name, jitter, hue = i * 55f)
        }
        if (i == 2) {
            add("Pisa (off-screen)", BasemapCoord(43.7230, 10.3966), 200f)
            add("No coordinate", null, 0f)
        }
        if (i == 4) add("Rome (off-screen)", BasemapCoord(41.9028, 12.4964), 300f)
    }
    return photos
}

/** A generated thumbnail: a sky-ish wash and a "sun", so circles are told apart at a glance. */
private fun swatch(hue: Float, random: Random): ImageBitmap {
    val image = ImageBitmap(96, 96)
    val canvas = Canvas(image)
    val paint = Paint()
    paint.color = Color.hsv(hue % 360f, 0.5f, 0.85f)
    canvas.drawRect(0f, 0f, 96f, 96f, paint)
    paint.color = Color.hsv((hue + 30f) % 360f, 0.6f, 0.55f)
    canvas.drawRect(0f, 62f, 96f, 96f, paint)
    paint.color = Color.White.copy(alpha = 0.8f)
    canvas.drawCircle(Offset(20f + random.nextFloat() * 56f, 28f), 12f, paint)
    return image
}

fun main() = application {
    val state = rememberWindowState(width = 1200.dp, height = 800.dp)
    Window(onCloseRequest = ::exitApplication, title = "Photo places map: PM-1 and PM-3 demo", state = state) {
        CompositionLocalProvider(LocalBasemapWindow provides window) {
            TenshuTheme {
                Surface(Modifier.fillMaxSize()) { DemoScreen() }
            }
        }
    }
}

@androidx.compose.runtime.Composable
private fun DemoScreen() {
    val all = remember { demoPhotos() }
    val points = remember(all) { all.mapNotNull { it.coord } }
    var area by remember { mutableStateOf<PhotoMapArea?>(null) }
    var opening by remember { mutableStateOf(0) }
    val asks = remember { mutableStateListOf<String>() }
    val photos = remember(area) {
        val a = area ?: return@remember all
        all.filter { p -> p.coord?.let { a.contains(it.latitude, it.longitude) } == true }
    }
    val list = rememberLazyListState()
    LaunchedEffect(area) { list.scrollToItem(0) }
    val current by remember(photos) {
        derivedStateOf { photos.getOrNull(list.firstVisibleItemIndex.coerceIn(0, (photos.size - 1).coerceAtLeast(0))) }
    }
    val provider = remember {
        PhotoMapStreamProvider { c ->
            asks += "stream asked at %.4f, %.4f".format(c.latitude, c.longitude)
            null
        }
    }

    Row(Modifier.fillMaxSize().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        PhotoPlacesBasemap(
            points = points,
            current = current?.coord,
            currentThumbnail = current?.thumbnail,
            modifier = Modifier.weight(1f).fillMaxHeight(),
            initialCamera = BasemapCoord(43.7696, 11.2558, zoom = 13.5),
            opening = opening,
            onVisibleArea = { area = it },
            streamAfterGesture = provider,
        ) {
            BasemapChrome(showPin = false)
        }
        Column(Modifier.width(320.dp).fillMaxHeight()) {
            Text(
                (if (area == null) "${points.size} of ${all.size} photos have a place." else "${photos.size} in this area.") +
                    " Now: ${current?.title ?: "none"}",
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.padding(bottom = 8.dp),
            )
            if (area != null) {
                TextButton(onClick = { area = null; opening++ }) { Text("Show all") }
            }
            Text(
                if (asks.isEmpty()) "No stream asked for." else asks.joinToString("\n"),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(bottom = 8.dp),
            )
            LazyColumn(state = list, verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.weight(1f)) {
                itemsIndexed(photos) { _, photo ->
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Image(
                            bitmap = photo.thumbnail,
                            contentDescription = null,
                            modifier = Modifier.size(56.dp).clip(RoundedCornerShape(8.dp)),
                        )
                        Text(photo.title, modifier = Modifier.padding(start = 12.dp))
                    }
                }
            }
        }
    }
}
