package org.tenshu.inference.proxy

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createCoreTestRegistry
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.inference.IndexingPaused
import org.tenshu.inference.common.inferenceServiceCommonModule
import org.tenshu.preference.common.preferenceServiceCommonModule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * *Index now* for documents (`drive-content-search.md` §17): [DocumentPassRunner]'s refusals, its
 * bar, how a press meets a running pass, the shared slot, and the progress it publishes.
 */
class DocumentPassRunnerTest {

    private fun proxy(): TestProxy = TestProxy(
        schemaRegistry = createCoreTestRegistry().apply {
            registerConfig(preferenceServiceCommonModule)
            registerConfig(inferenceServiceCommonModule)
        },
    )

    /** The device's state, both bars settable. */
    private class Device(var idleAndCharging: Boolean = true, var batteryNotLow: Boolean = true) : IndexingConditions {
        override fun allowIndexing() = idleAndCharging
        override fun allowManualIndexing() = batteryNotLow
    }

    /** A library whose reads can be held open, and which counts how many run at once. */
    private class Library {
        val fake = FakeLibrary()
        var walks = 0
        var inside = 0
        var mostAtOnce = 0
        var hold: CompletableDeferred<Unit>? = null

        init {
            fake.onRead = {
                inside++
                mostAtOnce = maxOf(mostAtOnce, inside)
                try {
                    hold?.await()
                } finally {
                    inside--
                }
            }
        }

        val source = DocumentSource { _: SessionContext ->
            walks++
            fake.completeWalk()
        }
    }

    private class World(
        scope: CoroutineScope,
        val index: TextIndex? = InMemoryTextIndex(),
        val device: Device = Device(),
        val slot: PassExclusion = PassExclusion.shared(),
    ) {
        val library = Library()
        val progress = IndexProgressHolder()
        val runner = DocumentPassRunner(
            indexer = DocumentIndexer(index, deviceId = { CONTENT_SEARCH_DEVICE }, conditions = device, progress = progress),
            source = library.source,
            exclusion = slot,
            conditions = device,
            scope = scope,
            progress = progress,
        )
    }

    private fun TestScope.world(
        index: TextIndex? = InMemoryTextIndex(),
        device: Device = Device(),
        slot: PassExclusion = PassExclusion.shared(),
    ) = World(backgroundScope, index, device, slot)

    // ── refusals, asked at the press ────────────────────────────────────────────────────────

    @Test
    fun aPress_withTheFeatureOff_isRefusedAsNoConsent_andWalksNothing() = runTest {
        val w = world()

        assertEquals(DocumentPassStart.NO_CONSENT, w.runner.start(proxy().sessionContext))
        runCurrent()
        assertEquals(0, w.library.walks)
    }

    @Test
    fun aPress_whilePaused_isRefusedAsPaused() = runTest {
        val proxy = proxy().apply {
            consentToDocumentText()
            write(IndexingPaused, true, deviceId = CONTENT_SEARCH_DEVICE)
        }
        val w = world()

        assertEquals(DocumentPassStart.PAUSED, w.runner.start(proxy.sessionContext))
        runCurrent()
        assertEquals(0, w.library.walks)
    }

    @Test
    fun aPress_onALowBattery_isRefusedAsNotReady() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val w = world(device = Device(batteryNotLow = false))

