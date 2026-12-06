package org.tenshu.sync.proxy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.tenshu.core.Data
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.entity.DataId
import org.tenshu.core.file.File
import org.tenshu.core.security.syncCryptoManager
import org.tenshu.core.toTString
import org.tenshu.file.common.fileServiceCommonModule
import org.tenshu.sync.BackgroundTask
import org.tenshu.sync.DeleteBlock
import org.tenshu.sync.GenericTaskSpec
import org.tenshu.sync.RegisterTask
import org.tenshu.sync.SyncBlock
import org.tenshu.sync.SyncService
import org.tenshu.sync.common.EmitWaitResult
import org.tenshu.sync.common.SyncBlockEmitter
import org.tenshu.sync.common.SyncBlockEmitterHolder
import org.tenshu.sync.common.TombstoneEmitterHolder
import org.tenshu.sync.common.awaitEmitIdle
import org.tenshu.sync.common.awaitEmitIdleResult
import org.tenshu.sync.common.syncServiceCommonModule
import org.tenshu.sync.TransitionTask
import org.tenshu.sync.proxy.impl.RegisterTaskImplementation
import org.tenshu.sync.proxy.impl.TransitionTaskImplementation

/**
 * The emitters a host keeps in its process-wide holders, with three client sessions on one sync
 * runtime ([SyncEngineHolder]). Every session's initialisation writes the holders, so they are
 * filled here the way a host fills them: from the components of the session that came **last**.
 */
class SessionEmittersTest {

    private class Fixture(private val scope: TestScope) {
        val proxy = TestProxy(schemaRegistry = createSyntheticTestRegistry(), coroutineScope = scope.backgroundScope)
            .also {
                it.schemaRegistry.registerConfig(syncServiceCommonModule)
                it.schemaRegistry.registerConfig(fileServiceCommonModule)
            }
        private val crypto = proxy.tContext.syncCryptoManager()
        private val syncManager = SyncManagerImpl(
            cryptoManager = crypto,
            storageDelegate = InMemorySecureStorageDelegate(),
            context = proxy.tContext,
        ).apply { initialize("mock phrase") }
        private val runtime = SyncEngineHolder()
        private val processorHolder = SyncProcessorHolder()
        var now = 0L
        val tasks = TaskRegistry(nowMs = { now }, leaseMs = LEASE_MS)

        val blocks = SyncBlockEmitterHolder()
        val tombstones = TombstoneEmitterHolder()

        /** One client session, initialised as a host's platform hook does it: the holders are overwritten. */
        fun session(clientId: String, lagging: Boolean = false): Pair<ExecutionContext, SyncProxyComponents> {
            val context = proxy.clientRegistry.getExecutionContext(clientId)
            val components = context.initSyncService(
                syncManager,
                crypto,
                coroutineScope = if (lagging) CoroutineScope(context.sessionScope.coroutineContext + Lagging(scope)) else null,
                syncProcessorHolder = processorHolder,
                engineHolder = runtime,
                taskRegistry = tasks,
                startBackgroundLoops = false,
                platformScheduler = NoOpPlatformScheduler,
            )
            tombstones.emitter = components.tombstoneEmitter
            blocks.emitter = components.syncBlockEmitter
            blocks.fileContentEmitter = components.fileContentEmitter
            return context to components
        }

        private fun queue(type: String, relationId: String) = ArrayDatabaseReference(
            arrayId = DataId.RelationDataId.create(context = proxy.tContext, type = type, relationId = relationId),
            isEntity = false,
            elementSchemaId = type,
        )

        fun pendingBlocks(): Int =
            proxy.database.getArrayData(queue(SyncBlock.ID, SyncService.Collections.PENDING_BLOCKS))?.toList()?.size ?: 0

        fun pendingTombstones(): Int =
            proxy.database.getArrayData(queue(DeleteBlock.ID, SyncService.Collections.PENDING_TOMBSTONES))?.toList()?.size ?: 0

        fun file(path: String): Data = File.create(proxy.tContext, path)

