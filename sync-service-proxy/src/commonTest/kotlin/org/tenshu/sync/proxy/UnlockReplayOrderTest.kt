package org.tenshu.sync.proxy

import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.tenshu.core.Data
import org.tenshu.core.TResult
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.parser.BinaryParser
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.proxy.InMemoryFileDatabase
import org.tenshu.core.core.dataFactory
import org.tenshu.core.core.schemaProvider
import org.tenshu.core.entity.DataId
import org.tenshu.core.file.File
import org.tenshu.core.security.syncCryptoManager
import org.tenshu.file.common.fileServiceCommonModule
import org.tenshu.sync.DataBlockPayload
import org.tenshu.sync.FileContentManifestPayload
import org.tenshu.sync.SyncBlock
import org.tenshu.sync.SyncService
import org.tenshu.sync.common.BlockPayloadEnvelope
import org.tenshu.sync.common.ContentBlobStore
import org.tenshu.sync.common.EnvelopeAuth
import org.tenshu.sync.common.syncServiceCommonModule

/**
 * The unlock edge with several client sessions on one sync engine ([SyncEngineHolder]): a row
 * saved while the realm had no keys is in the outbound queue before the content it names goes to
 * the content plane, whichever session saved it.
 *
 * A row's save is held by the saving session's observer; a content emit is held by the runtime's,
 * whichever app made it. "Content emitted" is observed as the first chunk `PUT` on the content
 * store, and "row enqueued" as a `DataBlockPayload` block in the pending queue at that moment.
 */
class UnlockReplayOrderTest {

    /** Records what the outbound queue held at each chunk `PUT`. */
    private class RecordingStore(
        private val inner: InMemoryContentBlobStore,
        private val queued: () -> List<Data>,
    ) : ContentBlobStore by inner {
        val queuedAtPut = mutableListOf<List<Data>>()
        var onPut: (Int) -> Unit = {}

        override suspend fun putChunk(ref: String, ciphertext: ByteArray): TResult<Data?> {
            queuedAtPut += queued()
            onPut(queuedAtPut.size)
            return inner.putChunk(ref, ciphertext)
        }
    }

    private class Fixture(private val scope: TestScope) {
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
        // Read while unlocked: the queue is inspected under a locked realm too.
        private val identityKey = syncManager.getDerivedKeys()!!.sharedIdentityKey
        private val runtime = SyncEngineHolder()
        private val processorHolder = SyncProcessorHolder()
        val files = InMemoryFileDatabase()

        private val pendingRef = ArrayDatabaseReference(
            arrayId = DataId.RelationDataId.create(
                context = proxy.tContext,
                type = SyncBlock.ID,
                relationId = SyncService.Collections.PENDING_BLOCKS,
            ),
            isEntity = false,
            elementSchemaId = SyncBlock.ID,
        )

        fun pending(): List<Data> = proxy.database.getArrayData(pendingRef)?.toList() ?: emptyList()

        val store = RecordingStore(InMemoryContentBlobStore(proxy.tContext), ::pending)

        fun session(clientId: String, dispatcher: CoroutineDispatcher? = null): Pair<ExecutionContext, SyncProxyComponents> {
            val context = proxy.clientRegistry.getExecutionContext(clientId)
            return context to context.initSyncService(
                syncManager,
                crypto,
                coroutineScope = dispatcher?.let { CoroutineScope(context.sessionScope.coroutineContext + it) },
                contentBlobStore = store,
                fileDatabase = files,
                syncProcessorHolder = processorHolder,
                engineHolder = runtime,
                startBackgroundLoops = false,
                platformScheduler = NoOpPlatformScheduler,
            )
        }

        private fun payloadOf(block: Data): Data {
            val plain = EnvelopeAuth.openSyncBlock(crypto, block as SyncBlock, identityKey)!!
            return BinaryParser(proxy.tContext.schemaProvider(), proxy.tContext.dataFactory())
                .parse<Data>(BlockPayloadEnvelope.open(plain)!!.payloadBytes)
        }

