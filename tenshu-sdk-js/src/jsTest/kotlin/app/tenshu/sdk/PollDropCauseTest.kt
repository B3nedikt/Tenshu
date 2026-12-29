package app.tenshu.sdk

import org.tenshu.sync.GetPendingPairingRequests
import kotlin.test.Test
import kotlin.test.assertEquals

class PollDropCauseTest {
    // ⚠ The refusal quotes the relay's message, which can contain "fetch".
    @Test
    fun aRefusalIsNotANetworkError() {
        val refused = "${GetPendingPairingRequests.ERROR_DEVICE_UNRECOGNIZED}: the relay does not " +
            "recognise this device (Challenge fetch failed: 401)"
        assertEquals("unrecognized", pollDropCause(refused))
        assertEquals("network", pollDropCause("Failed to fetch"))
        assertEquals("other", pollDropCause("500 Internal Server Error"))
    }
}
