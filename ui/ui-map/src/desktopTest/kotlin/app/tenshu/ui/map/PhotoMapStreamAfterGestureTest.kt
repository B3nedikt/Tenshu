package app.tenshu.ui.map

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import app.tenshu.basemap.BasemapBounds
import app.tenshu.ui.theme.TenshuTheme
import java.awt.Window
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * ⚠⚠ The photo map's stream rule (`photos-places-map.md` §5, PM-3, PM-4): the opening view is never
 * streamed, and a stream is asked for, and read from, only after the user has moved the map, where the
 * opening archive has nothing. [PhotoLiveMap] is the common session both the desktop and the Android
 * renderers sit behind, so this holds the rule for both. The renderer is replaced by a recorder; the
 * live MapLibre draw needs a GPU.
 */
@OptIn(ExperimentalTestApi::class)
class PhotoMapStreamAfterGestureTest {

    private val florence = BasemapCoord(43.7731, 11.2560)
    private val fiesole = BasemapCoord(43.8066, 11.2930)
    private val rome = BasemapCoord(41.9028, 12.4964)
    private val firenzeBounds = BasemapBounds(43.70, 11.15, 43.85, 11.35)

    /** Every byte a stream gives out goes through here: zero reads is zero requests. */
    private class RecordingSource {
        val reads = mutableListOf<Long>()
        val source = RegionStreamSource(id = "stream-lazio", totalSize = 1_000L) { offset, length ->
            reads += offset
            ByteArray(length)
        }
    }

    private class RecordingProvider(private val source: RegionStreamSource?) : PhotoMapStreamProvider {
        val asked = mutableListOf<BasemapCoord>()
        override suspend fun streamFor(center: BasemapCoord): RegionStreamSource? {
            asked += center
            return source
        }
    }

    /** An installed Firenze archive; a stream covering everything outside it. */
    private inner class FakeTiles : PhotoMapTiles {
        var openings = 0
        override suspend fun opening(target: BasemapBounds?): String {
            openings++
            return "pmtiles://file:///regions/firenze.pmtiles"
        }

        override fun covers(tilesUrl: String, point: BasemapCoord): Boolean =
            !tilesUrl.endsWith("firenze.pmtiles") ||
                firenzeBounds.intersects(BasemapBounds(point.latitude, point.longitude, point.latitude, point.longitude))

        override suspend fun stream(source: RegionStreamSource, point: BasemapCoord): String? {
            source.readRange(0L, 127) // the header read, as `streamCovers` makes it
            return "stream:${source.id}"
        }
    }

    private class Drawn {
        var scene: PhotoMapScene? = null
        val urls = mutableListOf<String>()
    }

    private val render: (Drawn) -> PhotoMapRender = { drawn ->
        { scene: PhotoMapScene, url: String, _: () -> Unit, _: Modifier, _: @Composable BoxScope.() -> Unit ->
            drawn.scene = scene
            if (drawn.urls.lastOrNull() != url) drawn.urls += url
        }
    }

    private fun PhotoMapScene.userMovedTo(at: BasemapCoord, zoom: Double = 12.0) =
        events.onUserCamera(PhotoMapCamera(at.latitude, at.longitude, zoom), 400.0, 300.0)

    @Test
    fun theOpeningViewAsksNoStreamAndReadsNone() = runComposeUiTest {
        val recording = RecordingSource()
        val provider = RecordingProvider(recording.source)
        val drawn = Drawn()
        val areas = mutableListOf<PhotoMapArea>()
        setContent {
            TenshuTheme {
                Box(Modifier.size(400.dp, 300.dp)) {
                    PhotoLiveMap(
                        points = listOf(florence, rome), current = rome, currentThumbnail = null,
                        modifier = Modifier, height = null, initialCamera = null, opening = 0,
                        onVisibleArea = { areas += it }, streamAfterGesture = provider,
                        tiles = FakeTiles(), render = render(drawn), content = {},
                    )
                }
            }
        }
        waitUntil { drawn.scene != null }
        waitForIdle()
        assertEquals(listOf("pmtiles://file:///regions/firenze.pmtiles"), drawn.urls)
        assertTrue(provider.asked.isEmpty(), "no stream may be asked for before a gesture")
        assertTrue(recording.reads.isEmpty(), "no stream byte may be read before a gesture")
        assertTrue(areas.isEmpty(), "the list follows the map only once the user moves it")
    }

    /** Nothing installed for the library: the case the map-online switch exists for (OB-D8). */
    private class NothingInstalled : PhotoMapTiles {
        override suspend fun opening(target: BasemapBounds?): String? = null
        override fun covers(tilesUrl: String, point: BasemapCoord) = true
        override suspend fun stream(source: RegionStreamSource, point: BasemapCoord): String? {
            source.readRange(0L, 127)
            return "stream:${source.id}"
        }
    }

    private fun ComposeUiTest.openMap(
        tiles: PhotoMapTiles,
        provider: PhotoMapStreamProvider,
        drawn: Drawn,
        openOnline: Boolean,
        streaming: MutableList<Boolean> = mutableListOf(),
        openOnlineAt: BasemapCoord? = null,
    ) = setContent {
        TenshuTheme {
            Box(Modifier.size(400.dp, 300.dp)) {
                PhotoLiveMap(
                    points = listOf(florence, rome), current = rome, currentThumbnail = null,
                    modifier = Modifier, height = null, initialCamera = null, opening = 0,
                    onVisibleArea = {}, streamAfterGesture = provider, onStreaming = { streaming += it },
                    openOnline = openOnline, openOnlineAt = openOnlineAt, tiles = tiles, render = render(drawn), content = {},
                )
            }
        }
    }

