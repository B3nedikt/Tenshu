package org.tenshu.sdk.ios

import app.tenshu.control.data.SyncRepository
import app.tenshu.control.di.closeProxyGraph
import app.tenshu.control.di.proxyGraphJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.core.Koin
import org.koin.core.module.Module
import org.koin.core.qualifier.named
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import org.tenshu.core.TResult
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.delegate.SecureStorageDelegate
import org.tenshu.core.common.proxy.ClientRegistry
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.proxy.db.DatabaseLock
import org.tenshu.core.common.proxy.db.InMemoryObjectStore
import org.tenshu.core.common.proxy.db.InProcessDatabaseLock
import org.tenshu.core.common.proxy.db.ObjectStore
import org.tenshu.core.common.proxy.db.RetryableStoreRefusal
import org.tenshu.core.common.proxy.db.StoreHandleFenced
import org.tenshu.sync.proxy.SyncEngine
import org.tenshu.sync.proxy.SyncEngineHolder
import org.tenshu.sync.proxy.SyncSchedulerHolder
import platform.Foundation.NSThread
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Control on iOS mints the proxy's own session, and its sync engine is built there
 * (`sync-runtime-process-owner.md`, "As built (P2c)").
 *
 * The graph is [ControlSurface.runtimeModules], the modules `installRealRuntime` assembles, over an
 * in-memory store and Keychain. A rebuild is what `ControlSurface.rebuildRealRuntime` does at a
 * fence: the old graph closed with [closeProxyGraph], then a new one assembled over the same rows.
 *
 * ⚠ Real dispatchers, with `Main` redirected: the graph's scopes run on `Dispatchers.Default` and
 * the test host has no main run loop.
 */
@OptIn(ExperimentalAtomicApi::class)
class ControlSystemSessionTest {

    private val opened = ArrayList<Koin>()

    @BeforeTest
    fun redirectMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun closeGraphs() {
        opened.forEach { koin -> runCatching { closeAndJoin(koin) } }
        opened.clear()
        Dispatchers.resetMain()
    }

    /** The rows two graphs of one process share, as they share the App Group store. */
    private class Rows {
        val store: ObjectStore = InMemoryObjectStore()
        val lock: DatabaseLock = InProcessDatabaseLock()
    }

    private fun controlGraph(rows: Rows, store: ObjectStore = rows.store, overrides: Module = module { }): Koin =
        koinApplication {
            modules(
                ControlSurface.runtimeModules() + module {
                    single<SecureStorageDelegate> { InMemorySecureStorageDelegate() }
                    single<ObjectStore> { store }
                    single<DatabaseLock> { rows.lock }
                } + overrides,
            )
        }.koin.also { opened += it }

    private fun Koin.controlSession(): ExecutionContext =
        get<ClientRegistry>().getExecutionContext(get<String>(named("platformPackageName")))

    private fun Koin.runtime(): SyncEngine =
        assertNotNull(get<SyncEngineHolder>().engine, "no sync engine was built")

    /** Closes [koin] as a rebuild does and waits for every coroutine of its graph to end. */
    private fun closeAndJoin(koin: Koin) {
        val root = proxyGraphJob(koin).job
        closeProxyGraph(koin)
        val ended = runBlocking { withTimeoutOrNull(GRAPH_JOIN_MS) { root.join() } }
        assertNotNull(ended, "the closed graph's coroutines had not ended after $GRAPH_JOIN_MS ms")
    }

    @Test
    fun controlsRuntimeIsBuiltOnTheSystemSession_notOnItsOwnClientSession() {
        val koin = controlGraph(Rows())
        val registry = koin.get<ClientRegistry>()
        assertTrue(registry.mintSystemSession, "Control's graph no longer turns the system session on")
        // A worker inside the system initialisation can park at the store's gate, which the main
        // thread reopens: nothing may block on the mint.
        assertNotNull(registry.systemMintWait, "Control's graph binds no step for a wait on the system mint")

        val own = koin.controlSession()
        val system = assertNotNull(registry.systemContext())

        assertNotSame(own, system)
        assertEquals(ClientRegistry.SYSTEM_CLIENT_ID, koin.runtime().builderClientId)
        assertTrue(system.ownsProcessWork)
        assertFalse(own.ownsProcessWork, "Control's own session would install the process's work a second time")
        // The per-process part ran on the system session: the holder head-less ops read names the
        // runtime's scheduler.
        assertSame(koin.runtime().components.scheduler, koin.get<SyncSchedulerHolder>().scheduler)
        // Sibling processes write the same store, so the stranded-row pass stays off.
        assertFalse(koin.get<SyncEngineHolder>().strandApplyEnabled)
    }

    /**
     * Why the scheduler is fed the client sessions' sum on Control: the system context's own
     * registry never holds an app's stream, and the one stream open after a start with no UI is
     * the system session's constraint gate reading the realm's preferences through Control's own
     * session. ⚠ That session must therefore live as long as the system session does.
     */
    @Test
    fun theSystemSessionsGateStreamsThroughControlsOwnSession_whichTheSystemContextsOwnCountNeverSees() {
        val koin = controlGraph(Rows())
        val registry = koin.get<ClientRegistry>()
        koin.controlSession()
        val system = assertNotNull(registry.systemContext())

        val watched = runBlocking { withTimeoutOrNull(STREAM_WAIT_MS) { registry.clientStreamCount.first { it > 0 } } }

        assertNotNull(watched, "no stream opened on a client session within $STREAM_WAIT_MS ms")
        assertEquals(0, system.streamRegistry.activeStreamCount.value)
    }

