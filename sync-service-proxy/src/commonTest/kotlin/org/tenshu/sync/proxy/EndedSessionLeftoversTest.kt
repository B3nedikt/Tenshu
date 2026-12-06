package org.tenshu.sync.proxy

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.runTest
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.entity.DataId
import org.tenshu.core.file.File
import org.tenshu.core.security.syncCryptoManager
import org.tenshu.file.common.fileServiceCommonModule
import org.tenshu.sync.SyncBlock
import org.tenshu.sync.SyncDelta
import org.tenshu.sync.SyncService
import org.tenshu.sync.common.syncServiceCommonModule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What a client session leaves on its own part of the engine's [SyncObserver] when it ends, and who
 * seals it (`sync-runtime-process-owner.md` §3.4, §6 test 5; `core-session-proxy-context.md` SC-D4).
 *
 * A client's part holds two kinds of work the engine's part never sees: the deltas staged in its
 * task lanes since their last checkpoint (durable in the lane journal, but sealed only by a
 * checkpoint, a close or a journal replay) and the saves it held while the realm was locked (in
 * memory only). The session's end cancels that part's emit consumer, so neither is sealed by
 * it. On a process-lifetime runtime the next journal replay is the next unlock or restart, which
 * can be days away; a held save has no replay at all once its part is gone.
 */
class EndedSessionLeftoversTest {

    private class Fixture(scope: TestScope) {
        val proxy = TestProxy(schemaRegistry = createSyntheticTestRegistry(), coroutineScope = scope.backgroundScope)
            .also {
                it.schemaRegistry.registerConfig(syncServiceCommonModule)
                it.schemaRegistry.registerConfig(fileServiceCommonModule)
            }
        private val crypto = proxy.tContext.syncCryptoManager()
        val syncManager = SyncManagerImpl(
            cryptoManager = crypto,
            storageDelegate = InMemorySecureStorageDelegate(),
            context = proxy.tContext,
        ).apply { initialize("mock phrase") }
        private val runtime = SyncEngineHolder()
        private val processorHolder = SyncProcessorHolder()

        fun session(clientId: String): Pair<ExecutionContext, SyncProxyComponents> {
            val context = proxy.clientRegistry.getExecutionContext(clientId)
            return context to context.initSyncService(
                syncManager,
                crypto,
                syncProcessorHolder = processorHolder,
                engineHolder = runtime,
                startBackgroundLoops = false,
                platformScheduler = NoOpPlatformScheduler,
            )
        }

        /** [components]' own part of the one observer: the session's emitter, as a part. */
        fun partOf(components: SyncProxyComponents): SyncObserver.SessionEmitter =
            components.sessionEmitter as SyncObserver.SessionEmitter

        private fun count(type: String, relationId: String): Int = proxy.database.getArrayData(
            ArrayDatabaseReference(
                arrayId = DataId.RelationDataId.create(context = proxy.tContext, type = type, relationId = relationId),
                isEntity = false,
                elementSchemaId = type,
            ),
        )?.toList()?.size ?: 0

        fun pendingBlocks(): Int = count(SyncBlock.ID, SyncService.Collections.PENDING_BLOCKS)

        fun laneJournal(): Int = count(SyncDelta.ID, SyncService.Collections.PENDING_LANE_DELTAS)

        fun file(path: String) = File.create(proxy.tContext, path)

        /** Queued blocks that carry [path]'s row as a whole (a lane batch names no target). */
        fun blocksFor(path: String): Int {
            val wireName = checkNotNull(proxy.executionContext.getDataId(file(path))).wireIdIn(syncManager)
            return proxy.database.getArrayData(
                ArrayDatabaseReference(
                    arrayId = DataId.RelationDataId.create(
                        context = proxy.tContext,
                        type = SyncBlock.ID,
                        relationId = SyncService.Collections.PENDING_BLOCKS,
                    ),
                    isEntity = false,
                    elementSchemaId = SyncBlock.ID,
                ),
            )?.toList().orEmpty().filterIsInstance<SyncBlock>().count { it.targetEntityIdHash?.get() == wireName }
        }
    }