    /** ⚠⚠ §5 unchanged with the switch off: a blank opening stays blank, and nothing is asked or read. */
    @Test
    fun aBlankOpeningIsNotStreamedWhileTheMapIsOffline() = runComposeUiTest {
        val recording = RecordingSource()
        val provider = RecordingProvider(recording.source)
        val drawn = Drawn()
        openMap(NothingInstalled(), provider, drawn, openOnline = false)
        waitForIdle()
        assertTrue(drawn.urls.isEmpty(), "no installed data: the map is not available, not streamed")
        assertTrue(provider.asked.isEmpty(), "no stream may be asked for the opening view")
        assertTrue(recording.reads.isEmpty(), "no stream byte may be read for the opening view")
    }

    /** OB-D8: the user turned the map online, so a blank opening streams the library's view, once. */
    @Test
    fun aBlankOpeningStreamsOnceTheUserTurnedTheMapOnline() = runComposeUiTest {
        val recording = RecordingSource()
        val provider = RecordingProvider(recording.source)
        val drawn = Drawn()
        val streaming = mutableListOf<Boolean>()
        openMap(NothingInstalled(), provider, drawn, openOnline = true, streaming = streaming)
        waitUntil { drawn.urls.isNotEmpty() }
        waitForIdle()
        assertEquals(listOf("stream:stream-lazio"), drawn.urls)
        assertEquals(1, provider.asked.size, "one stream for the opening, at the library's centre")
        val asked = provider.asked.single()
        assertTrue(asked.latitude in rome.latitude..florence.latitude && asked.longitude in florence.longitude..rome.longitude)
        assertEquals(true, streaming.last(), "words saying no region is installed must not stand over it")
    }

    /** ⚠ An installed region that fails to stage is "Map not available", never a reason to stream. */
    @Test
    fun aRegionThatFailsToStageIsNotStreamedEvenOnline() = runComposeUiTest {
        val recording = RecordingSource()
        val provider = RecordingProvider(recording.source)
        val drawn = Drawn()
        val failing = object : PhotoMapTiles {
            override suspend fun opening(target: BasemapBounds?): String = throw java.io.IOException("disk full")
            override fun covers(tilesUrl: String, point: BasemapCoord) = true
            override suspend fun stream(source: RegionStreamSource, point: BasemapCoord): String? = "stream:${source.id}"
        }
        openMap(failing, provider, drawn, openOnline = true)
        waitForIdle()
        assertTrue(drawn.urls.isEmpty())
        assertTrue(provider.asked.isEmpty())
    }

    /** ⚠ Online is a fallback, not a preference: an installed region still opens the map, unstreamed. */
    @Test
    fun anInstalledOpeningIsNotStreamedEvenOnline() = runComposeUiTest {
        val recording = RecordingSource()
        val provider = RecordingProvider(recording.source)
        val drawn = Drawn()
        openMap(FakeTiles(), provider, drawn, openOnline = true, openOnlineAt = florence)
        waitUntil { drawn.scene != null }
        waitForIdle()
        assertEquals(listOf("pmtiles://file:///regions/firenze.pmtiles"), drawn.urls)
        assertTrue(provider.asked.isEmpty())
        assertTrue(recording.reads.isEmpty())
    }

    /**
     * With no anchor the point is only the extent's centre, which may lie outside the installed region the
     * photos are in (a catalog that could not be read): the installed opening draws and is not streamed past.
     */
    @Test
    fun anInstalledOpeningWithNoAnchorIsNotStreamedPast() = runComposeUiTest {
        val recording = RecordingSource()
        val provider = RecordingProvider(recording.source)
        val drawn = Drawn()
        openMap(FakeTiles(), provider, drawn, openOnline = true, openOnlineAt = null)
        waitUntil { drawn.scene != null }
        waitForIdle()
        assertEquals(listOf("pmtiles://file:///regions/firenze.pmtiles"), drawn.urls)
        assertTrue(provider.asked.isEmpty(), "streamed past an installed region with no anchor")
    }

    /**
     * ⚠⚠ An opening that does not draw the library is not "installed": Android opens its bundled demo
     * extract when no region is downloaded, and online that blank demo kept the map from streaming (found
     * on a phone, 2026-12-19). Online, it streams at the anchor; offline it stays as it was.
     */
    @Test
    fun anOpeningThatDoesNotDrawTheAnchorStreamsOnline() = runComposeUiTest {
        val recording = RecordingSource()
        val provider = RecordingProvider(recording.source)
        val drawn = Drawn()
        openMap(FakeTiles(), provider, drawn, openOnline = true, openOnlineAt = rome)
        waitUntil { drawn.urls.isNotEmpty() }
        waitForIdle()
        assertEquals(listOf("stream:stream-lazio"), drawn.urls)
        assertEquals(listOf(rome), provider.asked)
    }

    @Test
    fun anOpeningThatDoesNotDrawTheAnchorIsNotStreamedOffline() = runComposeUiTest {
        val recording = RecordingSource()
        val provider = RecordingProvider(recording.source)
        val drawn = Drawn()
        openMap(FakeTiles(), provider, drawn, openOnline = false, openOnlineAt = rome)
        waitUntil { drawn.scene != null }
        waitForIdle()
        assertEquals(listOf("pmtiles://file:///regions/firenze.pmtiles"), drawn.urls)
        assertTrue(provider.asked.isEmpty())
        assertTrue(recording.reads.isEmpty())
    }

