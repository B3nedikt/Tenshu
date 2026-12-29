package app.tenshu.photos.ui.screens.places

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import app.tenshu.photos.model.Photo
import app.tenshu.photos.settings.PlacesAppleMapsSettings
import app.tenshu.photos.ui.setup.PlacesAppleMapsSetting
import app.tenshu.photos.ui.setup.SetupSheet
import app.tenshu.photos.ui.setup.SetupSheetScreen
import kotlinx.coroutines.delay
import java.awt.Color
import java.awt.Font
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO

/**
 * A fixed library for looking at the places map without a Control (`photos-feature-onboarding.md` §21.7):
 * the real [PlacesMapScreen], the real map choice ([rememberPlacesNativeMap]) and the real *Apple Maps*
 * row over [settings], with forty photos around Tuscany and Rome and painted thumbnails. A dev run only
 * (`Main.kt` checks `tenshu.release=false`); the iOS twin is `-photosFixture`.
 *
 * @param sheet the setup sheet's *Places* page instead of the map, as a Mac with the row sees it.
 */
@Composable
fun PlacesMapFixture(settings: PlacesAppleMapsSettings?, sheet: Boolean) {
    if (sheet) {
        // Read again every few seconds, as the real host does on focus and as regions sync: the user's
        // answers must survive it.
        var reads by remember { mutableStateOf(0) }
        LaunchedEffect(Unit) {
            while (true) {
                delay(3_000)
                reads++
            }
        }
        SetupSheetScreen(fixtureSheet(settings != null, reads), onSkip = {}, onContinue = {}, offersMobileData = false)
        return
    }
    val library = remember { fixtureLibrary() }
    var area by remember { mutableStateOf<PlacesMapArea?>(null) }
    var opening by remember { mutableStateOf(0) }
    var firstVisible by remember { mutableStateOf(0) }
    // An open shows a dialog where the app pushes the viewer: a Compose layer, so the map hides under it.
    var opened by remember { mutableStateOf<Photo?>(null) }
    val shown = placesInArea(library, area)
    val items = placesMapItems(shown) { it - Math.floorMod(it, DAY_MS) }
    val state = PlacesMapUiState(
        loading = false,
        items = items,
        points = remember(library) { placesMapPoints(library) },
        mapPhotos = library,
        area = area,
        libraryCount = library.size,
        opening = opening,
        current = currentPhotoAt(items, firstVisible),
    )
    val loadPreview: app.tenshu.photos.ui.components.PreviewLoader = { path, px -> thumbnail(path, px) }
    val nativeMap = rememberPlacesNativeMap(settings, state, onVisibleArea = { area = it }, onOpen = { opened = it }, loadPreview = loadPreview)
    Column(Modifier.fillMaxSize()) {
        PlacesAppleMapsSetting(settings)
        PlacesMapScreen(
            state = state,
            loadPreview = loadPreview,
            onFirstVisibleItem = { firstVisible = it },
            onPhotoClick = {},
            onRetry = {},
            onBack = {},
            onVisibleArea = { area = it },
            onShowAll = {
                area = null
                opening++
            },
            nativeMap = nativeMap,
        )
    }
    opened?.let { photo ->
        AlertDialog(
            onDismissRequest = { opened = null },
            confirmButton = { TextButton(onClick = { opened = null }) { Text("OK") } },
            text = { Text("Opened ${photo.path}") },
        )
    }
}

private fun fixtureSheet(appleMapsHere: Boolean, reads: Int) = SetupSheet.Sheet(
    rows = emptyList(),
    backup = null,
    places = SetupSheet.Places(
        toDownload = listOf(SetupSheet.MapRegion("it-toscana", "Tuscany", 210_000_000L + reads)),
        mapsReady = false,
        mapOnline = false,
        searchOnline = false,
        appleMaps = if (appleMapsHere) false else null,
        appleMapsHere = appleMapsHere,
    ),
)

/** Thirty photos in Tuscany, ten in Rome, a day apart; the newest first. */
private fun fixtureLibrary(): List<Photo> {
    val places = List(30) { i -> 43.30 + (i % 6) * 0.09 to 11.00 + (i / 6) * 0.11 } +
        List(10) { i -> 41.88 + (i % 3) * 0.01 to 12.47 + (i / 3) * 0.01 }
    val now = 1_765_000_000_000L
    return places.mapIndexed { i, (lat, lng) ->
        Photo("/Fixture/IMG_${1000 + i}.jpg", now - i * DAY_MS, isVideo = false, latE7 = (lat * 1e7).toLong(), lngE7 = (lng * 1e7).toLong())
    }
}

private fun thumbnail(path: String, px: Int): ByteArray {
    val n = path.filter(Char::isDigit).toIntOrNull() ?: 0
    val size = px.coerceIn(32, 512)
    val image = BufferedImage(size, size, BufferedImage.TYPE_INT_RGB)
    val g = image.createGraphics()
    g.color = Color.getHSBColor((n * 37 % 360) / 360f, 0.55f, 0.85f)
    g.fillRect(0, 0, size, size)
    g.color = Color.WHITE
    g.font = Font(Font.SANS_SERIF, Font.BOLD, size / 3)
    g.drawString("${n - 1000}", size / 8, size * 2 / 3)
    g.dispose()
    return ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
}

private const val DAY_MS = 86_400_000L
