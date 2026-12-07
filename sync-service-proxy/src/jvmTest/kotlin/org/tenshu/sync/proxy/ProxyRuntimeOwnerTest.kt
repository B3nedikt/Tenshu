package org.tenshu.sync.proxy

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.tenshu.core.Data
import org.tenshu.core.Operation
import org.tenshu.core.collection.list.TList
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.entitlement.StorageTiers
import org.tenshu.core.common.module.operation
import org.tenshu.core.common.module.tModule
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.proxy.ClientRegistry
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.ProxyContext
import org.tenshu.core.common.proxy.db.StoreHandleFenced
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.entity.DataId
import org.tenshu.core.schema.operation
import org.tenshu.core.security.SyncCryptoManager
import org.tenshu.core.security.syncCryptoManager
import org.tenshu.core.trait.HeadlessSafe
import org.tenshu.core.trait.TerminalOperation
import org.tenshu.identity.EntitlementSignature
import org.tenshu.identity.OwnedRealmMaster
import org.tenshu.identity.common.identityServiceCommonModule
import org.tenshu.sync.SyncBlock
import org.tenshu.sync.SyncService
import org.tenshu.sync.common.RealmContext
import org.tenshu.sync.common.syncServiceCommonModule
import java.util.Collections
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * A host has **one sync engine, built on the proxy's caller inside the proxy's initialisation, for
 * as long as the proxy graph lives**, and every session attaches its own part of it in the session
 * hook (`core-session-proxy-context.md` SC-D4, SC-D6, "As built (SC3b)").
 *
 * The fixture is the shape of Control's hosts: the process work, `initSyncService` among it, runs
 * in `proxyInitialization` on [ProxyContext.caller]; the session hook is [attachToSyncEngine].
 */
class ProxyRuntimeOwnerTest {

    private val scheduledOp = operation(id = "test/op/scheduled", traits = listOf(TerminalOperation.Schema, HeadlessSafe.Schema))

    /** Saves nothing and returns: what matters is which context ran it, and that it finished. */
    private class RecordingOp : AsyncOperationImplementation {
        val ranOn = Collections.synchronizedList(mutableListOf<String?>())

        override suspend fun <T : Data?> execute(
            sessionContext: SessionContext,
            operationContext: OperationContext?,
            implementationFactory: OperationImplementationFactory,
            caller: Any?,
            params: Map<String, Data>?,
        ): T {
            ranOn += sessionContext.clientId
            @Suppress("UNCHECKED_CAST")
            return null as T
        }
    }

    private class Issuer : RealmEntitlementIssuer {
        override suspend fun issue(realmId: String, master: SyncCryptoManager.KeyPair, requestedBytes: Long) =
            EntitlementSignature.SignedEntitlement(
                realmId, "p", StorageTiers.sharedRealmAllowance(requestedBytes), 0L, 10_000_000L, ByteArray(64),
            )

        override fun sessionMarker(): String? = "session"
    }

