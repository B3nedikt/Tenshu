package app.tenshu.ui.map

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import app.tenshu.ui.theme.TenshuTheme
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The photo places map (`photos-places-map.md` PM-1). The live render needs a GPU and is not
 * exercised here; the marker overlay, the no-map fallback and the scene's two hard rules are.
 */
@OptIn(ExperimentalTestApi::class)
class PhotoPlacesBasemapTest {

    private val firenze = PhotoMapCamera(43.7696, 11.2558, 13.0)
    private val duomo = BasemapCoord(43.7731, 11.2560)
    private val rome = BasemapCoord(41.9028, 12.4964)

    @Test
    fun aVisiblePhotoGetsTheCircleAndNoEdgeMarker() = runComposeUiTest {
        setContent {
            TenshuTheme {
                Box(Modifier.size(400.dp, 300.dp)) {
                    PhotoMarkerLayer(current = duomo, thumbnail = null, camera = { firenze }, onPanTo = {})
                }
            }
        }
        onNodeWithContentDescription("The current photo").assertExists()
        onNodeWithContentDescription("The current photo is off the map", substring = true).assertDoesNotExist()
    }

    @Test
    fun anOffScreenPhotoGetsTheEdgeMarkerAndATapPansThereKeepingTheZoom() = runComposeUiTest {
        var panned: PhotoMapCamera? = null
        setContent {
            TenshuTheme {
                Box(Modifier.size(400.dp, 300.dp)) {
                    PhotoMarkerLayer(current = rome, thumbnail = null, camera = { firenze }, onPanTo = { panned = it })
                }
            }
        }
        onNodeWithContentDescription("The current photo").assertDoesNotExist()
        onNodeWithContentDescription("The current photo is off the map", substring = true).performClick()
        assertEquals(PhotoMapCamera(rome.latitude, rome.longitude, firenze.zoom), panned)
    }

    /** Unsized, the edge marker took the circle's size: the arrow was drawn under the thumbnail. */
    @Test
    fun theEdgeMarkerIsLargeEnoughForItsArrowOutsideTheCircle() = runComposeUiTest {
        setContent {
            TenshuTheme {
                Box(Modifier.size(400.dp, 300.dp)) {
                    PhotoMarkerLayer(current = rome, thumbnail = null, camera = { firenze }, onPanTo = {})
                }
            }
        }
        onNodeWithContentDescription("The current photo is off the map", substring = true)
            .assertWidthIsEqualTo(72.dp)
            .assertHeightIsEqualTo(72.dp)
    }

    @Test
    fun changingThePhotoNeverMovesTheCamera() = runComposeUiTest {
        // PM-D5: the overlay only ever reads the camera. Walk the current photo from Firenze to Rome
        // and back; no pan may happen without a tap.
        var current by mutableStateOf<BasemapCoord?>(duomo)
        var pans = 0
        setContent {
            TenshuTheme {
                Box(Modifier.size(400.dp, 300.dp)) {
                    PhotoMarkerLayer(current = current, thumbnail = null, camera = { firenze }, onPanTo = { pans++ })
                }
            }
        }
        listOf(rome, null, duomo, rome).forEach {
            current = it
            waitForIdle()
        }
        assertEquals(0, pans)
    }

    @Test
    fun aPhotoWithNoCoordinateDrawsNoMarker() = runComposeUiTest {
        setContent {
            TenshuTheme {
                Box(Modifier.size(400.dp, 300.dp)) {
                    PhotoMarkerLayer(current = null, thumbnail = null, camera = { firenze }, onPanTo = {})
                }
            }
        }
        onNodeWithContentDescription("The current photo", substring = true).assertDoesNotExist()
    }

    @Test
    fun withNoEngineTheSceneSaysThereIsNoMap() = runComposeUiTest {
        setContent {
            TenshuTheme {
                Box(Modifier.size(400.dp, 300.dp)) {
                    PhotoPlacesBasemap(points = listOf(duomo, rome), current = duomo, currentThumbnail = null) {
                        BasemapChrome(showPin = false)
                    }
                }
            }
        }
        onNodeWithText("Map not available").assertExists()
        onNodeWithText("OpenStreetMap", substring = true).assertDoesNotExist()
    }