    /** §6 test 5. */
    @Test
    fun aSessionThatEndsWithDeltasStaged_hasThemSealedWithoutAnUnlock() = runTest {
        val fixture = Fixture(this)
        val (_, control) = fixture.session("control")
        val (drive, driveComponents) = fixture.session("drive")
        // The first tick is the unlock edge; nothing after it is one.
        control.scheduler.tickOnce()
        control.syncObserver.awaitEmitIdle()

        driveComponents.sessionEmitter.openSyncLane("task")
        drive.saveData(fixture.file("/staged-1"), WriteOrigin.USER, syncLaneId = "task")
        drive.saveData(fixture.file("/staged-2"), WriteOrigin.USER, syncLaneId = "task")
        driveComponents.sessionEmitter.awaitEmitIdle()
        assertEquals(2, fixture.laneJournal(), "staged in the lane, journalled")
        val before = fixture.pendingBlocks()

        fixture.proxy.clientRegistry.unregisterClient("drive")
        testScheduler.runCurrent()
        control.syncObserver.awaitEmitIdle()

        assertEquals(0, fixture.laneJournal(), "the ended session's staged deltas are still waiting for an unlock or a restart")
        assertTrue(fixture.pendingBlocks() > before, "and no block was queued for them")
        // Still no unlock edge: a tick now finds nothing left to seal.
        control.scheduler.tickOnce()
        control.syncObserver.awaitEmitIdle()
        assertEquals(0, fixture.laneJournal())
    }

    /** The same, for a lane that spilled to the journal alone while the realm was locked. */
    @Test
    fun aSessionThatEndsLockedWithDeltasStaged_hasThemSealedAtTheUnlock() = runTest {
        val fixture = Fixture(this)
        val (_, control) = fixture.session("control")
        val (drive, driveComponents) = fixture.session("drive")
        control.scheduler.tickOnce()
        control.syncObserver.awaitEmitIdle()

        driveComponents.sessionEmitter.openSyncLane("task")
        drive.saveData(fixture.file("/staged"), WriteOrigin.USER, syncLaneId = "task")
        driveComponents.sessionEmitter.awaitEmitIdle()
        fixture.syncManager.lock()
        control.scheduler.tickOnce()
        driveComponents.sessionEmitter.checkpointSyncLane("task")
        assertEquals(1, fixture.laneJournal(), "no realm to seal in: kept")
        fixture.proxy.clientRegistry.unregisterClient("drive")
        testScheduler.runCurrent()
        val before = fixture.pendingBlocks()

        fixture.syncManager.initialize("mock phrase")
        control.scheduler.tickOnce()
        testScheduler.runCurrent()
        control.syncObserver.awaitEmitIdle()

        assertEquals(0, fixture.laneJournal())
        assertTrue(fixture.pendingBlocks() > before)
    }

    /**
     * §3.4's second defect: a save a client held while the realm was locked lives only in that
     * client's observer. Its session ends before the unlock, and the unlock edge reads only the
     * sessions still listed.
     */
    @Test
    fun aSaveHeldDuringALock_isSealedAtTheUnlock_whenItsSessionEndedBeforeIt() = runTest {
        val fixture = Fixture(this)
        val (_, control) = fixture.session("control")
        val (drive, _) = fixture.session("drive")
        control.scheduler.tickOnce()
        control.syncObserver.awaitEmitIdle()

        fixture.syncManager.lock()
        control.scheduler.tickOnce()
        drive.saveData(fixture.file("/saved-while-locked"))
        fixture.proxy.clientRegistry.unregisterClient("drive")
        testScheduler.runCurrent()
        // The runtime's consumer runs while the realm is still locked: a save handed to it as an
        // emit now would find no realm and be dropped.
        control.syncObserver.awaitEmitIdle()

        fixture.syncManager.initialize("mock phrase")
        control.scheduler.tickOnce()
        testScheduler.runCurrent()
        control.syncObserver.awaitEmitIdle()

        assertEquals(1, fixture.blocksFor("/saved-while-locked"), "the ended session's locked-window save was never emitted")
    }