    private inner class Fixture(
        scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
        private val startLoops: Boolean = false,
        private val pollingIntervalMs: Long = 30_000,
        /** Where the scheduler reads "is an app watching" from. `false`: the builder's own registry. */
        private val passClientStreams: Boolean = true,
        /** A pause in the proxy's initialisation, ahead of its `initSyncService`. */
        private val processPauseMs: Long = 0,
        /** Thrown by the proxy's initialisation before it builds anything: the store's verdict. */
        private val refuse: (() -> Throwable?)? = null,
    ) {
        val holder = SyncEngineHolder()
        val built = Collections.synchronizedList(mutableListOf<Pair<String?, SyncProxyComponents>>())
        val attached = Collections.synchronizedList(mutableListOf<Pair<String?, Boolean>>())
        val op = RecordingOp()
        val dispatcher = ScheduledOpDispatcherHolder()
        val schedulerHolder = SyncSchedulerHolder()
        val entitlements = SharedRealmEntitlements(Issuer(), nowMs = { 1_000L })
        val ticks = AtomicInteger(0)
        val processRuns = AtomicInteger(0)

        /** A scope under the proxy's, so a test can kill the engine without ending the graph. */
        var engineScope: CoroutineScope? = null

        /** Runs of the stand-ins for the host's tick duties (invite pickup, mail, renewal; the sweeper). */
        val cycleDutyRuns = AtomicInteger(0)
        val maintenanceDutyRuns = AtomicInteger(0)

        val proxy: TestProxy = TestProxy(
            schemaRegistry = createSyntheticTestRegistry().apply {
                registerConfig(syncServiceCommonModule)
                registerConfig(identityServiceCommonModule)
                registerConfig(tModule { operation(interfaceClass = Operation::class, protocolSchema = scheduledOp) })
            },
            coroutineScope = scope,
            proxyInitialization = { caller.processWork() },
            sessionInitialization = { attached += clientId to attachToSyncEngine() },
            implementationFactoryOverride = { id, _ -> op.takeIf { id == scheduledOp.id.get() } },
        )
        private val crypto by lazy { proxy.tContext.syncCryptoManager() }
        val syncManager by lazy {
            SyncManagerImpl(
                cryptoManager = crypto,
                storageDelegate = InMemorySecureStorageDelegate(),
                context = proxy.tContext,
            ).also { it.initialize("mock phrase") }
        }

        /** The host's process work, in its order: holders, then the engine, then its tick duties. */
        private fun SessionContext.processWork() {
            processRuns.incrementAndGet()
            // wall-clock: the pause is the race window being held open; no assertion depends on its length.
            if (processPauseMs > 0) Thread.sleep(processPauseMs)
            refuse?.invoke()?.let { throw it }
            entitlements.bind(this)
            dispatcher.install(this)
            val components = build()
            built += clientId to components
            schedulerHolder.scheduler = components.scheduler
            components.scheduler.addSyncCycleHook { cycleDutyRuns.incrementAndGet() }
            components.scheduler.addMaintenanceHook { maintenanceDutyRuns.incrementAndGet() }
        }

        fun SessionContext.build(): SyncProxyComponents {
            val runtimeScope = CoroutineScope(proxy.scope.coroutineContext + Job(proxy.scope.coroutineContext[Job]))
            engineScope = runtimeScope
            return initSyncService(
                syncManager,
                crypto,
                engineHolder = holder,
                pollingIntervalMs = pollingIntervalMs,
                startBackgroundLoops = startLoops,
                platformScheduler = NoOpPlatformScheduler,
                coroutineScope = runtimeScope,
                activeStreamCount = this@Fixture.proxy.clientRegistry.clientStreamCount.takeIf { passClientStreams },
            )
        }

        val runtime: SyncEngine get() = assertNotNull(holder.engine, "no runtime was built")
        val observer: SyncObserver get() = runtime.components.syncObserver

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

        fun close() {
            built.forEach { (_, components) ->
                components.scheduler.stop()
                components.scheduleDrainLoop.stop()
            }
            runBlocking { proxy.shutdown() }
        }
    }

    /** The election, with the sessions arriving at once: one engine, on the caller, a part each. */
    @Test
    fun sessionsArrivingAtOnce_attachToTheOneEngineTheProxysCallerBuilt() {
        repeat(ROUNDS) { round ->
            // The pause holds the proxy's initialisation open while the other threads arrive.
            val fixture = Fixture(processPauseMs = 5)
            val barrier = CyclicBarrier(SESSIONS)
            val pool = Executors.newFixedThreadPool(SESSIONS)
            try {
                val sessions = (0 until SESSIONS).map { index ->
                    pool.submit<SessionContext> {
                        barrier.await()
                        fixture.proxy.clientRegistry.getSessionContext("app-$index")
                    }
                }.map { it.get(30, TimeUnit.SECONDS) }

                assertEquals(
                    ClientRegistry.SYSTEM_CLIENT_ID,
                    fixture.runtime.builderClientId,
                    "round $round: the runtime was built on an app's session",
                )
                assertEquals(1, fixture.built.size, "round $round: one engine")
                assertEquals(SESSIONS, fixture.attached.count { it.second }, "round $round: a session did not attach")
                for (session in sessions) {
                    assertNotNull(fixture.observer.partOf(session.session), "round $round: ${session.clientId} has no part")
                }
                assertEquals(SESSIONS, fixture.observer.sessionParts().size, "round $round: a part per session")
            } finally {
                pool.shutdownNow()
                fixture.close()
            }
        }
    }

