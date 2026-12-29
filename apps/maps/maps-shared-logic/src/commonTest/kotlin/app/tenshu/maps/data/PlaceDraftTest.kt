package app.tenshu.maps.data

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What may become a stored place, and the id a pin gets. */
class PlaceDraftTest {

    @Test
    fun aDraftTrimsTheNameAndCarriesE7Coordinates() {
        val draft = assertNotNull(PlaceDraft.of("  Duomo ", latitude = 43.7731, longitude = 11.2560))
        assertEquals("Duomo", draft.name)
        assertEquals(437_731_000L, draft.latE7)
        assertEquals(112_560_000L, draft.lngE7)
        assertEquals("pin:437731000,112560000", draft.placeId)
    }

    @Test
    fun southAndWestRoundToTheNearestE7_notTowardsZero() {
        val draft = assertNotNull(PlaceDraft.of("Ushuaia", latitude = -54.80191234, longitude = -68.30295678))
        assertEquals(-548_019_123L, draft.latE7)
        assertEquals(-683_029_568L, draft.lngE7)
    }

    @Test
    fun whatCannotBeAPlaceIsRefused() {
        assertNull(PlaceDraft.of("", 43.77, 11.25))
        assertNull(PlaceDraft.of(" \n", 43.77, 11.25))
        assertNull(PlaceDraft.of("Null Island", 0.0, 0.0))
        assertNull(PlaceDraft.of("North of north", 90.5, 11.25))
        assertNull(PlaceDraft.of("Past the date line", 43.77, 180.5))
        assertNull(PlaceDraft.of("Nowhere", Double.NaN, 11.25))
        // On the equator or the prime meridian alone is a real place.
        assertNotNull(PlaceDraft.of("Equator", 0.0, 11.25))
    }

    @Test
    fun theMockStoresAnAddedPlaceUnderYoursAndRenamesIt() = runTest {
        val repo = MockPlaceRepository()
        val before = repo.places().first().size

        val id = assertNotNull(repo.addPlace("Duomo", latitude = 43.7731, longitude = 11.2560))
        assertEquals(before + 1, repo.places().first().size)
        assertEquals("Duomo", repo.place(id)?.name)

        assertTrue(repo.renamePlace(id, "Cathedral"))
        assertEquals("Cathedral", repo.place(id)?.name)
        assertFalse(repo.renamePlace("no-such-place", "Somewhere"))
        assertNull(repo.addPlace("", latitude = 43.7731, longitude = 11.2560))
    }
}
