package app.tenshu.control.di

import kotlinx.coroutines.test.runTest
import org.tenshu.core.common.TestProxy
import org.tenshu.file.proxy.LargePreviewBackfill
import org.tenshu.file.proxy.writeLargePreviewBackfillMarker
import org.tenshu.file.test.createFileTestRegistry
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * SS-D12's gate as Android and desktop contribute it (`suite-sync-status.md` §14.5): the index pass
 * may not pull previews from the relay until this device's `LARGE` backfill marker reads done.
 * [LargePreviewBackfillWiringTest] pins that the gate is bound and handed to the media source; this
 * pins what it answers.
 */
class LargePreviewPullGateTest {

    private val device = "device-a"

    @Test
    fun closedUntilThisDevicesMarkerReadsDone() = runTest {
        val proxy = TestProxy(schemaRegistry = createFileTestRegistry())
        val gate = largePreviewBackfillPullGate { device }

        assertFalse(gate.mayPull(proxy.sessionContext), "no marker: the LARGE pass has not finished")

        proxy.sessionContext.writeLargePreviewBackfillMarker("device-b", LargePreviewBackfill.MARKER)
        assertFalse(gate.mayPull(proxy.sessionContext), "another device's marker does not open this one's gate")

        proxy.sessionContext.writeLargePreviewBackfillMarker(device, "large-v0")
        assertFalse(gate.mayPull(proxy.sessionContext), "a marker at another format is not done")

        proxy.sessionContext.writeLargePreviewBackfillMarker(device, LargePreviewBackfill.MARKER)
        assertTrue(gate.mayPull(proxy.sessionContext))
    }

    @Test
    fun anUnknownDeviceOpensTheGate() = runTest {
        val proxy = TestProxy(schemaRegistry = createFileTestRegistry())
        assertTrue(
            largePreviewBackfillPullGate { null }.mayPull(proxy.sessionContext),
            "the pass cannot run without a device id, so indexing must not wait on it",
        )
    }
}