        /**
         * A first save through [session], sealed. The first write of a service's types also raises
         * the realm's schema epoch, which is a block of its own; the counts below start after it.
         */
        suspend fun warmUp(session: ExecutionContext, components: SyncProxyComponents): Int {
            session.saveData(file("/warm-up"))
            components.sessionEmitter.awaitEmitIdle()
            return pendingBlocks()
        }

        fun fileId(path: String): DataId = DataId.StringDataId.create(proxy.tContext, File.ID, path)

        companion object {
            const val LEASE_MS = 1_000L
        }
    }

    /** The holders name the runtime's observer whichever session wrote them last. */
    @Test
    fun theHoldersNameTheRuntimesObserverNotTheLastSessions() = runTest {
        val fixture = Fixture(this)
        val (_, control) = fixture.session("control")
        fixture.session("drive")
        val (_, photos) = fixture.session("photos")

        assertSame(control.syncObserver, fixture.tombstones.emitter, "the tombstone holder names the last session's observer")
        assertSame(control.syncObserver, fixture.blocks.fileContentEmitter, "the content holder names the last session's observer")
        assertSame(photos.syncBlockEmitter, fixture.blocks.emitter)
        assertTrue(fixture.blocks.emitter !is SyncObserver, "the block holder names one session's observer")
    }

    /** Entity-before-bytes: the wait an operation makes after its save has to cover the session it saved through. */
    @Test
    fun aWaitThroughTheHolderCoversASaveMadeOnAnotherSession() = runTest {
        val fixture = Fixture(this)
        fixture.session("control")
        // ⚠ Its consumer runs a few turns late. On one test dispatcher every consumer is resumed in
        // the order it was sent to, so a wait on any other queue would return after this one's
        // work by accident.
        val (drive, _) = fixture.session("drive", lagging = true)
        fixture.session("photos")
        val emitter = assertNotNull(fixture.blocks.emitter)
        emitter.awaitEmitIdle()
        val before = fixture.pendingBlocks()

        drive.saveData(fixture.file("/saved-on-drive"))
        emitter.awaitEmitIdle()

        assertTrue(fixture.pendingBlocks() > before, "the wait returned before the saving session had sealed its block")
    }

    /** The same wait, asked of the executing session: its own queue, not the holder's. */
    @Test
    fun anOperationWaitsForItsOwnSession() = runTest {
        val fixture = Fixture(this)
        fixture.session("control")
        val (drive, _) = fixture.session("drive")
        fixture.session("photos")
        var asked = 0
        val elsewhere = SyncBlockEmitterHolder().also {
            it.emitter = object : SyncBlockEmitter {
                override fun emitPropertyBlock(targetEntityId: DataId, propertyId: String, value: Data) = Unit
                override suspend fun awaitEmitIdle() {
                    asked++
                }
            }
        }
        elsewhere.awaitEmitIdle(drive)
        val before = fixture.pendingBlocks()

        drive.saveData(fixture.file("/saved-on-drive"))
        elsewhere.awaitEmitIdle(drive)

        assertTrue(fixture.pendingBlocks() > before, "the executing session's own queue was not waited for")
        assertEquals(0, asked, "the holder's emitter was asked although the session has its own")
    }

    /**
     * ⚠⚠ A session's emit consumer ends with the session and its channel does not, so a barrier or
     * a lane event sent afterwards is never reached. Nothing may wait for one: not through the
     * holders, not on that session's own part.
     */
    @Test
    fun nothingWaitsOnASessionThatHasEnded() = runTest {
        val fixture = Fixture(this)
        fixture.session("control")
        val (drive, _) = fixture.session("drive")
        val (photos, photosComponents) = fixture.session("photos")

        photos.sessionScope.cancel()
        runCurrent()
        val emitter = assertNotNull(fixture.blocks.emitter)

        assertNotNull(withTimeoutOrNull(60_000) { emitter.awaitEmitIdle() }, "a wait through the holder never returned")
        assertNotNull(withTimeoutOrNull(60_000) { emitter.openSyncLane("task") }, "opening a lane through the holder never returned")
        assertNotNull(withTimeoutOrNull(60_000) { emitter.closeSyncLane("task") }, "closing a lane through the holder never returned")
        assertNotNull(
            withTimeoutOrNull(60_000) { photosComponents.sessionEmitter.awaitEmitIdle() },
            "an ended session's own part never answered",
        )
        assertNotNull(
            withTimeoutOrNull(60_000) { photosComponents.sessionEmitter.openSyncLane("task") },
            "an ended session's own part never opened a lane",
        )
        assertNotNull(
            withTimeoutOrNull(60_000) { fixture.blocks.awaitEmitIdle(photos) },
            "an operation still running on the ended session never returned",
        )

        // And the sessions that live are still served.
        val before = fixture.pendingBlocks()
        drive.saveData(fixture.file("/saved-after-photos-left"))
        emitter.awaitEmitIdle()
        assertTrue(fixture.pendingBlocks() > before, "a live session's save was not sealed once another had ended")
    }

