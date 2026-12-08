package org.tenshu.core.common.proxy

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.tenshu.core.Data
import org.tenshu.core.InternalError
import org.tenshu.core.Operation
import org.tenshu.core.PureOperationRunner
import org.tenshu.core.TResult
import org.tenshu.core.TenshuException
import org.tenshu.core.collection.list.toTList
import org.tenshu.core.common.createCoreTestRegistry
import org.tenshu.core.common.createTestContext
import org.tenshu.core.common.impl.InternalErrorDto
import org.tenshu.core.common.impl.OperationDto
import org.tenshu.core.common.module.ModuleConfigurationImpl
import org.tenshu.core.common.module.operation
import org.tenshu.core.common.module.tModule
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.db.RetryableStoreRefusal
import org.tenshu.core.common.proxy.db.StoreHandleFenced
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.relation.RelationScope
import org.tenshu.core.common.relation.RelationSpec
import org.tenshu.core.entity.DataId
import org.tenshu.core.schema.operation
import org.tenshu.core.trait.TerminalOperation
import org.tenshu.core.trait.traitResolver
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * `core-session-proxy-context.md` SC0: one [ProxyContext] per [ClientRegistry], shared by every
 * context it mints; a stable [Session] per app session; the proxy's scope, its install point and
 * its caller.
 */
class ProxyContextTest {

    // --- one proxy per registry ------------------------------------------------------------

