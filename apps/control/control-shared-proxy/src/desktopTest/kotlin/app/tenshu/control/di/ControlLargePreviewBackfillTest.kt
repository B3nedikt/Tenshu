package app.tenshu.control.di

import kotlinx.coroutines.flow.first
import org.tenshu.core.collection.list.flow
import org.tenshu.core.collection.list.toList
import org.tenshu.core.getOrNull
import org.tenshu.photo.toFigures
import kotlinx.coroutines.test.runTest
import org.tenshu.core.common.TenshuEnvironment
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.proxy.LocalTaskExecutor
import org.tenshu.core.common.request.LocalRequestChain
import org.tenshu.file.proxy.LargePreviewBackfill
import org.tenshu.photo.PhotoService
import org.tenshu.photo.PreviewBackfillFigures
import org.tenshu.photo.PreviewBackfillStatus
import org.tenshu.photo.client.photoServiceClientModule
import org.tenshu.photo.client.previewBackfill
import org.tenshu.photo.common.photoServiceCommonModule
import org.tenshu.sync.common.syncServiceCommonModule
import org.tenshu.sync.proxy.initSyncCatchUp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Control's seams for the preview backfill (`suite-sync-status.md` §14.2, SS-4b/SS-4c) — through the
 * store and the client chain Photos' settings read, not over fakes: the row a run writes is the row
 * the status line shows.
 */
class ControlLargePreviewBackfillTest {

    @Test
    fun aPublishedRowIsWhatThePhotosClientReads() = runTest {
        val proxy = proxy()
        val seams = controlLargePreviewBackfill("app.tenshu.control")
        val service = proxy.photoService()

        assertNull(service.previewBackfill().first(), "no run yet: nothing to show")

        seams.publish(
            proxy.sessionContext,
            LargePreviewBackfill.State.DOWNLOADING,
            LargePreviewBackfill.Counts(total = 5_000, present = 1_200, unavailable = 40),
            1_000L,
        )

        assertEquals(
            PreviewBackfillFigures(
                state = PreviewBackfillStatus.STATE_DOWNLOADING,
                total = 5_000, present = 1_200, unavailable = 40, updatedAtMillis = 1_000L,
            ),
            service.previewBackfill().first { it != null },
        )
    }

    @Test
    fun aWaitingRunChangesTheReasonAndKeepsTheCounts() = runTest {
        val proxy = proxy()
        val seams = controlLargePreviewBackfill("app.tenshu.control")
        seams.publish(proxy.sessionContext, LargePreviewBackfill.State.DOWNLOADING, LargePreviewBackfill.Counts(10, 4, 1), 1L)

        seams.publish(proxy.sessionContext, LargePreviewBackfill.State.WAITING_WIFI, null, 2L)

        val row = proxy.photoService().previewBackfill().first { it?.updatedAtMillis == 2L }!!
        assertEquals(PreviewBackfillStatus.STATE_WAITING_WIFI, row.state)
        assertEquals(Triple(10L, 4L, 1L), Triple(row.total, row.present, row.unavailable))
    }

    @Test
    fun eachWriterKeepsItsOwnRowAndTheNewestIsRead() = runTest {
        val proxy = proxy()
        controlLargePreviewBackfill("app.a")
            .publish(proxy.sessionContext, LargePreviewBackfill.State.DONE, LargePreviewBackfill.Counts(3, 3, 0), 5L)
        controlLargePreviewBackfill("app.b")
            .publish(proxy.sessionContext, LargePreviewBackfill.State.WAITING_WIFI, LargePreviewBackfill.Counts(9, 1, 0), 9L)
        controlLargePreviewBackfill("app.a")
            .publish(proxy.sessionContext, LargePreviewBackfill.State.DOWNLOADING, LargePreviewBackfill.Counts(3, 2, 0), 7L)

        val newest = proxy.photoService().previewBackfill().first { it?.updatedAtMillis == 9L }!!
        assertEquals(PreviewBackfillStatus.STATE_WAITING_WIFI, newest.state, "app.b's row is the newest")

        // Each writer keeps one row: app.a's second write replaced its first, and app.b's is untouched.
        val rows = proxy.photoService().previewBackfillStatuses.flow()
            .first { r -> r.getOrNull()?.toList()?.size == 2 }
            .getOrNull()!!.toList().map { it.toFigures() }
        assertEquals(listOf(7L, 9L), rows.map { it.updatedAtMillis }.sorted(), "one row per writer, the latest of each")
    }

    @Test
    fun theCatchUpGateReadsThisRuntimesOwnRow() = runTest {
        val proxy = proxy()
        val seams = controlLargePreviewBackfill("app.tenshu.control")
        assertFalse(seams.catchingUp(proxy.sessionContext), "no row reads as not catching up")

        val sibling = proxy.sessionContext.initSyncCatchUp(backgroundScope, "app.other")
        sibling.raise()
        assertFalse(seams.catchingUp(proxy.sessionContext), "a sibling's pull is not this runtime's")

        val own = proxy.sessionContext.initSyncCatchUp(backgroundScope, "app.tenshu.control")
        own.raise()
        assertTrue(seams.catchingUp(proxy.sessionContext))
    }

    @Test
    fun everyPassStateMapsOntoARowState() {
        val mapped = LargePreviewBackfill.State.entries.map { it.toStatusState() }.toSet()
        assertEquals(
            setOf(
                PreviewBackfillStatus.STATE_DOWNLOADING,
                PreviewBackfillStatus.STATE_WAITING_WIFI,
                PreviewBackfillStatus.STATE_WAITING_CATCH_UP,
                PreviewBackfillStatus.STATE_LOW_SPACE,
                PreviewBackfillStatus.STATE_WAITING_CONNECTION,
                PreviewBackfillStatus.STATE_DONE,
            ),
            mapped,
        )
    }

    private fun proxy(): TestProxy = TestProxy(schemaRegistry = createSyntheticTestRegistry()).apply {
        schemaRegistry.registerConfig(syncServiceCommonModule)
        schemaRegistry.registerConfig(photoServiceCommonModule)
        schemaRegistry.registerConfig(photoServiceClientModule)
    }

    private fun TestProxy.photoService(): PhotoService {
        val executor = LocalTaskExecutor(sessionContext)
        return TenshuEnvironment(
            taskExecutor = executor,
            schemaRegistry = schemaRegistry,
            requestChainFactory = { ctx -> LocalRequestChain(executor, ctx) },
            tContext = tContext,
        ).getService(PhotoService.ID)
    }
}
