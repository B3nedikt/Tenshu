package org.tenshu.sync.relay.routing

import org.tenshu.core.common.util.HlcStamp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** What the relay keeps of the admission stamp a caller asserts (threat model T-R-19). */
class AdmissionStampTest {

    @Test
    fun aStampWithAnOverlongDeviceId_isDropped_likeAMalformedOne() {
        val longest = "d".repeat(MAX_PAIRING_REQUEST_FIELD_LENGTH)
        assertEquals(longest, admissionStamp(HlcStamp(1_000L, 0L, longest).encode(), nowEpochMillis = 2_000L)?.deviceId)
        assertNull(admissionStamp(HlcStamp(1_000L, 0L, longest + "d").encode(), nowEpochMillis = 2_000L))
        assertNull(admissionStamp("no stamp", nowEpochMillis = 2_000L))
    }

    @Test
    fun aStampFromTheFuture_isClampedToTheRelaysClock() {
        val kept = admissionStamp(HlcStamp(9_000L, 7L, "phone").encode(), nowEpochMillis = 2_000L)
        assertEquals(HlcStamp(2_000L, 0L, "phone"), kept)
    }
}