    @Test
    fun everyContextOfARegistry_sharesItsOneProxy() {
        val registry = createRegistry()
        val a = registry.getSessionContext("app.a")
        val b = registry.getSessionContext("app.b")

        for (context in listOf(a, b, registry.proxy.caller)) {
            assertSame(registry.proxy, context.proxy, "${context.clientId}'s context")
        }
        val scope = CoroutineScope(Job())
        try {
            assertSame(registry.proxy, a.withEvaluationScope(scope).proxy, "a per-request context")
            assertSame(registry.proxy, b.withEvaluationScope(scope).withEvaluationScope(scope).proxy, "a nested one")
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun aContext_forwardsTheMembersThatMovedToItsProxy() {
        val registry = createRegistry()
        val context = registry.getSessionContext("app.a")
        val proxy = registry.proxy

        assertSame(registry.baseContext, context.context)
        assertSame(proxy.database, context.database)
        assertSame(registry.traitResolver, context.traitResolver)
        assertSame(registry.implementationFactory, context.implementationFactory)
        assertSame(registry.pureOperationRunner, context.pureOperationRunner)
        assertSame(registry.materializer, context.materializer)
        assertSame(proxy.schemaProvider, context.schemaProvider)
        assertSame(proxy.relationRegistry, context.relationRegistry)
    }

    // --- the session handle ---------------------------------------------------------------

    @Test
    fun aSessionsHandle_isOneObject_acrossEveryPerRequestContext() = runTest {
        val registry = createRegistry()
        val context = registry.getSessionContext("app.a")
        val session = assertNotNull(context.session)
        assertEquals("app.a", session.clientId)

        val scope = CoroutineScope(Job())
        try {
            val request = context.withEvaluationScope(scope, requestSyncLaneId = "lane")
            assertSame(session, request.session)
            assertSame(session, request.withEvaluationScope(scope).session)
            assertSame(session, registry.getSessionContext("app.a").session, "a cache hit is the same session")
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun eachSession_hasItsOwnHandle_andARebindMintsANewOne() {
        val registry = createRegistry()
        val a = registry.getSessionContext("app.a", "pid-1")
        val b = registry.getSessionContext("app.b")

        assertNotSame(a.session, b.session)

        val rebound = registry.getSessionContext("app.a", "pid-2")
        assertNotSame(a.session, rebound.session, "a re-bind is a new session, under the same id")
        assertEquals("app.a", rebound.session?.clientId)
    }

    @Test
    fun aContextBuiltOutsideARegistry_getsAPrivateProxy_andASessionOnlyWithAClientId() {
        val registry = createRegistry()
        val scope = CoroutineScope(Job())
        try {
            val withId = orphanContext(registry, scope, clientId = "fixture")
            val withoutId = orphanContext(registry, scope, clientId = null)

            assertEquals("fixture", withId.session?.clientId)
            assertNull(withoutId.session)
            assertNotSame(registry.proxy, withId.proxy)
            assertNotSame(withId.proxy, withoutId.proxy)
            assertSame(scope, withId.proxy.scope, "its only lifetime is its own session scope")
            assertSame(withId.proxy, withId.withEvaluationScope(scope).proxy)
            assertSame(withId.session, withId.withEvaluationScope(scope).session)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun aSessionOfAnotherClient_isRefused() {
        val registry = createRegistry()
        val scope = CoroutineScope(Job())
        try {
            assertFailsWith<IllegalArgumentException> {
                SessionContext(
                    proxy = registry.proxy,
                    clientConnection = SystemClientConnection(),
                    sessionScope = scope,
                    session = Session("app.a"),
                    clientId = "app.b",
                )
            }
        } finally {
            scope.cancel()
        }
    }

    // --- relationRegistry per schema generation ----------------------------------------------

    @Test
    fun relationRegistry_isCachedPerGeneration_andSeesAModuleRegisteredAfterFirstUse() {
        val schemaRegistry = createCoreTestRegistry()
        val registry = createRegistry(schemaRegistry = schemaRegistry)
        val context = registry.getSessionContext("app.a")
        val first = context.relationRegistry
        assertSame(first, registry.getSessionContext("app.b").relationRegistry, "one per generation, not per context")
        assertNull(first.serviceRelationSpec(LATE_RELATION))

        schemaRegistry.registerConfig(
            ModuleConfigurationImpl().apply {
                registerRelationMembership(RelationSpec(LATE_ELEMENT, RelationScope.Service(LATE_RELATION)))
            }
        )

        val scope = CoroutineScope(Job())
        try {
            val later = context.withEvaluationScope(scope).relationRegistry
            assertNotNull(later.serviceRelationSpec(LATE_RELATION), "a relation registered after first use")
            assertSame(later, context.relationRegistry, "and cached again for the new generation")
        } finally {
            scope.cancel()
        }
    }

    // --- the proxy's scope ------------------------------------------------------------------

    @Test
    fun theProxyScope_outlivesEverySession_andEndsWithShutdown() = runTest {
        val service = CoroutineScope(SupervisorJob())
        try {
            val registry = createRegistry(serviceScope = service)
            val a = registry.getSessionContext("app.a")
            val work = registry.proxy.scope.launch { awaitCancellation() }

            registry.unregisterClient("app.a")
            registry.getSessionContext("app.b")
            registry.quiesceSessionsAndJoin()
            assertFalse(a.sessionScope.isActive)
            assertTrue(registry.proxy.scope.isActive, "no session's end reaches the proxy scope")
            assertTrue(work.isActive)

            registry.shutdown()
            assertFalse(registry.proxy.scope.isActive, "shutdown ends it")
            assertTrue(work.isCancelled)
            assertTrue(service.isActive, "a child of the service scope, not its owner")
        } finally {
            service.cancel()
        }
    }

    @Test
    fun theProxyScope_isAChildOfTheServiceScope() {
        val service = CoroutineScope(SupervisorJob())
        val registry = createRegistry(serviceScope = service)
        service.cancel()
        assertFalse(registry.proxy.scope.isActive)
    }

    @Test
    fun withoutAServiceScope_theRegistryOwnsTheProxyScope_andShutdownEndsIt() {
        val registry = createRegistry(serviceScope = null)
        registry.getSessionContext("app.a")
        assertTrue(registry.proxy.scope.isActive)
        registry.shutdown()
        assertFalse(registry.proxy.scope.isActive)
    }

    @Test
    fun shutdownAndJoin_endsTheProxyScopeLast_andWaitsForIt() = runTest {
        val registry = createRegistry(serviceScope = null)
        val names = listOf("app.a", "app.b", "proxy")
        val entered = names.associateWith { CompletableDeferred<Unit>() }
        val release = names.associateWith { CompletableDeferred<Unit>() }
        val ended = mutableListOf<String>()
        // Undispatched, so each is suspended in awaitCancellation before the teardown starts: a job
        // cancelled before it ever ran would skip its finally. Each unwinds only once released, so
        // the order is the teardown's, step by step, with no clock in it.
        fun CoroutineScope.unwindsWhenReleased(name: String) = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) {
                    ended += name
                    entered.getValue(name).complete(Unit)
                    release.getValue(name).await()
                }
            }
        }
        registry.getSessionContext("app.a").sessionScope.unwindsWhenReleased("app.a")
        registry.getSessionContext("app.b").sessionScope.unwindsWhenReleased("app.b")
        registry.proxy.scope.unwindsWhenReleased("proxy")
        val proxyJob = assertNotNull(registry.proxy.scope.coroutineContext[Job])

        val teardown = launch { registry.shutdownAndJoin() }
        entered.getValue("app.a").await()
        assertTrue(proxyJob.isActive, "not cancelled while a session is still unwinding")
        release.getValue("app.a").complete(Unit)
        entered.getValue("app.b").await()
        assertTrue(proxyJob.isActive, "nor while the next one is")
        release.getValue("app.b").complete(Unit)
        entered.getValue("proxy").await()
        assertFalse(teardown.isCompleted, "joined: shutdownAndJoin waits for the proxy's own work")
        release.getValue("proxy").complete(Unit)
        teardown.join()

        assertTrue(proxyJob.isCompleted)
        assertEquals(names, ended)
    }

    // --- the install point ------------------------------------------------------------------

    @Test
    fun theInstallPoint_runsOnce_onTheProxy_beforeAnySessionIsBuiltOrPublished() {
        val events = mutableListOf<String>()
        lateinit var registry: ClientRegistry
        registry = createRegistry(
            connectionFactory = { clientId -> events += "connect $clientId"; silentConnection() },
            initialization = { events += "session $clientId" },
            proxyInitialization = {
                assertSame(registry.proxy, this)
                assertNull(registry.connectionFor("app.a"))
                events += "proxy"
            },
        )
        assertEquals(emptyList(), events, "not at construction")

        registry.getSessionContext("app.a")
        registry.getSessionContext("app.b")
        registry.getSessionContext("app.a", "another-pid")

        assertEquals(
            listOf(
                "proxy",
                "connect app.a", "session app.a",
                "connect app.b", "session app.b",
                "connect app.a", "session app.a",
            ),
            events,
        )
    }

    /**
     * A hook that reaches a session of its own registry on its own thread is a defect of the hook,
     * not of the store, so it is final like any other failure that is not the store's.
     */
    @Test
    fun theInstallPoint_refusesToReachASession_andThatFailureIsFinal() {
        var runs = 0
        lateinit var registry: ClientRegistry
        registry = createRegistry(
            proxyInitialization = {
                runs++
                registry.getSessionContext("from.the.hook")
            },
        )

        val failure = assertFailsWith<IllegalStateException> { registry.getSessionContext("app.a") }
        assertTrue(
            generateSequence<Throwable>(failure) { it.cause }.any { it.message.orEmpty().contains("before any session exists") },
            "the re-entry refusal is the cause: ${failure.message}",
        )
        assertNull(registry.connectionFor("app.a"), "the mint that ran it published nothing")
        assertNull(registry.connectionFor("from.the.hook"))

        assertFailsWith<IllegalStateException> { registry.getSessionContext("app.b") }
        assertEquals(1, runs, "never run again")
    }

    /**
     * A failure that is not the store's is final for the registry: the attempt is thrown away, this
     * lookup and every later one throws, no session is built, and the hook never runs again.
     */
    @Test
    fun aThrowingInstallPoint_isFinal() {
        var runs = 0
        val thrown = IllegalArgumentException("failed")
        val sessions = mutableListOf<String?>()
        val registry = createRegistry(
            initialization = { sessions += clientId },
            proxyInitialization = {
                runs++
                throw thrown
            },
        )

        val first = assertFailsWith<IllegalStateException> { registry.getSessionContext("app.a") }
        assertSame(thrown, first.cause)
        val later = assertFailsWith<IllegalStateException> { registry.getSessionContext("app.b") }
        assertSame(thrown, later.cause, "the same failure, latched")
        assertEquals(1, runs, "never run again")
        assertEquals(emptyList<String?>(), sessions, "no session was built")
        assertNull(registry.connectionFor("app.a"))
    }

    /**
     * A fenced store is for good, so the registry serves sessions without the proxy's work: the
     * attempt is thrown away whole (what it launched ends, what it registered is gone), the fresh
     * proxy has only its relation maintainer, and the hook never runs again.
     */
    @Test
    fun aFencedStoreInTheInstallPoint_servesSessionsWithoutTheProxysWork() = runTest {
        var runs = 0
        lateinit var attempt: ProxyContext
        lateinit var launched: Job
        val installed = object : DataObserver {
            override fun onDataSaved(data: Data, origin: WriteOrigin) {}
            override fun onDataDeleted(dataId: DataId, origin: WriteOrigin) {}
        }
        val registry = createRegistry(
            proxyInitialization = {
                runs++
                attempt = this
                launched = scope.launch { awaitCancellation() }
                observerRegistry.add(installed, ObserverPhase.POLICY)
                throw IllegalStateException("the hook read the store", StoreHandleFenced("fenced"))
            },
        )

        val context = registry.getSessionContext("app.a")
        registry.getSessionContext("app.b")

        assertEquals(1, runs, "never run again")
        assertNotSame(attempt, registry.proxy, "the failed attempt's proxy was replaced")
        assertSame(registry.proxy, context.proxy, "the sessions hold the published proxy")
        assertTrue(launched.isCancelled, "what the attempt launched ended with it")
        assertFalse(registry.proxy.observerRegistry.any { it === installed }, "what it registered is gone")
        assertTrue(
            registry.proxy.observerRegistry.any { it is org.tenshu.core.common.relation.RelationMaintainer },
            "the fresh proxy keeps its relation maintainer",
        )
    }

    /**
     * A refusal that may lift is thrown to the caller as the store's own, the attempt is thrown
     * away whole, and the next lookup tries again on a fresh proxy, where it succeeds.
     */
    @Test
    fun aRetryableRefusalInTheInstallPoint_isThrown_andTheNextLookupTriesAgainOnAFreshProxy() = runTest {
        var runs = 0
        val refused = NotNow()
        val attempts = mutableListOf<ProxyContext>()
        val launched = mutableListOf<Job>()
        val installed = mutableListOf<DataObserver>()
        val registry = createRegistry(
            proxyInitialization = {
                runs++
                attempts += this
                launched += scope.launch { awaitCancellation() }
                val observer = object : DataObserver {
                    override fun onDataSaved(data: Data, origin: WriteOrigin) {}
                    override fun onDataDeleted(dataId: DataId, origin: WriteOrigin) {}
                }
                installed += observer
                observerRegistry.add(observer, ObserverPhase.POLICY)
                if (runs == 1) throw refused
            },
        )

        assertSame(refused, assertFails { registry.getSessionContext("app.a") }, "the store's own refusal")
        assertNull(registry.connectionFor("app.a"), "no session was built")
        assertTrue(launched[0].isCancelled, "what the failed attempt launched ended with it")

        val context = registry.getSessionContext("app.a")
        assertEquals(2, runs, "tried again, once")
        assertNotSame(attempts[0], attempts[1], "on a fresh proxy")
        assertSame(attempts[1], registry.proxy)
        assertSame(registry.proxy, context.proxy)
        assertFalse(registry.proxy.observerRegistry.any { it === installed[0] }, "nothing of the failed attempt")
        assertTrue(registry.proxy.observerRegistry.any { it === installed[1] })
        assertFalse(launched[1].isCancelled)

        registry.getSessionContext("app.b")
        assertEquals(2, runs)
        registry.shutdown()
    }

    private class NotNow : RuntimeException("the access was deferred"), RetryableStoreRefusal

    // --- the proxy caller -------------------------------------------------------------------

    @Test
    fun theProxyCaller_isNoAppsSession() {
        val registry = createRegistry()
        val sessionHookRuns = mutableListOf<String?>()
        val withHook = createRegistry(initialization = { sessionHookRuns += clientId })
        val caller = registry.proxy.caller

        assertSame(caller, registry.proxy.caller, "one per proxy")
        assertEquals(ClientRegistry.SYSTEM_CLIENT_ID, caller.clientId)
        assertNull(caller.session, "the proxy caller has no session")
        assertSame(registry.proxy.scope, caller.sessionScope)
        assertIs<SystemClientConnection>(caller.clientConnection)
        assertNull(registry.connectionFor(ClientRegistry.SYSTEM_CLIENT_ID), "not listed among clients")

        withHook.proxy.caller
        assertEquals(emptyList<String?>(), sessionHookRuns, "no session hook runs on it")
        withHook.getSessionContext("app.a")
        assertEquals(listOf<String?>("app.a"), sessionHookRuns)
    }

    @Test
    fun anOperation_executesOnTheProxyCaller_whoseFailuresTheProcessWideRecorderRecords() = runTest {
        val recorded = mutableListOf<String>()
        val seen = mutableListOf<SessionContext>()
        var fail = false
        val schemaRegistry = createCoreTestRegistry().apply {
            registerConfig(tModule { operation(interfaceClass = Operation::class, protocolSchema = opSchema) })
        }
        val registry = createRegistry(
            schemaRegistry = schemaRegistry,
            implementationFactory = { id -> if (id == OP_ID) recordingImpl(seen) { fail } else null },
            errorEventRecorder = { _, operationId, _ -> recorded += operationId },
        )
        val caller = registry.proxy.caller
        val task = listOf<Data>(OperationDto(params = emptyMap(), schema = opSchema)).toTList(registry.baseContext)

        assertIs<TResult.Success<*>>(LocalTaskExecutor(caller).executeAsync(task))
        val ranOn = seen.single()
        assertSame(registry.proxy, ranOn.proxy)
        assertNull(ranOn.session)
        assertEquals(ClientRegistry.SYSTEM_CLIENT_ID, ranOn.clientId)
        assertEquals(0, registry.clientStreamCount.value, "not counted")

        fail = true
        assertIs<TResult.Failure<*>>(LocalTaskExecutor(caller).executeAsync(task))
        assertEquals(listOf(OP_ID), recorded)
    }

    @Test
    fun theProxyCaller_failsLoudlyOnceTheGraphHasEnded() = runTest {
        val registry = createRegistry(
            implementationFactory = { id -> if (id == OP_ID) recordingImpl(mutableListOf()) { false } else null },
            schemaRegistry = createCoreTestRegistry().apply {
                registerConfig(tModule { operation(interfaceClass = Operation::class, protocolSchema = opSchema) })
            },
        )
        val caller = registry.proxy.caller
        registry.getSessionContext("app.a")
        registry.unregisterClient("app.a")
        val task = listOf<Data>(OperationDto(params = emptyMap(), schema = opSchema)).toTList(registry.baseContext)
        assertIs<TResult.Success<*>>(LocalTaskExecutor(caller).executeAsync(task), "an app's end is not the graph's")

        registry.shutdown()
        val failure = assertIs<TResult.Failure<*>>(LocalTaskExecutor(caller).executeAsync(task))
        assertTrue(
            (failure.error as InternalError).internalDetail?.get().orEmpty().contains("torn down"),
            "the dead-scope guard reads the proxy scope",
        )
    }

    // --- fixtures ---------------------------------------------------------------------------

    private val opSchema = operation(id = OP_ID, traits = listOf(TerminalOperation.Schema))

    private fun recordingImpl(seen: MutableList<SessionContext>, fail: () -> Boolean) =
        object : AsyncOperationImplementation {
            @Suppress("UNCHECKED_CAST")
            override suspend fun <T : Data?> execute(
                sessionContext: SessionContext,
                operationContext: OperationContext?,
                implementationFactory: OperationImplementationFactory,
                caller: Any?,
                params: Map<String, Data>?,
            ): T {
                seen += sessionContext
                if (fail()) throw TenshuException(InternalErrorDto(internalDetail = "refused"))
                return null as T
            }
        }

    private fun silentConnection() = object : ClientConnection {
        override fun init() {}
        override fun send(data: Data) {}
        override fun destroy() {}
    }

    private fun orphanContext(registry: ClientRegistry, scope: CoroutineScope, clientId: String?) = SessionContext(
        context = registry.baseContext,
        database = registry.proxy.database,
        traitResolver = registry.traitResolver,
        implementationFactory = registry.implementationFactory,
        clientConnection = silentConnection(),
        pureOperationRunner = registry.pureOperationRunner,
        materializer = registry.materializer,
        sessionScope = scope,
        clientId = clientId,
    )

    private fun createRegistry(
        schemaRegistry: SchemaRegistry = createCoreTestRegistry(),
        serviceScope: CoroutineScope? = null,
        connectionFactory: (String) -> ClientConnection = { silentConnection() },
        implementationFactory: OperationImplementationFactory = OperationImplementationFactory { null },
        errorEventRecorder: ErrorEventRecorder? = null,
        initialization: SessionContext.() -> Unit = {},
        proxyInitialization: ProxyContext.() -> Unit = {},
    ): ClientRegistry {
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
                    onRemoved: (DataId, WriteOrigin) -> Unit,
                ): Long = 0L

                override fun removeArrayListener(handle: Long) {}
                override fun <R> transaction(block: () -> R): R = block()
            },
            traitResolver = tContext.traitResolver(),
            implementationFactory = implementationFactory,
            clientConnectionFactory = connectionFactory,
            materializer = CallstackMaterializer(schemaRegistry, tContext),
            pureOperationRunner = tContext.components[PureOperationRunner.ID] as PureOperationRunner,
            baseContext = tContext,
            serviceScope = serviceScope,
            errorEventRecorder = errorEventRecorder,
            initialization = initialization,
            proxyInitialization = proxyInitialization,
        )
    }

    private companion object {
        const val OP_ID = "proxy-context-test/op"
        const val LATE_ELEMENT = "proxy-context-test/late-element"
        const val LATE_RELATION = "proxy-context-test/late-relation"
    }
}
