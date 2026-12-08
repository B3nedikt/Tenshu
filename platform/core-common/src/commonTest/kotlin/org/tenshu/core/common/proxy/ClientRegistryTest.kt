package org.tenshu.core.common.proxy

import org.tenshu.core.Data
import org.tenshu.core.PureOperationRunner
import org.tenshu.core.common.createCoreTestRegistry
import org.tenshu.core.common.relation.RelationMaintainer
import org.tenshu.core.common.createTestContext
import org.tenshu.core.entity.DataId
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.runTest
import org.tenshu.core.trait.traitResolver
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ClientRegistryTest {

    @Test
    fun getSessionContext_returnsSameInstanceForSameIdentity() {
        val registry = createRegistry()
        val context1 = registry.getSessionContext("client1", "session1")
        val context2 = registry.getSessionContext("client1", "session1")
        assertSame(context1, context2)
    }

    @Test
    fun getSessionContext_returnsDifferentInstanceAndDestroysOldOneForNewIdentity() {
        var destroyCalled = false
        val registry = createRegistry(
            connectionFactory = {
                object : ClientConnection {
                    override fun init() {}
                    override fun send(data: Data) {}
                    override fun destroy() {
                        destroyCalled = true
                    }
                }
            }
        )

        val context1 = registry.getSessionContext("client1", "session1")
        val context2 = registry.getSessionContext("client1", "session2")

        assertNotSame(context1, context2)
        assertEquals(true, destroyCalled, "Old context should be destroyed")
    }

    @Test
    fun unregisterClient_destroysContext() {
        var destroyCalled = false
        val registry = createRegistry(
            connectionFactory = {
                object : ClientConnection {
                    override fun init() {}
                    override fun send(data: Data) {}
                    override fun destroy() {
                        destroyCalled = true
                    }
                }
            }
        )

        registry.getSessionContext("client1", "session1")
        registry.unregisterClient("client1")

        assertEquals(true, destroyCalled)
    }

    /**
     * The blast-radius guard for the 2026-08-21 IPC audit item #2. Android's
     * `ProxyService.onUnbind` used to call `unregisterAll()`, which drains every session the
     * registry holds — including the proxy's own in-process client and any EPC-paired peer,
     * neither of which is a Binder client. Releasing one client must release exactly one.
     */
    @Test
    fun unregisterClient_leavesEveryOtherSessionAlive() {
        val destroyed = mutableListOf<String>()
        val registry = createRegistry(
            connectionFactory = { clientId ->
                object : ClientConnection {
                    override fun init() {}
                    override fun send(data: Data) {}
                    override fun destroy() {
                        destroyed += clientId
                    }
                }
            }
        )

        val bound = registry.getSessionContext("app.tenshu.drive.android", "pid-1")
        val inProcess = registry.getSessionContext("app.tenshu.control.android", "local")
        val epc = registry.getSessionContext("epc-peer-1", "epc-session")

        registry.unregisterClient("app.tenshu.drive.android")

        assertEquals(listOf("app.tenshu.drive.android"), destroyed)
        // Still the *same* live sessions, not freshly minted replacements.
        assertSame(inProcess, registry.getSessionContext("app.tenshu.control.android", "local"))
        assertSame(epc, registry.getSessionContext("epc-peer-1", "epc-session"))
        // And the released one really was released: a re-bind mints a new context.
        assertNotSame(bound, registry.getSessionContext("app.tenshu.drive.android", "pid-1"))
    }

    /**
     * A proxy-side implementation must be able to scope per-client state to the caller it is
     * running for (audit item #2's other half: the Android upload path's descriptor cache).
     * The identity has to survive `withEvaluationScope`, because operations execute on a
     * per-request context rather than on the session one.
     */
    @Test
    fun clientId_reachesTheSessionContextAndSurvivesWithEvaluationScope() = runTest {
        val registry = createRegistry()

        val session = registry.getSessionContext("app.tenshu.drive.android", "pid-1")
        assertEquals("app.tenshu.drive.android", session.clientId)

        val perRequest = session.withEvaluationScope(this)
        assertEquals("app.tenshu.drive.android", perRequest.clientId)
    }

    @Test
    fun init_isCalledOnNewContext() {
        var initCount = 0
        val registry = createRegistry(
            connectionFactory = {
                object : ClientConnection {
                    override fun init() {
                        initCount++
                    }

                    override fun send(data: Data) {}
                    override fun destroy() {}
                }
            }
        )

        registry.getSessionContext("client1", "session1")
        assertEquals(1, initCount)

        registry.getSessionContext("client1", "session1")
        assertEquals(1, initCount, "Should not re-init for same session")

        registry.getSessionContext("client1", "session2")
        assertEquals(2, initCount, "Should init for new session")
    }

    @Test
    fun onSessionEstablished_firesOncePerNewSession_notOnCacheHit() {
        val established = mutableListOf<String>()
        val registry = createRegistry(
            onSessionEstablished = { clientId, _ -> established.add(clientId) }
        )

        // New session → fires.
        registry.getSessionContext("client1", "session1")
        assertEquals(listOf("client1"), established)

        // Same identity (cache hit) → does not fire again.
        registry.getSessionContext("client1", "session1")
        assertEquals(listOf("client1"), established, "cache hit must not re-fire the hook")

        // Identity change (e.g. new PID) mints a fresh session → fires again.
        registry.getSessionContext("client1", "session2")
        assertEquals(listOf("client1", "client1"), established)

        // A distinct client → fires for it too.
        registry.getSessionContext("client2", "session1")
        assertEquals(listOf("client1", "client1", "client2"), established)
    }

    @Test
    fun quiesceSessionsAndJoin_keepsTheRegistryOpen_forFreshSessions() = runTest {
        val registry = createRegistry()
        val before = registry.getSessionContext("client1")

        // The Android ProxyService.onDestroy path: sessions quiesced, process
        // (and registry) live on.
        registry.quiesceSessionsAndJoin()

        val after = registry.getSessionContext("client1")
        assertNotSame(before, after, "a fresh session is minted after a quiesce")
    }

    /**
     * Android's `ProxyService.onDestroy` (`core-session-proxy-context.md`, "As built (SC3b)"): the
     * service's sessions end, and what is not the service's stays. The proxy carries the sync
     * engine, which is not rebuilt. The host's own in-process session is what the constraint gate
     * and the background-sync registration read the realm's preferences through, as streams, and
     * an in-process stream is not opened again on a new session.
     */
    @Test
    fun quiesceSessionsAndJoin_endsTheServicesSessions_andKeepsTheProxyAndTheProcesssOwnSession() = runTest {
        val registry = createRegistry()
        val proxy = registry.proxy
        val control = registry.getSessionContext("app.tenshu.control")
        val drive = registry.getSessionContext("app.tenshu.drive", "pid-1")

        registry.quiesceSessionsAndJoin(processClientId = "app.tenshu.control")

        assertTrue(proxy.scope.isActive, "the service's teardown ended the proxy, and the sync engine with it")
        assertSame(proxy, registry.proxy)
        assertTrue(control.sessionScope.isActive, "the host's own in-process session was ended by the service's teardown")
        assertSame(control, registry.getSessionContext("app.tenshu.control"), "the in-process session was replaced")
        assertTrue(!drive.sessionScope.isActive, "an app's session outlived the service that served it")
        assertNotSame(drive, registry.getSessionContext("app.tenshu.drive", "pid-1"), "a re-bind is served by a fresh session")
    }

    @Test
    fun shutdownAndJoin_closesTheRegistry_againstNewSessions() = runTest {
        val registry = createRegistry()
        registry.getSessionContext("client1")

        registry.shutdownAndJoin()

        assertFailsWith<IllegalStateException>("a final shutdown must refuse to resurrect sessions") {
            registry.getSessionContext("client1")
        }
    }

    @Test
    fun shutdown_closesTheRegistry_againstNewSessions() {
        val registry = createRegistry()
        registry.getSessionContext("client1")

        registry.shutdown()

        assertFailsWith<IllegalStateException> {
            registry.getSessionContext("client1")
        }
    }

    /**
     * The `initialization` hook starts background work that re-enters
     * [ClientRegistry.getSessionContext] for the same clientId — the
     * in-process `SessionAwareLocalTaskExecutor` session provider does exactly
     * this. That re-entry must find the session being built, not mint a second
     * one: each extra session carries a full set of background loops (sync
     * scheduler, schedule-drain, sync-health collector) and only the last one
     * registered is reachable for teardown, so the rest tick on forever against
     * DI singletons that shutdown has already dropped.
     */
    @Test
    fun getSessionContext_reentrantLookupDuringInitialization_reusesTheSameSession() {
        val seen = mutableListOf<SessionContext>()
        lateinit var registry: ClientRegistry
        registry = createRegistry(
            initialization = {
                // Re-enter exactly as the in-process executor's sessionProvider does.
                seen += registry.getSessionContext("client1")
            }
        )

        val context = registry.getSessionContext("client1")

        // The claim is about identity: every re-entrant lookup must land on the SAME session
        // rather than minting a parallel one, which nothing could reach for teardown.
        assertEquals(
            1,
            seen.distinct().size,
            "re-entrant lookups must all reuse one session, never mint parallel ones",
        )
        assertSame(context, seen.first(), "re-entrant lookup must reuse the session being built")
    }

    /**
     * The proxy carries the process's work (the sync engine, `core-session-proxy-context.md` SC-D6):
     * no app's session ending, nor the service's teardown, may end it; a final shutdown does.
     */
    @Test
    fun theProxy_outlivesEveryClientsTeardown_butNotShutdown() {
        val registry = createRegistry()
        val proxy = registry.proxy
        registry.getSessionContext("client1")

        registry.unregisterClient("client1")
        registry.clear()
        assertTrue(proxy.scope.isActive, "a client disconnecting took the proxy, and the sync engine, with it")
        assertSame(proxy, registry.proxy)

        registry.shutdown()
        assertFalse(proxy.scope.isActive, "after a final shutdown nothing may keep proxy loops running")
    }

    /**
     * ⚠⚠ **The session-init window.** `mintSession` publishes a session's context — making it
     * reachable and able to serve ops — **before** `runInitialization()`, and that ordering is
     * load-bearing (the hook re-enters `getSessionContext`). But `runInitialization()` is what
     * used to run every `init<X>Service()` and therefore `installRelationMaintainer()`.
     *
     * So a save served in that window fanned out to an observer registry with **no**
     * `RelationMaintainer`: the entity was written and never added to its service relation, and
     * nothing retried, because a save is not re-observed. The row stayed on disk and invisible
     * forever — `ContactsLocalRuntimeTest` failed ~7 in 10 whole-class runs on exactly this, and
     * `hasMaintainer` measured inside `saveData` correlated perfectly with which rows were lost
     * (`docs/tech-debt.md`, "a save during the session-init window loses its relation").
     *
     * ⚠ This harness installs nothing of its own — the default `initialization` is empty — so
     * without the registry's own install (on its proxy, before any session is built) there is no
     * maintainer here at all, and both assertions below fail.
     */
    @Test
    fun aMintedSessionCanMaintainRelationsBeforeItsInitialisationHookRuns() {
        var presentWhenTheHookRan: Boolean? = null
        val registry = createRegistry(
            initialization = {
                presentWhenTheHookRan = proxy.observerRegistry.any { it is RelationMaintainer }
            },
        )

        val context = registry.getSessionContext("client1", "session1")

        // Store-wide: every save through the session dispatches its proxy's registry.
        assertTrue(
            context.proxy.observerRegistry.any { it is RelationMaintainer },
            "a reachable session must be able to maintain relations",
        )
        // ⚠ The ordering, not just the presence: installed BEFORE the initialisation hook, so the
        // window between `publish` and `runInitialization()` is covered rather than narrowed.
        assertEquals(
            true,
            presentWhenTheHookRan,
            "the maintainer must already be installed when the initialisation hook runs",
        )
    }

    private fun createRegistry(
        connectionFactory: (String) -> ClientConnection = {
            object : ClientConnection {
                override fun init() {}
                override fun send(data: Data) {}
                override fun destroy() {}
            }
        },
        onSessionEstablished: (clientId: String, context: SessionContext) -> Unit = { _, _ -> },
        initialization: SessionContext.() -> Unit = {},
    ): ClientRegistry {
        val schemaRegistry = createCoreTestRegistry()
        val tContext = createTestContext(schemaRegistry)
        return ClientRegistry(
            database = object : Database {
                override fun getData(dataId: DataId, asEntity: Boolean, projection: Projection?) = null
                override fun saveData(data: Data) {}
                override fun deleteData(dataId: DataId) {}
                override fun getArrayData(reference: ArrayDatabaseReference, projection: Projection?) = emptySequence<Data>()
                override fun getComposite(reference: CompositeDatabaseReference): Data? = null
                override fun addToArray(reference: ArrayDatabaseReference, value: Data, origin: WriteOrigin) {}
                override fun removeFromArray(reference: ArrayDatabaseReference, dataId: DataId, origin: WriteOrigin) {}
                override fun setArrayListener(
                    reference: ArrayDatabaseReference,
                    onAdded: (Data, WriteOrigin) -> Unit,
                    onRemoved: (DataId, WriteOrigin) -> Unit
                ): Long = 0L

                override fun removeArrayListener(handle: Long) {}
                override fun <R> transaction(block: () -> R): R = block()
            },
            traitResolver = tContext.traitResolver(),
            implementationFactory = { null },
            clientConnectionFactory = connectionFactory,
            materializer = CallstackMaterializer(schemaRegistry, tContext),
            pureOperationRunner = tContext.components[PureOperationRunner.ID] as PureOperationRunner,
            baseContext = tContext,
            initialization = initialization,
            onSessionEstablished = onSessionEstablished,
        )
    }
}
