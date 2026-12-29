package app.tenshu.photos.ui

import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.v2.runComposeUiTest
import app.tenshu.photos.model.Photo
import app.tenshu.photos.ui.screens.collections.CollectionsScreen
import app.tenshu.photos.ui.screens.collections.CollectionsUiState
import app.tenshu.photos.ui.screens.places.PLACES_LIST_TAG
import app.tenshu.photos.ui.screens.places.PLACES_MAP_AREA_TAG
import app.tenshu.photos.ui.screens.places.PLACES_SHEET_DAY_TAG
import app.tenshu.photos.ui.screens.places.PLACES_SHEET_TAG
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import app.tenshu.photos.ui.screens.places.PLACES_SHEET_HANDLE_TAG
import app.tenshu.photos.ui.screens.places.PLACES_STATUS_TAG
import app.tenshu.photos.ui.screens.places.PLACES_SUBTITLE_TAG
import app.tenshu.photos.ui.screens.places.PLACES_SHOW_ALL_TAG
import app.tenshu.photos.ui.screens.places.PLACES_MAP_NO_REGION_TAG
import app.tenshu.photos.ui.screens.places.LocalPlacesMapOnline
import app.tenshu.photos.ui.screens.places.PlacesMapAnchor
import app.tenshu.photos.ui.screens.places.PlacesMapOffer
import app.tenshu.photos.ui.screens.places.PLACES_MAP_ONLINE_TAG
import app.tenshu.photos.ui.screens.places.PLACES_MAP_ONLINE_FAILED_TAG
import app.tenshu.photos.ui.screens.places.PLACES_MAP_DOWNLOAD_TAG
import app.tenshu.photos.ui.screens.places.LocalPlacesMapTiles
import app.tenshu.photos.ui.screens.places.PlacesMapArea
import app.tenshu.photos.ui.screens.places.PlacesMapStream
import app.tenshu.photos.ui.screens.places.PlacesMapTiles
import app.tenshu.photos.ui.screens.places.placesInArea
import app.tenshu.photos.ui.screens.places.PhotoMapPoint
import app.tenshu.photos.ui.screens.places.PlacesMapCircle
import app.tenshu.photos.ui.screens.places.PlacesMapCopy
import app.tenshu.photos.ui.screens.places.PlacesMapScreen
import app.tenshu.photos.ui.screens.places.PlacesMapUiState
import app.tenshu.photos.ui.screens.places.currentPhotoAt
import app.tenshu.photos.ui.screens.places.placesMapItems
import app.tenshu.photos.ui.screens.places.placesMapPhotos
import app.tenshu.photos.ui.screens.places.placesMapPoints
import app.tenshu.ui.theme.TenshuTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.tenshu.ui.test.NoMotion

/**
 * The places map screen (`photos-places-map.md` PM-2, §4.1; the phone layout, PM-4 §6.4): the list's
 * scroll moves the circle the map slot is handed, the points stay what they were, and the screen says
 * what it shows. Side by side on a wide screen; on a phone the map over the list's sheet.
 */
@OptIn(ExperimentalTestApi::class)
class PlacesMapScreenTest {

    private val day = 86_400_000L

    /** Forty photographs, one a day, each at its own latitude so the circle names the photograph. */
    private val library = (0 until 40).map { i ->
        Photo("/Camera/p$i.jpg", (100 - i) * day + 1_000, isVideo = false, latE7 = 100L + i, lngE7 = 7L)
    }

    private fun stateFor(photos: List<Photo>, firstVisible: Int = 0): PlacesMapUiState {
        val shown = placesMapPhotos(photos)
        val items = placesMapItems(shown) { it - ((it % day) + day) % day }
        return PlacesMapUiState(
            loading = false,
            items = items,
            points = placesMapPoints(shown),
            libraryCount = shown.size,
            current = currentPhotoAt(items, firstVisible),
        )
    }

    @Test
    fun scrollingTheListMovesTheCircle_andHandsTheMapTheSamePoints() = runComposeUiTest(effectContext = NoMotion) {
        val circles = mutableListOf<PlacesMapCircle?>()
        val pointsSeen = mutableListOf<List<PhotoMapPoint>>()
        setContent {
            var state by remember { mutableStateOf(stateFor(library)) }
            TenshuTheme {
                PlacesMapScreen(
                    state = state,
                    loadPreview = { _, _ -> null },
                    // The view model's rule, inline: the scroll moves `current` and nothing else.
                    onFirstVisibleItem = { i -> state = state.copy(current = currentPhotoAt(state.items, i)) },
                    onPhotoClick = {},
                    onRetry = {},
                    onBack = {},
                    map = { points, current, _, _, _ ->
                        if (circles.lastOrNull() != current) circles += current
                        if (pointsSeen.lastOrNull() !== points) pointsSeen += points
                    },
                )
            }
        }
        waitForIdle()
        assertEquals(100L, circles.last()?.latE7, "before a scroll the circle is on the newest photograph")

        // Item 21 is photograph 10's header (header, tile, header, tile, ...): the circle goes to photo 10.
        onNodeWithTag(PLACES_LIST_TAG).performScrollToIndex(21)
        waitForIdle()
        assertEquals(110L, circles.last()?.latE7, "the circle follows the list")
        assertEquals(7L, circles.last()?.lngE7)
        assertEquals(1, pointsSeen.size, "scrolling hands the map the same points: nothing about the map but the circle moves")
        assertEquals(40, pointsSeen.single().size)
    }