    /**
     * ⚠⚠ A wait that returns is not a wait that sealed. While a session is cancelled and its Job
     * still open, its part says its consumer is gone: on the part, through the holder for an
     * operation still running on it, and for a lane it can no longer seal. A live session's says
     * sealed.
     *
     * Once the Job completes, the engine's part has adopted what the part left, and a later save on
     * the ended session goes to the engine's part too (`core-session-proxy-context.md` SC-Q3): an
     * operation still running on it waits there, and that wait is a seal.
     */
    @Test
    fun aWaitOnASessionThatHasEndedSaysItsConsumerIsGone() = runTest {
        val fixture = Fixture(this)
        val (_, control) = fixture.session("control")
        val (drive, driveComponents) = fixture.session("drive")
        val (photos, photosComponents) = fixture.session("photos")
        val emitter = assertNotNull(fixture.blocks.emitter)
        photosComponents.sessionEmitter.openSyncLane("task")

        val release = CompletableDeferred<Unit>()
        photos.sessionScope.launch(start = CoroutineStart.UNDISPATCHED) { withContext(NonCancellable) { release.await() } }
        photos.sessionScope.cancel()
        runCurrent()

        assertEquals(EmitWaitResult.ConsumerGone, photosComponents.sessionEmitter.awaitEmitIdleResult())
        assertEquals(EmitWaitResult.ConsumerGone, photosComponents.sessionEmitter.closeSyncLaneResult("task"))
        assertEquals(EmitWaitResult.ConsumerGone, fixture.blocks.awaitEmitIdleResult(photos))

        drive.saveData(fixture.file("/saved-after-photos-left"))
        assertEquals(EmitWaitResult.Sealed, driveComponents.sessionEmitter.awaitEmitIdleResult())
        assertEquals(EmitWaitResult.Sealed, fixture.blocks.awaitEmitIdleResult(drive))
        // The holder's emitter asks the sessions that can still answer, so one that left does not spoil it.
        assertEquals(EmitWaitResult.Sealed, emitter.awaitEmitIdleResult())
        assertEquals(EmitWaitResult.Sealed, emitter.closeSyncLaneResult("no-such-lane"))

        release.complete(Unit)
        runCurrent()
        assertEquals(EmitWaitResult.ConsumerGone, photosComponents.sessionEmitter.awaitEmitIdleResult(), "the ended part answered")
        assertSame(control.syncObserver.enginePart, control.syncObserver.emitterFor(photos.session))
        val before = fixture.pendingBlocks()
        photos.saveData(fixture.file("/saved-on-the-ended-session"))
        assertEquals(EmitWaitResult.Sealed, fixture.blocks.awaitEmitIdleResult(photos))
        assertTrue(fixture.pendingBlocks() > before, "a wait on the ended session returned before the engine's part sealed its save")
    }

    /** The runtime's own observer is always asked through the holder: with its consumer gone, nothing is known sealed. */
    @Test
    fun aWaitThroughTheHolderSaysGoneOnceTheRuntimesConsumerIs() = runTest {
        val fixture = Fixture(this)
        val (control, _) = fixture.session("control")
        fixture.session("drive")
        val emitter = assertNotNull(fixture.blocks.emitter)

        control.sessionScope.cancel()
        runCurrent()

        assertEquals(EmitWaitResult.ConsumerGone, emitter.awaitEmitIdleResult())
        assertEquals(EmitWaitResult.ConsumerGone, emitter.closeSyncLaneResult("task"))
    }

