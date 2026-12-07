package org.tenshu.sync.proxy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.test.runTest
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.storeWideCopiesOf
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.entity.DataId
import org.tenshu.core.file.File
import org.tenshu.core.security.syncCryptoManager
import org.tenshu.file.common.fileServiceCommonModule
import org.tenshu.sync.DeleteBlock
import org.tenshu.sync.SyncBlock
import org.tenshu.sync.SyncService
import org.tenshu.sync.common.EnvelopeAuth
import org.tenshu.sync.common.syncServiceCommonModule
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CompletableDeferred

/**
 * What the one sync engine of a process owes **every** client session, not only the session that
 * built it ([SyncEngineHolder]). Each case is a duty that was done for one session only.
 */
class LaterSessionRuntimeDutiesTest {

    /** [mintSystemSession]: the registry mints the proxy's own session, as every Control host's does. */
    private class Fixture(scope: TestScope, mintSystemSession: Boolean = false) {
        val proxy = TestProxy(
            schemaRegistry = createSyntheticTestRegistry(),
            coroutineScope = scope.backgroundScope,
            mintSystemSession = mintSystemSession,
        )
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

        fun session(clientId: String): Pair<ExecutionContext, SyncProxyComponents> =
            init(proxy.clientRegistry.getExecutionContext(clientId))

        /** The system session, initialised by hand: the fixture's registry runs no hook of its own. */
        fun system(): Pair<ExecutionContext, SyncProxyComponents> =
            init(assertNotNull(proxy.clientRegistry.systemContext(), "the fixture mints no system session"))

        private fun init(context: ExecutionContext): Pair<ExecutionContext, SyncProxyComponents> =
            context to context.initSyncService(
                syncManager,
                crypto,
                syncProcessorHolder = processorHolder,
                engineHolder = runtime,
                startBackgroundLoops = false,
                platformScheduler = NoOpPlatformScheduler,
            )

        private val pendingRef = ArrayDatabaseReference(
            arrayId = DataId.RelationDataId.create(
                context = proxy.tContext,
                type = SyncBlock.ID,
                relationId = SyncService.Collections.PENDING_BLOCKS,
            ),
            isEntity = false,
            elementSchemaId = SyncBlock.ID,
        )

        fun pendingBlocks(): Int = proxy.database.getArrayData(pendingRef)?.toList()?.size ?: 0
    }

    /**
     * A save made while the realm is locked is held by the saving session's observer and replayed
     * on the unlock edge. The edge is the one scheduler's, so it has to replay every session's.
     */
    @Test
    fun aSaveMadeWhileLockedThroughALaterSessionIsEmittedOnUnlock() = runTest {
        val fixture = Fixture(this)
        val (_, control) = fixture.session("control")
        val (app, appComponents) = fixture.session("drive")
        control.scheduler.tickOnce()
        control.syncObserver.awaitEmitIdle()

        fixture.syncManager.lock()
        control.scheduler.tickOnce()
        app.saveData(File.create(fixture.proxy.tContext, "/saved-while-locked"))
        val before = fixture.pendingBlocks()

        fixture.syncManager.initialize("mock phrase")
        control.scheduler.tickOnce()
        // The other session's replay runs on that session's scope, not inside the tick.
        testScheduler.runCurrent()
        control.syncObserver.awaitEmitIdle()
        appComponents.sessionEmitter.awaitEmitIdle()

        assertTrue(fixture.pendingBlocks() > before, "a later session's locked-window save was never emitted")
    }