    @Test
    fun theBarSaysTheScreenIsAboutPhotosWithALocation() = runComposeUiTest(effectContext = NoMotion) {
        val withAndWithout = library.take(3) + Photo("/Camera/nowhere.jpg", 5 * day, isVideo = false)
        setContent {
            TenshuTheme {
                PlacesMapScreen(stateFor(withAndWithout), { _, _ -> null }, {}, {}, {}, {})
            }
        }
        waitUntil { onAllNodesWithTag(PLACES_SUBTITLE_TAG).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag(PLACES_SUBTITLE_TAG).assertTextEquals("3 photos with a location")
        // The default seam is the `:ui-map` scene. With no engine (this harness, Windows) it says so.
        onNodeWithText("Map not available").assertExists()
        assertTrue(onAllNodesWithTag(PLACES_SHOW_ALL_TAG).fetchSemanticsNodes().isEmpty(), "nothing to widen yet")
    }

    @Test
    fun theListFollowsWhereTheMapReports_andShowAllWidensIt() = runComposeUiTest(effectContext = NoMotion) {
        val areas = mutableListOf<PlacesMapArea>()
        val openings = mutableListOf<Int>()
        val pointsSeen = mutableListOf<List<PhotoMapPoint>>()
        var report: (PlacesMapArea) -> Unit = {}
        val all = stateFor(library)
        val located = placesMapPhotos(library)
        setContent {
            var state by remember { mutableStateOf(all) }
            TenshuTheme {
                PlacesMapScreen(
                    state = state,
                    loadPreview = { _, _ -> null },
                    onFirstVisibleItem = { i -> state = state.copy(current = currentPhotoAt(state.items, i)) },
                    onPhotoClick = {},
                    onRetry = {},
                    onBack = {},
                    // The view model's rules, inline: the list narrows; points and opening stay.
                    onVisibleArea = { area ->
                        areas += area
                        val items = placesMapItems(placesInArea(located, area)) { it - ((it % day) + day) % day }
                        state = state.copy(area = area, items = items, current = currentPhotoAt(items, 0))
                    },
                    onShowAll = { state = all.copy(opening = state.opening + 1) },
                    map = { points, _, opening, onArea, _ ->
                        report = onArea
                        if (openings.lastOrNull() != opening) openings += opening
                        if (pointsSeen.lastOrNull() !== points) pointsSeen += points
                    },
                )
            }
        }
        waitForIdle()
        // Photographs sit at latE7 100..139: an area around 100..104 holds five of them.
        runOnIdle { report(PlacesMapArea(100L, 0L, 104L, 10L)) }
        waitUntil { onAllNodesWithTag(PLACES_SHOW_ALL_TAG).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag(PLACES_SUBTITLE_TAG).assertTextEquals("5 photos of 40 in this area")
        assertEquals(1, areas.size)
        assertEquals(listOf(0), openings, "the list following the map never reopens the map")
        assertEquals(1, pointsSeen.size, "nor hands it new points")

        onNodeWithTag(PLACES_SHOW_ALL_TAG).performClick()
        waitUntil { onAllNodesWithTag(PLACES_SHOW_ALL_TAG).fetchSemanticsNodes().isEmpty() }
        onNodeWithTag(PLACES_SUBTITLE_TAG).assertTextEquals("40 photos with a location")
        assertEquals(listOf(0, 1), openings, "Show all reopens the map at the library's extent")
    }

    @Test
    fun withNoRegionDownloadedTheMapSaysSo_andNeverAsksForAStream() = runComposeUiTest(effectContext = NoMotion) {
        val tiles = object : PlacesMapTiles {
            var installedAsked = 0
            var streamAsked = 0
            override suspend fun installedRegionFor(latitude: Double, longitude: Double): String? {
                installedAsked++
                return null
            }
            override suspend fun streamFor(latitude: Double, longitude: Double): PlacesMapStream? {
                streamAsked++
                return null
            }
        }
        setContent {
            TenshuTheme {
                CompositionLocalProvider(LocalPlacesMapTiles provides tiles) {
                    PlacesMapScreen(stateFor(library), { _, _ -> null }, {}, {}, {}, {})
                }
            }
        }
        waitUntil { onAllNodesWithTag(PLACES_MAP_NO_REGION_TAG).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithText(PlacesMapCopy.NO_REGION).assertExists()
        assertEquals(1, tiles.installedAsked)
        assertEquals(0, tiles.streamAsked, "§5: opening the map never asks for a stream")
    }

    /** OB-D8: over a blank map, the two choices the setup sheet offers, writing what it writes. */
    @Test
    fun aBlankMapOffersTheRegionAndTheOnlineSwitch() = runComposeUiTest(effectContext = NoMotion) {
        val tiles = object : PlacesMapTiles {
            var installedAsked = 0
            val downloaded = mutableListOf<String>()
            override suspend fun installedRegionFor(latitude: Double, longitude: Double): String? {
                installedAsked++
                return null
            }
            override suspend fun streamFor(latitude: Double, longitude: Double): PlacesMapStream? = null
            override suspend fun offerFor(latitude: Double, longitude: Double) = PlacesMapOffer("de-by", "Bavaria", 340_000_000)
            override suspend fun download(regionId: String, onBytes: (Long) -> Unit): Boolean {
                downloaded += regionId
                return true
            }
        }
        val online = object : app.tenshu.photos.settings.PlacesMapOnlineSettings {
            val written = mutableListOf<Boolean>()
            override fun observe() = kotlinx.coroutines.flow.flowOf(false)
            override suspend fun readOrNull() = false
            override suspend fun set(on: Boolean): Boolean { written += on; return true }
        }
        setContent {
            TenshuTheme {
                CompositionLocalProvider(LocalPlacesMapTiles provides tiles, LocalPlacesMapOnline provides online) {
                    PlacesMapScreen(stateFor(library), { _, _ -> null }, {}, {}, {}, {})
                }
            }
        }
        waitUntil { onAllNodesWithTag(PLACES_MAP_DOWNLOAD_TAG).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithText(PlacesMapCopy.NO_REGION_HERE).assertExists()
        onNodeWithTag(PLACES_MAP_DOWNLOAD_TAG).assertTextEquals("Download Bavaria · 340 MB")

        onNodeWithTag(PLACES_MAP_ONLINE_TAG).performClick()
        waitUntil { online.written.isNotEmpty() }
        assertEquals(listOf(true), online.written)

        onNodeWithTag(PLACES_MAP_DOWNLOAD_TAG).performClick()
        waitUntil { tiles.installedAsked >= 2 }
        assertEquals(listOf("de-by"), tiles.downloaded, "a landed download looks for the installed region again")
    }

    /** A blank map's tiles with an offer, and a switch whose stream never says it changed. */
    private class SilentSwitch(private val saves: Boolean) : app.tenshu.photos.settings.PlacesMapOnlineSettings {
        val written = mutableListOf<Boolean>()
        override fun observe() = kotlinx.coroutines.flow.flowOf(false)
        override suspend fun readOrNull() = false
        override suspend fun set(on: Boolean): Boolean { written += on; return saves }
    }

    private val blankTiles = object : PlacesMapTiles {
        override suspend fun installedRegionFor(latitude: Double, longitude: Double): String? = null
        override suspend fun streamFor(latitude: Double, longitude: Double): PlacesMapStream? = null
        override suspend fun offerFor(latitude: Double, longitude: Double) = PlacesMapOffer("de-by", "Bavaria", 340_000_000)
    }

    /**
     * ⚠⚠ Found on Windows (2026-12-24): *Load it online* saved the switch, but the open map heard nothing back
     * from the switch's stream, so it never reopened online and the button stayed, doing nothing. The write's
     * own answer turns the map online.
     */
    @Test
    fun loadItOnlineOpensTheMapFromItsOwnWrite_whenTheSwitchStreamStaysSilent() = runComposeUiTest(effectContext = NoMotion) {
        val online = SilentSwitch(saves = true)
        setContent {
            TenshuTheme {
                CompositionLocalProvider(LocalPlacesMapTiles provides blankTiles, LocalPlacesMapOnline provides online) {
                    PlacesMapScreen(stateFor(library), { _, _ -> null }, {}, {}, {}, {})
                }
            }
        }
        waitUntil { onAllNodesWithTag(PLACES_MAP_ONLINE_TAG).fetchSemanticsNodes().isNotEmpty() }

        onNodeWithTag(PLACES_MAP_ONLINE_TAG).performClick()
        waitUntil { online.written.isNotEmpty() }
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag(PLACES_MAP_ONLINE_TAG).fetchSemanticsNodes().isEmpty() }
        assertEquals(listOf(true), online.written)
        assertEquals(0, onAllNodesWithTag(PLACES_MAP_ONLINE_FAILED_TAG).fetchSemanticsNodes().size)
    }

    /** A switch Control would not save is said, and the button stays to try again: never a button that does nothing. */
    @Test
    fun anOnlineSwitchThatWasNotSavedSaysSo_andKeepsTheButton() = runComposeUiTest(effectContext = NoMotion) {
        val online = SilentSwitch(saves = false)
        setContent {
            TenshuTheme {
                CompositionLocalProvider(LocalPlacesMapTiles provides blankTiles, LocalPlacesMapOnline provides online) {
                    PlacesMapScreen(stateFor(library), { _, _ -> null }, {}, {}, {}, {})
                }
            }
        }
        waitUntil { onAllNodesWithTag(PLACES_MAP_ONLINE_TAG).fetchSemanticsNodes().isNotEmpty() }

        onNodeWithTag(PLACES_MAP_ONLINE_TAG).performClick()
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag(PLACES_MAP_ONLINE_FAILED_TAG).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag(PLACES_MAP_ONLINE_TAG).assertExists()
    }

    /**
     * ⚠⚠ Found on a phone (2026-12-19): a library in Bavaria, Valencia and the Algarve has its extent's
     * centre over no region, so the map found nothing there. It looks where the anchor says.
     */
    @Test
    fun theMapLooksForItsRegionAtTheAnchor_notTheExtentsCentre() = runComposeUiTest(effectContext = NoMotion) {
        val asked = mutableListOf<Pair<Double, Double>>()
        val tiles = object : PlacesMapTiles {
            override suspend fun installedRegionFor(latitude: Double, longitude: Double): String? {
                asked += latitude to longitude
                return null
            }
            override suspend fun streamFor(latitude: Double, longitude: Double): PlacesMapStream? = null
            override suspend fun anchorFor(points: List<Pair<Double, Double>>) = PlacesMapAnchor(47.47 to 11.06)
            override suspend fun offerFor(latitude: Double, longitude: Double) =
                PlacesMapOffer("de-by", "Bavaria", 340_000_000).takeIf { latitude == 47.47 && longitude == 11.06 }
        }
        setContent {
            TenshuTheme {
                CompositionLocalProvider(LocalPlacesMapTiles provides tiles) {
                    PlacesMapScreen(stateFor(library), { _, _ -> null }, {}, {}, {}, {})
                }
            }
        }
        waitUntil { onAllNodesWithTag(PLACES_MAP_DOWNLOAD_TAG).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag(PLACES_MAP_DOWNLOAD_TAG).assertTextEquals("Download Bavaria · 340 MB")
        assertEquals(listOf(47.47 to 11.06), asked)
    }

    /** No region covers any photo: no offer of a download or of the online map, and no "in Control". */
    @Test
    fun aLibraryNoRegionCoversSaysThereIsNoMapYet_andOffersNothing() = runComposeUiTest(effectContext = NoMotion) {
        val tiles = object : PlacesMapTiles {
            override suspend fun installedRegionFor(latitude: Double, longitude: Double): String? = null
            override suspend fun streamFor(latitude: Double, longitude: Double): PlacesMapStream? = null
            override suspend fun anchorFor(points: List<Pair<Double, Double>>) = PlacesMapAnchor(null)
        }
        val online = object : app.tenshu.photos.settings.PlacesMapOnlineSettings {
            override fun observe() = kotlinx.coroutines.flow.flowOf(false)
            override suspend fun readOrNull() = false
            override suspend fun set(on: Boolean): Boolean = true
        }
        setContent {
            TenshuTheme {
                CompositionLocalProvider(LocalPlacesMapTiles provides tiles, LocalPlacesMapOnline provides online) {
                    PlacesMapScreen(stateFor(library), { _, _ -> null }, {}, {}, {}, {})
                }
            }
        }
        waitUntil { onAllNodesWithTag(PLACES_MAP_NO_REGION_TAG).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithText(PlacesMapCopy.NO_REGION_ANYWHERE).assertExists()
        assertEquals(0, onAllNodesWithTag(PLACES_MAP_ONLINE_TAG).fetchSemanticsNodes().size)
        assertEquals(0, onAllNodesWithTag(PLACES_MAP_DOWNLOAD_TAG).fetchSemanticsNodes().size)
    }

    /**
     * ⚠⚠ Photos outside every installed region, with another region (Bavaria) installed and the online switch off:
     * the map must offer the region the photos are in and the online switch, never open on Bavaria's tiles, which
     * would be an empty map with an OSM credit (§6.1b).
     */
    @Test
    fun withAnUnrelatedRegionInstalledTheMapStillOffersTheRegionAndTheOnlineSwitch() = runComposeUiTest(effectContext = NoMotion) {
        val italy = 43.77 to 11.25
        val tiles = object : PlacesMapTiles {
            val asked = mutableListOf<Pair<Double, Double>>()
            var streamAsked = 0
            // Bavaria is installed and covers only Bavaria, as `requireCovering` makes the terminus answer.
            override suspend fun installedRegionFor(latitude: Double, longitude: Double): String? {
                asked += latitude to longitude
                return "/regions/de-bayern.pmtiles".takeIf { latitude in 47.2..50.6 && longitude in 8.9..13.9 }
            }
            override suspend fun streamFor(latitude: Double, longitude: Double): PlacesMapStream? {
                streamAsked++
                return null
            }
            override suspend fun anchorFor(points: List<Pair<Double, Double>>) = PlacesMapAnchor(italy)
            override suspend fun offerFor(latitude: Double, longitude: Double) =
                PlacesMapOffer("it-toscana", "Tuscany", 410_000_000).takeIf { latitude to longitude == italy }
        }
        val online = SilentSwitch(saves = true)
        setContent {
            TenshuTheme {
                CompositionLocalProvider(LocalPlacesMapTiles provides tiles, LocalPlacesMapOnline provides online) {
                    PlacesMapScreen(stateFor(library), { _, _ -> null }, {}, {}, {}, {})
                }
            }
        }
        waitUntil { onAllNodesWithTag(PLACES_MAP_DOWNLOAD_TAG).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithText(PlacesMapCopy.NO_REGION_HERE).assertExists()
        onNodeWithTag(PLACES_MAP_DOWNLOAD_TAG).assertTextEquals("Download Tuscany · 410 MB")
        onNodeWithTag(PLACES_MAP_ONLINE_TAG).assertExists()
        assertEquals(listOf(italy), tiles.asked, "the installed region is looked for where the photos are")
        assertEquals(0, tiles.streamAsked, "§5: with the switch off, opening the map asks for no stream")
        assertTrue(online.written.isEmpty())
    }

    /** While the region is looked up the map's place says the map is loading, never an empty square (§6.1b). */
    @Test
    fun whileTheRegionIsLookedUpTheMapSaysItIsLoading() = runComposeUiTest(effectContext = NoMotion) {
        val lookup = kotlinx.coroutines.CompletableDeferred<String?>()
        val tiles = object : PlacesMapTiles {
            override suspend fun installedRegionFor(latitude: Double, longitude: Double): String? = lookup.await()
            override suspend fun streamFor(latitude: Double, longitude: Double): PlacesMapStream? = null
        }
        setContent {
            TenshuTheme {
                CompositionLocalProvider(LocalPlacesMapTiles provides tiles) {
                    PlacesMapScreen(stateFor(library), { _, _ -> null }, {}, {}, {}, {})
                }
            }
        }
        waitUntil { onAllNodesWithTag(app.tenshu.photos.ui.screens.places.PLACES_MAP_PENDING_TAG).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag(app.tenshu.ui.map.MAP_LOADING_TAG).assertExists()
        onNodeWithText("Loading map…").assertExists()

        lookup.complete(null)
        waitUntil { onAllNodesWithTag(PLACES_MAP_NO_REGION_TAG).fetchSemanticsNodes().isNotEmpty() }
        // No engine in this harness: the map says so, and is no longer loading.
        onNodeWithText("Map not available").assertExists()
        assertEquals(0, onAllNodesWithTag(app.tenshu.ui.map.MAP_LOADING_TAG).fetchSemanticsNodes().size)
    }

    @Test
    fun aFailedReadSaysSoAndOffersARetry() = runComposeUiTest(effectContext = NoMotion) {
        var retried = 0
        setContent {
            TenshuTheme {
                PlacesMapScreen(PlacesMapUiState(loading = false, failed = true), { _, _ -> null }, {}, {}, { retried++ }, {})
            }
        }
        waitUntil { onAllNodesWithText(PlacesMapCopy.FAILED).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithText("Try again").performClick()
        assertEquals(1, retried)
    }

    @Test
    fun collectionsOffersTheMapTile_onlyWhenGivenAWayToOpenIt() = runComposeUiTest(effectContext = NoMotion) {
        var opened = 0
        var offer by mutableStateOf(true)
        setContent {
            TenshuTheme {
                CollectionsScreen(
                    state = CollectionsUiState(),
                    loadPreview = { _, _ -> null },
                    onOpenAlbum = { _, _ -> },
                    onOpenSmartAlbum = {},
                    onOpenFavourites = {},
                    onOpenDuplicates = {},
                    onCreateAlbum = {},
                    onRetry = {},
                    faceModelOffered = false,
                    onOpenPlacesMap = { opened += 1; Unit }.takeIf { offer },
                )
            }
        }
        waitUntil { onAllNodesWithText(PlacesMapCopy.TILE_SUBTITLE).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithText(PlacesMapCopy.TILE_TITLE).performClick()
        assertEquals(1, opened)

        offer = false
        waitForIdle()
        assertTrue(onAllNodesWithText(PlacesMapCopy.TILE_SUBTITLE).fetchSemanticsNodes().isEmpty(), "no tile where nothing can open it")
    }

    /** The scene frames its opening camera from the first points it sees: never hand it the empty list of a read in flight. */
    @Test
    fun theMapIsNotComposedUntilTheLibraryReadLands() = runComposeUiTest(effectContext = NoMotion) {
        val handed = mutableListOf<Int>()
        var state by mutableStateOf(PlacesMapUiState(loading = true))
        setContent {
            TenshuTheme {
                PlacesMapScreen(
                    state = state,
                    loadPreview = { _, _ -> null },
                    onFirstVisibleItem = {},
                    onPhotoClick = {},
                    onRetry = {},
                    onBack = {},
                    map = { points, _, _, _, _ -> handed += points.size },
                )
            }
        }
        waitForIdle()
        assertTrue(handed.isEmpty(), "the map was handed ${'$'}handed while loading")
        state = PlacesMapUiState(loading = false, failed = true)
        waitForIdle()
        assertTrue(handed.isEmpty(), "the map was handed ${'$'}handed after a failed read")
        state = stateFor(library)
        waitForIdle()
        assertEquals(library.size, handed.first())
    }

    /** Coming back from the viewer keeps the list where it was, even while it follows the map. */
    @Test
    fun comingBackFromAPhotoKeepsTheListsPlace() = runComposeUiTest(effectContext = NoMotion) {
        val firstVisible = mutableListOf<Int>()
        var shown by mutableStateOf(true)
        val following = stateFor(library).copy(area = PlacesMapArea(0L, 0L, 1_000L, 10L))
        setContent {
            val holder = rememberSaveableStateHolder()
            TenshuTheme {
                if (shown) {
                    holder.SaveableStateProvider("places") {
                        PlacesMapScreen(
                            state = following,
                            loadPreview = { _, _ -> null },
                            onFirstVisibleItem = { firstVisible += it },
                            onPhotoClick = {},
                            onRetry = {},
                            onBack = {},
                            map = { _, _, _, _, _ -> },
                        )
                    }
                }
            }
        }
        onNodeWithTag(PLACES_LIST_TAG).performScrollToIndex(20)
        waitForIdle()
        val before = firstVisible.last()
        assertTrue(before > 0)
        shown = false // into the viewer
        waitForIdle()
        shown = true // and back
        waitForIdle()
        assertEquals(before, firstVisible.last(), "the list jumped on the way back: ${'$'}firstVisible")
    }

    // ── the phone layout (PM-4) ──────────────────────────────────────────────────────────────

    private fun textOf(tag: String, test: androidx.compose.ui.test.ComposeUiTest): String =
        test.onNodeWithTag(tag).fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.Text]
            .joinToString("") { it.text }

    /**
     * On a phone (PM-D4): the map on top, the list in a sheet under it, the sheet's scroll moving the
     * circle and naming its day, and the map never handed new points by it (PM-D5).
     */
    @Test
    fun onAPhoneTheMapSitsAboveTheListsSheet_andTheSheetsScrollMovesTheCircle() = runComposeUiTest(effectContext = NoMotion) {
        val circles = mutableListOf<PlacesMapCircle?>()
        val pointsSeen = mutableListOf<List<PhotoMapPoint>>()
        setContent {
            var state by remember { mutableStateOf(stateFor(library)) }
            TenshuTheme {
                Box(Modifier.size(400.dp, 800.dp)) {
                    PlacesMapScreen(
                        state = state,
                        loadPreview = { _, _ -> null },
                        onFirstVisibleItem = { i -> state = state.copy(current = currentPhotoAt(state.items, i)) },
                        onPhotoClick = {},
                        onRetry = {},
                        onBack = {},
                        map = { points, current, _, _, m ->
                            if (circles.lastOrNull() != current) circles += current
                            if (pointsSeen.lastOrNull() !== points) pointsSeen += points
                            Box(m)
                        },
                    )
                }
            }
        }
        waitForIdle()
        onNodeWithTag(PLACES_SHEET_TAG).assertExists()
        // ⚠⚠ The map is laid out above the resting sheet, so the area it reports is the part on screen.
        val map = onNodeWithTag(PLACES_MAP_AREA_TAG).getBoundsInRoot()
        val list = onNodeWithTag(PLACES_LIST_TAG).getBoundsInRoot()
        assertTrue(map.bottom <= list.top, "the map (to ${map.bottom}) reaches under the list (from ${list.top})")
        assertTrue(map.bottom > 200.dp, "the map takes the top of the screen, to ${map.bottom}")

        val before = textOf(PLACES_SHEET_DAY_TAG, this)
        assertTrue(before.isNotEmpty(), "the sheet names the circle's day")
        assertTrue(onAllNodesWithText(before).fetchSemanticsNodes().size >= 2, "the same words as the list's day header")

        onNodeWithTag(PLACES_LIST_TAG).performScrollToIndex(21)
        waitForIdle()
        assertEquals(110L, circles.last()?.latE7, "the circle follows the sheet's list")
        val after = textOf(PLACES_SHEET_DAY_TAG, this)
        assertTrue(after != before, "the header follows the circle's day: still $after")
        assertEquals(1, pointsSeen.size, "scrolling the sheet hands the map the same points")
    }

    /**
     * ⚠⚠ As Google's: a swipe on the photographs scrolls them inside the sheet and leaves the sheet where it
     * rests; only the handle raises it over the map. Material's sheet took the swipe and covered the map
     * (found on a phone, 2026-12-19).
     */
    @Test
    fun aSwipeOnThePhotosScrollsThemAndLeavesTheSheet_theHandleRaisesIt() = runComposeUiTest(effectContext = NoMotion) {
        setContent {
            TenshuTheme {
                Box(Modifier.size(400.dp, 800.dp)) {
                    PlacesMapScreen(stateFor(library), { _, _ -> null }, {}, {}, {}, {}, map = { _, _, _, _, m -> Box(m) })
                }
            }
        }
        waitForIdle()
        val resting = onNodeWithTag(PLACES_SHEET_TAG).getBoundsInRoot().top
        onNodeWithTag(PLACES_LIST_TAG).performTouchInput { swipeUp() }
        waitForIdle()
        assertEquals(resting, onNodeWithTag(PLACES_SHEET_TAG).getBoundsInRoot().top, "a swipe on the photos moved the sheet")

        onNodeWithTag(PLACES_SHEET_HANDLE_TAG).performTouchInput { swipeUp(startY = centerY, endY = top - 600f) }
        waitForIdle()
        val raised = onNodeWithTag(PLACES_SHEET_TAG).getBoundsInRoot().top
        assertTrue(raised < resting - 100.dp, "the handle raises the sheet: $resting to $raised")
        assertTrue(onNodeWithTag(PLACES_SHEET_TAG).getBoundsInRoot().bottom <= 800.dp + 1.dp, "the sheet ends at the screen's edge")

        // ⚠ Without a drag too, for TalkBack and switch access: the handle's action lowers it again.
        val actions = onNodeWithTag(PLACES_SHEET_HANDLE_TAG).fetchSemanticsNode().config[SemanticsActions.CustomActions]
        assertEquals(listOf(PlacesMapCopy.SHEET_LOWER), actions.map { it.label })
        runOnIdle { actions.single().action() }
        waitForIdle()
        assertEquals(resting, onNodeWithTag(PLACES_SHEET_TAG).getBoundsInRoot().top, "the action lowers the sheet to rest")
    }

    @Test
    fun onAWideScreenThereIsNoSheet() = runComposeUiTest(effectContext = NoMotion) {
        setContent {
            TenshuTheme {
                Box(Modifier.size(1000.dp, 700.dp)) {
                    PlacesMapScreen(stateFor(library), { _, _ -> null }, {}, {}, {}, {}, map = { _, _, _, _, m -> Box(m) })
                }
            }
        }
        waitForIdle()
        onNodeWithTag(PLACES_LIST_TAG).assertExists()
        assertTrue(onAllNodesWithTag(PLACES_SHEET_TAG).fetchSemanticsNodes().isEmpty(), "a sheet beside the map")
    }

    /** On a phone the list still follows the map, and *Show all* is in the bar (PM-D7). */
    @Test
    fun onAPhoneTheSheetsListFollowsTheMap() = runComposeUiTest(effectContext = NoMotion) {
        var report: (PlacesMapArea) -> Unit = {}
        val all = stateFor(library)
        val located = placesMapPhotos(library)
        setContent {
            var state by remember { mutableStateOf(all) }
            TenshuTheme {
                Box(Modifier.size(400.dp, 800.dp)) {
                    PlacesMapScreen(
                        state = state,
                        loadPreview = { _, _ -> null },
                        onFirstVisibleItem = { i -> state = state.copy(current = currentPhotoAt(state.items, i)) },
                        onPhotoClick = {},
                        onRetry = {},
                        onBack = {},
                        onVisibleArea = { area ->
                            val items = placesMapItems(placesInArea(located, area)) { it - ((it % day) + day) % day }
                            state = state.copy(area = area, items = items, current = currentPhotoAt(items, 0))
                        },
                        onShowAll = { state = all.copy(opening = state.opening + 1) },
                        map = { _, _, _, onArea, m ->
                            report = onArea
                            Box(m)
                        },
                    )
                }
            }
        }
        waitForIdle()
        runOnIdle { report(PlacesMapArea(100L, 0L, 104L, 10L)) }
        waitUntil { onAllNodesWithTag(PLACES_SHOW_ALL_TAG).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag(PLACES_SUBTITLE_TAG).assertTextEquals("5 photos of 40 in this area")
        onAllNodesWithText("5 photos").onFirst().assertExists()
    }

    /** ⚠⚠ The no-region words never stand over streamed tiles, and only when no region is installed. */
    @Test
    fun theNoRegionWordsStepAsideWhileAStreamDraws() {
        assertTrue(app.tenshu.photos.ui.screens.places.showsNoRegionWords(hasTiles = true, installed = false, streaming = false))
        assertFalse(app.tenshu.photos.ui.screens.places.showsNoRegionWords(hasTiles = true, installed = false, streaming = true))
        assertFalse(app.tenshu.photos.ui.screens.places.showsNoRegionWords(hasTiles = true, installed = true, streaming = false))
        assertFalse(app.tenshu.photos.ui.screens.places.showsNoRegionWords(hasTiles = false, installed = false, streaming = false))
    }

    /**
     * ⚠⚠ The desktop reads an installed region in place (`maps-region-delivery.md` §7.2): it is installed data,
     * so the map says nothing about a missing region, offers no download, and opening it asks for no stream.
     */
    @Test
    fun anInstalledRegionReadInPlaceOpensTheMap_withNoOfferAndNoStream() = runComposeUiTest(effectContext = NoMotion) {
        val tiles = object : PlacesMapTiles {
            var installedAsked = 0
            var inPlaceAsked = 0
            var streamAsked = 0
            var offerAsked = 0
            override suspend fun installedRegionFor(latitude: Double, longitude: Double): String? {
                installedAsked++
                return null
            }
            override suspend fun installedStreamFor(latitude: Double, longitude: Double): PlacesMapStream {
                inPlaceAsked++
                return PlacesMapStream("de-bayern", 1_000L) { _, _ -> null }
            }
            override suspend fun streamFor(latitude: Double, longitude: Double): PlacesMapStream? {
                streamAsked++
                return null
            }
            override suspend fun offerFor(latitude: Double, longitude: Double): PlacesMapOffer {
                offerAsked++
                return PlacesMapOffer("de-bayern", "Bavaria", 1_000L)
            }
        }
        setContent {
            TenshuTheme {
                CompositionLocalProvider(LocalPlacesMapTiles provides tiles) {
                    PlacesMapScreen(stateFor(library), { _, _ -> null }, {}, {}, {}, {})
                }
            }
        }
        waitUntil { tiles.inPlaceAsked == 1 }
        waitForIdle()
        assertEquals(1, tiles.installedAsked)
        assertEquals(0, tiles.offerAsked, "an installed region is never offered for download")
        assertEquals(0, tiles.streamAsked, "§5: opening the map never asks for a stream")
        assertEquals(0, onAllNodesWithTag(PLACES_MAP_NO_REGION_TAG).fetchSemanticsNodes().size)
    }

    /**
     * ⚠⚠ An area with nothing in it says so where the resting sheet shows it: the sheet is as tall as
     * the screen, so a sentence centred in it sat below the screen's edge and the sheet looked empty.
     */
    @Test
    fun onAPhoneAnEmptyAreaSaysSoInTheRestingSheet() = runComposeUiTest(effectContext = NoMotion) {
        var report: (PlacesMapArea) -> Unit = {}
        val all = stateFor(library)
        setContent {
            var state by remember { mutableStateOf(all) }
            TenshuTheme {
                Box(Modifier.size(400.dp, 700.dp)) {
                    PlacesMapScreen(
                        state = state,
                        loadPreview = { _, _ -> null },
                        onFirstVisibleItem = {},
                        onPhotoClick = {},
                        onRetry = {},
                        onBack = {},
                        onVisibleArea = { area -> state = state.copy(area = area, items = emptyList(), current = null) },
                        onShowAll = {},
                        map = { _, _, _, onArea, m ->
                            report = onArea
                            Box(m)
                        },
                    )
                }
            }
        }
        waitForIdle()
        runOnIdle { report(PlacesMapArea(-800_000_000L, 0L, -799_000_000L, 10L)) }
        waitUntil { onAllNodesWithTag(PLACES_STATUS_TAG).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag(PLACES_STATUS_TAG).assertTextEquals(PlacesMapCopy.AREA_EMPTY)
        val bottom = onNodeWithTag(PLACES_STATUS_TAG).getUnclippedBoundsInRoot().bottom
        assertTrue(bottom < 700.dp, "the sentence ends at $bottom, below the 700 dp screen")
    }

    /**
     * ⚠⚠ Turning the phone composes the map in the other layout, at its opening camera: a list still on
     * the old area would name an area the map no longer shows, so the switch is *Show all*.
     */
    @Test
    fun switchingLayoutWhileFollowingShowsAll() = runComposeUiTest(effectContext = NoMotion) {
        var report: (PlacesMapArea) -> Unit = {}
        val all = stateFor(library)
        val located = placesMapPhotos(library)
        var width by mutableStateOf(400.dp)
        var showAlls = 0
        setContent {
            var state by remember { mutableStateOf(all) }
            TenshuTheme {
                Box(Modifier.size(width, 800.dp)) {
                    PlacesMapScreen(
                        state = state,
                        loadPreview = { _, _ -> null },
                        onFirstVisibleItem = {},
                        onPhotoClick = {},
                        onRetry = {},
                        onBack = {},
                        onVisibleArea = { area ->
                            val items = placesMapItems(placesInArea(located, area)) { it - ((it % day) + day) % day }
                            state = state.copy(area = area, items = items, current = currentPhotoAt(items, 0))
                        },
                        onShowAll = {
                            showAlls++
                            state = all.copy(opening = state.opening + 1)
                        },
                        map = { _, _, _, onArea, m ->
                            report = onArea
                            Box(m)
                        },
                    )
                }
            }
        }
        waitForIdle()
        width = 1000.dp
        waitForIdle()
        assertEquals(0, showAlls, "nothing to show all of: the list was the whole library")
        runOnIdle { report(PlacesMapArea(100L, 0L, 104L, 10L)) }
        waitUntil { onAllNodesWithTag(PLACES_SHOW_ALL_TAG).fetchSemanticsNodes().isNotEmpty() }
        width = 400.dp
        waitForIdle()
        assertEquals(1, showAlls)
        onNodeWithTag(PLACES_SUBTITLE_TAG).assertTextEquals("40 photos with a location")
    }

    /**
     * §21, AP-2: with a native map (Apple Maps on macOS) the screen draws it in the map's place and never
     * the Tenshu scene, and keeps map and list side by side even in a narrow window: a native view draws
     * above all of Compose, so a sheet over it would be hidden under it.
     */
    @Test
    fun aNativeMapTakesTheMapsPlace_andNoSheetEverCoversIt() = runComposeUiTest(effectContext = NoMotion) {
        var tenshuScene = 0
        setContent {
            TenshuTheme {
                Box(Modifier.size(400.dp, 800.dp)) {
                    PlacesMapScreen(
                        stateFor(library), { _, _ -> null }, {}, {}, {}, {},
                        map = { _, _, _, _, m -> tenshuScene++; Box(m) },
                        nativeMap = { m -> Box(m.testTag("nativeMap")) },
                    )
                }
            }
        }
        waitForIdle()
        onNodeWithTag("nativeMap").assertExists()
        onNodeWithTag(PLACES_LIST_TAG).assertExists()
        assertEquals(0, tenshuScene, "the Tenshu scene was composed beside the native map")
        assertTrue(onAllNodesWithTag(PLACES_SHEET_TAG).fetchSemanticsNodes().isEmpty(), "a sheet over a native view")
        val map = onNodeWithTag("nativeMap").getBoundsInRoot()
        val list = onNodeWithTag(PLACES_LIST_TAG).getBoundsInRoot()
        assertTrue(map.right <= list.left, "the map (to ${map.right}) reaches under the list (from ${list.left})")
    }

    /** Before the library read lands, no map of either kind is drawn. */
    @Test
    fun aNativeMapWaitsForTheLibraryRead() = runComposeUiTest(effectContext = NoMotion) {
        setContent {
            TenshuTheme {
                PlacesMapScreen(
                    PlacesMapUiState(loading = true), { _, _ -> null }, {}, {}, {}, {},
                    nativeMap = { m -> Box(m.testTag("nativeMap")) },
                )
            }
        }
        waitForIdle()
        onNodeWithTag("nativeMap").assertDoesNotExist()
    }
}
