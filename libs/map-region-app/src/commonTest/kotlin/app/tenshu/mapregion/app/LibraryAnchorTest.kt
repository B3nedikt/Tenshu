package app.tenshu.mapregion.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Where the places map anchors a library spread over far areas (`photos-feature-onboarding.md` §18.2),
 * and which region it streams once the whole-world region is in the catalog (`maps-region-delivery.md` §6.1).
 */
class LibraryAnchorTest {

    private val bayern = ResolvableRegion("de-bayern", GeoBounds(minLat = 47.27, minLng = 8.98, maxLat = 50.56, maxLng = 13.84))
    private val austria = ResolvableRegion("at", GeoBounds(minLat = 46.37, minLng = 9.53, maxLat = 49.02, maxLng = 17.16))
    private val world = ResolvableRegion("global", GeoBounds(minLat = -90.0, minLng = -180.0, maxLat = 90.0, maxLng = 180.0))
    private val catalog = listOf(bayern, austria)
    private val withWorld = listOf(world, bayern, austria)
    private val worldIds = setOf("global")

    private val garmisch = listOf(LatLng(47.47, 11.06), LatLng(47.46, 10.99), LatLng(47.49, 11.10))
    private val nuremberg = listOf(LatLng(49.45, 11.08), LatLng(49.46, 11.07), LatLng(49.44, 11.10))
    private val vienna = listOf(LatLng(48.21, 16.37), LatLng(48.20, 16.36))
    private val algarve = listOf(LatLng(37.09, -8.67), LatLng(37.08, -8.43), LatLng(37.02, -7.85), LatLng(37.00, -7.98))
    private val valencia = listOf(LatLng(39.45, -0.35), LatLng(39.47, -0.38))

    @Test
    fun aLibraryWhoseCentreIsOverNoRegionAnchorsInTheRegionThatCoversItsPhotos() {
        // ⚠⚠ The phone's library (2026-12-19): Bavaria, Valencia and the Algarve. Its extent's centre is
        // near the Pyrenees; the map asked there and found nothing. The uncovered photos outnumber the
        // covered ones and still lose: only a covered point can be drawn.
        val anchor = libraryAnchor(algarve + valencia + garmisch, catalog, emptySet())
        assertEquals(LatLng(47.47, 11.06), anchor?.at)
        assertEquals("de-bayern", anchor?.regionId)
    }

    @Test
    fun theRegionWithMorePhotosWinsWhenNoRegionHoldsThemAll() {
        // Nuremberg is north of Austria's box and Vienna east of Bavaria's: neither region holds both.
        assertEquals("de-bayern", libraryAnchor(nuremberg + vienna, catalog, emptySet())?.regionId)
    }

    @Test
    fun anInstalledRegionWinsOverOneWithMorePhotos() {
        val anchor = libraryAnchor(nuremberg + vienna, catalog, installedIds = setOf("at"))!!
        assertEquals("at", anchor.regionId)
        assertEquals("at", RegionResolver.coveringRegion(anchor.at, catalog)?.regionId)
    }

    @Test
    fun aDownloadedRegionThatHoldsEveryPhotoIsTheOneStreamed() {
        // Garmisch is inside Austria's box as well as Bavaria's: Austria holds the whole library, Bavaria
        // does not hold Vienna. Streaming Bavaria would leave Vienna blank.
        assertEquals("at", libraryAnchor(garmisch + vienna, withWorld, setOf("at", "de-bayern"), worldIds)?.regionId)
    }

    @Test
    fun aRegionThatIsNotDownloadedIsNeverStreamedWhileTheWorldIsInTheCatalog() {
        // ⚠⚠ Bavaria's box holds the whole library, and it still streams the world: section 6.2.
        val anchor = libraryAnchor(garmisch, withWorld, emptySet(), worldIds)!!
        assertEquals("global", anchor.regionId)
        assertEquals(LatLng(47.47, 11.06), anchor.at)
        // Without the world there is nothing else to stream, so the tightest box does.
        assertEquals("de-bayern", libraryAnchor(garmisch, catalog, emptySet())?.regionId)
    }

    @Test
    fun anInstalledRegionThatHoldsEveryPhotoWinsOverATighterOne() {
        assertEquals("at", libraryAnchor(garmisch, withWorld, setOf("at"), worldIds)?.regionId)
    }

    @Test
    fun aLibraryNoRegionHoldsStreamsTheWorld() {
        // ⚠⚠ Mostly Bavaria is not all Bavaria: one stream per opening, so Bavaria's would leave the
        // Algarve blank. The anchor point stays in Bavaria, where the most photos are.
        val anchor = libraryAnchor(garmisch + nuremberg + algarve, withWorld, emptySet(), worldIds)!!
        assertEquals("global", anchor.regionId)
        assertEquals("de-bayern", RegionResolver.coveringRegion(anchor.at, catalog)?.regionId)
    }

    @Test
    fun anInstalledRegionStillPlacesTheAnchorWhenTheWorldIsStreamed() {
        val anchor = libraryAnchor(nuremberg + vienna, withWorld, setOf("at"), worldIds)!!
        assertEquals("global", anchor.regionId)
        assertEquals("at", RegionResolver.coveringRegion(anchor.at, catalog)?.regionId)
    }

    @Test
    fun aLibraryOnlyTheWorldCoversAnchorsOnTheWorld() {
        val anchor = libraryAnchor(algarve + valencia, withWorld, emptySet(), worldIds)!!
        assertEquals("global", anchor.regionId)
        assertEquals(true, anchor.at in algarve + valencia)
    }

    /**
     * ⚠⚠ Photos outside every installed region, with Bavaria installed (`photos-places-map.md` §6.1b): the anchor
     * is where the photos are, so the map offers that region; an installed region covering none of them never
     * wins by being installed.
     */
    @Test
    fun anInstalledRegionCoveringNoPhotoDoesNotPullTheAnchor() {
        val toscana = ResolvableRegion("it-toscana", GeoBounds(minLat = 42.24, minLng = 9.68, maxLat = 44.47, maxLng = 12.37))
        val florence = listOf(LatLng(43.77, 11.25), LatLng(43.78, 11.26))
        val anchor = libraryAnchor(florence, catalog + toscana, installedIds = setOf("de-bayern"))!!
        assertEquals("it-toscana", RegionResolver.coveringRegion(anchor.at, catalog + toscana)?.regionId)
        assertEquals("it-toscana", anchor.regionId)
        assertNull(libraryAnchor(algarve + valencia, catalog, installedIds = setOf("de-bayern")))
    }

    @Test
    fun noRegionCoveringAnyPhotoIsNoAnchor() {
        assertNull(libraryAnchor(algarve + valencia, catalog, emptySet()))
        assertNull(libraryAnchor(emptyList(), catalog, emptySet()))
        assertNull(libraryAnchor(emptyList(), withWorld, emptySet(), worldIds))
    }
}