    @Test
    fun theOpeningCameraIsTheCallersWhenGivenAndTheExtentOtherwise() {
        val given = BasemapCoord(48.1, 11.5, zoom = 9.0)
        assertEquals(PhotoMapCamera(48.1, 11.5, 9.0), photoMapOpeningCamera(emptyList(), given, 400.0, 300.0))
        assertEquals(1.0, photoMapOpeningCamera(emptyList(), null, 400.0, 300.0).zoom)
        val heat = app.tenshu.basemap.binHeatPoints(listOf(duomo, rome))
        val fitted = photoMapOpeningCamera(heat, null, 400.0, 300.0)
        assertTrue(fitted.centerLatitude in rome.latitude..duomo.latitude)
        assertTrue(fitted.zoom in 1.0..10.0, "zoom ${fitted.zoom}")
    }

    // --- the two hard rules, held at the source --------------------------------------------------

    private val sources = listOf(
        "src/commonMain/kotlin/app/tenshu/ui/map/PhotoPlacesBasemap.kt",
        "src/desktopMain/kotlin/app/tenshu/ui/map/PhotoPlacesBasemap.desktop.kt",
        "src/androidMain/kotlin/app/tenshu/ui/map/PhotoPlacesBasemap.android.kt",
        "src/iosMain/kotlin/app/tenshu/ui/map/PhotoPlacesBasemap.ios.kt",
        "src/commonMain/kotlin/app/tenshu/ui/map/PhotoLiveMap.kt",
        "src/androidMain/kotlin/app/tenshu/ui/map/PhotoMapStreams.android.kt",
    ).map { File(it) }

    /** The file with its comments removed: the KDoc names what the code must never call. */
    private fun code(file: File): String = file.readText()
        .replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
        .replace(Regex("//[^\n]*"), "")

    @Test
    fun theTenshuPhotoSceneNeverReachesApplesRenderer() {
        // ⚠⚠ The MapLibre scene draws Tenshu's tiles only. Apple Maps draws the places map only as its own
        // surface, ApplePlacesMap, behind the places switch (photos-feature-onboarding.md §21): the two
        // never mix, so turning the switch off leaves nothing of Apple's in this scene.
        val banned = listOf("appleMaps", "AppleMaps", "AppleLive", "ApplePlaces", "MapChoice", "DesktopMapRendererControl", "MacMapSnapshotter", "MacLiveMapView")
        sources.forEach { file ->
            assertTrue(file.isFile, "missing ${file.path}")
            val code = code(file)
            banned.forEach { assertFalse(code.contains(it), "${file.path} reaches $it") }
        }
    }

    /**
     * ⚠⚠ §21 (AP-D2), which narrows `ios-apple-maps-option.md` D6 by this one map: Photos' places map may
     * draw on Apple Maps on macOS, but only behind **its own** switch. The hero election
     * (`DesktopMapRendererControl`, off by default in Maps, Fit and Timeline, D1/D9) never turns it on,
     * and the Apple surface never streams Tenshu tiles or reads the snapshotter.
     */
    @Test
    fun theApplePlacesMapIsGatedOnItsOwnSwitch_neverTheHeroElection() {
        val apple = code(File("src/desktopMain/kotlin/app/tenshu/ui/map/ApplePlacesMap.kt"))
        listOf("DesktopMapRendererControl", "usesAppleMaps", "appleMapsDrawHere", "MacMapSnapshotter", "streamFor", "PhotoMapStreams").forEach {
            assertFalse(apple.contains(it), "ApplePlacesMap reaches $it")
        }
        // The gate is re-read on every pass and is the first thing the controller decides.
        val sync = apple.substringAfter("fun sync(inputs: ApplePlacesInputs)").substringBefore("val current = id")
        assertTrue(sync.contains("if (!inputs.enabled)") && sync.contains("tearDown()"), "the switch is not the controller's first check")
        // The creation call sits behind that check, in the controller alone.
        assertEquals(1, Regex("""port\.create\(""").findAll(apple).count())

        // Photos reaches it only through the places switch, which is bound on macOS alone.
        val photos = File("../../apps/photos/photos-shared-ui/src")
        val desktop = code(File(photos, "desktopMain/kotlin/app/tenshu/photos/ui/screens/places/PlacesAppleMap.desktop.kt"))
        assertTrue(desktop.contains("ApplePlacesMap("), "the macOS actual draws the Apple places map")
        val app = code(File(photos, "commonMain/kotlin/app/tenshu/photos/ui/App.kt"))
        assertTrue(app.contains("getOrNull<app.tenshu.photos.settings.PlacesAppleMapsSettings>()"), "the map is chosen by the places switch")
        listOf("DesktopMapRendererControl", "usesAppleMaps").forEach { assertFalse(app.contains(it), "Photos' app reaches $it") }
        val android = code(File(photos, "androidMain/kotlin/app/tenshu/photos/ui/screens/places/PlacesAppleMap.android.kt"))
        assertFalse(android.contains("ApplePlacesMap") || android.contains("MacLiveMapView"), "Android draws Apple Maps")
        val module = code(File(photos, "desktopMain/kotlin/app/tenshu/photos/di/PlatformClientModule.kt"))
        val binding = module.substringBefore("single<app.tenshu.photos.settings.PlacesAppleMapsSettings>")
        assertTrue(binding.trimEnd().endsWith("{") && binding.contains("placesAppleMapsHere("), "the switch is bound outside the macOS check")
    }

