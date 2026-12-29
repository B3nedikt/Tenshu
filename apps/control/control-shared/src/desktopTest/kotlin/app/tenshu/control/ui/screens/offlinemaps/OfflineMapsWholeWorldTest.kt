package app.tenshu.control.ui.screens.offlinemaps

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Offline maps never lists the whole-world region for download (`maps-region-delivery.md` §6.1): it is
 * ~70 GB and every device streams it instead.
 */
class OfflineMapsWholeWorldTest {

    private val world = RegionFacts("global", "World", 20_000_000_000L, "sha-world", coverage = "-180,-90,180,90")
    private val bayern = RegionFacts("de-bayern", "Bayern", 210_000_000L, "sha-by", coverage = "8.98,47.27,13.84,50.56")

    @Test
    fun theWholeWorldIsNotListedFromTheCatalog() {
        val snapshot = offlineMapsSnapshot(installed = emptyList(), catalog = listOf(world, bayern))
        assertEquals(listOf("de-bayern"), snapshot.regions.map { it.regionId })
    }

    @Test
    fun theWholeWorldIsNotListedFromTheLastKnownCatalog() {
        val snapshot = offlineMapsSnapshot(installed = emptyList(), catalog = null, lastKnownCatalog = listOf(world, bayern))
        assertEquals(listOf("de-bayern"), snapshot.regions.map { it.regionId })
    }

    @Test
    fun aResidentWholeWorldCopyStillListsSoItCanBeDeleted() {
        val snapshot = offlineMapsSnapshot(installed = listOf(world), catalog = listOf(world, bayern))
        assertEquals(listOf("global", "de-bayern"), snapshot.regions.map { it.regionId })
        assertTrue(snapshot.regions.first().installed)
    }
}