        assertEquals(DocumentPassStart.NOT_READY, w.runner.start(proxy.sessionContext))
        runCurrent()
        assertEquals(0, w.library.walks)
    }

    @Test
    fun aPress_whereThereIsNoIndex_isNoIndex() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val w = world(index = null)

        assertEquals(DocumentPassStart.NO_INDEX, w.runner.start(proxy.sessionContext))
    }

    // ── the bar ─────────────────────────────────────────────────────────────────────────────

    /** ⚠⚠ The person is holding the device: a pressed pass is not stopped for being in use. */
    @Test
    fun aPressedPass_isHeldToTheManualBar_notToIdleAndCharging() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val w = world(device = Device(idleAndCharging = false))
        w.library.fake.put("/a.txt", "c1", "apricots")
        w.library.fake.put("/b.txt", "c2", "quinces")

        assertEquals(DocumentPassStart.STARTED, w.runner.start(proxy.sessionContext))
        runCurrent()

        val result = assertNotNull(w.runner.lastResult.value)
        assertEquals(2, result.indexed)
        assertTrue(result.completed)
        assertEquals(1L, w.progress.completedPasses.value)
    }

    /** ⚠ A pass the device stops half-way ends, and is not the whole library (`FeatureSetup`'s *done*). */
    @Test
    fun aPassStoppedHalfWay_isNotCountedAsCompleted() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val w = world()
        w.library.fake.put("/a.txt", "c1", "apricots")
        w.library.fake.put("/b.txt", "c2", "quinces")
        w.library.fake.onRead = { w.device.batteryNotLow = false }

        w.runner.start(proxy.sessionContext)
        runCurrent()

        assertNull(w.progress.progress.value, "the pass ended")
        assertEquals(0L, w.progress.completedPasses.value)
    }

    // ── a press and a running pass ──────────────────────────────────────────────────────────

    /**
     * ⚠⚠ A press while the scheduled pass runs REPLACES it — the scheduled one would stop the
     * moment the device is in use — and the two never read at once. The scheduled caller is told
     * to come back, not that it failed.
     */
    @Test
    fun aPress_whileAScheduledPassRuns_replacesIt_andTheTwoNeverRunAtOnce() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val w = world()
        w.library.fake.put("/a.txt", "c1", "apricots")
        w.library.hold = CompletableDeferred()

        val scheduled = async { w.runner.runScheduled(proxy.sessionContext) }
        runCurrent()
        assertEquals(1, w.library.inside, "precondition: the scheduled pass is reading")

        assertEquals(DocumentPassStart.STARTED, w.runner.start(proxy.sessionContext))
        runCurrent()
        w.library.hold!!.complete(Unit)
        runCurrent()

        assertEquals(true, scheduled.await()?.deferred, "the replaced scheduled pass was not told to come back")
        assertEquals(1, w.library.mostAtOnce, "two passes read at once")
        assertEquals(2, w.library.walks, "the press did not start its own pass")
        assertTrue(assertNotNull(w.runner.lastResult.value).completed)
    }

    /** A second press while a pressed pass runs joins it: one walk. */
    @Test
    fun aSecondPress_joinsThePressedPass() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val w = world()
        w.library.fake.put("/a.txt", "c1", "apricots")
        w.library.hold = CompletableDeferred()

        assertEquals(DocumentPassStart.STARTED, w.runner.start(proxy.sessionContext))
        runCurrent()
        assertEquals(DocumentPassStart.STARTED, w.runner.start(proxy.sessionContext))
        w.library.hold!!.complete(Unit)
        runCurrent()

        assertEquals(1, w.library.walks)
    }

    /** ⚠ The schedule firing while a pressed pass runs waits for it rather than walking again. */
    @Test
    fun theScheduledRun_whileAPressedPassRuns_joinsIt() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val w = world()
        w.library.fake.put("/a.txt", "c1", "apricots")
        w.library.hold = CompletableDeferred()

        w.runner.start(proxy.sessionContext)
        runCurrent()
        val scheduled = async { w.runner.runScheduled(proxy.sessionContext) }
        runCurrent()
        w.library.hold!!.complete(Unit)
        runCurrent()

        assertEquals(1, w.library.walks)
        assertEquals(true, scheduled.await()?.completed)
    }

    // ── the shared slot, and the progress a screen reads ────────────────────────────────────

    /**
     * ⚠⚠ A press while the photo pass holds the shared slot waits for it — and is shown as
     * running meanwhile, with no total yet, so the screen does not say "idle" over a press.
     */
    @Test
    fun aPress_waitsForTheSharedSlot_andIsShownAsRunningMeanwhile() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val slot = PassExclusion.shared()
        val w = world(slot = slot)
        w.library.fake.put("/a.txt", "c1", "apricots")
        val photoPassMayEnd = CompletableDeferred<Unit>()
        val photoPass = launch { slot.around { photoPassMayEnd.await() } }
        runCurrent()

        assertEquals(DocumentPassStart.STARTED, w.runner.start(proxy.sessionContext))
        runCurrent()

        assertEquals(IndexProgressSnapshot(done = 0, total = 0), w.progress.progress.value)
        assertEquals(0, w.library.fake.totalReads, "the document pass read while the photo pass held the slot")

        photoPassMayEnd.complete(Unit)
        photoPass.join()
        runCurrent()
        assertEquals(1, w.library.fake.totalReads)
        assertNull(w.progress.progress.value, "the bar was left up after the pass ended")
    }

    /** The bar says how far through the documents the pass is. */
    @Test
    fun thePass_ticksDocumentsDoneOfTotal() = runTest {
        val proxy = proxy().apply { consentToDocumentText() }
        val w = world()
        w.library.fake.put("/a.txt", "c1", "apricots")
        w.library.fake.put("/b.txt", "c2", "quinces")
        w.library.fake.put("/c.txt", "c3", "medlars")
        var seenAtThird: IndexProgressSnapshot? = null
        w.library.fake.onRead = { path -> if (path == "/c.txt") seenAtThird = w.progress.progress.value }

        w.runner.start(proxy.sessionContext)
        runCurrent()

        assertEquals(IndexProgressSnapshot(done = 2, total = 3), seenAtThird)
        assertNull(w.progress.progress.value)
    }
}
