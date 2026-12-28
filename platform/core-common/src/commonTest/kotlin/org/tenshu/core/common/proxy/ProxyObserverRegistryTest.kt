package org.tenshu.core.common.proxy

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.assertFailsWith
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import org.tenshu.core.Data
import org.tenshu.core.common.SyntheticTestData
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.relation.RelationMaintainer
import org.tenshu.core.common.relation.installRelationMaintainer
import org.tenshu.core.entity.DataId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * `core-session-proxy-context.md` §2: the proxy's [ObserverRegistry] is the only one, and every
 * context of the proxy dispatches it.
 *
 * ⚠⚠ The invariant under test: a save reaches each observer exactly once, whichever context it
 * was made through (two app sessions, a per-request context of one, the proxy caller, an ingest
 * write). A context has no registry of its own, so no save can reach a second copy through one.
 */
class ProxyObserverRegistryTest {

    private val proxy = TestProxy(schemaRegistry = createSyntheticTestRegistry())
    private val sessionA = proxy.clientRegistry.getSessionContext("app.a")
    private val sessionB = proxy.clientRegistry.getSessionContext("app.b")
    private val store = proxy.clientRegistry.proxy

    private fun item(name: String, value: Long = 1): SyntheticTestData =
        SyntheticTestData.Factory.create(proxy.tContext, name, value)

    private fun idOf(name: String): DataId = DataId.StringDataId.create(proxy.tContext, SyntheticTestData.ID, name)

    // --- every save reaches a store-wide observer once -----------------------------------------

    @Test
    fun aSaveThroughEitherSessionThroughTheCallerOrByIngest_reachesAProxyObserverOnce() {
        val counter = Recorder("proxy")
        store.observerRegistry.add(counter)

        val scope = CoroutineScope(Job())
        try {
            sessionA.saveData(item("a"))
            sessionB.saveData(item("b"))
            sessionA.withEvaluationScope(scope).saveData(item("a-request"))
            store.caller.saveData(item("caller"))
            // An ingest-origin write. Real ingest saves through the context that built the engine,
            // a session like the two above, until SC3 moves it to the proxy caller.
            store.caller.saveData(item("ingest"), WriteOrigin.SYNC_INGEST)
        } finally {
            scope.cancel()
        }

        assertEquals(listOf("a", "b", "a-request", "caller", "ingest"), counter.saved)
    }

    @Test
    fun aDeleteThroughAnyContext_reachesAProxyObserverOnce_beforeAndAfter() {
        val counter = Recorder("proxy")
        store.observerRegistry.add(counter)
        for (name in listOf("a", "b", "caller")) sessionA.saveData(item(name))
        counter.events.clear()

        sessionA.deleteData(idOf("a"))
        sessionB.deleteData(idOf("b"))
        store.caller.deleteData(idOf("caller"), WriteOrigin.SYNC_INGEST)

        assertEquals(
            listOf("before:a", "deleted:a", "before:b", "deleted:b", "before:caller", "deleted:caller"),
            counter.events,
        )
    }

    // --- §2's pinned order --------------------------------------------------------------------

    @Test
    fun dispatchOrder_isByPhase_thenRegistrationOrder_whateverTheRegistrationOrder() {
        val order = mutableListOf<String>()
        // Registered in the worst order on purpose: policy first, relation maintenance last.
        store.observerRegistry.add(Recorder("policy-1", order), ObserverPhase.POLICY)
        store.observerRegistry.add(Recorder("sync-core", order), ObserverPhase.SYNC_CORE)
        store.observerRegistry.add(Recorder("policy-2", order))
        store.observerRegistry.add(Recorder("relations", order), ObserverPhase.RELATION_MAINTENANCE)

        sessionA.saveData(item("x"))
        assertEquals(
            listOf("relations", "sync-core", "policy-1", "policy-2"),
            order.map { it.substringBefore(':') },
            "save dispatch order",
        )
        assertTrue(store.observerRegistry.snapshot().first() is RelationMaintainer, "the install point's copy is first")

        order.clear()
        sessionA.deleteData(idOf("x"))
        val inOrder = listOf("relations", "sync-core", "policy-1", "policy-2")
        assertEquals(
            inOrder.map { "$it:before" } + inOrder.map { "$it:deleted" },
            order,
            "delete dispatch order: every observer's before, the delete, every observer's after",
        )
    }

    // --- the lane is decided once, for every lane-aware observer -------------------------------

