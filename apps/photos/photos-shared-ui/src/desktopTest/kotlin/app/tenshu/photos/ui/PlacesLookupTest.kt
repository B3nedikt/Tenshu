package app.tenshu.photos.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import app.tenshu.photos.ui.screens.places.PlacesLookup
import app.tenshu.photos.ui.screens.places.PlacesMapAnchor
import app.tenshu.photos.ui.screens.places.PlacesMapStream
import app.tenshu.photos.ui.screens.places.PlacesMapTiles
import app.tenshu.photos.ui.screens.places.rememberPlacesLookup
import app.tenshu.ui.map.BasemapCoord
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** What the places map opens on is looked up again for a grown library, until the user touches the map. */
@OptIn(ExperimentalTestApi::class)
class PlacesLookupTest {

    /** The anchor is the newest photograph asked about, so a grown library has another one. */
    private class Tiles : PlacesMapTiles {
        var asked = 0
        override suspend fun anchorFor(points: List<Pair<Double, Double>>): PlacesMapAnchor {
            asked++
            return PlacesMapAnchor(points.last())
        }
        override suspend fun installedRegionFor(latitude: Double, longitude: Double): String = "region-$latitude"
        override suspend fun streamFor(latitude: Double, longitude: Double): PlacesMapStream? = null
    }

    private val florence = BasemapCoord(43.77, 11.25)
    private val rome = BasemapCoord(41.89, 12.49)
    private val berlin = BasemapCoord(52.52, 13.40)

    @Test
    fun aTouchedMapKeepsItsLookup_acrossAGrownLibraryAndAReturnToTheScreen() = runComposeUiTest {
        val tiles = Tiles()
        var library by mutableStateOf(listOf(florence))
        var opening by mutableIntStateOf(0)
        lateinit var lookup: PlacesLookup
        var onScreen by mutableStateOf(true)
        setContent {
            // As the back stack keeps a screen under the viewer.
            val stack = rememberSaveableStateHolder()
            if (onScreen) stack.SaveableStateProvider("map") { lookup = rememberPlacesLookup(library, opening, tiles) }
        }
        waitUntil { lookup.done }

        library = listOf(florence, rome)
        waitUntil { lookup.done && lookup.anchor == rome }

        runOnIdle { lookup.hold() }
        waitForIdle()
        val held = lookup
        library = listOf(florence, rome, berlin)
        waitForIdle()
        assertSame(held, lookup, "a new lookup takes the map away")
        assertTrue(lookup.done)
        assertEquals(2, tiles.asked)

        onScreen = false
        waitForIdle()
        onScreen = true
        waitUntil { lookup !== held && lookup.done }
        assertEquals(rome, lookup.anchor, "the map is keyed on it: another one drops the user's camera")
        assertEquals("region-${rome.latitude}", lookup.regionPath)

        opening = 1
        waitUntil { lookup.done && lookup.anchor == berlin }
    }
}