        /** How many of [blocks] carry a row, as opposed to a content manifest. */
        fun rows(blocks: List<Data>): Int = blocks.count { payloadOf(it) is DataBlockPayload }

        fun manifests(): Int = pending().count { payloadOf(it) is FileContentManifestPayload }

        fun fileId(path: String): DataId = DataId.StringDataId.create(proxy.tContext, File.ID, path)

        /**
         * A `File` row saved through [session] and its content emitted, as an upload does it: the
         * row on the saving session, the bytes through the runtime's emitter.
         */
        suspend fun upload(session: ExecutionContext, runtime: SyncProxyComponents, path: String): Boolean {
            files.writeRawByteArray(path, ByteArray(10) { it.toByte() })
            session.saveData(File.create(proxy.tContext, path))
            return runtime.fileContentEmitter.emitFileContent(fileId(path), CONTENT_PROPERTY, path)
        }

        /** Both sessions sealed past their first write (which also raises the realm's schema epoch), then locked. */
        suspend fun warmUpAndLock(control: Pair<ExecutionContext, SyncProxyComponents>, app: Pair<ExecutionContext, SyncProxyComponents>) {
            control.second.scheduler.tickOnce()
            control.first.saveData(File.create(proxy.tContext, "/warm-up-control"))
            app.first.saveData(File.create(proxy.tContext, "/warm-up-app"))
            control.second.syncObserver.awaitEmitIdle()
            app.second.syncObserver.awaitEmitIdle()
            syncManager.lock()
            control.second.scheduler.tickOnce()
        }

        fun unlock() = syncManager.initialize("mock phrase")
    }

    @Test
    fun aRowSavedOnAnAppSessionWhileLockedIsQueuedBeforeItsBytesGo() = runTest {
        val fixture = Fixture(this)
        val control = fixture.session("control")
        // ⚠ Its consumer runs a few turns late, so the row cannot be sealed first by accident.
        val drive = fixture.session("drive", Lagging(this))
        fixture.warmUpAndLock(control, drive)
        val rowsBefore = fixture.rows(fixture.pending())

        assertEquals(false, fixture.upload(drive.first, control.second, "/made-while-locked"), "the fixture's emit was not held")
        assertEquals(0, fixture.store.queuedAtPut.size, "bytes went out while the realm was locked")

        fixture.unlock()
        control.second.scheduler.tickOnce()

        val atFirstPut = assertNotNull(fixture.store.queuedAtPut.firstOrNull(), "the held content was never emitted")
        assertEquals(
            rowsBefore + 1,
            fixture.rows(atFirstPut),
            "the content went to the content plane before its row was in the outbound queue",
        )
        assertEquals(1, fixture.manifests(), "the held content was not published exactly once")
    }

    @Test
    fun aRowSavedOnTheRuntimeSessionWhileLockedIsQueuedBeforeItsBytesGo() = runTest {
        val fixture = Fixture(this)
        val control = fixture.session("control", Lagging(this))
        val drive = fixture.session("drive")
        fixture.warmUpAndLock(control, drive)
        val rowsBefore = fixture.rows(fixture.pending())

        fixture.upload(control.first, control.second, "/made-while-locked")
        fixture.unlock()
        control.second.scheduler.tickOnce()

        val atFirstPut = assertNotNull(fixture.store.queuedAtPut.firstOrNull(), "the held content was never emitted")
        assertEquals(rowsBefore + 1, fixture.rows(atFirstPut), "the content went out before its row was in the outbound queue")
        assertEquals(1, fixture.manifests())
    }