    /**
     * Apps come and go, and the runtime they find is always the first one. With no second build,
     * the strand pass is installed once: only a build installs it.
     */
    @Test
    fun clientsConnectingAndUnbinding_neverGetASecondRuntime() {
        val fixture = Fixture()
        try {
            val registry = fixture.proxy.clientRegistry
            registry.getSessionContext("drive", sessionIdentity = 1)
            val first = fixture.runtime
            assertEquals(ClientRegistry.SYSTEM_CLIENT_ID, first.builderClientId)

            // An unbind, a rebind under a new identity (desktop: the app reconnected), a second app.
            registry.unregisterClient("drive")
            assertTrue(first.isAlive(), "the runtime ended with the first app")
            registry.getSessionContext("drive", sessionIdentity = 2)
            registry.getSessionContext("drive", sessionIdentity = 3)
            registry.getSessionContext("photos")
            registry.unregisterClient("photos")
            registry.unregisterClient("drive")
            val photos = registry.getSessionContext("photos")

            assertSame(first, fixture.holder.engine, "a later session replaced the runtime")
            assertTrue(first.isAlive())
            assertEquals(1, fixture.built.size, "a second engine was built")
            assertEquals(1, fixture.processRuns.get(), "the proxy's initialisation ran again")
            assertEquals(
                listOf<String?>("drive", "drive", "drive", "photos", "photos"),
                fixture.attached.map { it.first },
                "every session attached once",
            )
            assertNotNull(fixture.observer.partOf(photos.session), "the last session has no part")
        } finally {
            fixture.close()
        }
    }

    /**
     * The one replacement kept (SC-D6): a dead runtime the proxy's caller built is replaced by the
     * caller of the next attempt, here built again on the same caller to stand for it. On iOS Control
     * the whole path runs in `ControlProxyInitialisationTest`.
     */
    @Test
    fun aDeadRuntimeTheProxysCallerBuilt_isReplacedOnTheCaller() {
        val fixture = Fixture()
        try {
            fixture.proxy.clientRegistry.getSessionContext("drive")
            val caller = fixture.proxy.clientRegistry.proxy.caller
            val first = fixture.runtime
            fixture.engineScope!!.cancel()
            assertFalse(first.isAlive())

            with(fixture) { caller.build() }

            assertTrue(fixture.runtime !== first, "the caller was refused the replacement of its own dead runtime")
            assertEquals(ClientRegistry.SYSTEM_CLIENT_ID, fixture.runtime.builderClientId)
        } finally {
            fixture.close()
        }
    }

    /**
     * A dead runtime an app's session built is never replaced (SC-D6): the sessions that outlived
     * it may hold its registries. No host builds on a session any more, so it is refused loudly.
     */
    @Test
    fun aDeadRuntimeAnAppsSessionBuilt_isNotReplaced() {
        val fixture = Fixture(refuse = null)
        try {
            val drive = fixture.proxy.clientRegistry.getSessionContext("drive")
            val photos = fixture.proxy.clientRegistry.getSessionContext("photos")
            // Stand an app-built engine in for the caller's: what a session hook that still built did.
            fixture.engineScope!!.cancel()
            with(fixture) { drive.build() }
            val appBuilt = fixture.runtime
            assertEquals("drive", appBuilt.builderClientId)
            fixture.engineScope!!.cancel()

            val refused = assertFailsWith<IllegalStateException> { with(fixture) { photos.build() } }
            assertTrue("replaced only when the proxy caller built it" in refused.message.orEmpty(), refused.message)
            assertSame(appBuilt, fixture.holder.engine, "a dead runtime an app built was replaced")
        } finally {
            fixture.close()
        }
    }

    /**
     * A fenced store: the proxy's initialisation is thrown away and never runs again, sessions are
     * served for reads, and no engine is built for them to attach to (`core-session-proxy-context.md`
     * "As built (SC3b)": the store refuses every write for good, so there is nothing to seal).
     */
    @Test
    fun aFencedProxyInitialisation_servesSessions_andBuildsNothing() {
        val fixture = Fixture(refuse = { StoreHandleFenced("fenced") })
        try {
            val drive = fixture.proxy.clientRegistry.getSessionContext("drive")
            fixture.proxy.clientRegistry.getSessionContext("photos")

            assertTrue(drive.sessionScope.isActive(), "the fenced graph served no session")
            assertEquals(null, fixture.holder.engine, "a fenced attempt published an engine")
            assertTrue(fixture.built.isEmpty(), "a fenced attempt built an engine")
            assertEquals(listOf<Pair<String?, Boolean>>("drive" to false, "photos" to false), fixture.attached.toList())
            assertEquals(1, fixture.processRuns.get(), "the proxy's initialisation ran again after the fence")
        } finally {
            fixture.close()
        }
    }

