package app.tenshu.photos.settings

import app.tenshu.photos.di.placesAppleMapsHere
import java.util.prefs.AbstractPreferences
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The macOS *Apple Maps* switch for the places map (`photos-feature-onboarding.md` §21, AP-2/AP-D3):
 * device-local, absent is off, and a key of its own beside the hero election's.
 */
class MacPlacesAppleMapsTest {

    /** An in-memory node, so no test writes the machine's real preferences. */
    private class MemoryNode : AbstractPreferences(null, "") {
        val values = linkedMapOf<String, String>()
        override fun putSpi(key: String, value: String) { values[key] = value }
        override fun getSpi(key: String): String? = values[key]
        override fun removeSpi(key: String) { values.remove(key) }
        override fun removeNodeSpi() = Unit
        override fun keysSpi(): Array<String> = values.keys.toTypedArray()
        override fun childrenNamesSpi(): Array<String> = emptyArray()
        override fun childSpi(name: String): AbstractPreferences = MemoryNode()
        override fun syncSpi() = Unit
        override fun flushSpi() = Unit
    }

    @Test
    fun absentIsOff() = runTest {
        val switch = MacPlacesAppleMaps(MemoryNode())
        assertEquals(false, switch.readOrNull())
        assertEquals(false, switch.observe().value)
    }

    @Test
    fun yesIsStoredUnderItsOwnKey_neverTheHeroElections() = runTest {
        val node = MemoryNode().apply { put("renderer", "mapLibre") }
        val switch = MacPlacesAppleMaps(node)
        assertTrue(switch.set(true))
        assertEquals("true", node.values[MacPlacesAppleMaps.KEY])
        assertEquals("mapLibre", node.values["renderer"], "the hero election is not this switch's to touch")
        assertEquals(true, switch.observe().value)
        assertEquals(true, MacPlacesAppleMaps(node).readOrNull(), "a new launch reads what was stored")
    }

    @Test
    fun offRemovesTheKey_soAbsenceIsNoAgain() = runTest {
        val node = MemoryNode()
        val switch = MacPlacesAppleMaps(node)
        switch.set(true)
        switch.set(false)
        assertNull(node.values[MacPlacesAppleMaps.KEY])
        assertEquals(false, switch.observe().value)
    }

    /** A hero election of Apple Maps does not turn this map's switch on, nor the reverse (AP-D2). */
    @Test
    fun theHeroElectionIsNotThisSwitch() = runTest {
        val node = MemoryNode().apply { put("renderer", "mapKit") }
        assertEquals(false, MacPlacesAppleMaps(node).readOrNull())
    }

    /** macOS with the bridge only: Windows and Linux never offer it (AP-D2). */
    @Test
    fun offeredOnMacWithTheBridgeOnly() {
        assertTrue(placesAppleMapsHere("Mac OS X", bridgeInBuild = true))
        assertFalse(placesAppleMapsHere("Mac OS X", bridgeInBuild = false), "a row that promises a map this build cannot draw")
        assertFalse(placesAppleMapsHere("Windows 11", bridgeInBuild = true))
        assertFalse(placesAppleMapsHere("Linux", bridgeInBuild = true))
    }
}