    /**
     * ⚠⚠ The unlock edge runs under the scheduler's tick lock and now waits for each session's
     * consumer to seal its held saves. A session that is cancelled while the tick waits has no
     * consumer left, and its Job can stay incomplete for as long as a child runs uncancellably.
     */
    @Test
    fun aSessionCancelledWhileTheTickWaitsForItCannotBlockTheTick() = runTest {
        val fixture = Fixture(this)
        val gate = Gated(this)
        val control = fixture.session("control")
        val drive = fixture.session("drive", gate)
        gate.open()
        fixture.warmUpAndLock(control, drive)
        fixture.upload(drive.first, control.second, "/made-while-locked")
        val release = CompletableDeferred<Unit>()
        drive.first.sessionScope.launch(start = CoroutineStart.UNDISPATCHED) { withContext(NonCancellable) { release.await() } }

        gate.close()
        fixture.unlock()
        val tick = launch { control.second.scheduler.tickOnce() }
        testScheduler.runCurrent()
        assertTrue(tick.isActive, "the fixture's tick is not waiting on the session")

        drive.first.sessionScope.cancel()
        testScheduler.runCurrent()

        assertTrue(drive.first.sessionScope.coroutineContext[Job]?.isCompleted == false, "the fixture must hold the session's Job open")
        assertTrue(tick.isCompleted, "the tick is still waiting on a session that was cancelled")
        assertNotNull(withTimeoutOrNull(60_000) { control.second.scheduler.tickOnce() }, "a later tick never started")
        // The bytes are the runtime's to send and still go; the row is the ended session's and does not.
        assertEquals(1, fixture.manifests(), "the held content was dropped with the session that saved its row")
        release.complete(Unit)
    }

    /**
     * ⚠⚠ A session that is alive and whose emit consumer never gets a turn. The unlock edge waits for
     * it under the scheduler's tick lock, so the wait has a bound: the tick ends, no held content
     * goes out ahead of its row, and the edge is taken again on a later tick. The held save is
     * sealed once, by the consumer it was handed to, however many ticks asked.
     */
    @Test
    fun aSessionThatNeverAnswersHoldsTheUnlockTickOnlyForTheBound() = runTest {
        val fixture = Fixture(this)
        val gate = Gated(this)
        val control = fixture.session("control")
        val drive = fixture.session("drive", gate)
        gate.open()
        fixture.warmUpAndLock(control, drive)
        val rowsBefore = fixture.rows(fixture.pending())
        fixture.upload(drive.first, control.second, "/made-while-locked")

        gate.close()
        fixture.unlock()
        val started = testScheduler.currentTime
        assertNotNull(
            withTimeoutOrNull(UNANSWERED_TICK_MS) { control.second.scheduler.tickOnce() },
            "the unlock tick is held by a session that is alive and not answering",
        )
        assertTrue(testScheduler.currentTime - started < UNANSWERED_TICK_MS, "the tick outlasted its bound")
        assertEquals(0, fixture.store.queuedAtPut.size, "held content went out before every held row was sealed")

        // Still not answering: the edge is taken again, and ends again.
        assertNotNull(withTimeoutOrNull(UNANSWERED_TICK_MS) { control.second.scheduler.tickOnce() }, "a later tick never ended")
        assertEquals(0, fixture.store.queuedAtPut.size, "held content went out before every held row was sealed")

        gate.open()
        control.second.scheduler.tickOnce()

        val atFirstPut = assertNotNull(fixture.store.queuedAtPut.firstOrNull(), "the held content was dropped by the edge that timed out")
        assertEquals(rowsBefore + 1, fixture.rows(atFirstPut), "the content went out before its row was in the outbound queue")
        assertEquals(1, fixture.manifests(), "the held content was not published exactly once")
        control.second.scheduler.tickOnce()
        assertEquals(rowsBefore + 1, fixture.rows(fixture.pending()), "the held save was sealed more than once")
        assertEquals(1, fixture.manifests(), "the held content was published again by a later tick")
    }

    /**
     * ⚠⚠ A session that keeps saving while its consumer answers later than the edge's bound (a bulk
     * import, a photo backup). The barrier that says "the saves held at the unlock are sealed" is
     * placed once, right behind them, and every later tick waits on that one: a tick that queued its
     * own would put it behind everything saved since, and never see it reached while the load lasts.
     */
    @Test
    fun aSessionThatKeepsSavingCannotStarveTheUnlockEdge() = runTest {
        val fixture = Fixture(this)
        val control = fixture.session("control")
        val drive = fixture.session("drive", Slow(this))
        assertEdgeIsConsumedUnderLoad(fixture, control, saving = drive)
    }

