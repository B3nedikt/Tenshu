package app.tenshu.mapregion.app

import org.tenshu.core.mapregion.WholeWorldRegion
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The one rule the apps share with `scripts/tiles-build.sh` for the whole-world region (`maps-region-delivery.md` §6.1). */
class WholeWorldRegionTest {

    @Test
    fun theWorldBoxIsTheWorld() {
        assertTrue(WholeWorldRegion.isWholeWorld("-180,-90,180,90"))
        assertTrue(WholeWorldRegion.isWholeWorld(" -180, -90, 180, 90 "))
        assertTrue(WholeWorldRegion.isWholeWorld("-180.0,-90.0,180.0,90.0"))
    }

    @Test
    fun aRegionalBoxIsNot() {
        assertFalse(WholeWorldRegion.isWholeWorld("8.98,47.27,13.84,50.56"))
        // The Web Mercator extent is not the world box the build marks as `global`.
        assertFalse(WholeWorldRegion.isWholeWorld("-180,-85.05,180,85.05"))
    }

    @Test
    fun noCoverageOrAnUnreadableOneIsNotTheWorld() {
        assertFalse(WholeWorldRegion.isWholeWorld(null))
        assertFalse(WholeWorldRegion.isWholeWorld(""))
        assertFalse(WholeWorldRegion.isWholeWorld("poly"))
        assertFalse(WholeWorldRegion.isWholeWorld("-180,-90,180"))
    }
}