    /** ⚠ An opening that fails to stage (a full disk) is "Map not available", never a crash. */
    @Test
    fun anOpeningThatThrowsLeavesTheMapUnavailable() = runComposeUiTest {
        val drawn = Drawn()
        val failing = object : PhotoMapTiles {
            override suspend fun opening(target: BasemapBounds?): String = throw java.io.IOException("disk full")
            override fun covers(tilesUrl: String, point: BasemapCoord) = true
            override suspend fun stream(source: RegionStreamSource, point: BasemapCoord): String? = null
        }
        setContent {
            TenshuTheme {
                Box(Modifier.size(400.dp, 300.dp)) {
                    PhotoLiveMap(
                        points = listOf(florence, rome), current = rome, currentThumbnail = null,
                        modifier = Modifier, height = null, initialCamera = null, opening = 0,
                        onVisibleArea = {}, streamAfterGesture = null,
                        tiles = failing, render = render(drawn), content = {},
                    )
                }
            }
        }
        waitForIdle()
        assertTrue(drawn.urls.isEmpty(), "nothing to draw")
    }

    @Test
    fun aMoveInsideTheInstalledRegionReportsTheAreaAndStillStreamsNothing() = runComposeUiTest {
        val recording = RecordingSource()
        val provider = RecordingProvider(recording.source)
        val drawn = Drawn()
        val areas = mutableListOf<PhotoMapArea>()
        setContent {
            TenshuTheme {
                PhotoLiveMap(
                    points = listOf(florence, rome), current = null, currentThumbnail = null,
                    modifier = Modifier, height = null, initialCamera = null, opening = 0,
                    onVisibleArea = { areas += it }, streamAfterGesture = provider,
                    tiles = FakeTiles(), render = render(drawn), content = {},
                )
            }
        }
        waitUntil { drawn.scene != null }
        runOnIdle { drawn.scene!!.userMovedTo(fiesole) }
        waitForIdle()
        assertEquals(1, areas.size)
        assertTrue(areas.single().contains(fiesole.latitude, fiesole.longitude))
        assertTrue(provider.asked.isEmpty(), "installed data covers it: nothing to stream")
        assertTrue(recording.reads.isEmpty())
    }

    @Test
    fun aMoveOffTheInstalledRegionAttachesTheStreamAtTheUsersViewAndShowAllDetachesIt() = runComposeUiTest {
        val recording = RecordingSource()
        val provider = RecordingProvider(recording.source)
        val drawn = Drawn()
        val tiles = FakeTiles()
        var opening by mutableIntStateOf(0)
        val streaming = mutableListOf<Boolean>()
        setContent {
            TenshuTheme {
                PhotoLiveMap(
                    points = listOf(florence, rome), current = null, currentThumbnail = null,
                    modifier = Modifier, height = null, initialCamera = null, opening = opening,
                    onVisibleArea = {}, streamAfterGesture = provider, onStreaming = { streaming += it },
                    tiles = tiles, render = render(drawn), content = {},
                )
            }
        }
        waitUntil { drawn.scene != null }
        val before = drawn.scene
        runOnIdle { drawn.scene!!.userMovedTo(rome) }
        waitUntil { drawn.urls.size == 2 }
        // ⚠ Said once the stream draws, so words saying no region is installed can step aside.
        waitUntil { streaming.lastOrNull() == true }
        assertEquals(listOf(false, true), streaming)

        // Asked once, with where the user went, never the library's extent.
        assertEquals(listOf(BasemapCoord(rome.latitude, rome.longitude, 12.0)), provider.asked)
        assertEquals("stream:stream-lazio", drawn.urls.last())
        assertTrue(recording.reads.isNotEmpty())
        // ⚠⚠ The same scene: the map stays mounted, so the engine keeps the user's camera and only its
        // style changes. A new scene would be a new map at the opening camera, streamed.
        assertTrue(before === drawn.scene)

        // A move the stream draws does not ask again.
        runOnIdle { drawn.scene!!.userMovedTo(rome.copy(latitude = 41.0)) }
        waitForIdle()
        assertEquals(1, provider.asked.size)

        // Show all: reopen on installed data, unstreamed, and the gate is shut again until a move.
        val readsBefore = recording.reads.size
        opening = 1
        waitUntil { drawn.urls.last().endsWith("firenze.pmtiles") }
        waitForIdle()
        assertEquals(2, tiles.openings)
        assertEquals(listOf(false, true, false), streaming, "Show all draws installed data again")
        assertEquals(1, provider.asked.size)
        assertEquals(readsBefore, recording.reads.size)
        runOnIdle { drawn.scene!!.userMovedTo(rome) }
        waitUntil { provider.asked.size == 2 }
    }

    /** ⚠⚠ PM-D5: a library that grows while the map is open must not take the user's camera away. */
    @Test
    fun aLibraryThatOutgrowsTheMapReopensItOnlyWhileTheUserHasNotTouchedIt() = runComposeUiTest {
        val drawn = Drawn()
        val tiles = FakeTiles()
        var opening by mutableIntStateOf(0)
        var library by androidx.compose.runtime.mutableStateOf(listOf(florence))
        setContent {
            TenshuTheme {
                PhotoLiveMap(
                    points = library, current = null, currentThumbnail = null,
                    modifier = Modifier, height = null, initialCamera = null, opening = opening,
                    onVisibleArea = {}, streamAfterGesture = null,
                    tiles = tiles, render = render(drawn), content = {},
                )
            }
        }
        waitUntil { tiles.openings == 1 && drawn.scene != null }

        library = listOf(florence, rome)
        waitUntil { tiles.openings == 2 }

        // ⚠ The first touch, not the settled move: photos may land while the finger is still down.
        runOnIdle { drawn.scene!!.events.onUserTouch() }
        waitForIdle()
        library = listOf(florence, rome, BasemapCoord(52.5, 13.4))
        waitForIdle()
        assertEquals(2, tiles.openings, "the map stays mounted under the user")
        assertEquals(3, drawn.scene!!.heat.size, "and draws the photo that arrived")

        opening = 1
        waitUntil { tiles.openings == 3 }
    }