    /** The same for the runtime's own observer, which the edge waits for first. */
    @Test
    fun theRuntimeSessionKeepingSavingCannotStarveTheUnlockEdge() = runTest {
        val fixture = Fixture(this)
        val control = fixture.session("control", Slow(this))
        val drive = fixture.session("drive")
        assertEdgeIsConsumedUnderLoad(fixture, control, saving = control)
    }

    private suspend fun TestScope.assertEdgeIsConsumedUnderLoad(
        fixture: Fixture,
        control: Pair<ExecutionContext, SyncProxyComponents>,
        saving: Pair<ExecutionContext, SyncProxyComponents>,
    ) {
        val other = if (saving === control) fixture.session("other") else control
        fixture.warmUpAndLock(control, if (saving === control) other else saving)
        delay(SETTLE_MS)
        val rowsBefore = fixture.rows(fixture.pending())
        fixture.upload(saving.first, control.second, "/made-while-locked")

        fixture.unlock()
        var ticksBeforeTheBytesWent = 0
        repeat(LOADED_TICKS) { nth ->
            // One more save lands ahead of every tick, and the consumer needs longer than the bound to get to it.
            saving.first.saveData(File.create(fixture.proxy.tContext, "/busy-$nth"))
            val started = testScheduler.currentTime
            control.second.scheduler.tickOnce()
            assertTrue(testScheduler.currentTime - started < UNANSWERED_TICK_MS, "tick $nth outlasted its bound")
            if (fixture.store.queuedAtPut.isEmpty()) ticksBeforeTheBytesWent++
            delay(TICK_GAP_MS)
        }

        val atFirstPut = assertNotNull(
            fixture.store.queuedAtPut.firstOrNull(),
            "the unlock edge was never consumed in $LOADED_TICKS ticks of a session that keeps saving",
        )
        assertTrue(ticksBeforeTheBytesWent <= 2, "the edge took $ticksBeforeTheBytesWent ticks: each one waited behind newer saves")
        assertTrue(fixture.rows(atFirstPut) > rowsBefore, "the content went out before its row was in the outbound queue")
        assertEquals(1, fixture.manifests(), "the held content was not published exactly once")
        assertEquals(0, control.second.realmRegistry.sessionObservers.heldSealCount, "a consumed edge left a barrier behind")
    }

    /**
     * A second lock, with a save held under it, while the first edge's barrier is still pending. The
     * barrier of the first edge says nothing about that save: the next edge places its own behind it.
     */
    @Test
    fun aSaveHeldUnderASecondLockIsSealedBeforeTheEdgeIsConsumed() = runTest {
        val fixture = Fixture(this)
        val gate = Gated(this)
        val control = fixture.session("control")
        val drive = fixture.session("drive", gate)
        gate.open()
        fixture.warmUpAndLock(control, drive)
        val rowsBefore = fixture.rows(fixture.pending())
        drive.first.saveData(File.create(fixture.proxy.tContext, "/held-under-the-first-lock"))

        gate.close()
        fixture.unlock()
        control.second.scheduler.tickOnce()
        assertEquals(2, control.second.realmRegistry.sessionObservers.heldSealCount, "the unconsumed edge keeps one barrier per observer")

        // Locked and unlocked again between two ticks, so no tick saw the realm locked.
        fixture.syncManager.lock()
        fixture.upload(drive.first, control.second, "/held-under-the-second-lock")
        fixture.unlock()
        // The first edge's barrier is reached; the save held under the second lock is behind a closed gate.
        gate.openFor(1)
        testScheduler.runCurrent()
        control.second.scheduler.tickOnce()
        assertEquals(0, fixture.store.queuedAtPut.size, "the first edge's barrier answered for a save held after it")

        gate.open()
        control.second.scheduler.tickOnce()
        val atFirstPut = assertNotNull(fixture.store.queuedAtPut.firstOrNull(), "the held content was never emitted")
        assertEquals(rowsBefore + 2, fixture.rows(atFirstPut), "the content went out before its row was in the outbound queue")
        assertEquals(0, control.second.realmRegistry.sessionObservers.heldSealCount)
    }