    /**
     * The seal of an ended session's lanes replays the whole journal, which also holds what other
     * sessions' open lanes staged (the journal records no session). So it runs only for a session
     * that left deltas behind: an app that ends with nothing staged leaves another app's task alone.
     */
    @Test
    fun aSessionThatEndsWithNothingStaged_leavesAnotherSessionsLaneAlone() = runTest {
        val fixture = Fixture(this)
        val (_, control) = fixture.session("control")
        fixture.session("drive")
        val (photos, photosComponents) = fixture.session("photos")
        control.scheduler.tickOnce()
        control.syncObserver.awaitEmitIdle()

        photosComponents.sessionEmitter.openSyncLane("import")
        photos.saveData(fixture.file("/importing"), WriteOrigin.USER, syncLaneId = "import")
        photosComponents.sessionEmitter.awaitEmitIdle()
        val before = fixture.pendingBlocks()

        fixture.proxy.clientRegistry.unregisterClient("drive")
        testScheduler.runCurrent()
        control.syncObserver.awaitEmitIdle()

        assertEquals(1, fixture.laneJournal(), "another session's open lane was sealed under it")
        assertEquals(before, fixture.pendingBlocks())
    }

    /**
     * A session that is cancelled stays listed until its Job completes, which an upload inside a
     * `NonCancellable` span can hold off, and the unlock edge does not ask a session that is not
     * answering. Its held row must still be sealed by that edge, ahead of any held content the
     * edge then publishes: a row is in the outbound queue before its bytes go.
     */
    @Test
    fun aSaveHeldByASessionCancelledButNotYetComplete_isSealedByTheUnlockEdge() = runTest {
        val fixture = Fixture(this)
        val (_, control) = fixture.session("control")
        val (drive, _) = fixture.session("drive")
        control.scheduler.tickOnce()
        control.syncObserver.awaitEmitIdle()

        fixture.syncManager.lock()
        control.scheduler.tickOnce()
        drive.saveData(fixture.file("/held"))
        val upload = CompletableDeferred<Unit>()
        drive.sessionScope.launch { withContext(NonCancellable) { upload.await() } }
        testScheduler.runCurrent()
        fixture.proxy.clientRegistry.unregisterClient("drive")
        testScheduler.runCurrent()
        assertTrue(drive.sessionScope.coroutineContext[Job]?.isCompleted == false, "the fixture no longer holds the session's Job open")

        fixture.syncManager.initialize("mock phrase")
        control.scheduler.tickOnce()
        testScheduler.runCurrent()
        control.syncObserver.awaitEmitIdle()
        assertEquals(1, fixture.blocksFor("/held"), "the unlock edge sealed no row for a session cancelled and not yet complete")

        upload.complete(Unit)
        testScheduler.runCurrent()
        control.syncObserver.awaitEmitIdle()
        assertEquals(1, fixture.blocksFor("/held"), "sealed a second time when the session completed")
    }

    /**
     * Saves already handed to a session's emit channel when it is cancelled: the first was given to
     * the consumer waiting at the channel, which is cancelled before it runs, and the second is
     * still queued behind it. Neither reaches that consumer.
     */
    @Test
    fun savesHandedToASessionsChannel_areSealedWhenItIsCancelledBeforeItsConsumerRuns() = runTest {
        val fixture = Fixture(this)
        val (_, control) = fixture.session("control")
        val (drive, _) = fixture.session("drive")
        control.scheduler.tickOnce()
        control.syncObserver.awaitEmitIdle()
        testScheduler.runCurrent()

        drive.saveData(fixture.file("/in-flight-1"))
        drive.saveData(fixture.file("/in-flight-2"))
        fixture.proxy.clientRegistry.unregisterClient("drive")
        testScheduler.runCurrent()
        control.syncObserver.awaitEmitIdle()

        assertEquals(1, fixture.blocksFor("/in-flight-1"), "the save given to the cancelled consumer was lost")
        assertEquals(1, fixture.blocksFor("/in-flight-2"), "the save queued behind it was lost")
    }

