package app.tenshu.mapregion.app

import kotlin.test.Test
import kotlin.test.assertEquals

/** Which regions a route still needs for an offline map (`control-settings-topics.md` ST-5, Fit). */
class MissingRegionsForRouteTest {

    private val lisbon = ResolvableRegion(
        regionId = "pt-lisboa",
        bounds = GeoBounds(minLat = 38.69, minLng = -9.20, maxLat = 38.75, maxLng = -9.10),
        bundlePath = "pt-lisboa",
    )
    private val portugal = ResolvableRegion(
        regionId = "pt",
        bounds = GeoBounds(minLat = 36.9, minLng = -9.6, maxLat = 42.2, maxLng = -6.1),
        bundlePath = "pt",
    )
    private val catalog = listOf(lisbon, portugal)
    private val inLisbon = LatLng(latitude = 38.71, longitude = -9.14)
    private val inPorto = LatLng(latitude = 41.15, longitude = -8.61)

    @Test
    fun aLargerDownloadedRegionSatisfiesAPointATighterOneAlsoCovers() {
        // ⚠⚠ The review's case: the tightest region is not downloaded, but a bigger one that covers the
        // same point is, and the map renders from it. Nothing is missing.
        assertEquals(emptyList(), missingRegionsForRoute(listOf(inLisbon, inPorto), catalog, installedIds = setOf("pt")))
    }

    @Test
    fun withNothingDownloadedEachPointAsksForItsTightestRegion() {
        assertEquals(listOf("pt-lisboa", "pt"), missingRegionsForRoute(listOf(inLisbon, inPorto, inLisbon), catalog, emptySet()))
    }

    @Test
    fun onlyTheUncoveredPartOfARouteIsMissing() {
        assertEquals(listOf("pt"), missingRegionsForRoute(listOf(inLisbon, inPorto), catalog, setOf("pt-lisboa")))
    }

    @Test
    fun aPointNoRegionCoversAsksForNothing() {
        val paris = LatLng(latitude = 48.85, longitude = 2.35)
        assertEquals(emptyList(), missingRegionsForRoute(listOf(paris), catalog, emptySet()))
    }
}