    /** ⚠ A stream whose style fails is "Map not available", not streamed tiles: it says so. */
    @Test
    fun aStreamThatFailsToDrawIsNotStreaming() = runComposeUiTest {
        val recording = RecordingSource()
        val provider = RecordingProvider(recording.source)
        var scene: PhotoMapScene? = null
        val streaming = mutableListOf<Boolean>()
        val failsOnStream: PhotoMapRender = { s: PhotoMapScene, url: String, onFailed: () -> Unit, _: Modifier, _: @Composable BoxScope.() -> Unit ->
            scene = s
            if (url.startsWith("stream:")) androidx.compose.runtime.LaunchedEffect(url) { onFailed() }
        }
        setContent {
            TenshuTheme {
                PhotoLiveMap(
                    points = listOf(florence, rome), current = null, currentThumbnail = null,
                    modifier = Modifier, height = null, initialCamera = null, opening = 0,
                    onVisibleArea = {}, streamAfterGesture = provider, onStreaming = { streaming += it },
                    tiles = FakeTiles(), render = failsOnStream, content = {},
                )
            }
        }
        waitUntil { scene != null }
        runOnIdle { scene!!.userMovedTo(rome) }
        waitUntil { streaming.size >= 3 }
        assertEquals(listOf(false, true, false), streaming)
    }

    @Test
    fun aProviderWithNothingThereLeavesTheMapOnItsOpeningArchive() = runComposeUiTest {
        val provider = RecordingProvider(null)
        val drawn = Drawn()
        setContent {
            TenshuTheme {
                PhotoLiveMap(
                    points = listOf(florence, rome), current = null, currentThumbnail = null,
                    modifier = Modifier, height = null, initialCamera = null, opening = 0,
                    onVisibleArea = {}, streamAfterGesture = provider,
                    tiles = FakeTiles(), render = render(drawn), content = {},
                )
            }
        }
        waitUntil { drawn.scene != null }
        runOnIdle { drawn.scene!!.userMovedTo(rome) }
        waitUntil { provider.asked.size == 1 }
        waitForIdle()
        assertEquals(1, drawn.urls.size)
        // The gate stays open: the next move may find one.
        runOnIdle { drawn.scene!!.userMovedTo(rome.copy(latitude = 41.5)) }
        waitUntil { provider.asked.size == 2 }
    }

    /** ⚠ The gate never swaps one archive for itself: the same stream again is no stream. */
    @Test
    fun theGateNeverAttachesTheSameStreamTwice() = runTest {
        val recording = RecordingSource()
        val provider = RecordingProvider(recording.source)
        val gate = PhotoStreamGate({ provider }, FakeTiles())
        assertEquals("stream:stream-lazio", gate.attach(rome))
        assertNull(gate.attach(rome.copy(latitude = 41.0)), "the archive already drawn is not attached again")
        assertNull(PhotoStreamGate({ null }, FakeTiles()).attach(rome), "no provider, no stream")
    }

    // --- a regional stream gives way to the world (`photos-places-map.md` §6.7) ---------------------

    private val lazioBounds = BasemapBounds(41.0, 11.4, 42.9, 14.1)
    private val milan = BasemapCoord(45.4642, 9.1900)
    private val paris = BasemapCoord(48.8566, 2.3522)

    /** Lazio where it is asked inside Lazio's box, else the whole world: `streamRegionFor`'s order. */
    private class RegionalThenWorldProvider(private val lazio: RegionStreamSource, private val world: RegionStreamSource) :
        PhotoMapStreamProvider {
        val asked = mutableListOf<BasemapCoord>()
        override suspend fun streamFor(center: BasemapCoord): RegionStreamSource {
            asked += center
            val inLazio = center.latitude in 41.0..42.9 && center.longitude in 11.4..14.1
            return if (inLazio) lazio else world
        }
    }

    /** The installed Firenze archive, and each stream covering what its header says. */
    private inner class BoundedTiles : PhotoMapTiles {
        override suspend fun opening(target: BasemapBounds?): String = "pmtiles://file:///regions/firenze.pmtiles"

        override fun covers(tilesUrl: String, point: BasemapCoord): Boolean = when (tilesUrl) {
            "pmtiles://file:///regions/firenze.pmtiles" -> firenzeBounds.intersects(point.box())
            "stream:lazio" -> lazioBounds.intersects(point.box())
            else -> true
        }

        override suspend fun stream(source: RegionStreamSource, point: BasemapCoord): String? {
            source.readRange(0L, 127)
            return "stream:${source.id}".takeIf { covers(it, point) }
        }
    }

    private fun BasemapCoord.box() = BasemapBounds(latitude, longitude, latitude, longitude)