    @Test
    fun afterAFenceRebuild_theRuntimeIsOnTheNewGraphsSystemSession_andTheOldOnesLoopsHaveEnded() {
        val rows = Rows()
        val old = controlGraph(rows)
        old.controlSession()
        val oldSystem = assertNotNull(old.get<ClientRegistry>().systemContext())
        val oldRuntime = old.runtime()
        assertTrue(oldRuntime.isAlive())

        closeAndJoin(old)
        opened -= old

        assertFalse(oldRuntime.isAlive(), "the old graph's runtime outlived its graph")
        assertFalse(oldSystem.sessionScope.isActive, "the old graph's system session outlived its graph")

        val rebuilt = controlGraph(rows)
        rebuilt.controlSession()
        val newSystem = assertNotNull(rebuilt.get<ClientRegistry>().systemContext())
        val newRuntime = rebuilt.runtime()

        assertNotSame(oldSystem, newSystem)
        assertNotSame(oldRuntime, newRuntime)
        assertTrue(newRuntime.isAlive())
        assertEquals(ClientRegistry.SYSTEM_CLIENT_ID, newRuntime.builderClientId)
        assertTrue(newSystem.sessionScope.isActive)
        assertSame(newRuntime.components.scheduler, rebuilt.get<SyncSchedulerHolder>().scheduler)
    }

    /**
     * A graph over the shared store's not-ready stand-in: reads answer absent and writes throw, so
     * the system session's initialisation fails at its first save. Such a graph serves until its
     * rebuild, and its callers do not expect the session lookup to throw: the first one meets the
     * store's refusal and the ones after it are served.
     */
    @Test
    fun overAStoreThatRefusesWrites_theGraphServesWithoutASystemSession_andTheRebuildHasOne() {
        val rows = Rows()
        val standIn = controlGraph(rows, store = RefusesWrites())
        val registry = standIn.get<ClientRegistry>()

        assertFailsWith<StoreHandleFenced> { standIn.controlSession() }
        val served = standIn.controlSession()
        assertSame(served, standIn.controlSession())
        assertEquals(null, registry.systemContext(), "the half-built system session was handed out")
        assertEquals(null, standIn.get<SyncEngineHolder>().engine, "a runtime was built over a store that refuses writes")

        closeAndJoin(standIn)
        opened -= standIn

        val rebuilt = controlGraph(rows)
        rebuilt.controlSession()
        assertNotNull(rebuilt.get<ClientRegistry>().systemContext())
        assertEquals(ClientRegistry.SYSTEM_CLIENT_ID, rebuilt.runtime().builderClientId)
    }

    /**
     * The store refuses one access of the system initialisation for now (an admission deferred,
     * an unverified `-wal` reset), wherever in the hook that read or write falls. Nothing is
     * fenced, so no rebuild follows: the next request must find a registry that mints again and
     * ends with a live runtime on the system session, whatever the first attempt left behind on
     * the graph's singletons.
     */
    @Test
    fun anAccessRefusedForNow_anywhereInTheSystemInitialisation_isRecoveredByTheNextRequest() {
        var failedRequests = 0
        for (nth in 1..ACCESSES_SWEPT) {
            val rows = Rows()
            val store = RefusesTheNthAccess(rows.store, nth)
            val koin = controlGraph(rows, store = store)

            store.arm()
            val first = runCatching { koin.controlSession() }
            store.disarm()
            // A read the hook guards may swallow its refusal; a request that failed must have met one.
            if (first.isFailure) {
                failedRequests++
                assertTrue(store.refused, "access $nth: the request failed with no refusal: ${first.exceptionOrNull()}")
            }

            koin.controlSession()
            assertARuntimeOnTheSystemSession(koin, "access $nth")

            closeAndJoin(koin)
            opened -= koin
        }
        // ⚠ Anti-vacuity: a sweep in which no request failed shows nothing.
        assertTrue(failedRequests >= MIN_FAILED, "only $failedRequests of $ACCESSES_SWEPT sweeps failed a request; the hook reads and writes less than this test assumes")
    }

