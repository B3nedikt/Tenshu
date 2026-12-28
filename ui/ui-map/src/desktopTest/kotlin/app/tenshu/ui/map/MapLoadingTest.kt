package app.tenshu.ui.map

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import app.tenshu.basemap.BasemapBounds
import app.tenshu.ui.theme.TenshuTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The map's first moments (`photos-places-map.md` §6.1b): until a desktop map has drawn a complete frame it
 * says "Loading map…" in its place, never an empty square, and the words a caller puts over the map stay
 * there while it loads.
 */
@OptIn(ExperimentalTestApi::class)
class MapLoadingTest {

    // --- when the cover lifts -------------------------------------------------------------------------

    @Test
    fun theFirstCompleteFrameLiftsIt_notTheEnginesFirstFrame() = runTest {
        val signals = MutableSharedFlow<MapFrameSignal>()
        val waiting = async { awaitFirstMapFrame(signals, graceMs = 5_000) }
        runCurrent()
        // MapLibre's first frame is the style's background alone (measured on Windows): still loading.
        signals.emit(MapFrameSignal.Partial)
        signals.emit(MapFrameSignal.Partial)
        advanceTimeBy(1_000)
        assertTrue(waiting.isActive, "a background-only frame lifted the cover")
        signals.emit(MapFrameSignal.Full)
        runCurrent()
        assertTrue(waiting.isCompleted)
    }

    @Test
    fun anIdleMapCountsAsDrawn() = runTest {
        awaitFirstMapFrame(flowOf(MapFrameSignal.Idle), graceMs = 5_000)
    }

    /** A streamed region over a slow line fills in in front of the user rather than behind a spinner. */
    @Test
    fun aMapStillReadingTilesShowsItselfAfterTheGrace() = runTest {
        val signals = MutableSharedFlow<MapFrameSignal>()
        val waiting = async { awaitFirstMapFrame(signals, graceMs = 5_000) }
        runCurrent()
        signals.emit(MapFrameSignal.Partial)
        advanceTimeBy(4_000)
        // ⚠ Measured from the first partial frame, not the last: they come every frame while tiles arrive.
        signals.emit(MapFrameSignal.Partial)
        advanceTimeBy(1_001)
        assertTrue(waiting.isCompleted, "the grace restarted with every partial frame")
    }

    /** A map that has drawn nothing at all is still loading: the cover never lifts by time alone. */
    @Test
    fun noFrameAtAllKeepsItLoading() = runTest {
        val never = MutableSharedFlow<MapFrameSignal>()
        assertNull(withTimeoutOrNull(60_000) { awaitFirstMapFrame(never, graceMs = 5_000) })
        awaitFirstMapFrame(emptyFlow(), graceMs = 5_000) // and a map that went away ends the wait
    }

    // --- what the user sees ---------------------------------------------------------------------------

    /** Stands in for the engine: draws the covered chrome, and hands its first-frame callback to the test. */
    private class FakeEngine {
        var firstFrame: (() -> Unit)? = null
        val render: @Composable (() -> Unit, @Composable BoxScope.() -> Unit) -> Unit = { onFirstFrame, covered ->
            firstFrame = onFirstFrame
            Box(Modifier.size(400.dp, 300.dp)) { covered() }
        }
    }

    @Test
    fun aLiveMapSaysItIsLoadingUntilItsFirstFrame_withTheCallersWordsOnTop() = runComposeUiTest {
        val engine = FakeEngine()
        var drawnCalls = 0
        setContent {
            TenshuTheme {
                CoveredUntilFirstFrame(onDrawn = { drawnCalls++ }, render = engine.render) {
                    OsmDataContent {
                        BasemapChrome(showPin = false)
                        androidx.compose.material3.Text("No map downloaded for these photos.")
                    }
                }
            }
        }
        waitForIdle()
        onNodeWithTag(MAP_LOADING_TAG).assertExists()
        onNodeWithText("Loading map…").assertExists()
        onNodeWithText("No map downloaded for these photos.").assertExists()
        // ⚠ No OSM data shows under the cover, so no credit is claimed for it yet.
        onNodeWithText("© OpenStreetMap contributors").assertDoesNotExist()

        runOnIdle { engine.firstFrame!!.invoke() }
        waitForIdle()
        assertEquals(0, onAllNodesWithTag(MAP_LOADING_TAG).fetchSemanticsNodes().size)
        onNodeWithText("© OpenStreetMap contributors").assertExists()
        onNodeWithText("No map downloaded for these photos.").assertExists()

        runOnIdle { engine.firstFrame!!.invoke() }
        waitForIdle()
        assertEquals(1, drawnCalls, "the first frame is reported once per map")
    }

    /**
     * ⚠⚠ The Apple live maps keep a Pending surface under their native view for its whole life: a spinner there
     * showed "Loading map…" whenever a menu hid that view (found in review). Only a surface asked to load says so.
     */
    @Test
    fun aPendingSurfaceSaysLoadingOnlyWhenAsked() = runComposeUiTest {
        var loading by androidx.compose.runtime.mutableStateOf(false)
        setContent {
            TenshuTheme {
                NoBasemapSurface(Modifier, height = 200.dp, data = BasemapData.Pending, loading = loading) {}
            }
        }
        waitForIdle()
        assertEquals(0, onAllNodesWithTag(MAP_LOADING_TAG).fetchSemanticsNodes().size)
        loading = true
        waitForIdle()
        onNodeWithText("Loading map…").assertExists()
    }

    /** While the opening archive is still being found, the photo map says it is loading, not "Map not available". */
    @Test
    fun thePhotoMapSaysItIsLoadingWhileItsTilesResolve_andNotAvailableWhenThereAreNone() = runComposeUiTest {
        val answer = CompletableDeferred<String?>()
        val tiles = object : PhotoMapTiles {
            override suspend fun opening(target: BasemapBounds?): String? = answer.await()
            override fun covers(tilesUrl: String, point: BasemapCoord) = true
            override suspend fun stream(source: RegionStreamSource, point: BasemapCoord): String? = null
        }
        setContent {
            TenshuTheme {
                Box(Modifier.size(400.dp, 300.dp)) {
                    PhotoLiveMap(
                        points = listOf(BasemapCoord(43.77, 11.25)), current = null, currentThumbnail = null,
                        modifier = Modifier, height = null, initialCamera = null, opening = 0,
                        onVisibleArea = {}, streamAfterGesture = null, tiles = tiles,
                        render = { _, _, _, _, _ -> }, content = { BasemapChrome(showPin = false) },
                    )
                }
            }
        }
        waitForIdle()
        onNodeWithText("Loading map…").assertExists()
        onNodeWithText("Map not available").assertDoesNotExist()

        answer.complete(null)
        waitUntil { onAllNodesWithTag(MAP_LOADING_TAG).fetchSemanticsNodes().isEmpty() }
        onNodeWithText("Map not available").assertExists()
    }
}