    /**
     * ⚠⚠ The bug found on Windows (2026-12-26): the first move off the installed region attached a regional
     * stream, and the gate, holding one stream per opening, never asked again. Everything outside that region
     * stayed black until the map was opened again. Now a move off the attached stream asks once more, and the
     * whole-world stream replaces it on the same mounted map.
     */
    @Test
    fun aMoveOffARegionalStreamAttachesTheWorldInTheSameOpening() = runComposeUiTest {
        val lazio = RegionStreamSource("lazio", 1_000L) { _, length -> ByteArray(length) }
        val world = RegionStreamSource("world", 1_000L) { _, length -> ByteArray(length) }
        val provider = RegionalThenWorldProvider(lazio, world)
        val drawn = Drawn()
        setContent {
            TenshuTheme {
                PhotoLiveMap(
                    points = listOf(florence, rome), current = null, currentThumbnail = null,
                    modifier = Modifier, height = null, initialCamera = null, opening = 0,
                    onVisibleArea = {}, streamAfterGesture = provider,
                    tiles = BoundedTiles(), render = render(drawn), content = {},
                )
            }
        }
        waitUntil { drawn.scene != null }
        val before = drawn.scene
        runOnIdle { drawn.scene!!.userMovedTo(rome) }
        waitUntil { drawn.urls.lastOrNull() == "stream:lazio" }

        // Inside Lazio: it draws there, nothing more is asked.
        runOnIdle { drawn.scene!!.userMovedTo(rome.copy(latitude = 42.0)) }
        waitForIdle()
        assertEquals(1, provider.asked.size)

        // Off it: the world, in this opening, on the same map.
        runOnIdle { drawn.scene!!.userMovedTo(milan) }
        waitUntil { drawn.urls.lastOrNull() == "stream:world" }
        assertEquals(2, provider.asked.size)
        assertTrue(before === drawn.scene, "a style swap on the mounted map, never a new map at the opening camera")

        // The world draws everywhere: no further ask, wherever the user goes.
        runOnIdle { drawn.scene!!.userMovedTo(paris) }
        waitForIdle()
        assertEquals(2, provider.asked.size)
        assertEquals(listOf("pmtiles://file:///regions/firenze.pmtiles", "stream:lazio", "stream:world"), drawn.urls)
    }

    /** Without a whole-world region, regional streams could follow the user forever: bounded per opening. */
    @Test
    fun theGateAttachesAtMostAFewStreamsPerOpening() = runTest {
        var n = 0
        val provider = PhotoMapStreamProvider { RegionStreamSource("region-${n++}", 1_000L) { _, length -> ByteArray(length) } }
        val gate = PhotoStreamGate({ provider }, NothingInstalled())
        val attached = (0 until 10).mapNotNull { i -> gate.attach(rome.copy(latitude = 30.0 + i)) }
        assertEquals(PhotoStreamGate.MAX_STREAMS_PER_OPENING, attached.size)
        assertEquals(attached.size, attached.toSet().size)
    }

    /** Panning over open sea must not ask Control for a catalog and a header on every move. */
    @Test
    fun aGateThatFindsNothingStopsAskingAfterAFewMoves() = runTest {
        val nothing = RecordingProvider(null)
        val gate = PhotoStreamGate({ nothing }, FakeTiles())
        repeat(10) { i -> assertNull(gate.attach(rome.copy(latitude = 30.0 + i))) }
        assertEquals(PhotoStreamGate.MAX_FAILED_ATTEMPTS, nothing.asked.size)
    }

    // --- what an attach costs, and what a failed one costs (`photos-places-map.md` §6.8) -------------

    private val toscanaBounds = BasemapBounds(42.2, 9.6, 44.5, 12.4)
    private val tyrrhenian = BasemapCoord(40.0, 11.0)
    private val adriatic = BasemapCoord(43.5, 15.0)

    private fun region(id: String, onDevice: Boolean = false) =
        RegionStreamSource(id, 1_000L, onDevice) { _, length -> ByteArray(length) }

    /** Which region each point streams, as Control would answer; null where it has none. Counts the asks. */
    private class PlacedProvider(private val place: suspend (BasemapCoord) -> RegionStreamSource?) : PhotoMapStreamProvider {
        val asked = mutableListOf<BasemapCoord>()
        override suspend fun streamFor(center: BasemapCoord): RegionStreamSource? {
            asked += center
            return place(center)
        }
    }

    /** The installed Firenze file, and streams of Toscana and Lazio covering their boxes; any other covers all. */
    private inner class RegionalTiles : PhotoMapTiles {
        val headerReads = mutableListOf<String>()
        override suspend fun opening(target: BasemapBounds?): String = "pmtiles://file:///regions/firenze.pmtiles"

        override fun covers(tilesUrl: String, point: BasemapCoord): Boolean = when (tilesUrl) {
            "pmtiles://file:///regions/firenze.pmtiles" -> firenzeBounds.intersects(point.box())
            "stream:toscana" -> toscanaBounds.intersects(point.box())
            "stream:lazio" -> lazioBounds.intersects(point.box())
            else -> true
        }

        override suspend fun stream(source: RegionStreamSource, point: BasemapCoord): String? {
            headerReads += source.id
            return "stream:${source.id}".takeIf { covers(it, point) }
        }
    }

    private fun BasemapCoord.inside(box: BasemapBounds) = box.intersects(box())

    private fun ComposeUiTest.openOn(tiles: PhotoMapTiles, provider: PhotoMapStreamProvider, drawn: Drawn) {
        setContent {
            TenshuTheme {
                PhotoLiveMap(
                    points = listOf(florence, rome), current = null, currentThumbnail = null,
                    modifier = Modifier, height = null, initialCamera = null, opening = 0,
                    onVisibleArea = {}, streamAfterGesture = provider,
                    tiles = tiles, render = render(drawn), content = {},
                )
            }
        }
        waitUntil { drawn.scene != null }
    }

    private fun ComposeUiTest.moveAndDraw(drawn: Drawn, to: BasemapCoord, url: String) {
        runOnIdle { drawn.scene!!.userMovedTo(to) }
        waitUntil { drawn.urls.lastOrNull() == url }
    }