    /** A tick that sees the realm locked drops the pending barriers: the next edge starts with none. */
    @Test
    fun aLockedTickDiscardsThePendingBarriers() = runTest {
        val fixture = Fixture(this)
        val gate = Gated(this)
        val control = fixture.session("control")
        val drive = fixture.session("drive", gate)
        gate.open()
        fixture.warmUpAndLock(control, drive)
        fixture.upload(drive.first, control.second, "/made-while-locked")

        gate.close()
        fixture.unlock()
        control.second.scheduler.tickOnce()
        assertEquals(2, control.second.realmRegistry.sessionObservers.heldSealCount, "the unconsumed edge keeps one barrier per observer")

        fixture.syncManager.lock()
        control.second.scheduler.tickOnce()
        assertEquals(0, control.second.realmRegistry.sessionObservers.heldSealCount, "a barrier outlived the lock that ended its edge")

        gate.open()
        fixture.unlock()
        control.second.scheduler.tickOnce()
        assertEquals(1, fixture.manifests(), "the held content was not published exactly once after the second unlock")
        assertEquals(0, control.second.realmRegistry.sessionObservers.heldSealCount)
    }

    /** A session that ends between two ticks takes its pending barrier with it. */
    @Test
    fun aSessionThatEndsBetweenTicksTakesItsPendingBarrierWithIt() = runTest {
        val fixture = Fixture(this)
        val gate = Gated(this)
        val control = fixture.session("control")
        val drive = fixture.session("drive", gate)
        gate.open()
        fixture.warmUpAndLock(control, drive)
        fixture.upload(drive.first, control.second, "/made-while-locked")

        gate.close()
        fixture.unlock()
        control.second.scheduler.tickOnce()
        assertEquals(0, fixture.store.queuedAtPut.size, "the fixture's first tick consumed the edge")

        drive.first.sessionScope.cancel()
        gate.open()
        testScheduler.runCurrent()
        assertEquals(1, control.second.realmRegistry.sessionObservers.heldSealCount, "only the runtime's own barrier is left once the session ended")

        control.second.scheduler.tickOnce()
        assertEquals(1, fixture.manifests(), "the edge stayed unconsumed for a session that is gone")
        assertEquals(0, control.second.realmRegistry.sessionObservers.heldSealCount)
    }

    /**
     * A second lock while the saves are being sealed. The content stays held and is published once,
     * on the next unlock.
     *
     * ⚠ The row is NOT: a save already handed to its consumer finds no realm and is logged as not
     * queued, so it reaches peers at its next save. That is the consumer's behaviour for any save
     * racing a lock, pinned here so that a change to it is a decision.
     */
    @Test
    fun aSecondLockWhileTheSavesAreSealedKeepsTheContentHeld() = runTest {
        val fixture = Fixture(this)
        val gate = Gated(this)
        val control = fixture.session("control")
        val drive = fixture.session("drive", gate)
        gate.open()
        fixture.warmUpAndLock(control, drive)
        val rowsBefore = fixture.rows(fixture.pending())
        fixture.upload(drive.first, control.second, "/made-while-locked")

        gate.close()
        fixture.unlock()
        val tick = launch { control.second.scheduler.tickOnce() }
        testScheduler.runCurrent()
        assertTrue(tick.isActive, "the fixture's tick is not waiting on the session")
        fixture.syncManager.lock()
        gate.open()
        testScheduler.runCurrent()

        assertTrue(tick.isCompleted, "the tick never returned")
        assertEquals(0, fixture.store.queuedAtPut.size, "bytes went out under a locked realm")

        control.second.scheduler.tickOnce()
        fixture.unlock()
        control.second.scheduler.tickOnce()
        control.second.scheduler.tickOnce()

        assertEquals(1, fixture.manifests(), "the held content was not published exactly once after the second unlock")
        assertEquals(rowsBefore, fixture.rows(fixture.pending()), "a save that raced the lock is now queued: update this test's note")
    }