    /**
     * ⚠⚠ The unlock edge runs under the scheduler's tick lock, and a session's replay waits for that
     * session's emit consumer. A session that ended while still listed has none, so a tick that
     * awaited its replay would never return, and no later tick would start.
     */
    @Test
    fun anEndedSessionCannotBlockTheTick() = runTest {
        val fixture = Fixture(this)
        val (_, control) = fixture.session("control")
        val (app, appComponents) = fixture.session("drive")
        control.scheduler.tickOnce()

        // The session is cancelled and its Job held open: still listed, nobody consuming.
        val release = CompletableDeferred<Unit>()
        app.sessionScope.launch(start = CoroutineStart.UNDISPATCHED) { withContext(NonCancellable) { release.await() } }
        app.sessionScope.cancel()
        testScheduler.runCurrent()
        assertTrue(
            control.syncObserver.sessionParts().any { it === appComponents.sessionEmitter },
            "the fixture no longer keeps the ended session's part listed",
        )

        fixture.syncManager.lock()
        control.scheduler.tickOnce()
        fixture.syncManager.initialize("mock phrase")
        val returned = withTimeoutOrNull(60_000) { control.scheduler.tickOnce() }
        assertNotNull(returned, "the tick after an unlock waited on a session that had ended")
        assertNotNull(withTimeoutOrNull(60_000) { control.scheduler.tickOnce() }, "a later tick never started")
        release.complete(Unit)
    }

    /**
     * A cancelled session stays in the list until its Job completes, which a child can delay for as
     * long as it runs uncancellably. Its consumer is gone at once, so it must stop being asked at once.
     */
    @Test
    fun aCancelledSessionIsNotAsked_evenBeforeItsJobCompletes() = runTest {
        val fixture = Fixture(this)
        val (_, control) = fixture.session("control")
        val (app, appComponents) = fixture.session("drive")
        val release = CompletableDeferred<Unit>()
        app.sessionScope.launch(start = CoroutineStart.UNDISPATCHED) { withContext(NonCancellable) { release.await() } }

        app.sessionScope.cancel()
        testScheduler.runCurrent()

        assertTrue(app.sessionScope.coroutineContext[Job]?.isCompleted == false, "the fixture must hold the session's Job open")
        val part = control.syncObserver.sessionParts().single { it === appComponents.sessionEmitter }
        assertTrue(!part.answering, "a session with no consumer left is still asked")
        release.complete(Unit)
    }

    /**
     * The runtime's own observer seals for as long as the runtime runs, in the shape every Control
     * host has: built on the system session, with the apps' sessions coming and going. Its emit
     * consumer is on the system session's scope, so no app's session ending stops it (§3.1a).
     */
    @Test
    fun theRuntimesObserverSealsAfterEveryAppSessionEnded() = runTest {
        val fixture = Fixture(this, mintSystemSession = true)
        val (system, runtime) = fixture.system()
        val (app, _) = fixture.session("drive")
        runtime.scheduler.tickOnce()
        // The first write of a service's types also raises the realm's schema epoch: seal past it.
        system.saveData(File.create(fixture.proxy.tContext, "/warm-up"))
        runtime.syncObserver.awaitEmitIdle()
        runtime.syncObserver.awaitEmitIdle()
        val before = fixture.pendingBlocks()

        fixture.proxy.clientRegistry.unregisterClient("drive")
        testScheduler.runCurrent()
        assertTrue(app.sessionScope.coroutineContext[Job]?.isActive == false, "the app's session did not end")
        system.saveData(File.create(fixture.proxy.tContext, "/saved-after-the-apps-session-ended"))
        assertNotNull(withTimeoutOrNull(60_000) { runtime.syncObserver.awaitEmitIdle() }, "the wait never returned")

        assertEquals(before + 1, fixture.pendingBlocks(), "the runtime's emit consumer ended with an app's session")
        assertTrue(runtime.syncObserver.enginePart.answering, "the engine's part does not answer while the runtime's scope lives")
    }

    /**
     * The share reconciler learns that a realm changed only from the saves and deletes it observes,
     * so every save must reach it once: one store-wide copy, on the proxy, on no session (a copy on
     * a session as well would see that session's saves twice).
     */
    @Test
    fun theShareReconcilerObservesALaterSession() = runTest {
        val fixture = Fixture(this)
        val (controlContext, control) = fixture.session("control")
        val (app, _) = fixture.session("drive")
        val reconciler = assertNotNull(control.realmRegistry.shareReconciler, "the fixture builds no reconciler")
        val store = fixture.proxy.clientRegistry.proxy

        assertEquals(
            listOf("proxy"),
            storeWideCopiesOf(store, listOf(controlContext, app, store.caller)) { it === reconciler },
            "a save through an app's session, or the proxy caller, must reach the reconciler once",
        )
    }
}