    /**
     * The holders an OS-woken worker and the renewal read are bound on the proxy's caller, so they
     * still work when no app is connected.
     */
    @Test
    fun withEveryClientUnregistered_aScheduledOpCompletes_andARenewalsSaveIsQueued() = runBlocking {
        val fixture = Fixture()
        try {
            val registry = fixture.proxy.clientRegistry
            registry.getSessionContext("drive")
            registry.getSessionContext("photos")
            val caller = registry.proxy.caller
            val components = fixture.built.single().second
            // The first tick is the unlock edge, after which a save is sealed as it is made.
            components.scheduler.tickOnce()
            components.syncObserver.awaitEmitIdle()

            registry.unregisterClient("drive")
            registry.unregisterClient("photos")

            withTimeout(30_000) { fixture.dispatcher.dispatch!!(scheduledOp.id.get()) }
            assertEquals(listOf<String?>(ClientRegistry.SYSTEM_CLIENT_ID), fixture.op.ranOn.toList())

            val realm = "realm-1"
            caller.saveData(OwnedRealmMaster.create(fixture.proxy.tContext, realm, ByteArray(32) { 1 }, ByteArray(32) { 2 }))
            components.syncObserver.awaitEmitIdle()
            val before = fixture.pendingBlocks()
            fixture.entitlements.renewDue(
                listOf(
                    RealmContext(
                        ownerId = realm,
                        deviceId = "d",
                        derivedKeys = SyncCryptoManager.DerivedKeys(ByteArray(32) { 1 }, ByteArray(32) { 2 }),
                        deviceSigningKeyPair = SyncCryptoManager.KeyPair(ByteArray(32) { 3 }, ByteArray(32) { 3 }),
                        masterKeyPair = null,
                    ),
                ),
            )
            components.syncObserver.awaitEmitIdle()
            assertTrue(fixture.pendingBlocks() > before, "the renewed entitlement record was saved and no block was queued for it")
        } finally {
            fixture.close()
        }
    }

    /**
     * Android's order of events when the last app goes (`ProxyService.onUnbind`, then `onDestroy`
     * while the process lives on). The scheduler `SyncPushWorker` reads is the live one and a by-hand
     * drain runs a tick on it, the op `TenshuOperationWorker` dispatches completes instead of
     * deferring, and the teardown keeps Control's in-process session (§13.3 of the sync track) and
     * the engine. An app that binds afterwards attaches to that engine.
     */
    @Test
    fun afterEveryAppUnbindsAndTheServiceIsDestroyed_theEngineRuns_andTheHoldersReachIt(): Unit = runBlocking {
        val fixture = Fixture()
        try {
            val registry = fixture.proxy.clientRegistry
            val control = registry.getSessionContext(CONTROL)
            registry.getSessionContext("drive", sessionIdentity = 1)
            registry.getSessionContext("photos", sessionIdentity = 1)
            val first = fixture.runtime
            val ticks = AtomicInteger(0)
            first.components.scheduler.addMaintenanceHook { ticks.incrementAndGet() }

            // onUnbind: exactly the Binder clients. onDestroy: the service's teardown.
            registry.unregisterClient("drive")
            registry.unregisterClient("photos")
            registry.quiesceSessionsAndJoin(processClientId = CONTROL)

            assertSame(first, fixture.holder.engine, "the service's teardown replaced the runtime")
            assertTrue(first.isAlive(), "the service's teardown ended the runtime")
            assertTrue(control.sessionScope.isActive(), "the service's teardown ended Control's in-process session")
            val scheduler = assertNotNull(fixture.schedulerHolder.scheduler, "no scheduler for the push worker")
            assertSame(first.components.scheduler, scheduler, "the push worker would drain another scheduler than the runtime's")
            withTimeout(30_000) { scheduler.drainNowStalled() }
            assertEquals(1, ticks.get(), "the by-hand drain ran no tick")

            withTimeout(30_000) { fixture.dispatcher.dispatch!!(scheduledOp.id.get()) }
            assertEquals(listOf<String?>(ClientRegistry.SYSTEM_CLIENT_ID), fixture.op.ranOn.toList())

            // A later bind attaches to the runtime and builds nothing.
            val drive = registry.getSessionContext("drive", sessionIdentity = 2)
            assertSame(first, fixture.holder.engine)
            assertEquals(1, fixture.built.size, "a bind after onDestroy built an engine")
            assertNotNull(first.components.syncObserver.partOf(drive.session), "the later bind has no part")
        } finally {
            fixture.close()
        }
    }

