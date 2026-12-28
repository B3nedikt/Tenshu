package org.tenshu.timeline.proxy.transit

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TransitStopNameStoreTest {

    @Test
    fun aFullyNamedLegReloadsAsNeverToBeAskedAgain() {
        val saved = StopLookup("München Ost", "Odeonsplatz", "U5", attempts = 1)
        val (key, loaded) = TransitStopNameStore.decode(TransitStopNameStore.encode("t1|true", saved))!!

        assertEquals("t1|true", key)
        assertEquals(saved.copy(attempts = 0), loaded)
        assertFalse(StopLookup.shouldAsk(loaded))
    }

    @Test
    fun aPartlyNamedLegReloadsWithExactlyOneRetryLeft() {
        val saved = StopLookup("München Ost", "", "", attempts = StopLookup.MAX_ATTEMPTS)
        val (_, loaded) = TransitStopNameStore.decode(TransitStopNameStore.encode("t1|true", saved))!!

        assertTrue(StopLookup.shouldAsk(loaded))
        assertFalse(StopLookup.shouldAsk(loaded.copy(attempts = loaded.attempts + 1)))
        assertEquals("München Ost", loaded.originStop)
    }

    @Test
    fun aDamagedEntryIsSkippedNotFatal() {
        assertNull(TransitStopNameStore.decode("not an entry"))
        assertNull(TransitStopNameStore.decode(""))
    }
}