    /**
     * ⚠⚠ Two downloaded regions: going back and forth between them reads the device's disk, and must not
     * spend the streams an opening may attach. The world still attaches after it, where neither has anything.
     */
    @Test
    fun movesBetweenDownloadedRegionsDoNotSpendTheOpeningsStreams() = runComposeUiTest {
        val toscana = region("toscana", onDevice = true)
        val lazio = region("lazio", onDevice = true)
        val world = region("world")
        val provider = PlacedProvider { at ->
            when {
                at.inside(lazioBounds) -> lazio
                at.inside(toscanaBounds) -> toscana
                else -> world
            }
        }
        val drawn = Drawn()
        openOn(RegionalTiles(), provider, drawn)

        val siena = BasemapCoord(43.3188, 11.3308)
        moveAndDraw(drawn, rome, "stream:lazio")
        moveAndDraw(drawn, siena, "stream:toscana")
        moveAndDraw(drawn, rome, "stream:lazio")
        moveAndDraw(drawn, siena, "stream:toscana")
        moveAndDraw(drawn, rome, "stream:lazio")
        moveAndDraw(drawn, milan, "stream:world")
    }

    /**
     * A stream attached earlier in the opening is attached again without counting, and without a second
     * header read: its tiles are the ones already fetched.
     */
    @Test
    fun aStreamAttachedEarlierInTheOpeningIsNotCountedOrReadAgain() = runTest {
        val toscana = region("toscana")
        val lazio = region("lazio")
        val world = region("world")
        val provider = PlacedProvider { at ->
            when {
                at.inside(lazioBounds) -> lazio
                at.inside(toscanaBounds) -> toscana
                else -> world
            }
        }
        val tiles = RegionalTiles()
        val gate = PhotoStreamGate({ provider }, tiles)
        val siena = BasemapCoord(43.3188, 11.3308)
        assertEquals("stream:lazio", gate.attach(rome))
        assertEquals("stream:toscana", gate.attach(siena))
        assertEquals("stream:lazio", gate.attach(rome))
        assertEquals("stream:toscana", gate.attach(siena))
        assertEquals("stream:world", gate.attach(milan))
        assertEquals(listOf("lazio", "toscana", "world"), tiles.headerReads)
    }

    /**
     * ⚠⚠ What the bound is for is unchanged: streams read from the tile host are still counted, and one
     * past the bound is refused before its header is read. A downloaded region still attaches after that.
     */
    @Test
    fun streamsFromTheTileHostStayBoundedWhileDownloadedOnesStillAttach() = runTest {
        var n = 0
        var downloaded = false
        val provider = PhotoMapStreamProvider {
            if (downloaded) region("downloaded", onDevice = true) else region("region-${n++}")
        }
        val headers = mutableListOf<String>()
        val tiles = object : PhotoMapTiles {
            override suspend fun opening(target: BasemapBounds?): String? = null
            override fun covers(tilesUrl: String, point: BasemapCoord) = true
            override suspend fun stream(source: RegionStreamSource, point: BasemapCoord): String {
                headers += source.id
                return "stream:${source.id}"
            }
        }
        val gate = PhotoStreamGate({ provider }, tiles)
        val attached = (0 until 5).mapNotNull { i -> gate.attach(rome.copy(latitude = 30.0 + i)) }
        assertEquals(PhotoStreamGate.MAX_STREAMS_PER_OPENING, attached.size)
        assertEquals(PhotoStreamGate.MAX_STREAMS_PER_OPENING, headers.size, "a refused stream's header is never read")

        downloaded = true
        assertEquals("stream:downloaded", gate.attach(rome))
    }

    /**
     * ⚠⚠ Two moves over open sea and one read that failed must not shut the world out: a place with no
     * region and a read that failed are counted apart (`photos-places-map.md` §6.8).
     */
    @Test
    fun twoPlacesWithNoRegionAndOneFailedReadStillLeaveTheWorldAskable() = runComposeUiTest {
        val world = region("world")
        var blips = 1
        val provider = PlacedProvider { at ->
            when {
                at == tyrrhenian.copy(zoom = 12.0) || at == adriatic.copy(zoom = 12.0) -> null
                blips-- > 0 -> throw java.io.IOException("the catalog read timed out")
                else -> world
            }
        }
        val drawn = Drawn()
        openOn(RegionalTiles(), provider, drawn)

        runOnIdle { drawn.scene!!.userMovedTo(tyrrhenian) }
        waitUntil { provider.asked.size == 1 }
        runOnIdle { drawn.scene!!.userMovedTo(adriatic) }
        waitUntil { provider.asked.size == 2 }
        runOnIdle { drawn.scene!!.userMovedTo(milan) }
        waitUntil { provider.asked.size == 3 }
        waitForIdle()
        assertEquals(1, drawn.urls.size, "the read failed: nothing attached yet")

        moveAndDraw(drawn, paris, "stream:world")
    }

    /** A header that cannot be read is a failed read, not a place with no region. */
    @Test
    fun aHeaderThatCannotBeReadCountsAsAFailedReadNotAsNoRegion() = runTest {
        var broken = true
        val provider = PlacedProvider { at -> if (at.latitude < 35.0) null else region("world") }
        val tiles = object : PhotoMapTiles {
            override suspend fun opening(target: BasemapBounds?): String? = null
            override fun covers(tilesUrl: String, point: BasemapCoord) = true
            override suspend fun stream(source: RegionStreamSource, point: BasemapCoord): String =
                if (broken) throw java.io.IOException("the header read timed out") else "stream:${source.id}"
        }
        val gate = PhotoStreamGate({ provider }, tiles)
        assertNull(gate.attach(rome.copy(latitude = 30.0)))
        assertNull(gate.attach(rome.copy(latitude = 31.0)))
        assertNull(gate.attach(milan))
        assertNull(gate.attach(paris))
        broken = false
        assertEquals("stream:world", gate.attach(milan))
    }

