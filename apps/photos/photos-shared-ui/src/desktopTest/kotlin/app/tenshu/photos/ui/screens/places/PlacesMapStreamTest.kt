package app.tenshu.photos.ui.screens.places

import app.tenshu.ui.map.BasemapCoord
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * ⚠⚠ The places map streams the region its anchor chose (the whole world for a library no one region
 * holds), not the tightest one where it asks: one stream per opening, so Bavaria's would leave the rest
 * of the library blank (`maps-region-delivery.md` §6.1).
 */
class PlacesMapStreamTest {

    @Test
    fun theAnchorsRegionReachesTheStream() = runTest {
        val asked = mutableListOf<String?>()
        val tiles = object : PlacesMapTiles {
            override suspend fun installedRegionFor(latitude: Double, longitude: Double): String? = null
            override suspend fun streamFor(latitude: Double, longitude: Double): PlacesMapStream? =
                error("the anchor's region must reach the stream")
            override suspend fun streamFor(latitude: Double, longitude: Double, prefer: String?): PlacesMapStream {
                asked += prefer
                return PlacesMapStream(prefer ?: "tightest", 42L) { _, _ -> null }
            }
        }

        val streamed = placesMapStream(tiles, anchorRegion = "global").streamFor(BasemapCoord(47.47, 11.06))
        assertEquals(listOf<String?>("global"), asked)
        assertEquals("global", streamed?.id)

        placesMapStream(tiles, anchorRegion = null).streamFor(BasemapCoord(47.47, 11.06))
        assertEquals(listOf<String?>("global", null), asked)
    }
}