    @Test
    fun aStreamIsAskedForOnlyBehindTheGate_onEveryPlatform() {
        // ⚠⚠ photos-places-map.md §5: no opening camera may be streamed. iOS never streams this map. The
        // desktop and Android both open on installed data and ask the provider in one place, the gate a
        // user's move opens (PhotoMapStreamAfterGestureTest, which drives the shared session).
        val (common, desktop, android, ios) = listOf(sources[4], sources[1], sources[2], sources[3]).map { code(it) }
        val androidStreams = code(sources[5])
        listOf(ios, android, androidStreams, desktop).forEach { code ->
            assertFalse(code.contains("buildStreamedPartial"), "the first-camera prefetch streams the library's extent")
            assertFalse(code.contains(".streamFor("), "only the gate asks for a stream")
        }
        assertFalse(ios.contains("streamTilesUrl") || ios.contains("PhotoMapStreams"), "iOS streams")

        // The opening seams pass no stream: the desktop's a constant null, Android's no stream at all.
        assertTrue(desktop.contains("streamSource = null"), "the desktop opening must pass no stream source")
        val androidOpening = android.substringAfter("override suspend fun opening(").substringBefore("override fun covers(")
        assertFalse(androidOpening.contains("Stream"), "the Android opening reaches a stream")
        // Android's stream URL is minted in one place, the tile seam's `stream`, which only the gate calls.
        assertEquals(1, Regex("""PhotoMapStreams\.urlFor\(""").findAll(android).count())
        val androidStream = android.substringAfter("override suspend fun stream(").substringBefore("private companion object")
        assertTrue(androidStream.contains("PhotoMapStreams.urlFor("), "the Android stream URL is minted in the seam's stream()")

        assertEquals(1, Regex("""\.streamFor\(""").findAll(common).count(), "one call site, inside PhotoStreamGate")
        val gate = common.substringAfter("class PhotoStreamGate").substringBefore("\n}\n")
        assertTrue(gate.contains(".streamFor("), "the call site is the gate")
        assertEquals(1, Regex("""\.stream\(""").findAll(common).count(), "the tile seam's stream() is reached from the gate alone")
        assertTrue(gate.contains("tiles.stream("), "the call site is the gate")
        // ⚠⚠ OB-D8: the opening reaches the gate only on the user's online switch, and only where nothing that
        // opened draws the point: a bundled demo elsewhere is not installed data for it
        // (PhotoMapStreamAfterGestureTest pins the behaviour).
        assertTrue(common.contains("!drawsCentre && !stageFailed && openOnline"), "an opening may stream only behind the online switch, never past a region that failed to stage")
        assertTrue(common.contains("installed != null && (openOnlineAt == null || tiles.covers(installed, openOnlineAt))"), "an installed archive is never streamed past, unless the anchor shows it does not draw the photos")
    }
}