    /** An attach clears both counts: a long opening does not add up its failures across what worked between. */
    @Test
    fun anAttachClearsTheFailuresBeforeIt() = runTest {
        var up = true
        val provider = PlacedProvider { at ->
            when {
                !up -> throw java.io.IOException("Control did not answer")
                at.inside(lazioBounds) -> region("lazio", onDevice = true)
                at.inside(toscanaBounds) -> region("toscana", onDevice = true)
                else -> region("world")
            }
        }
        val gate = PhotoStreamGate({ provider }, RegionalTiles())
        val siena = BasemapCoord(43.3188, 11.3308)
        repeat(3) {
            up = false
            repeat(PhotoStreamGate.MAX_FAILED_ATTEMPTS - 1) { assertNull(gate.attach(milan)) }
            up = true
            assertEquals("stream:lazio", gate.attach(rome))
            assertEquals("stream:toscana", gate.attach(siena))
        }
        assertEquals("stream:world", gate.attach(milan))
    }

    /** Reads that keep failing still stop being repeated on every move. */
    @Test
    fun readsThatKeepFailingStopBeingAsked() = runTest {
        val provider = PlacedProvider { throw java.io.IOException("Control did not answer") }
        val gate = PhotoStreamGate({ provider }, RegionalTiles())
        repeat(10) { i -> assertNull(gate.attach(rome.copy(latitude = 30.0 + i))) }
        assertEquals(PhotoStreamGate.MAX_FAILED_ATTEMPTS, provider.asked.size)
    }

    /**
     * ⚠⚠ A move the user makes while a stream is being attached is looked at when that attach is done: off
     * the stream it found, the map asks again there, with no further gesture.
     */
    @Test
    fun aMoveMadeWhileAStreamAttachesIsAnsweredWhenItHasAttached() = runComposeUiTest {
        val lazio = region("lazio")
        val world = region("world")
        val slow = kotlinx.coroutines.CompletableDeferred<Unit>()
        val provider = PlacedProvider { at ->
            if (at.inside(lazioBounds)) {
                slow.await()
                lazio
            } else {
                world
            }
        }
        val drawn = Drawn()
        openOn(RegionalTiles(), provider, drawn)

        runOnIdle { drawn.scene!!.userMovedTo(rome) }
        waitUntil { provider.asked.size == 1 }
        runOnIdle { drawn.scene!!.userMovedTo(milan) }
        waitForIdle()
        assertEquals(1, provider.asked.size, "one attach at a time")
        slow.complete(Unit)

        waitUntil { drawn.urls.lastOrNull() == "stream:world" }
        assertEquals(listOf(rome.copy(zoom = 12.0), milan.copy(zoom = 12.0)), provider.asked)
    }

    /**
     * ⚠⚠ Back on the archive the map draws before the stream arrives: nothing is swapped in. The stream found
     * for where the user was would draw nothing where they are now.
     */
    @Test
    fun aUserBackOnTheDrawnArchiveBeforeAStreamArrivesKeepsIt() = runComposeUiTest {
        val lazio = region("lazio")
        val slow = kotlinx.coroutines.CompletableDeferred<Unit>()
        val provider = PlacedProvider {
            slow.await()
            lazio
        }
        val drawn = Drawn()
        val streaming = mutableListOf<Boolean>()
        setContent {
            TenshuTheme {
                PhotoLiveMap(
                    points = listOf(florence, rome), current = null, currentThumbnail = null,
                    modifier = Modifier, height = null, initialCamera = null, opening = 0,
                    onVisibleArea = {}, streamAfterGesture = provider, onStreaming = { streaming += it },
                    tiles = RegionalTiles(), render = render(drawn), content = {},
                )
            }
        }
        waitUntil { drawn.scene != null }

        runOnIdle { drawn.scene!!.userMovedTo(rome) }
        waitUntil { provider.asked.size == 1 }
        runOnIdle { drawn.scene!!.userMovedTo(fiesole) }
        waitForIdle()
        slow.complete(Unit)
        waitForIdle()

        assertEquals(listOf("pmtiles://file:///regions/firenze.pmtiles"), drawn.urls)
        assertEquals(listOf(false), streaming)
        assertEquals(1, provider.asked.size)

        // The stream is still there for the next move off the installed region.
        moveAndDraw(drawn, rome, "stream:lazio")
    }

    // --- the desktop tile seam --------------------------------------------------------------------

    private class FakeLive(private val file: String?) : DesktopLiveBasemap {
        val streamed = mutableListOf<String>()
        var asked: Pair<String?, BasemapBounds?>? = null
        override fun isAvailable() = true
        override fun canPresentIn(window: Window) = true
        override fun prepareAssets() = Unit
        override fun resolveTiles(regionBundlePath: String?, target: BasemapBounds?): String? {
            asked = regionBundlePath to target
            return file
        }
        override fun streamTilesUrl(source: RegionStreamSource): String {
            streamed += source.id
            return "stream:${source.id}"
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
        ) = Unit
    }

    private val archive = File("src/androidMain/assets/tenshu_basemap.pmtiles")

    @Test
    fun theDesktopOpeningIsTheInstalledArchiveAndNeverAStream() = runTest {
        val live = FakeLive(archive.absolutePath)
        val tiles = DesktopPhotoMapTiles(live, "/regions/toscana.pmtiles")
        val target = BasemapBounds(43.7, 11.2, 43.8, 11.3)
        assertEquals("pmtiles://file://${archive.absolutePath}", tiles.opening(target))
        assertEquals("/regions/toscana.pmtiles" to target, live.asked)
        assertTrue(live.streamed.isEmpty())
    }