    /**
     * `TransitionTask` on a session whose consumer is gone: the task is terminal all the same, and
     * the row comes back. The operation cannot seal the lane, its consumer being gone, and does not
     * wait for ever; the runtime's observer seals it when the session ends.
     */
    @Test
    fun finishingATaskOnAnEndedSessionStillReturnsTheTerminalRow() = runTest {
        val fixture = Fixture(this)
        val (_, control) = fixture.session("control")
        val (drive, driveComponents) = fixture.session("drive")
        val before = fixture.warmUp(drive, driveComponents)
        fixture.register(drive, "task") { null }
        drive.saveData(fixture.file("/staged"), syncLaneId = "task")
        driveComponents.sessionEmitter.awaitEmitIdle()

        drive.sessionScope.cancel()
        runCurrent()
        val row = withTimeoutOrNull(60_000) {
            TransitionTaskImplementation(fixture.tasks) { null }.execute<BackgroundTask>(
                executionContext = drive,
                operationContext = null,
                implementationFactory = drive.implementationFactory,
                caller = null,
                params = mapOf(
                    TransitionTask.Params.TASK_ID to "task".toTString(fixture.proxy.tContext),
                    TransitionTask.Params.TRANSITION to TransitionTask.Transitions.COMPLETE.toTString(fixture.proxy.tContext),
                ),
            )
        }

        assertEquals(BackgroundTask.States.DONE, assertNotNull(row, "the transition never returned").state.get())
        // The ended session's lane is sealed once, by the runtime's observer when the session ended
        // (`sync-runtime-process-owner.md` §3.4), not by the transition on the gone consumer.
        control.syncObserver.awaitEmitIdle()
        assertEquals(before + 1, fixture.pendingBlocks(), "the ended session's staged lane was not sealed exactly once")
    }

    /** The outbound queues are the store's, so a delete is queued whichever sessions have come and gone. */
    @Test
    fun aTombstoneEmittedAfterTheLastSessionEndedIsQueued() = runTest {
        val fixture = Fixture(this)
        fixture.session("control")
        val (drive, _) = fixture.session("drive")
        val (photos, _) = fixture.session("photos")
        drive.saveData(fixture.file("/doomed"))
        assertNotNull(fixture.blocks.emitter).awaitEmitIdle()

        photos.sessionScope.cancel()
        runCurrent()
        val before = fixture.pendingTombstones()
        drive.deleteData(fixture.fileId("/doomed"))
        val name = assertNotNull(fixture.tombstones.emitter).emit(fixture.fileId("/doomed"), File.ID)

        assertNotNull(name, "the tombstone was refused")
        assertEquals(before + 1, fixture.pendingTombstones(), "the tombstone never reached the outbound queue")
    }

    /**
     * `withTask`: a task's saves stage into its lane instead of sealing one block each, and the
     * lane is on the saving session's observer. Opened through the holder it has to be there.
     */
    @Test
    fun aLaneOpenedThroughTheHolderStagesTheSavingSessionsSaves() = runTest {
        val fixture = Fixture(this)
        fixture.session("control")
        val (drive, driveComponents) = fixture.session("drive")
        fixture.session("photos")
        val emitter = assertNotNull(fixture.blocks.emitter)
        val before = fixture.warmUp(drive, driveComponents)

        emitter.openSyncLane("task")
        drive.saveData(fixture.file("/batched-1"), syncLaneId = "task")
        drive.saveData(fixture.file("/batched-2"), syncLaneId = "task")
        driveComponents.sessionEmitter.awaitEmitIdle()
        assertEquals(before, fixture.pendingBlocks(), "a save in an open lane sealed its own block: the lane is on another session")

        emitter.closeSyncLane("task")
        assertEquals(before + 1, fixture.pendingBlocks(), "closing the lane did not seal the one batch")
    }

