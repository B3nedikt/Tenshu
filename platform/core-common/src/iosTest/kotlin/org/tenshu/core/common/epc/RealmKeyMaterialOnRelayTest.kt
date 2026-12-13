package org.tenshu.core.common.epc

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The relay-state item Control publishes beside the route-1 key material (`drive-shared-placements.md` §17.5). */
class RealmKeyMaterialOnRelayTest {

    @Test
    fun bothStatesRoundTrip() {
        assertEquals(true, RealmKeyMaterialBridge.decodeOnRelay(RealmKeyMaterialBridge.encodeOnRelay(true)))
        assertEquals(false, RealmKeyMaterialBridge.decodeOnRelay(RealmKeyMaterialBridge.encodeOnRelay(false)))
    }

    /** ⚠⚠ Only an explicit "0" is off the relay: absent is unknown, and anything else errs the safe way. */
    @Test
    fun onlyAnExplicitZeroIsOffTheRelay() {
        assertNull(RealmKeyMaterialBridge.decodeOnRelay(null))
        assertEquals(true, RealmKeyMaterialBridge.decodeOnRelay(ByteArray(0)))
        assertEquals(true, RealmKeyMaterialBridge.decodeOnRelay("yes".encodeToByteArray()))
    }
}