    @Test
    fun theOpeningArchiveCoversWhatItsHeaderSays() {
        val tiles = DesktopPhotoMapTiles(FakeLive(null), null)
        val url = "pmtiles://file://${archive.absolutePath}"
        assertTrue(tiles.covers(url, florence))
        assertFalse(tiles.covers(url, rome))
        assertTrue(tiles.covers("stream:x", rome), "a stream whose header was never read: unknown counts as yes")
    }

    @Test
    fun aStreamThatMissesThePointIsRefused() = runTest {
        // The catalog falls back to its first region: one elsewhere must not draw empty tiles.
        val live = FakeLive(null)
        val firenze = RegionStreamSource("firenze", archive.length()) { offset, length ->
            java.io.RandomAccessFile(archive, "r").use { f -> f.seek(offset); ByteArray(length).also(f::readFully) }
        }
        val tiles = DesktopPhotoMapTiles(live, null)
        assertNull(tiles.stream(firenze, rome))
        assertEquals("stream:firenze", tiles.stream(firenze, florence))
    }

    /**
     * ⚠⚠ An attached stream covers what its header says, not everywhere: otherwise a move off a regional
     * stream is never seen, and the world never replaces it (`photos-places-map.md` §6.7).
     */
    @Test
    fun anAttachedStreamCoversWhatItsHeaderSays() = runTest {
        val firenze = RegionStreamSource("firenze", archive.length()) { offset, length ->
            java.io.RandomAccessFile(archive, "r").use { f -> f.seek(offset); ByteArray(length).also(f::readFully) }
        }
        val tiles = DesktopPhotoMapTiles(FakeLive(null), null)
        val url = assertNotNull(tiles.stream(firenze, florence))
        assertTrue(tiles.covers(url, florence))
        assertFalse(tiles.covers(url, rome), "off the attached stream, the gate may ask again")
    }

    // --- an installed region read in place (`maps-region-delivery.md` §7.2) ------------------------

    /** The demo archive as an installed region read through Control, counting what was read. */
    private class InPlace(private val file: File) {
        val reads = mutableListOf<LongRange>()
        var gone = false
        val source = RegionStreamSource("installed-firenze", file.length()) { offset, length ->
            if (gone) return@RegionStreamSource null
            reads += offset until offset + length
            java.io.RandomAccessFile(file, "r").use { f -> f.seek(offset); ByteArray(length).also(f::readFully) }
        }
    }

    /** ⚠⚠ The desktop opens an installed region read in place: no copy, no file, and never the tile host. */
    @Test
    fun anInstalledRegionReadInPlaceOpensTheMap_andNeverAsksForAFile() = runTest {
        val live = FakeLive(archive.absolutePath)
        val installed = InPlace(archive)
        val tiles = DesktopPhotoMapTiles(live, regionBundlePath = null, installedRegion = installed.source)
        val url = tiles.opening(BasemapBounds(43.7, 11.2, 43.8, 11.3))
        assertEquals("stream:installed-firenze", url)
        assertNull(live.asked, "an installed region read in place needs no file")
        assertEquals(listOf(0L until 127L), installed.reads, "only its header, to see what it covers")
        assertEquals("installed", tiles.kindOf(url!!))
        assertEquals("file", tiles.kindOf("pmtiles://file:///x.pmtiles"))
        assertEquals("stream", tiles.kindOf("stream:other"))
    }

    /**
     * ⚠⚠ The installed region covers what its header says, unlike a stream: a user who pans out of it can
     * still have a stream attached there, after their gesture.
     */
    @Test
    fun anInstalledRegionCoversWhatItsHeaderSays() = runTest {
        val tiles = DesktopPhotoMapTiles(FakeLive(null), null, InPlace(archive).source)
        val url = assertNotNull(tiles.opening(BasemapBounds(43.7, 11.2, 43.8, 11.3)))
        assertTrue(tiles.covers(url, florence))
        assertFalse(tiles.covers(url, rome), "outside it, the gate may attach a stream after a move")
    }

    /** An installed region elsewhere draws nothing for the library: the demo or "Map not available", as for a file. */
    @Test
    fun anInstalledRegionThatMissesTheLibraryIsNotOpened() = runTest {
        val live = FakeLive(null)
        val tiles = DesktopPhotoMapTiles(live, null, InPlace(archive).source)
        val romeBox = BasemapBounds(41.8, 12.4, 41.9, 12.5)
        assertNull(tiles.opening(romeBox))
        assertEquals(null to romeBox, live.asked, "fell back to the file path, which has nothing")
        assertTrue(live.streamed.isEmpty())
    }

    /**
     * ⚠⚠ Control gone before the header is read: a failure, as a staging copy that failed was. [PhotoLiveMap] then
     * says "Map not available" and never streams the opening, even with the map turned online.
     */
    @Test
    fun anInstalledRegionWhoseHeaderCannotBeReadFailsTheOpening() = runTest {
        val installed = InPlace(archive).apply { gone = true }
        val live = FakeLive(archive.absolutePath)
        val tiles = DesktopPhotoMapTiles(live, null, installed.source)
        assertFailsWith<IllegalStateException> { tiles.opening(BasemapBounds(43.7, 11.2, 43.8, 11.3)) }
        assertTrue(live.streamed.isEmpty())

        // A short header is no header: unknown bounds would open a blank map that "covers" everywhere.
        val short = RegionStreamSource("installed-short", archive.length()) { _, _ -> ByteArray(10) }
        assertFailsWith<IllegalStateException> {
            DesktopPhotoMapTiles(live, null, short).opening(BasemapBounds(43.7, 11.2, 43.8, 11.3))
        }
        assertTrue(live.streamed.isEmpty())
    }
}