    /**
     * The refusal that leaves the most behind: it lands after `initSyncService` has built the
     * runtime and published it to the holder. On an empty store no access of the hook falls
     * there, so it is thrown by a dependency the per-process part resolves after it. The first
     * attempt's runtime is dead with its session; the next attempt must replace it, not reuse it.
     */
    @Test
    fun aRefusalAfterTheRuntimeWasPublished_leavesADeadRuntime_whichTheNextRequestReplaces() {
        // Read on whichever thread resolves the single; compare-and-set, so exactly one resolution is refused.
        val refuse = AtomicInt(1)
        val koin = controlGraph(
            Rows(),
            overrides = module {
                single(named("mailServerUrl")) {
                    if (refuse.compareAndSet(1, 0)) throw DeferredForNow()
                    ""
                }
            },
        )

        val first = runCatching { koin.controlSession() }
        assertTrue(first.isFailure, "the refusal after the runtime's publish did not reach the request")
        val abandoned = assertNotNull(koin.get<SyncEngineHolder>().engine, "the refusal came before the runtime was published; the test no longer reaches its case")
        assertFalse(abandoned.isAlive(), "the first attempt's runtime outlived its torn-down session")

        koin.controlSession()

        assertARuntimeOnTheSystemSession(koin, "after the retry")
        assertNotSame(abandoned, koin.runtime(), "the dead runtime of the first attempt was reused")
    }

    /**
     * While the store refuses for now, every session lookup of the graph throws. An op asked
     * through Control's in-process client must come back as a failure, never as a throw: a throw
     * that reaches Swift through a call not bridged as throwing ends the process.
     */
    @Test
    fun whileTheStoreRefusesForNow_anOpThroughControlsClientAnswersAFailure_andSucceedsOnceItLifts() {
        val rows = Rows()
        val store = RefusesWhileArmed(rows.store)
        val koin = controlGraph(rows, store = store)
        val repository = koin.get<SyncRepository>()

        val refused = runBlocking { runCatching { repository.getUnlockStatus() } }

        assertEquals(null, refused.exceptionOrNull(), "the refused session lookup was thrown at the op's caller")
        assertIs<TResult.Failure<*>>(refused.getOrNull())
        assertEquals(null, koin.get<SyncEngineHolder>().engine, "a session was minted while the store refused; the test no longer reaches its case")

        store.armed = false
        assertIs<TResult.Success<*>>(runBlocking { repository.getUnlockStatus() })
        assertARuntimeOnTheSystemSession(koin, "once the refusal lifted")
    }

    /** [rows], refusing every read and write on every thread while [armed]. */
    private class RefusesWhileArmed(private val rows: ObjectStore) : ObjectStore by rows {
        @kotlin.concurrent.Volatile
        var armed = true

        override fun storeObject(dbEntry: ObjectStore.DbEntry) {
            if (armed) throw DeferredForNow()
            rows.storeObject(dbEntry)
        }

        override fun getObject(dataIdHash: Long): ObjectStore.DbEntry? {
            if (armed) throw DeferredForNow()
            return rows.getObject(dataIdHash)
        }
    }

    private fun assertARuntimeOnTheSystemSession(koin: Koin, what: String) {
        val system = assertNotNull(koin.get<ClientRegistry>().systemContext(), "$what: no system session")
        val runtime = koin.runtime()
        assertEquals(ClientRegistry.SYSTEM_CLIENT_ID, runtime.builderClientId, what)
        assertTrue(runtime.isAlive(), "$what: the runtime the holder names is a dead one")
        assertTrue(system.sessionScope.isActive, what)
        assertSame(runtime.components.scheduler, koin.get<SyncSchedulerHolder>().scheduler, what)
    }

    /** A refusal that may lift, as the shared store's `StoreUnavailable` is. */
    private class DeferredForNow : RuntimeException("the access was deferred"), RetryableStoreRefusal

    /**
     * [rows], refusing the [nth] read or write made on the arming thread while armed. The system
     * initialisation runs on the thread that asks for the session, so only its accesses count.
     */
    private class RefusesTheNthAccess(private val rows: ObjectStore, private val nth: Int) : ObjectStore by rows {
        private var armedThread: NSThread? = null
        private var accesses = 0
        var refused = false
            private set

        fun arm() {
            armedThread = NSThread.currentThread
        }

        fun disarm() {
            armedThread = null
        }

        private fun admit() {
            if (armedThread == null || NSThread.currentThread != armedThread) return
            accesses++
            if (accesses == nth) {
                refused = true
                throw DeferredForNow()
            }
        }

        override fun storeObject(dbEntry: ObjectStore.DbEntry) {
            admit()
            rows.storeObject(dbEntry)
        }

        override fun getObject(dataIdHash: Long): ObjectStore.DbEntry? {
            admit()
            return rows.getObject(dataIdHash)
        }
    }

    /** As the shared store's not-ready stand-in and a fenced handle answer (`NotReadyReplicaStore`). */
    private class RefusesWrites : ObjectStore {
        override fun storeObject(dbEntry: ObjectStore.DbEntry) = throw StoreHandleFenced("the store is not ready")
        override fun getObject(dataIdHash: Long): ObjectStore.DbEntry? = null
        override fun setListener(dataIdHash: Long, listener: (update: ObjectStore.DbEntry) -> Unit) = Unit
        override fun removeListener(dataIdHash: Long) = Unit
        override fun removeObject(dataIdHash: Long) = throw StoreHandleFenced("the store is not ready")
    }

    private companion object {
        const val GRAPH_JOIN_MS = 20_000L
        const val STREAM_WAIT_MS = 20_000L

        /** How many positions of the refused access are tried, and how many requests must have failed. */
        const val ACCESSES_SWEPT = 30
        const val MIN_FAILED = 8
    }
}
