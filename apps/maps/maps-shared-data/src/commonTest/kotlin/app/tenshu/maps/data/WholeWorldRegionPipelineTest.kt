package app.tenshu.maps.data

import app.tenshu.mapregion.app.LatLng
import app.tenshu.mapregion.app.RegionTerminus
import app.tenshu.maps.model.GeoPoint
import kotlinx.coroutines.test.runTest
import org.tenshu.mapregion.proxy.RegionEntryData
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The whole-world region (`global`, the planet capped at z14) in the catalog, over the real service
 * surface (`maps-region-delivery.md` §6.1): every surface that offers a download leaves it out, and every
 * stream may use it.
 */
class WholeWorldRegionPipelineTest {

    private val world = RegionEntryData(
        regionId = "global", name = "World", coverage = "-180,-90,180,90",
        byteSize = 20_000_000_000L, sha256 = "dev-global", tileSchemaVersion = 4,
        path = "regions/2026-07/global.pmtiles",
    )
    private val reykjavik = LatLng(64.15, -21.94)
    private val munich = LatLng(48.14, 11.58)
    private val lisbon = LatLng(38.71, -9.14)

    @Test
    fun theWholeWorldIsNeverOfferedForDownload() = runTest {
        val proxy = InProcessMapRegionProxy(backgroundScope, MockRegionCatalogSource(extra = listOf(world)))
        val terminus = RegionTerminus(proxy.client, stager = null)

        // Maps' region picker (and the iOS one, which reads the same view model).
        val listed = (proxy.repository.regions() as RegionsRead.Regions).regions.map { it.regionId }
        assertEquals(setOf("de-bayern", "at", "ch"), listed.toSet())

        // A place only the world covers has nothing to offer; a place in Bavaria still offers Bavaria.
        assertNull(terminus.offerFor(reykjavik))
        assertNull(proxy.repository.offlineOffer(GeoPoint(reykjavik.latitude, reykjavik.longitude)))
        assertEquals("de-bayern", terminus.offerFor(munich)?.regionId)

        // Timeline's trip offer, Photos' setup sheet and Fit's route check. (Nuremberg is in Bavaria's box
        // alone: the dev seed installs Austria, whose box also holds Munich.)
        val nuremberg = LatLng(49.45, 11.08)
        assertEquals(listOf("de-bayern"), terminus.offersForRoute(listOf(nuremberg, reykjavik, lisbon)).map { it.regionId })
        assertEquals(listOf("de-bayern"), terminus.missingForRoute(listOf(nuremberg, reykjavik, lisbon)))

        // And a caller that asks anyway is refused by the proxy.
        assertFalse(proxy.repository.download("global"))
    }

    @Test
    fun theWholeWorldStreamsWhereNoRegionCovers() = runTest {
        val proxy = InProcessMapRegionProxy(backgroundScope, MockRegionCatalogSource(extra = listOf(world)))
        val terminus = RegionTerminus(proxy.client, stager = null)

        assertEquals("global", terminus.renderableStream(reykjavik)?.regionId)
        // A downloaded region is streamed where it holds the point (the dev seed installs Austria, whose
        // box holds Munich), though Bavaria's box is the tighter one there.
        assertEquals("at", terminus.renderableStream(munich)?.regionId)
        // Bavaria is not downloaded, so where it alone holds the point the world streams.
        assertEquals("global", terminus.renderableStream(LatLng(49.45, 11.08))?.regionId)
        // A caller that chose the world (a library no region holds) gets it inside Bavaria too.
        assertEquals("global", terminus.renderableStream(munich, prefer = "global")?.regionId)
        // A preferred region that does not hold the point is not forced on it.
        assertEquals("global", terminus.renderableStream(reykjavik, prefer = "de-bayern")?.regionId)
    }

    @Test
    fun aPhotoLibraryAcrossRegionsAnchorsOnTheWorld() = runTest {
        val proxy = InProcessMapRegionProxy(backgroundScope, MockRegionCatalogSource(extra = listOf(world)))
        val terminus = RegionTerminus(proxy.client, stager = null)

        val acrossRegions = terminus.anchorFor(listOf(munich, munich, lisbon))!!
        assertEquals("global", acrossRegions.regionId)
        assertEquals(munich, acrossRegions.at)

        // A library a downloaded region holds stays on it (the dev seed installs Austria); one that only a
        // region not downloaded holds streams the world. (Nuremberg is north of Austria's box.)
        assertEquals("at", terminus.anchorFor(listOf(LatLng(48.21, 16.37), LatLng(48.20, 16.36)))?.regionId)
        val nuremberg = LatLng(49.45, 11.08)
        assertEquals("global", terminus.anchorFor(listOf(nuremberg, LatLng(49.46, 11.07)))?.regionId)
    }

    @Test
    fun withoutTheWorldInTheCatalogNothingChanges() = runTest {
        val proxy = InProcessMapRegionProxy(backgroundScope)
        val terminus = RegionTerminus(proxy.client, stager = null)
        assertNull(terminus.offerFor(reykjavik))
        assertEquals("de-bayern", terminus.anchorFor(listOf(munich, munich, lisbon))?.regionId)
        assertTrue(terminus.renderableStream(reykjavik) != null)
    }
}