    @Test
    fun aLaneOneObserverRefuses_isRefusedForEveryOther() {
        val refusing = LaneRecorder(admits = false)
        val admitting = LaneRecorder(admits = true)
        store.observerRegistry.add(refusing, ObserverPhase.SYNC_CORE)
        store.observerRegistry.add(admitting)

        sessionA.saveData(item("x"), syncLaneId = "lane-1")

        assertEquals(listOf<String?>(null), refusing.lanes)
        assertEquals(listOf<String?>(null), admitting.lanes, "an observer must not stage what another refused")
    }

    @Test
    fun aLaneAllAdmit_reachesEach_andEachGetsItsOwnToken() {
        val first = LaneRecorder(admits = true, token = "first-token")
        val second = LaneRecorder(admits = true, token = "second-token")
        store.observerRegistry.add(first, ObserverPhase.SYNC_CORE)
        store.observerRegistry.add(second)

        sessionA.saveData(item("x"), syncLaneId = "lane-1")

        assertEquals(listOf<String?>("lane-1"), first.lanes)
        assertEquals(listOf<String?>("lane-1"), second.lanes)
        assertEquals(listOf<Any?>("first-token"), first.tokens)
        assertEquals(listOf<Any?>("second-token"), second.tokens)
        assertEquals(1, first.asked, "each lane-aware observer is asked once per save")
        assertEquals(1, second.asked)
    }

    // --- SC-D3: the save's session, through the whole lane-aware contract ----------------------

    @Test
    fun theSavingSession_reachesPrepareLaneAndDispatch_asTheSessionNotTheContext() {
        val observer = LaneRecorder(admits = true)
        store.observerRegistry.add(observer, ObserverPhase.SYNC_CORE)
        val requests = CoroutineScope(Job())
        try {
            val first = sessionA.withEvaluationScope(requests)
            val second = sessionA.withEvaluationScope(requests)
            assertTrue(first !== second, "each request is a context of its own")
            first.saveData(item("first"), syncLaneId = "lane-1")
            second.saveData(item("second"), syncLaneId = "lane-1")
            sessionB.saveData(item("b"), syncLaneId = "lane-1")
            store.caller.saveData(item("caller"), syncLaneId = "lane-1")
        } finally {
            requests.cancel()
        }

        val a = assertNotNullSession(sessionA.session)
        val b = assertNotNullSession(sessionB.session)
        assertEquals(
            listOf(Triple(a, a, a), Triple(a, a, a), Triple(b, b, b), Triple<Session?, Session?, Session?>(null, null, null)),
            observer.sources,
            "every hook of a save is handed the one Session of its session, and none for the proxy caller",
        )
    }

    @Test
    fun aSaveWithNoLane_stillCarriesItsSession_toPrepareAndDispatch() {
        val observer = LaneRecorder(admits = true)
        store.observerRegistry.add(observer, ObserverPhase.SYNC_CORE)

        sessionB.saveData(item("x"))

        val b = assertNotNullSession(sessionB.session)
        assertEquals(listOf(Triple<Session?, Session?, Session?>(null, b, b)), observer.sources, "no lane: nothing to admit, the rest carries B")
    }

    private fun assertNotNullSession(session: Session?): Session = requireNotNull(session) { "a minted session has a Session" }

    // --- wantsSaveOutcome ---------------------------------------------------------------------

    @Test
    fun anObserverWantingTheOutcome_isToldARedundantSave_whicheverSessionMadeIt() {
        val outcome = OutcomeRecorder()
        store.observerRegistry.add(outcome)

        sessionB.saveData(item("x"))
        sessionA.saveData(item("x"))

        assertEquals(listOf(false, true), outcome.redundant)
    }

    // --- cascade drains ----------------------------------------------------------------------

    @Test
    fun aLargeDelete_drainsEveryCascadeInSlices() {
        val first = Cascade(rows = 7)
        val second = Cascade(rows = 5)
        store.observerRegistry.add(first)
        store.observerRegistry.add(second)

        sessionA.drainDeleteCascade(idOf("folder"), sliceRows = 3)

        assertEquals(0, first.rows)
        assertEquals(0, second.rows)
        assertEquals(listOf(3, 3, 3), first.slices, "in slices of at most sliceRows, until one comes back short")
        assertEquals(listOf(3, 3), second.slices)
    }