    /**
     * A second lock while the content is going out: what is still held stays held, the replay
     * returns, and the next unlock publishes it once.
     */
    @Test
    fun aSecondLockWhileTheContentIsReplayedLeavesTheRestHeld() = runTest {
        val fixture = Fixture(this)
        val control = fixture.session("control")
        val drive = fixture.session("drive")
        fixture.warmUpAndLock(control, drive)
        fixture.upload(drive.first, control.second, "/first")
        fixture.upload(drive.first, control.second, "/second")

        fixture.store.onPut = { nth -> if (nth == 1) fixture.syncManager.lock() }
        fixture.unlock()
        assertNotNull(withTimeoutOrNull(60_000) { control.second.scheduler.tickOnce() }, "the replay never returned")
        assertEquals(1, fixture.store.queuedAtPut.size, "content went out under a locked realm")

        fixture.store.onPut = {}
        control.second.scheduler.tickOnce()
        fixture.unlock()
        control.second.scheduler.tickOnce()
        control.second.scheduler.tickOnce()

        assertEquals(2, fixture.manifests(), "each held content is published exactly once after the second unlock")
    }

    /** A replay asked for under a locked realm leaves the saves held, for the edge that has keys. */
    @Test
    fun aReplayUnderALockedRealmKeepsTheSavesHeld() = runTest {
        val fixture = Fixture(this)
        val control = fixture.session("control")
        val drive = fixture.session("drive")
        fixture.warmUpAndLock(control, drive)
        val rowsBefore = fixture.rows(fixture.pending())
        drive.first.saveData(File.create(fixture.proxy.tContext, "/made-while-locked"))

        drive.second.syncObserver.reemitPendingLockedWork()
        fixture.unlock()
        drive.second.syncObserver.reemitPendingLockedWork()

        assertEquals(rowsBefore + 1, fixture.rows(fixture.pending()), "a save replayed under a locked realm was dropped")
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

    /**
     * Hands each resumption on [LAG_MS] of virtual time late: a consumer that is alive, answers, and
     * takes longer than the unlock edge's bound to get to what was just queued.
     */
    private class Slow(private val scope: TestScope) : CoroutineDispatcher() {
        private val dispatcher = checkNotNull(scope.coroutineContext[ContinuationInterceptor] as? CoroutineDispatcher)

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            scope.backgroundScope.launch(dispatcher) {
                delay(LAG_MS)
                block.run()
            }
        }

        private companion object {
            const val LAG_MS = SessionSyncObservers.SEAL_HELD_SAVES_BOUND_MS * 3 / 2
        }
    }

    /** Holds every resumption while closed: a session whose consumer is alive and not getting a turn. */
    private class Gated(scope: TestScope) : CoroutineDispatcher() {
        private val dispatcher = checkNotNull(scope.coroutineContext[ContinuationInterceptor] as? CoroutineDispatcher)
        private val held = ArrayDeque<Pair<CoroutineContext, Runnable>>()
        private var closed = true

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (closed) held += context to block else dispatcher.dispatch(context, block)
        }

        fun close() {
            closed = true
        }

        /** Lets [turns] held resumptions through and stays closed. */
        fun openFor(turns: Int) = repeat(turns) {
            val (context, block) = held.removeFirstOrNull() ?: return@repeat
            dispatcher.dispatch(context, block)
        }

        fun open() {
            closed = false
            while (true) {
                val (context, block) = held.removeFirstOrNull() ?: break
                dispatcher.dispatch(context, block)
            }
        }
    }

    private companion object {
        const val CONTENT_PROPERTY = "tenshu/file/file/data"

        /** Well past any bound the unlock edge may put on its wait. */
        const val UNANSWERED_TICK_MS = 60_000L

        /** Ticks of the loaded session; the edge is consumed long before the last. */
        const val LOADED_TICKS = 6

        /** Between two ticks: long enough for a [Slow] consumer to reach what the last tick queued. */
        const val TICK_GAP_MS = 1_000L

        /** For a [Slow] consumer to finish the warm-up before the test starts counting. */
        const val SETTLE_MS = 10_000L
    }
}