    /**
     * The exit path of desktop Control and the Hub: `shutdownAndJoin` joins every session before it
     * ends the proxy's scope, so each session's part ends while the engine on that scope still
     * answers, and the engine adopts what the session left unsealed. Ending the proxy first would
     * leave each part's leftovers with no live engine ("no live sync engine took over").
     */
    @Test
    fun shutdownAndJoin_endsEverySessionsPart_whileTheEngineStillAdoptsItsLeftovers(): Unit = runBlocking {
        val fixture = Fixture()
        try {
            val registry = fixture.proxy.clientRegistry
            registry.getSessionContext(CONTROL)
            registry.getSessionContext("drive")
            registry.getSessionContext("photos")
            val observer = fixture.observer
            val endedWhileAnswering = Collections.synchronizedList(mutableListOf<Pair<String?, Boolean>>())
            observer.betweenPartEndSteps = { part -> endedWhileAnswering += part.session?.clientId to observer.enginePart.answering }

            withTimeout(30_000) { registry.shutdownAndJoin() }

            assertEquals(
                setOf(CONTROL, "drive", "photos"),
                endedWhileAnswering.mapNotNull { it.first }.toSet(),
                "a session's part never ended",
            )
            assertTrue(
                endedWhileAnswering.all { it.second },
                "a session's part ended after the engine stopped answering, so its leftovers were dropped: $endedWhileAnswering",
            )
        } finally {
            fixture.close()
        }
    }

    /**
     * With every app gone, a by-hand drain (`SyncPushWorker`'s) runs the process's tick duties,
     * and runs each once however many sessions came and went before: the proxy's initialisation
     * installs them, once.
     */
    @Test
    fun afterEveryClientUnbinds_aByHandDrainRunsEachProcessDutyOnce() = runBlocking {
        val fixture = Fixture()
        try {
            val registry = fixture.proxy.clientRegistry
            registry.getSessionContext("drive", sessionIdentity = 1)
            registry.getSessionContext("photos")
            registry.getSessionContext("drive", sessionIdentity = 2)
            registry.unregisterClient("drive")
            registry.unregisterClient("photos")

            val scheduler = assertNotNull(fixture.schedulerHolder.scheduler)
            withTimeout(30_000) { scheduler.drainNowStalled() }
            assertEquals(1, fixture.maintenanceDutyRuns.get(), "the maintenance duty ran more than once")
            assertEquals(1, fixture.cycleDutyRuns.get(), "the cycle duty ran more than once")
        } finally {
            fixture.close()
        }
    }

    /**
     * An app with a stream open puts the scheduler on its fast interval. The runtime is on the
     * proxy's caller, whose own registry never holds an app's stream.
     */
    @Test
    fun aStreamOpenedOnAClientSession_selectsTheFastPollInterval() = runTest {
        assertTrue(ticksWhileAnAppStreams(passClientStreams = true) >= 5, "the scheduler stayed on its slow interval")
    }

    /** The default input, the building context's own count, is why the host has to pass the sum. */
    @Test
    fun theCallersOwnStreamCount_neverSelectsTheFastInterval() = runTest {
        assertEquals(0, ticksWhileAnAppStreams(passClientStreams = false))
    }

    /** Ticks in fifteen seconds with one app's stream open, on a scheduler whose slow interval is an hour. */
    private suspend fun kotlinx.coroutines.test.TestScope.ticksWhileAnAppStreams(passClientStreams: Boolean): Int {
        val fixture = Fixture(scope = this, startLoops = true, pollingIntervalMs = 3_600_000, passClientStreams = passClientStreams)
        val drive = fixture.proxy.clientRegistry.getSessionContext("drive")
        val scheduler = fixture.built.single().second.scheduler
        scheduler.addMaintenanceHook { fixture.ticks.incrementAndGet() }
        // The tick at start, and then nothing for an hour.
        advanceTimeBy(60_000)
        runCurrent()
        val idle = fixture.ticks.get()

        drive.streamRegistry.setDatabaseListener(
            drive,
            streamId = 1L,
            ArrayDatabaseReference(
                arrayId = DataId.EntityFieldDataId.create(
                    type = TList.ID,
                    parentEntity = DataId.StringDataId.create(type = "tenshu/file", keyValue = "/"),
                    fieldRef = "tenshu/file/files",
                ),
                isEntity = false,
            ),
            emptyList(),
        )
        advanceTimeBy(15_000)
        runCurrent()
        return fixture.ticks.get() - idle
    }

    private fun CoroutineScope.isActive(): Boolean = coroutineContext[Job]?.isActive == true

    private companion object {
        const val CONTROL = "app.tenshu.control"
        const val SESSIONS = 6
        const val ROUNDS = 10
    }
}