    @Test
    fun oneSlice_spendsOneBudgetAcrossTheCascades_inDispatchOrder() {
        val first = Cascade(rows = 3)
        val second = Cascade(rows = 3)
        store.observerRegistry.add(first)
        store.observerRegistry.add(second)

        val used = sessionA.drainDeleteCascadeSlice(idOf("folder"), WriteOrigin.USER, maxRows = 4)

        assertEquals(4, used)
        assertEquals(0, first.rows)
        assertEquals(2, second.rows, "the second cascade got what the first left of the budget")
    }

    // --- one registry, by construction -------------------------------------------------------

    @Test
    fun theRelationMaintainer_isOneCopy_whicheverContextInstallsIt() {
        sessionA.installRelationMaintainer()
        sessionB.installRelationMaintainer()
        store.caller.installRelationMaintainer()

        assertEquals(1, store.observerRegistry.snapshot().count { it is RelationMaintainer })
    }

    /**
     * Every context of the proxy (each session, a per-request context of one, the proxy caller)
     * reaches observers only through the proxy's registry, so an observer registered anywhere is
     * on the one registry every write dispatches.
     */
    @Test
    fun everyContext_dispatchesTheProxysOneRegistry() {
        val requests = CoroutineScope(Job())
        try {
            val contexts = listOf(sessionA, sessionB, sessionA.withEvaluationScope(requests), store.caller)
            for (context in contexts) {
                assertSame(store, context.proxy, "${context.clientId} is on another proxy")
            }
        } finally {
            requests.cancel()
        }
    }

    /** One instance registered twice would see every write twice; the registry refuses it. */
    @Test
    fun anObserverAlreadyRegistered_isRefused() {
        val storeWide = Recorder("store-wide")
        store.observerRegistry.add(storeWide)

        assertFailsWith<IllegalArgumentException> { store.observerRegistry.add(storeWide, ObserverPhase.SYNC_CORE) }

        sessionA.saveData(item("once"))
        assertEquals(listOf("once"), storeWide.saved)
    }

    @Test
    fun aDestroyedSession_leavesTheStoreWideObservers() {
        val counter = Recorder("proxy")
        store.observerRegistry.add(counter)

        sessionA.destroy()
        sessionB.saveData(item("after"))

        assertEquals(listOf("after"), counter.saved)
    }

    @Test
    fun aContextBuiltOutsideARegistry_hasAPrivateProxy_thatItsDestroyDisposes() {
        val context = proxy.clientRegistry.let { registry ->
            SessionContext(
                context = registry.baseContext,
                database = registry.proxy.database,
                traitResolver = registry.traitResolver,
                implementationFactory = registry.implementationFactory,
                clientConnection = SystemClientConnection(),
                pureOperationRunner = registry.pureOperationRunner,
                materializer = registry.materializer,
                sessionScope = CoroutineScope(Job()),
            )
        }
        val counter = Recorder("private")
        context.proxy.observerRegistry.add(counter)
        context.saveData(item("x"))
        assertEquals(listOf("x"), counter.saved)

        context.destroy()

        assertTrue(context.proxy.observerRegistry.snapshot().isEmpty())
        assertNull(store.observerRegistry.snapshot().firstOrNull { it === counter }, "the registry's proxy is untouched")
    }

    @Test
    fun aStoreWideObserverWithALifetime_leavesWhenItsJobCompletes_andNotBefore() {
        val engine = Job()
        val counter = Recorder("engine-scoped")
        store.addStoreWideObserver(counter, ObserverPhase.SYNC_CORE, CoroutineScope(engine))

        sessionA.saveData(item("while-running"))
        engine.cancel()
        sessionA.saveData(item("after"))

        assertEquals(listOf("while-running"), counter.saved)
        assertTrue(store.observerRegistry.snapshot().none { it === counter })
    }

