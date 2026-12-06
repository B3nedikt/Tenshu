package org.tenshu.sync.proxy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.proxy.Session
import org.tenshu.core.entity.DataId
import org.tenshu.core.file.File
import org.tenshu.core.security.syncCryptoManager
import org.tenshu.file.common.fileServiceCommonModule
import org.tenshu.sync.SyncBlock
import org.tenshu.sync.SyncService
import org.tenshu.sync.common.EmitWaitResult
import org.tenshu.sync.common.syncServiceCommonModule

/**
 * The engine's one [SyncObserver] and its per-session parts (`core-session-proxy-context.md`
 * SC-D4): which part a save lands in, what a wait on a part says, whose lanes a save may stage
 * into, and which part seals what was held while the realm was locked.
 */
class SyncObserverSessionPartsTest {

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
        ).apply { initialize(PHRASE) }
        private val runtime = SyncEngineHolder()
        private val processorHolder = SyncProcessorHolder()

        /** The session that builds the engine; its saves use the engine's part. */
        val control: SyncProxyComponents = session("control").second
        val observer: SyncObserver get() = control.syncObserver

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

        fun partOf(components: SyncProxyComponents): SyncObserver.SessionEmitter =
            components.sessionEmitter as SyncObserver.SessionEmitter

        fun file(path: String) = File.create(proxy.tContext, path)

        private val pendingRef = ArrayDatabaseReference(
            arrayId = DataId.RelationDataId.create(
                context = proxy.tContext,
                type = SyncBlock.ID,
                relationId = SyncService.Collections.PENDING_BLOCKS,
            ),
            isEntity = false,
            elementSchemaId = SyncBlock.ID,
        )

        fun queued(): List<SyncBlock> = proxy.database.getArrayData(pendingRef)?.toList().orEmpty().filterIsInstance<SyncBlock>()

        /** The paths whose blocks are queued, in queue order, out of [paths]. */
        fun queuedOf(vararg paths: String): List<String> {
            val byWire = paths.associateBy { DataId.StringDataId.create(proxy.tContext, File.ID, it).wireIdIn(syncManager) }
            return queued().mapNotNull { byWire[it.targetEntityIdHash?.get()] }
        }

        /** Locks the realm as the scheduler sees it: a tick under the lock ends any pending edge. */
        suspend fun lock() {
            control.scheduler.tickOnce()
            control.syncObserver.awaitEmitIdle()
            syncManager.lock()
            control.scheduler.tickOnce()
        }

        companion object {
            const val PHRASE = "mock phrase"
        }
    }

    /** Requests of one session are contexts of their own; their saves are the session's, in one part, in save order. */
    @Test
    fun savesThroughTwoRequestsOfOneSession_landInOnePart_inSaveOrder() = runTest {
        val fixture = Fixture(this)
        val (drive, driveComponents) = fixture.session("drive")
        val part = fixture.partOf(driveComponents)
        val requests = CoroutineScope(Job())
        try {
            val first = drive.withEvaluationScope(requests)
            val second = drive.withEvaluationScope(requests)
            fixture.lock()
            first.saveData(fixture.file("/one"))
            second.saveData(fixture.file("/two"))
            first.saveData(fixture.file("/three"))
            fixture.syncManager.initialize(Fixture.PHRASE)

            assertEquals(1, fixture.observer.sessionParts().count { it.session == drive.session }, "a request got a part of its own")
            assertEquals(3, part.replayHeldSaves(), "the session's part did not hold every request's save")
            assertEquals(0, fixture.observer.enginePart.replayHeldSaves(), "a request's save went to the engine's part")
            part.awaitEmitIdle()
            assertEquals(listOf("/one", "/two", "/three"), fixture.queuedOf("/one", "/two", "/three"))
        } finally {
            requests.cancel()
        }
    }

    /** ⚠⚠ A wait that returns is not a wait that sealed: a part whose session ended says so; a busy live one is waited out. */
    @Test
    fun aDeadSessionsPartReportsConsumerGone_aBusyOneDoesNot() = runTest {
        val fixture = Fixture(this)
        val (drive, driveComponents) = fixture.session("drive")
        val (photos, photosComponents) = fixture.session("photos")
        val release = CompletableDeferred<Unit>()
        photos.sessionScope.launch(start = CoroutineStart.UNDISPATCHED) { withContext(NonCancellable) { release.await() } }
        photos.sessionScope.cancel()
        testScheduler.runCurrent()
        assertSame(
            photosComponents.sessionEmitter,
            fixture.observer.emitterFor(photos.session),
            "the ended session's part is no longer the one its waits go to",
        )

        repeat(20) { drive.saveData(fixture.file("/busy-$it")) }

        assertEquals(EmitWaitResult.ConsumerGone, photosComponents.sessionEmitter.awaitEmitIdleResult())
        assertEquals(EmitWaitResult.Sealed, driveComponents.sessionEmitter.awaitEmitIdleResult())
        assertEquals(20, fixture.queuedOf(*Array(20) { "/busy-$it" }).size, "the busy part's wait returned before its saves were sealed")
        release.complete(Unit)
    }

    /** A task lane is the part's that opened it: another session's save tagged with its id takes the ordinary path. */
    @Test
    fun aLaneOpenedBySessionA_isNotStagedIntoBySessionB() = runTest {
        val fixture = Fixture(this)
        val (drive, driveComponents) = fixture.session("drive")
        val (photos, photosComponents) = fixture.session("photos")
        val drivePart = fixture.partOf(driveComponents)
        drivePart.openSyncLane("task")
        drive.saveData(fixture.file("/drive-save"), syncLaneId = "task")
        drivePart.awaitEmitIdle()
        val staged = assertNotNull(drivePart.laneMemoryOf("task"), "the lane's own session did not stage into it")

        photos.saveData(fixture.file("/photos-save"), syncLaneId = "task")
        photosComponents.sessionEmitter.awaitEmitIdle()
        drivePart.awaitEmitIdle()

        assertEquals(staged, drivePart.laneMemoryOf("task"), "another session's save staged into the lane")
        assertNull(fixture.partOf(photosComponents).laneMemoryOf("task"), "the other session has a lane it never opened")
        assertEquals(listOf("/photos-save"), fixture.queuedOf("/photos-save", "/drive-save"), "only the other session's save is sealed on its own")
    }

    /** One unlock edge seals what every session held while locked, and keeps no barrier once it is consumed. */
    @Test
    fun theHeldSavesOfTwoSessions_areBothSealedAtOneUnlock() = runTest {
        val fixture = Fixture(this)
        val (drive, _) = fixture.session("drive")
        val (photos, _) = fixture.session("photos")
        fixture.lock()
        val before = fixture.queued().size
        drive.saveData(fixture.file("/drive-held"))
        photos.saveData(fixture.file("/photos-held"))
        assertEquals(before, fixture.queued().size, "the fixture's saves were not held")

        fixture.syncManager.initialize(Fixture.PHRASE)
        fixture.control.scheduler.tickOnce()

        assertEquals(setOf("/drive-held", "/photos-held"), fixture.queuedOf("/drive-held", "/photos-held").toSet())
        assertEquals(0, fixture.observer.heldSealCount, "a consumed edge left a barrier behind")
    }

    /** A write no app made has no part of its own: the engine's holds it, and the unlock edge seals it. */
    @Test
    fun aSaveThroughTheProxyCaller_isHeldAndSealedByTheEnginesPart() = runTest {
        val fixture = Fixture(this)
        val (_, driveComponents) = fixture.session("drive")
        fixture.lock()
        fixture.proxy.clientRegistry.proxy.caller.saveData(fixture.file("/proxy-held"))

        fixture.syncManager.initialize(Fixture.PHRASE)
        assertEquals(0, fixture.partOf(driveComponents).replayHeldSaves(), "a session's part holds the proxy's write")
        assertEquals(1, fixture.observer.enginePart.replayHeldSaves(), "the engine's part does not hold the proxy's write")
        fixture.observer.enginePart.awaitEmitIdle()
        assertEquals(listOf("/proxy-held"), fixture.queuedOf("/proxy-held"))
    }

    /** SC-Q3: a save through a session whose scope has ended goes to the engine's part, which seals it. */
    @Test
    fun aSaveThroughASessionWhoseScopeEnded_isSealedByTheEnginesPart() = runTest {
        val fixture = Fixture(this)
        val (drive, driveComponents) = fixture.session("drive")
        val release = CompletableDeferred<Unit>()
        drive.sessionScope.launch(start = CoroutineStart.UNDISPATCHED) { withContext(NonCancellable) { release.await() } }
        drive.sessionScope.cancel()
        testScheduler.runCurrent()
        val part = fixture.partOf(driveComponents)
        assertTrue(fixture.observer.sessionParts().any { it === part }, "the fixture no longer keeps the ended part listed")
        fixture.lock()

        drive.saveData(fixture.file("/after-the-end"))
        fixture.syncManager.initialize(Fixture.PHRASE)

        assertEquals(0, part.replayHeldSaves(), "the ended session's part took a save it can never seal")
        assertEquals(1, fixture.observer.enginePart.replayHeldSaves(), "the engine's part did not take the ended session's save")
        fixture.observer.enginePart.awaitEmitIdle()
        assertEquals(listOf("/after-the-end"), fixture.queuedOf("/after-the-end"))
        release.complete(Unit)
    }

    /** The lease sweep closes an expired task's lane on the part of the session that registered it. */
    @Test
    fun anExpiredTasksLane_isClosedOnItsSessionsPart() = runTest {
        val fixture = Fixture(this)
        val (drive, driveComponents) = fixture.session("drive")
        val (photos, photosComponents) = fixture.session("photos")
        val drivePart = fixture.partOf(driveComponents)
        val photosPart = fixture.partOf(photosComponents)
        var now = 0L
        val tasks = TaskRegistry(nowMs = { now }, leaseMs = 1_000)
        tasks.register("task", "test-kind", drive.session)
        drivePart.openSyncLane("task")
        photosPart.openSyncLane("task")
        drive.saveData(fixture.file("/staged"), syncLaneId = "task")
        photos.saveData(fixture.file("/photos-staged"), syncLaneId = "task")
        drivePart.awaitEmitIdle()
        photosPart.awaitEmitIdle()
        val photosStaged = photosPart.laneMemoryOf("task")

        val before = fixture.queued().size
        now += 2_000
        val expired = tasks.sweepExpiredRows().single()
        assertSame(drive.session, expired.session, "the task's row does not name the session that registered it")
        assertEquals(EmitWaitResult.Sealed, fixture.observer.closeLaneOf(expired.session, expired.taskId))

        assertNull(drivePart.laneMemoryOf("task"), "the registering session's lane is still open")
        assertEquals(photosStaged, photosPart.laneMemoryOf("task"), "the sweep closed another session's lane of the same id")
        // A lane seals one batch block, which names no entity on the wire.
        assertEquals(before + 1, fixture.queued().size, "closing the lane did not seal its one batch")
    }

    /**
     * ⚠⚠ A session's saves are sealed in its save order across its end: the HLC ticks when a block is
     * sealed, so a save sealed before an older one of the same row would lose to it at every peer.
     * One save is still on the session's part when its scope is cancelled; an uncancellable child of
     * the session saves again. (Two rows, so the queue says which is which; the order is the claim.)
     */
    @Test
    fun aSaveAfterTheSessionsScopeEnded_isSealedAfterTheSavesItsPartStillHad() = runTest {
        val fixture = Fixture(this)
        val (drive, driveComponents) = fixture.session("drive")
        drive.saveData(fixture.file("/warm-up"))
        driveComponents.sessionEmitter.awaitEmitIdle()
        val release = CompletableDeferred<Unit>()
        drive.sessionScope.launch(start = CoroutineStart.UNDISPATCHED) { withContext(NonCancellable) { release.await() } }

        // Queued on the part, and its consumer is cancelled before it gets a turn.
        drive.saveData(fixture.file("/older"))
        drive.sessionScope.cancel()
        testScheduler.runCurrent()
        drive.saveData(fixture.file("/newer"))
        // Its part has handed what it had to the engine's, so the session's waits go there too.
        assertSame(fixture.observer.enginePart, fixture.observer.emitterFor(drive.session))
        assertEquals(EmitWaitResult.Sealed, fixture.observer.emitterFor(drive.session).awaitEmitIdleResult())
        release.complete(Unit)
        testScheduler.runCurrent()
        fixture.observer.enginePart.awaitEmitIdle()

        assertEquals(listOf("/older", "/newer"), fixture.queuedOf("/older", "/newer"), "a newer save was sealed before an older one")
    }

    /** A task registered again from another session (the app restarted) has its lane on that session's part: the row follows. */
    @Test
    fun aTaskRegisteredAgainFromAnotherSession_recordsTheNewSession() = runTest {
        val fixture = Fixture(this)
        val (before, _) = fixture.session("drive-before-a-restart")
        val (after, _) = fixture.session("drive-after-a-restart")
        val tasks = TaskRegistry(nowMs = { 0L }, leaseMs = 1_000)

        tasks.register("task", "test-kind", before.session)
        val row = tasks.register("task", "test-kind", after.session)

        assertSame(after.session, row.session, "the sweep would close the lane on the session that registered it first")
    }

    /** A lane the holder opened on every part is closed by the lease sweep on every part, not left open on the rest. */
    @Test
    fun aLaneOpenedThroughTheHolder_isClosedOnEveryPartByTheSweep() = runTest {
        val fixture = Fixture(this)
        val (drive, driveComponents) = fixture.session("drive")
        val drivePart = fixture.partOf(driveComponents)
        fixture.control.syncBlockEmitter.openSyncLane("task")
        assertNotNull(fixture.observer.enginePart.laneMemoryOf("task"), "the holder did not open the lane on the engine's part")
        assertNotNull(drivePart.laneMemoryOf("task"), "the holder did not open the lane on the session's part")

        assertEquals(EmitWaitResult.Sealed, fixture.observer.closeLaneOf(drive.session, "task"))
        fixture.observer.enginePart.awaitEmitIdle()

        assertNull(drivePart.laneMemoryOf("task"), "the session's lane is still open")
        assertNull(fixture.observer.enginePart.laneMemoryOf("task"), "an empty lane is left open on the engine's part for good")
    }

    /**
     * A lane a session's part spilled while the realm was locked is sealed by the unlock's journal
     * replay, and the part's own consumer replays it too, so the lane batches again: without that,
     * every later save of the task would go to the journal alone until its next checkpoint.
     */
    @Test
    fun aLaneSpilledUnderALock_batchesAgainAfterTheUnlock() = runTest {
        val fixture = Fixture(this)
        val (drive, driveComponents) = fixture.session("drive")
        val part = fixture.partOf(driveComponents)
        part.openSyncLane("task")
        drive.saveData(fixture.file("/staged-before-the-lock"), syncLaneId = "task")
        part.awaitEmitIdle()
        fixture.lock()
        part.checkpointSyncLane("task")
        assertEquals(0, part.laneMemoryOf("task"), "the fixture's lane did not spill under the lock")

        fixture.syncManager.initialize(Fixture.PHRASE)
        fixture.control.scheduler.tickOnce()
        testScheduler.runCurrent()
        part.awaitEmitIdle()
        drive.saveData(fixture.file("/staged-after-the-unlock"), syncLaneId = "task")
        part.awaitEmitIdle()

        assertTrue((part.laneMemoryOf("task") ?: 0) > 0, "the lane still spills every save to the journal after the unlock")
    }

    /** A part is unlisted and its leftovers adopted when its scope's Job completes: a scope with none is refused. */
    @OptIn(DelicateCoroutinesApi::class)
    @Test
    fun aPartIsRefused_aScopeWithNoJob() = runTest {
        val fixture = Fixture(this)
        assertFailsWith<IllegalArgumentException> { fixture.observer.attachSession(Session("no-job"), GlobalScope) }
    }

    /**
     * ⚠⚠ The same order when the save races the part's end itself: made while the part's Job
     * completes, between the part leaving the list and its leftovers being handed over, it must
     * still be sealed after what the part had.
     */
    @Test
    fun aSaveRacingThePartsEnd_isSealedAfterTheSavesItsPartStillHad() = runTest {
        val fixture = Fixture(this)
        val (drive, driveComponents) = fixture.session("drive")
        drive.saveData(fixture.file("/warm-up"))
        driveComponents.sessionEmitter.awaitEmitIdle()
        var raced = false
        fixture.observer.betweenPartEndSteps = { part ->
            if (part.session == drive.session && !raced) {
                raced = true
                drive.saveData(fixture.file("/newer"))
            }
        }

        // Queued on the part, and its consumer is cancelled before it gets a turn; the Job then completes.
        drive.saveData(fixture.file("/older"))
        drive.sessionScope.cancel()
        testScheduler.runCurrent()
        fixture.observer.enginePart.awaitEmitIdle()

        assertTrue(raced, "the fixture's save never raced the part's end")
        assertEquals(listOf("/older", "/newer"), fixture.queuedOf("/older", "/newer"), "a save racing the part's end was sealed before an older one")
    }
}
