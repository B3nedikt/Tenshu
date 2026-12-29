package app.tenshu.mapregion.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Which region a streamed map reads (`maps-region-delivery.md` §6.2): a downloaded one, else the world. */
class StreamRegionTest {

    private val bayern = ResolvableRegion("de-bayern", GeoBounds(minLat = 47.27, minLng = 8.98, maxLat = 50.56, maxLng = 13.84))
    private val austria = ResolvableRegion("at", GeoBounds(minLat = 46.37, minLng = 9.53, maxLat = 49.02, maxLng = 17.16))
    private val world = ResolvableRegion("global", GeoBounds(minLat = -90.0, minLng = -180.0, maxLat = 90.0, maxLng = 180.0))
    private val withWorld = listOf(world, bayern, austria)
    private val worldIds = setOf("global")

    // Inside Bavaria's box and Austria's; Bavaria's is the smaller.
    private val salzburg = LatLng(47.80, 13.04)
    private val nuremberg = LatLng(49.45, 11.08)
    private val lisbon = LatLng(38.71, -9.14)

    @Test
    fun aDownloadedRegionIsStreamedEvenWhereATighterBoxHoldsThePoint() {
        // ⚠⚠ The tightest box is Bavaria's. A device holding Austria must not go to the network for it.
        assertEquals("at", streamRegionFor(salzburg, null, withWorld, setOf("at"), worldIds))
        assertEquals("at", streamRegionFor(salzburg, null, listOf(bayern, austria), setOf("at"), emptySet()))
    }

    @Test
    fun ofTwoDownloadedRegionsTheTighterOneIsStreamed() {
        assertEquals("de-bayern", streamRegionFor(salzburg, null, withWorld, setOf("at", "de-bayern"), worldIds))
    }

    @Test
    fun aRegionThatIsNotDownloadedIsNeverStreamedWhileTheWorldIsInTheCatalog() {
        assertEquals("global", streamRegionFor(nuremberg, null, withWorld, emptySet(), worldIds))
        // Austria is downloaded and does not hold Nuremberg.
        assertEquals("global", streamRegionFor(nuremberg, null, withWorld, setOf("at"), worldIds))
        assertEquals("global", streamRegionFor(lisbon, null, withWorld, setOf("at"), worldIds))
        assertEquals("global", streamRegionFor(null, null, withWorld, setOf("at"), worldIds))
    }

    @Test
    fun withoutTheWorldTheTightestBoxIsStreamedAndNoBoxIsNoRegion() {
        val catalog = listOf(bayern, austria)
        assertEquals("de-bayern", streamRegionFor(salzburg, null, catalog, emptySet(), emptySet()))
        assertNull(streamRegionFor(lisbon, null, catalog, emptySet(), emptySet()))
    }

    @Test
    fun thePreferredRegionWinsOnlyWhereItHoldsThePoint() {
        assertEquals("global", streamRegionFor(salzburg, "global", withWorld, setOf("at"), worldIds))
        assertEquals("global", streamRegionFor(lisbon, "de-bayern", withWorld, emptySet(), worldIds))
    }
}