    /** An observer whose engine part's consumer is gone takes nothing over, so a live one still can. */
    @Test
    fun anObserverWhoseConsumerIsGone_refusesTheLeftovers() = runTest {
        val fixture = Fixture(this)
        val (control, _) = fixture.session("control")
        val (_, photos) = fixture.session("photos")
        val crypto = fixture.proxy.tContext.syncCryptoManager()
        fun observerOnItsOwnScope() = CoroutineScope(Job() + StandardTestDispatcher(testScheduler)).let { scope ->
            scope to SyncObserver(control, fixture.syncManager, crypto, coroutineScope = scope)
        }
        val (endedScope, endedObserver) = observerOnItsOwnScope()
        control.proxy.observerRegistry.add(endedObserver)
        val ended = endedObserver.enginePart
        testScheduler.runCurrent()
        fixture.syncManager.lock()
        control.saveData(fixture.file("/held"))
        endedScope.cancel()
        val (goneScope, gone) = observerOnItsOwnScope()
        goneScope.cancel()
        testScheduler.runCurrent()
        assertTrue(ended.consumerFinished)

        assertNull(gone.adoptLeftoversOf(ended), "an observer with no consumer took the leftovers")
        assertEquals(1, assertNotNull(photos.syncObserver.adoptLeftoversOf(ended)).saves)
    }

    /**
     * The unlock edge takes a cancelled session's saves only once its consumer has stopped. Until
     * then that consumer may still be sealing what is queued, so the edge is not taken.
     */
    @Test
    fun theUnlockEdgeWaitsForACancelledSessionsConsumerToStop() = runTest {
        val fixture = Fixture(this)
        val (_, control) = fixture.session("control")
        val (drive, driveComponents) = fixture.session("drive")
        control.scheduler.tickOnce()
        control.syncObserver.awaitEmitIdle()
        fixture.syncManager.lock()
        control.scheduler.tickOnce()
        drive.saveData(fixture.file("/held"))
        testScheduler.runCurrent()

        fixture.proxy.clientRegistry.unregisterClient("drive")
        fixture.syncManager.initialize("mock phrase")
        assertTrue(!fixture.partOf(driveComponents).consumerFinished, "the fixture no longer catches the consumer before it stops")
        assertTrue(!control.syncObserver.sealHeldSaves(), "the edge was taken while a cancelled session's consumer still ran")

        testScheduler.runCurrent()
        assertTrue(control.syncObserver.sealHeldSaves())
        control.syncObserver.awaitEmitIdle()
        assertEquals(1, fixture.blocksFor("/held"))
    }

    /**
     * A save adopted while the realm reads locked is held, and the realm can come back before the
     * hold, after the unlock edge took the held saves. It is handed on then, not left for the
     * next lock and unlock.
     */
    @Test
    fun aSaveAdoptedAsTheRealmUnlocks_isNotLeftHeld() = runTest {
        val fixture = Fixture(this)
        val (control, _) = fixture.session("control")
        val crypto = fixture.proxy.tContext.syncCryptoManager()
        val endedScope = CoroutineScope(Job() + StandardTestDispatcher(testScheduler))
        val endedObserver = SyncObserver(control, fixture.syncManager, crypto, coroutineScope = endedScope)
        control.proxy.observerRegistry.add(endedObserver)
        val ended = endedObserver.enginePart
        testScheduler.runCurrent()
        fixture.syncManager.lock()
        control.saveData(fixture.file("/held"))
        endedScope.cancel()
        testScheduler.runCurrent()
        fixture.syncManager.initialize("mock phrase")

        // The first look at the realm is taken before the unlock, every later one after it.
        var looks = 0
        val unlocking = object : org.tenshu.sync.common.SyncManager by fixture.syncManager {
            override fun isEnabled() = if (looks++ == 0) false else fixture.syncManager.isEnabled()
        }
        val target = SyncObserver(control, unlocking, crypto, coroutineScope = backgroundScope)
        testScheduler.runCurrent()
        assertEquals(1, assertNotNull(target.adoptLeftoversOf(ended)).saves)
        target.awaitEmitIdle()
        assertEquals(1, fixture.blocksFor("/held"), "the adopted save was left held until the next unlock")
    }
}
