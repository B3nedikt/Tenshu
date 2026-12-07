package org.tenshu.sync.proxy

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.proxy.OperationContext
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
 * A host that mints a system session (`ClientRegistry.mintSystemSession`) has **one sync engine,
 * on the system context, for as long as the proxy graph lives** (`sync-runtime-process-owner.md`
 * §3.3, §3.5, §3.6, §3.8, §3.10).
 *
 * The fixture's session hook is the shape of a host's: the process part behind
 * `ExecutionContext.ownsProcessWork`, then `initSyncService` as the last statement.
 */
class SystemSessionRuntimeOwnerTest {

    private val scheduledOp = operation(id = "test/op/scheduled", traits = listOf(TerminalOperation.Schema, HeadlessSafe.Schema))

    /** Saves nothing and returns: what matters is which context ran it, and that it finished. */
    private class RecordingOp : AsyncOperationImplementation {
        val ranOn = Collections.synchronizedList(mutableListOf<String?>())

        override suspend fun <T : Data?> execute(
            executionContext: ExecutionContext,
            operationContext: OperationContext?,
            implementationFactory: OperationImplementationFactory,
            caller: Any?,
            params: Map<String, Data>?,
        ): T {
            ranOn += executionContext.clientId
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
        /** A pause in the system session's hook, ahead of its `initSyncService`. */
        private val systemHookPauseMs: Long = 0,
        /** `false` models a system session whose hook never reached `initSyncService`. */
        private val systemBuildsRuntime: Boolean = true,
        mintSystemSession: Boolean = true,
    ) {
        val holder = SyncEngineHolder()
        val built = Collections.synchronizedList(mutableListOf<Pair<String?, SyncProxyComponents>>())
        val op = RecordingOp()
        val dispatcher = ScheduledOpDispatcherHolder()
        val schedulerHolder = SyncSchedulerHolder()
        val entitlements = SharedRealmEntitlements(Issuer(), nowMs = { 1_000L })
        val ticks = AtomicInteger(0)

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
            mintSystemSession = mintSystemSession,
            sessionInitialization = { hook() },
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

        private fun ExecutionContext.hook() {
            val isSystem = clientId == ClientRegistry.SYSTEM_CLIENT_ID
            // wall-clock: the pause is the race window being held open; no assertion depends on its length.
            if (isSystem && systemHookPauseMs > 0) Thread.sleep(systemHookPauseMs)
            if (ownsProcessWork) {
                entitlements.bind(this)
                dispatcher.install(this)
            }
            if (isSystem && !systemBuildsRuntime) return
            val components = build()
            built += clientId to components
            // After `initSyncService`, as the hosts write it: the scheduler the OS-woken push reads.
            if (ownsProcessWork) schedulerHolder.scheduler = components.scheduler
            // The host's tick duties, in its per-process part.
            if (ownsProcessWork) {
                components.scheduler.addSyncCycleHook { cycleDutyRuns.incrementAndGet() }
                components.scheduler.addMaintenanceHook { maintenanceDutyRuns.incrementAndGet() }
            }
        }

        fun ExecutionContext.build(): SyncProxyComponents = initSyncService(
            syncManager,
            crypto,
            engineHolder = holder,
            pollingIntervalMs = pollingIntervalMs,
            startBackgroundLoops = startLoops,
            platformScheduler = NoOpPlatformScheduler,
            activeStreamCount = this@Fixture.proxy.clientRegistry.clientStreamCount.takeIf { passClientStreams },
        )

        val runtime: SyncEngine get() = assertNotNull(holder.engine, "no runtime was built")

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

    /** §6 test 10: the election, with the sessions arriving at once. */
    @Test
    fun sessionsArrivingAtOnce_buildTheRuntimeOnTheSystemContext() {
        repeat(ROUNDS) { round ->
            // The pause holds the system session's hook open while the other threads arrive.
            val fixture = Fixture(systemHookPauseMs = 5)
            val barrier = CyclicBarrier(SESSIONS)
            val pool = Executors.newFixedThreadPool(SESSIONS)
            try {
                (0 until SESSIONS).map { index ->
                    pool.submit {
                        barrier.await()
                        fixture.proxy.clientRegistry.getExecutionContext("app-$index")
                    }
                }.forEach { it.get(30, TimeUnit.SECONDS) }

                assertEquals(
                    ClientRegistry.SYSTEM_CLIENT_ID,
                    fixture.runtime.builderClientId,
                    "round $round: the runtime was built on an app's session",
                )
                assertEquals(1, fixture.built.map { it.second.scheduler }.distinct().size, "round $round: one scheduler")
                assertEquals(1, fixture.built.map { it.second.syncObserver }.distinct().size, "round $round: one observer")
                assertEquals(
                    SESSIONS + 1,
                    fixture.built.map { it.second.sessionEmitter }.distinct().size,
                    "round $round: the system session and each app have their own part",
                )
            } finally {
                pool.shutdownNow()
                fixture.close()
            }
        }
    }

    /**
     * §6 test 4: apps come and go, and the runtime they find is always the first one. With no
     * second build, the strand pass is installed once: only a build installs it.
     */
    @Test
    fun clientsConnectingAndUnbinding_neverGetASecondRuntime() {
        val fixture = Fixture()
        try {
            val registry = fixture.proxy.clientRegistry
            registry.getExecutionContext("drive", sessionIdentity = 1)
            val first = fixture.runtime
            assertEquals(ClientRegistry.SYSTEM_CLIENT_ID, first.builderClientId)

            // An unbind, a rebind under a new identity (desktop: the app reconnected), a second app.
            registry.unregisterClient("drive")
            assertTrue(first.isAlive(), "the runtime ended with the first app")
            registry.getExecutionContext("drive", sessionIdentity = 2)
            registry.getExecutionContext("drive", sessionIdentity = 3)
            registry.getExecutionContext("photos")
            registry.unregisterClient("photos")
            registry.unregisterClient("drive")
            registry.getExecutionContext("photos")

            assertSame(first, fixture.holder.engine, "a later session replaced the runtime")
            assertTrue(first.isAlive())
            assertEquals(1, fixture.built.map { it.second.scheduler }.distinct().size, "a second scheduler was built")
            assertEquals(
                listOf(ClientRegistry.SYSTEM_CLIENT_ID, "drive", "drive", "drive", "photos", "photos"),
                fixture.built.map { it.first },
                "every session ran its own initSyncService and none but the system session built",
            )
        } finally {
            fixture.close()
        }
    }

    /**
     * The backstop behind the ordering (§3.10) and what keeps an app from replacing the runtime
     * (§3.6): on a host with a system session an app's session never builds, whether nothing was
     * published or what was published has died.
     */
    @Test
    fun anAppSession_isRefusedTheBuild_withNoRuntimeAndWithADeadOne() {
        val unbuilt = Fixture(systemBuildsRuntime = false)
        try {
            val refused = assertFailsWith<IllegalStateException> { unbuilt.proxy.clientRegistry.getExecutionContext("drive") }
            assertTrue("system session" in refused.message.orEmpty(), refused.message)
            assertEquals(null, unbuilt.holder.engine, "the refused session published a runtime")
        } finally {
            unbuilt.close()
        }

        val fixture = Fixture()
        try {
            val drive = fixture.proxy.clientRegistry.getExecutionContext("drive")
            val system = assertNotNull(fixture.proxy.clientRegistry.systemContext())
            val first = fixture.runtime
            system.sessionScope.cancel()
            assertFalse(first.isAlive())

            assertFailsWith<IllegalStateException> { with(fixture) { drive.build() } }
            assertSame(first, fixture.holder.engine, "a dead runtime was replaced by one on an app's session")
        } finally {
            fixture.close()
        }
    }

    /**
     * The one replacement kept (§3.6, §14.4): a dead runtime the system session built is replaced
     * by the system session, here built again on the same context to stand for the one minted
     * after the store refused the first initialisation. On iOS Control the whole path runs in
     * `ControlSystemSessionTest`.
     */
    @Test
    fun aDeadRuntimeTheSystemSessionBuilt_isReplacedByTheSystemSession() {
        val fixture = Fixture()
        try {
            val system = assertNotNull(fixture.proxy.clientRegistry.systemContext())
            val first = fixture.runtime
            system.sessionScope.cancel()
            assertFalse(first.isAlive())

            with(fixture) { system.build() }

            assertTrue(fixture.runtime !== first, "the system session was refused the replacement of its own dead runtime")
            assertEquals(ClientRegistry.SYSTEM_CLIENT_ID, fixture.runtime.builderClientId)
        } finally {
            fixture.close()
        }
    }

    /**
     * The same hook on a host without a system session: the first app builds, as it always did.
     * A dead runtime an app built is never replaced by another app (§3.6): the sessions that
     * outlived it may hold its registries. No production host reaches it, since a route-1 graph
     * has one session, so it is refused loudly rather than rebuilt.
     */
    @Test
    fun withoutASystemSession_theFirstAppBuilds_andADeadRuntimeIsNotReplacedByAnotherApp() {
        val fixture = Fixture(mintSystemSession = false)
        try {
            val drive = fixture.proxy.clientRegistry.getExecutionContext("drive")
            assertEquals("drive", fixture.runtime.builderClientId)
            val first = fixture.runtime

            drive.sessionScope.cancel()
            val refused = assertFailsWith<IllegalStateException> { fixture.proxy.clientRegistry.getExecutionContext("photos") }
            assertTrue("refusing to replace" in refused.message.orEmpty(), refused.message)

            assertSame(first, fixture.holder.engine, "a dead runtime an app built was replaced by another app's session")
            assertTrue(fixture.built.none { it.first == "photos" }, "the refused session built a runtime")
        } finally {
            fixture.close()
        }
    }

    /**
     * §6 test 6: the holders an OS-woken worker and the renewal read are bound from the system
     * context, so they still work when no app is connected.
     */
    @Test
    fun withEveryClientUnregistered_aScheduledOpCompletes_andARenewalsSaveIsQueued() = runBlocking {
        val fixture = Fixture()
        try {
            val registry = fixture.proxy.clientRegistry
            registry.getExecutionContext("drive")
            registry.getExecutionContext("photos")
            val system = assertNotNull(registry.systemContext())
            val components = fixture.built.first { it.first == ClientRegistry.SYSTEM_CLIENT_ID }.second
            // The first tick is the unlock edge, after which a save is sealed as it is made.
            components.scheduler.tickOnce()
            components.syncObserver.awaitEmitIdle()

            registry.unregisterClient("drive")
            registry.unregisterClient("photos")

            withTimeout(30_000) { fixture.dispatcher.dispatch!!(scheduledOp.id.get()) }
            assertEquals(listOf<String?>(ClientRegistry.SYSTEM_CLIENT_ID), fixture.op.ranOn.toList())

            val realm = "realm-1"
            system.saveData(OwnedRealmMaster.create(fixture.proxy.tContext, realm, ByteArray(32) { 1 }, ByteArray(32) { 2 }))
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
     * while the process lives on), on a hook of Android's shape. The JVM twin of the two device
     * checks of §6: the scheduler `SyncPushWorker` reads is the live one and a by-hand drain runs
     * a tick on it, and the op `TenshuOperationWorker` dispatches completes instead of deferring.
     * And the outcome chosen for `onDestroy`: the runtime is the one built at start, it is alive,
     * and an app that binds afterwards is served by it. A dead runtime would not be rebuilt on
     * this host, so "alive" is the whole of what a later bind has.
     */
    @Test
    fun afterEveryAppUnbindsAndTheServiceIsDestroyed_theWorkersHoldersStillReachTheLiveRuntime() = runBlocking {
        val fixture = Fixture()
        try {
            val registry = fixture.proxy.clientRegistry
            registry.getExecutionContext(CONTROL)
            registry.getExecutionContext("drive", sessionIdentity = 1)
            registry.getExecutionContext("photos", sessionIdentity = 1)
            val first = fixture.runtime
            val ticks = AtomicInteger(0)
            first.components.scheduler.addMaintenanceHook { ticks.incrementAndGet() }

            // onUnbind: exactly the Binder clients. onDestroy: the service's teardown.
            registry.unregisterClient("drive")
            registry.unregisterClient("photos")
            registry.quiesceSessionsAndJoin(processClientId = CONTROL)

            assertSame(first, fixture.holder.engine, "the service's teardown replaced the runtime")
            assertTrue(first.isAlive(), "the service's teardown ended the runtime, and nothing rebuilds it on this host")
            val scheduler = assertNotNull(fixture.schedulerHolder.scheduler, "no scheduler for the push worker")
            assertSame(first.components.scheduler, scheduler, "the push worker would drain another scheduler than the runtime's")
            withTimeout(30_000) { scheduler.drainNowStalled() }
            assertEquals(1, ticks.get(), "the by-hand drain ran no tick")

            withTimeout(30_000) { fixture.dispatcher.dispatch!!(scheduledOp.id.get()) }
            assertEquals(listOf<String?>(ClientRegistry.SYSTEM_CLIENT_ID), fixture.op.ranOn.toList())

            // A later bind: its own initSyncService finds the runtime and builds nothing.
            registry.getExecutionContext("drive", sessionIdentity = 2)
            assertSame(first, fixture.holder.engine)
            assertEquals(1, fixture.built.map { it.second.scheduler }.distinct().size, "a bind after onDestroy built a scheduler")
            assertEquals(ClientRegistry.SYSTEM_CLIENT_ID, fixture.runtime.builderClientId)
        } finally {
            fixture.close()
        }
    }

    /**
     * §6 test 7: with every app gone, a by-hand drain (`SyncPushWorker`'s) runs the process's tick
     * duties, and runs each once however many sessions came and went before. Installed from the
     * per-process part, they are the system session's alone, and that session ends only with the
     * graph.
     */
    @Test
    fun afterEveryClientUnbinds_aByHandDrainRunsEachProcessDutyOnce() = runBlocking {
        val fixture = Fixture()
        try {
            val registry = fixture.proxy.clientRegistry
            registry.getExecutionContext("drive", sessionIdentity = 1)
            registry.getExecutionContext("photos")
            registry.getExecutionContext("drive", sessionIdentity = 2)
            registry.unregisterClient("drive")
            registry.unregisterClient("photos")

            val scheduler = assertNotNull(fixture.schedulerHolder.scheduler)
            withTimeout(30_000) { scheduler.drainNowStalled() }
            assertEquals(1, fixture.maintenanceDutyRuns.get(), "the maintenance duty ran once per installing session, not once")
            assertEquals(1, fixture.cycleDutyRuns.get(), "the cycle duty ran once per installing session, not once")
        } finally {
            fixture.close()
        }
    }

    /**
     * The twin on a host without a system session (a route-1 app, the system-test wiring): every
     * session installs its own copy on the one scheduler. No such host runs more than one session
     * today (`sync-runtime-process-owner.md`, "As built (P3)"), so this pins the shape, not a defect.
     */
    @Test
    fun withoutASystemSession_eachSessionInstallsTheDutiesOnTheOneScheduler() = runBlocking {
        val fixture = Fixture(mintSystemSession = false)
        try {
            val registry = fixture.proxy.clientRegistry
            registry.getExecutionContext("drive")
            registry.getExecutionContext("photos")
            withTimeout(30_000) { fixture.runtime.components.scheduler.drainNowStalled() }
            assertEquals(2, fixture.maintenanceDutyRuns.get())
        } finally {
            fixture.close()
        }
    }

    /**
     * The same events on a host without a system session: the runtime
     * the holder names ended with the sessions, and the worker's op is not run.
     */
    @Test
    fun withoutASystemSession_theServicesTeardownEndsTheRuntimeTheHoldersName() = runBlocking {
        val fixture = Fixture(mintSystemSession = false)
        try {
            val registry = fixture.proxy.clientRegistry
            registry.getExecutionContext(CONTROL)
            registry.getExecutionContext("drive", sessionIdentity = 1)
            val first = fixture.runtime

            registry.unregisterClient("drive")
            registry.quiesceSessionsAndJoin(processClientId = CONTROL)

            assertFalse(first.isAlive())
            assertSame(first.components.scheduler, fixture.schedulerHolder.scheduler, "the holder still names the dead runtime's scheduler")
            assertFailsWith<org.tenshu.sync.ScheduledRunDeferred> { withTimeout(30_000) { fixture.dispatcher.dispatch!!(scheduledOp.id.get()) } }
            assertTrue(fixture.op.ranOn.isEmpty(), "the op ran through a session that had ended")
        } finally {
            fixture.close()
        }
    }

    /**
     * What the test above replaces, on a host without a system session: the holders name the last
     * session to initialise, and that session ends with its app.
     */
    @Test
    fun withoutASystemSession_theHoldersEndWithTheLastApp() = runBlocking {
        val fixture = Fixture(mintSystemSession = false)
        try {
            val registry = fixture.proxy.clientRegistry
            registry.getExecutionContext("drive")
            registry.getExecutionContext("photos")
            registry.unregisterClient("photos")

            // Refused by the torn-down session; an op already running there is deferred instead
            // (`PlatformOwnedScheduleTest`). Either way the OS-woken work does not run.
            assertFailsWith<Exception> { withTimeout(30_000) { fixture.dispatcher.dispatch!!(scheduledOp.id.get()) } }
            assertTrue(fixture.op.ranOn.isEmpty(), "the op ran through a session that had ended")
        } finally {
            fixture.close()
        }
    }

    /**
     * §6 test 8: an app with a stream open puts the scheduler on its fast interval. The runtime is
     * on the system context, whose own registry never holds an app's stream.
     */
    @Test
    fun aStreamOpenedOnAClientSession_selectsTheFastPollInterval() = runTest {
        assertTrue(ticksWhileAnAppStreams(passClientStreams = true) >= 5, "the scheduler stayed on its slow interval")
    }

    /** The default input, the building context's own count, is why the host has to pass the sum. */
    @Test
    fun theSystemContextsOwnStreamCount_neverSelectsTheFastInterval() = runTest {
        assertEquals(0, ticksWhileAnAppStreams(passClientStreams = false))
    }

    /** Ticks in fifteen seconds with one app's stream open, on a scheduler whose slow interval is an hour. */
    private suspend fun kotlinx.coroutines.test.TestScope.ticksWhileAnAppStreams(passClientStreams: Boolean): Int {
        val fixture = Fixture(scope = this, startLoops = true, pollingIntervalMs = 3_600_000, passClientStreams = passClientStreams)
        val drive = fixture.proxy.clientRegistry.getExecutionContext("drive")
        val scheduler = fixture.built.first { it.first == ClientRegistry.SYSTEM_CLIENT_ID }.second.scheduler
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

    private companion object {
        const val CONTROL = "app.tenshu.control"
        const val SESSIONS = 6
        const val ROUNDS = 10
    }
}