    /** `RegisterTask` opens the lane on the session it executes on, whatever the holder names. */
    @Test
    fun registeringATaskOpensItsLaneOnTheExecutingSession() = runTest {
        val fixture = Fixture(this)
        fixture.session("control")
        val (drive, driveComponents) = fixture.session("drive")
        fixture.session("photos")
        val before = fixture.warmUp(drive, driveComponents)

        fixture.register(drive, "task") { null }
        drive.saveData(fixture.file("/batched"), syncLaneId = "task")
        driveComponents.sessionEmitter.awaitEmitIdle()

        assertEquals(before, fixture.pendingBlocks(), "the task's lane is not open on the session that registered it")
    }

    /** `TransitionTask` seals and closes the lane where the task's saves staged. */
    @Test
    fun finishingATaskSealsItsLaneOnTheExecutingSession() = runTest {
        val fixture = Fixture(this)
        fixture.session("control")
        val (drive, driveComponents) = fixture.session("drive")
        fixture.session("photos")
        val before = fixture.warmUp(drive, driveComponents)

        fixture.register(drive, "task") { null }
        drive.saveData(fixture.file("/batched"), syncLaneId = "task")
        TransitionTaskImplementation(fixture.tasks) { null }.execute<BackgroundTask>(
            executionContext = drive,
            operationContext = null,
            implementationFactory = drive.implementationFactory,
            caller = null,
            params = mapOf(
                TransitionTask.Params.TASK_ID to "task".toTString(fixture.proxy.tContext),
                TransitionTask.Params.TRANSITION to TransitionTask.Transitions.COMPLETE.toTString(fixture.proxy.tContext),
            ),
        )

        assertEquals(before + 1, fixture.pendingBlocks(), "the finished task's staged save was never sealed")
    }

    /** A task whose client went away: the lease sweep seals what the task staged, on the session that staged it. */
    @Test
    fun anExpiredLeaseClosesTheLaneOnTheSessionThatStagedIntoIt() = runTest {
        val fixture = Fixture(this)
        fixture.session("control")
        val (drive, driveComponents) = fixture.session("drive")
        fixture.session("photos")
        val before = fixture.warmUp(drive, driveComponents)

        fixture.register(drive, "task") { null }
        drive.saveData(fixture.file("/staged-then-abandoned"), syncLaneId = "task")
        driveComponents.sessionEmitter.awaitEmitIdle()
        assertEquals(before, fixture.pendingBlocks(), "the fixture's save did not stage")

        fixture.now += Fixture.LEASE_MS * 2
        advanceTimeBy(Fixture.LEASE_MS)
        runCurrent()
        driveComponents.sessionEmitter.awaitEmitIdle()

        assertEquals(before + 1, fixture.pendingBlocks(), "the expired task's staged save was never sealed")
    }

    /** Hands each resumption on only after [HOPS] turns of the test dispatcher. */
    private class Lagging(scope: TestScope) : CoroutineDispatcher() {
        private val dispatcher = checkNotNull(scope.coroutineContext[ContinuationInterceptor] as? CoroutineDispatcher)

        override fun dispatch(context: CoroutineContext, block: Runnable) = hop(context, block, HOPS)

        private fun hop(context: CoroutineContext, block: Runnable, left: Int) {
            if (left == 0) dispatcher.dispatch(context, block)
            else dispatcher.dispatch(context, Runnable { hop(context, block, left - 1) })
        }

        private companion object {
            const val HOPS = 6
        }
    }

    private suspend fun Fixture.register(session: ExecutionContext, taskId: String, holder: () -> SyncBlockEmitter?) {
        RegisterTaskImplementation(tasks, holder).execute<BackgroundTask>(
            executionContext = session,
            operationContext = null,
            implementationFactory = session.implementationFactory,
            caller = null,
            params = mapOf(
                RegisterTask.Params.TASK_ID to taskId.toTString(proxy.tContext),
                RegisterTask.Params.SPEC to GenericTaskSpec.create(proxy.tContext, "test-kind"),
            ),
        )
    }
}