    /**
     * ⚠⚠ Off the registry when its lifetime is CANCELLED, not when its Job completes: a cancelled
     * engine is dead to the rebuild gate at once (`SyncEngine.isAlive` is `scope.isActive`), while
     * its Job completes only once its children have unwound. A rebuild in that window must not find
     * the dead engine's copy still registered beside its own.
     */
    @Test
    fun aStoreWideObserverLeavesWhenItsLifetimeIsCancelled_whileAChildIsStillUnwinding() {
        val engine = Job()
        val unwinding = CompletableDeferred<Unit>()
        CoroutineScope(engine).launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable) { unwinding.await() }
        }
        val counter = Recorder("engine-scoped")
        store.addStoreWideObserver(counter, ObserverPhase.SYNC_CORE, CoroutineScope(engine))

        engine.cancel()
        assertTrue(!engine.isCompleted, "the fixture must hold the lifetime's Job open")
        sessionA.saveData(item("after-cancel"))

        assertTrue(store.observerRegistry.snapshot().none { it === counter }, "still registered after its lifetime was cancelled")
        assertTrue(counter.saved.isEmpty())
        unwinding.complete(Unit)
    }

    @Test
    fun aLifetimeWithNoJob_isRefused() {
        assertFailsWith<IllegalArgumentException> {
            // `CoroutineScope(…)` would add a Job of its own; `GlobalScope` is the production shape.
            val jobless = object : CoroutineScope { override val coroutineContext = EmptyCoroutineContext }
            store.addStoreWideObserver(Recorder("never removed"), ObserverPhase.SYNC_CORE, jobless)
        }
    }

    @Test
    fun addIfAbsent_addsOne_andReturnsTheOneThere() {
        val registry = ObserverRegistry()
        val first = registry.addIfAbsent(ObserverPhase.POLICY, { it is Recorder }) { Recorder("first") }
        val second = registry.addIfAbsent(ObserverPhase.POLICY, { it is Recorder }) { Recorder("second") }

        assertSame(first, second)
        assertEquals(1, registry.snapshot().size)
        registry.remove(first)
        assertTrue(registry.snapshot().isEmpty())
    }

    // --- fixtures -----------------------------------------------------------------------------

    private class Recorder(
        val name: String,
        private val order: MutableList<String>? = null,
    ) : DataObserver {
        val events = mutableListOf<String>()
        val saved get() = events.filter { !it.startsWith("before:") && !it.startsWith("deleted:") }

        override fun onDataSaved(data: Data, origin: WriteOrigin) {
            events += nameOf(data)
            order?.add("$name:saved")
        }

        override fun beforeDataDeleted(dataId: DataId, origin: WriteOrigin) {
            events += "before:${keyOf(dataId)}"
            order?.add("$name:before")
        }

        override fun onDataDeleted(dataId: DataId, origin: WriteOrigin) {
            events += "deleted:${keyOf(dataId)}"
            order?.add("$name:deleted")
        }
    }

    private class LaneRecorder(private val admits: Boolean, private val token: Any? = null) : LaneAwareDataObserver {
        val lanes = mutableListOf<String?>()
        val tokens = mutableListOf<Any?>()
        var asked = 0

        /** Per save, the source each of the three hooks was handed: (admit, prepare, dispatch). */
        val sources = mutableListOf<Triple<Session?, Session?, Session?>>()
        private var admittedSource: Session? = null
        private var preparedSource: Session? = null

        override fun admitsToLane(data: Data, origin: WriteOrigin, syncLaneId: String, source: Session?): Boolean {
            asked++
            admittedSource = source
            return admits
        }

        override fun prepareSave(data: Data, origin: WriteOrigin, source: Session?): Any? {
            preparedSource = source
            return token
        }

        override fun onDataSaved(data: Data, origin: WriteOrigin, syncLaneId: String?) {
            lanes += syncLaneId
        }

        override fun onDataSaved(data: Data, origin: WriteOrigin, syncLaneId: String?, prepared: Any?, source: Session?) {
            lanes += syncLaneId
            tokens += prepared
            sources += Triple(admittedSource, preparedSource, source)
            admittedSource = null
            preparedSource = null
        }

        override fun onDataDeleted(dataId: DataId, origin: WriteOrigin) = Unit
    }

    private class OutcomeRecorder : SaveOutcomeAwareDataObserver {
        val redundant = mutableListOf<Boolean>()

        override fun onDataSaved(data: Data, origin: WriteOrigin, redundant: Boolean) {
            this.redundant += redundant
        }

        override fun onDataDeleted(dataId: DataId, origin: WriteOrigin) = Unit
    }

    private class Cascade(var rows: Int) : DataObserver, StagedDeleteCascade {
        val slices = mutableListOf<Int>()

        override fun drainAhead(dataId: DataId, origin: WriteOrigin, maxRows: Int, deadline: kotlin.time.TimeMark?): Int {
            val n = minOf(rows, maxRows)
            rows -= n
            slices += maxRows
            return n
        }

        override fun onDataSaved(data: Data, origin: WriteOrigin) = Unit
        override fun onDataDeleted(dataId: DataId, origin: WriteOrigin) = Unit
    }

    private companion object {
        fun nameOf(data: Data): String = (data as SyntheticTestData).name.get()
        fun keyOf(dataId: DataId): String = (dataId as DataId.StringDataId).keyValue.get()
    }
}
