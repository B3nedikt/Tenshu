package org.tenshu.core.common.proxy

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import org.tenshu.core.BackgroundScopeProvider
import org.tenshu.core.Data
import org.tenshu.core.PureOperationRunner
import org.tenshu.core.TResult
import org.tenshu.core.TString
import org.tenshu.core.TenshuException
import org.tenshu.core.common.impl.InternalErrorDto
import org.tenshu.core.collection.list.TList
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.proxy.executor.PureOperationImplementation
import org.tenshu.core.common.proxy.executor.SyncOperationImplementation
import org.tenshu.core.core.TComponent
import org.tenshu.core.core.TContext
import org.tenshu.core.core.schemaProvider
import org.tenshu.core.common.schema.requireGenericSlotsWithinBounds
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.DataIdProvider
import org.tenshu.core.entity.Entity
import org.tenshu.core.id
import org.tenshu.core.number.TInteger
import org.tenshu.core.reference.DynamicPropertyTypeReference
import org.tenshu.core.reference.PropertyTypeReference
import org.tenshu.core.reference.Reference
import org.tenshu.core.reference.ServiceTypeReference
import org.tenshu.core.schema.OperationSchema
import org.tenshu.core.trait.TraitResolver
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.tenshu.core.collection.list.toList
import org.tenshu.core.schema.isSubtypeOf
import org.tenshu.core.trait.isBackground
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * SessionContext is the core of the Platform logic on the proxy side.
 * It manages:
 * - Data retrieval and storage via [Database].
 * - Trait resolution and execution via [TraitResolver].
 * - Operation execution using implementations from [OperationImplementationFactory].
 * - Navigation through the protocol graph (services, entities, lists, properties).
 * - Reactive streaming of list updates to [ClientConnection].
 */
class SessionContext(
    /**
     * What this context shares with every other context of its proxy graph (`core-session-proxy-context.md`
     * SC-D1): the store, the base [TContext], the resolvers and runners. One per [ClientRegistry]
     * ([ClientRegistry.proxy]); a context built outside a registry has a private one. The members
     * below that moved there ([context], [database], [traitResolver], [implementationFactory],
     * [pureOperationRunner], [materializer], [schemaProvider], [relationRegistry]) are forwarded.
     */
    val proxy: ProxyContext,
    val clientConnection: ClientConnection,
    val sessionScope: CoroutineScope,
    /**
     * The app session this context serves, shared by [withEvaluationScope] with every per-request
     * context of it, so it is the key for per-session state (see [Session]). `null` for the proxy
     * caller ([ProxyContext.caller]) and for a context built outside a registry without a client id.
     */
    val session: Session? = null,
    val referenceResolver: ReferenceResolver = ReferenceResolverImpl(proxy.context, proxy.database, proxy.materializer),
    /**
     * Owns per-stream listener state — which `ArrayDatabaseReference`s have
     * listeners, which stream IDs are subscribed to which references, and what
     * items each stream has most recently emitted. Shared by [withEvaluationScope]
     * across per-request contexts derived from the same session: stream lifecycle
     * (start, listener-fire, end) crosses request boundaries, so the backing maps
     * cannot live on a per-request context.
     */
    val streamRegistry: StreamRegistry = StreamRegistry(),
    /**
     * Per-session schema-announce state (`core-schema-evolution.md` §6.4),
     * written by `AnnounceSessionImplementation`. Shared by
     * [withEvaluationScope] like [streamRegistry]: the
     * announce op executes on a per-request context, but the admitted vector
     * is a property of the session.
     */
    val sessionAnnouncement: SessionAnnouncement = SessionAnnouncement(),
    /**
     * Who this session belongs to — the identity the transport *attested*, never one the
     * client stated: the calling package on Android (`Binder.getCallingUid()` →
     * `PackageManager`), the peer's code-signing identifier on desktop, the proxy's own
     * package for the in-process client, [ClientRegistry.SYSTEM_CLIENT_ID] for the system
     * session and for the proxy caller ([ProxyContext.caller], told apart by its `null`
     * [session]). `null` only for a context minted outside [ClientRegistry] (tests, in-process
     * fixtures).
     *
     * Carried on the context so a proxy-side implementation can scope per-client state to
     * the caller it is running for. First consumer: the Android upload path, whose
     * `ParcelFileDescriptor` cache is one process-wide map that every Binder client writes
     * into — without an identity to key on, one client could seed or overwrite the entry
     * another was about to upload under. Shared by [withEvaluationScope] like the rest of
     * the session-scoped state.
     */
    val clientId: String? = null,
    val evaluationScope: CoroutineScope? = null,
    /**
     * Phase L2 (docs/proposals/core-background-processing.md §8). When `true`,
     * an `AsyncOperationImplementation` whose schema carries
     * [org.tenshu.core.trait.BackgroundOperation] runs as an *awaited*
     * [AsyncReference] on [evaluationScope] (the per-request scope) instead of
     * the legacy detached `sessionScope.launch` + immediate `Success(null)`.
     * That keeps the work inside `requestJob`, so a wire `cancel(taskId)` —
     * which cancels `requestJob` — actually unwinds it, and the real result
     * flows back through the [TaskHandle]. Set only by `ProxyGateway.call`
     * when the request carried a client-minted task id; the legacy
     * fire-and-forget path (e.g. `StartPairing` via `asTaskInteractor`, polled
     * by the pairing wizard) is unchanged until the §7.5 migration.
     */
    val runBackgroundInRequestScope: Boolean = false,
    /**
     * Task-scoped sync lane (TS-3, `core-task-composite.md` §5): the task id
     * the current request rode in on (the Phase-L2 cancellable envelope's
     * client-minted id), threaded here by `ProxyGateway.call` via
     * [withEvaluationScope]. [saveData] falls back to it when the caller
     * passes no explicit `syncLaneId`, so a constituent op running under
     * `withTask` joins the task's sync lane with **zero op changes**. Safe
     * for non-task cancellable calls (e.g. `AwaitPairing`): `SyncObserver`
     * only stages into lanes that were **explicitly opened** by
     * `RegisterTask` — an unopened lane id falls through to the ordinary
     * per-save path.
     */
    val requestSyncLaneId: String? = null,
    /**
     * Set only on the per-request context of a **cancellable read** (`ProxyGateway` with a read id,
     * `LocalTaskExecutor.executeAsyncCancellableRead`): the row seams below ([getArrayData],
     * [getArrayDataWindow], [resolveList]) and `evaluateCallstack`'s step loop call its
     * [RequestCancellation.checkpoint], so an abandoned read stops walking instead of finishing in
     * the dark (`core-background-processing.md` §6.2.1). `null` everywhere else — no check, no cost.
     */
    val requestCancellation: RequestCancellation? = null,
    /**
     * Phase 5 of `docs/proposals/core-error-channel.md`: proxy-side diagnostic
     * recorder, invoked by [LocalTaskExecutor]'s catch-all whenever an
     * exception escapes an op body (typed [org.tenshu.core.TenshuException]
     * or an unexpected `Throwable`). `null` when no `:logging-service-proxy`
     * is wired (test harnesses, JS in-process runtime); production wires a
     * real [ErrorEventRecorder] in `PlatformProxyModule` post-construction
     * (the recorder needs `this` `SessionContext` to save into the realm,
     * so it can't be constructor-supplied without a two-pass dance).
     */
    var errorEventRecorder: ErrorEventRecorder? = null,
    private val initialization: SessionContext.() -> Unit = {},
) : TContext {

    /**
     * A context built outside a [ClientRegistry] (test fixtures): the same parameters as ever, over
     * a [ProxyContext] of its own whose scope is [sessionScope], the only lifetime such a context
     * has. It gets a [Session] when it is given a [clientId].
     */
    constructor(
        context: TContext,
        database: Database,
        traitResolver: TraitResolver,
        implementationFactory: OperationImplementationFactory,
        clientConnection: ClientConnection,
        pureOperationRunner: PureOperationRunner,
        materializer: CallstackMaterializer,
        sessionScope: CoroutineScope,
        referenceResolver: ReferenceResolver = ReferenceResolverImpl(context, database, materializer),
        streamRegistry: StreamRegistry = StreamRegistry(),
        sessionAnnouncement: SessionAnnouncement = SessionAnnouncement(),
        clientId: String? = null,
        evaluationScope: CoroutineScope? = null,
        runBackgroundInRequestScope: Boolean = false,
        requestSyncLaneId: String? = null,
        requestCancellation: RequestCancellation? = null,
        errorEventRecorder: ErrorEventRecorder? = null,
        initialization: SessionContext.() -> Unit = {},
    ) : this(
        proxy = ProxyContext(
            context = context,
            database = database,
            traitResolver = traitResolver,
            implementationFactory = implementationFactory,
            pureOperationRunner = pureOperationRunner,
            materializer = materializer,
            scope = sessionScope,
            errorEventRecorder = errorEventRecorder,
            ownedByOneContext = true,
        ),
        clientConnection = clientConnection,
        sessionScope = sessionScope,
        session = clientId?.let(::Session),
        referenceResolver = referenceResolver,
        streamRegistry = streamRegistry,
        sessionAnnouncement = sessionAnnouncement,
        clientId = clientId,
        evaluationScope = evaluationScope,
        runBackgroundInRequestScope = runBackgroundInRequestScope,
        requestSyncLaneId = requestSyncLaneId,
        requestCancellation = requestCancellation,
        errorEventRecorder = errorEventRecorder,
        initialization = initialization,
    )

    init {
        require(session == null || session.clientId == clientId) {
            "A context's session belongs to '${session?.clientId}', but the context to '$clientId'"
        }
    }

    val context: TContext get() = proxy.context
    val database: Database get() = proxy.database
    val traitResolver: TraitResolver get() = proxy.traitResolver
    val implementationFactory: OperationImplementationFactory get() = proxy.implementationFactory
    val pureOperationRunner: PureOperationRunner get() = proxy.pureOperationRunner
    val materializer: CallstackMaterializer get() = proxy.materializer

    val schemaProvider get() = proxy.schemaProvider

    /**
     * Every declared relation's [RelationSpec][org.tenshu.core.common.relation.RelationSpec],
     * indexed (`core-relation-system.md` §9.2). The one place a relation's
     * `ArrayDatabaseReference` is derived, so a **reader** and the
     * [RelationMaintainer][org.tenshu.core.common.relation.RelationMaintainer]
     * that writes the same array cannot disagree about `isEntity` or
     * `elementSchemaId` — the D4 duplication. Reach it through
     * [relationReference][org.tenshu.core.common.relation.relationReference]
     * rather than hand-building the reference.
     *
     * One per schema generation, on the [proxy]: a module registered later is seen.
     */
    val relationRegistry: org.tenshu.core.common.relation.RelationRegistry
        get() = proxy.relationRegistry

    override val components: Map<String, TComponent> by lazy {
        val base = context.components
        base + (BackgroundScopeProvider.ID to object : BackgroundScopeProvider {
            override val serviceScope: CoroutineScope = this@SessionContext.sessionScope
        })
    }

    private var initializationRan = false

    fun init() {
        clientConnection.init()
    }

    /**
     * Runs the session's `initialization` hook: what is genuinely this session's (its part in the
     * proxy's sync engine, the error recorder it reports through). The proxy's own work (service
     * wiring, the sync engine, schedules, holders) is the registry's `proxyInitialization`, which
     * has returned before any session is built (`core-session-proxy-context.md` SC-D6).
     *
     * Deliberately **not** run from the constructor. The hook starts background
     * work that re-enters [ClientRegistry.getSessionContext] for the *same*
     * clientId — the in-process `SessionAwareLocalTaskExecutor` path
     * (`sessionProvider = { clientRegistry.getSessionContext(clientId) }`),
     * reached from the schema announce and from any client-side stream the
     * wiring opens. While this context was still inside its constructor it was
     * not yet in the registry's session map, so that re-entry did not find it
     * and minted a *second* session — which ran `initialization` again and
     * re-entered once more. Every session but the last was then dropped from
     * the map (same clientId, copy-on-write overwrite) without its
     * `sessionScope` ever being cancelled, so its scheduler / drain loop /
     * health collector ticked on forever against DI singletons that teardown
     * had already dropped.
     *
     * [ClientRegistry] therefore registers the session **first** and calls this
     * after: the re-entrant lookup now finds and reuses the one true session.
     * Idempotent, so a second call (or a caller that also calls [init]) is a
     * no-op.
     */
    fun runInitialization() {
        if (initializationRan) return
        initializationRan = true
        initialization()
    }

    fun destroy() {
        streamRegistry.clear()
        // A proxy built for this context alone goes with it; a registry's proxy outlives its sessions.
        if (proxy.ownedByOneContext) proxy.observerRegistry.clear()
        clientConnection.destroy()
    }

    /**
     * Deterministic, suspend teardown: stop the session's background work and
     * **wait for it to unwind** before disposing the context. Cancelling
     * [sessionScope] alone is not enough — cancellation is cooperative and
     * asynchronous, so a tick already in flight (e.g. the sync scheduler or the
     * constraint-gate collector, which do synchronous, non-suspending context
     * access like `dataFactory()` between suspension points) can still touch a
     * half-disposed context or a dropped DI singleton after a plain `cancel()`
     * returns. [cancelAndJoin] gives us the missing *join*: it returns only once
     * every coroutine on [sessionScope] (the loops launched there by
     * `initSyncService`, the constraint-gate collector, stream fan-out) has
     * actually completed. Only then do we [destroy].
     *
     * This is why teardown is `suspend`: a cancel-and-join is not expressible
     * via `runBlocking` in `commonMain` (and is impossible on the JS event
     * loop). Callers that cannot suspend keep using the synchronous
     * [ClientRegistry] teardown path; callers that can (tests, app/JS shutdown)
     * route through [ClientRegistry.shutdownAndJoin] to close the teardown race.
     */
    suspend fun quiesce() {
        sessionScope.coroutineContext[Job]?.cancelAndJoin()
        destroy()
    }

    suspend fun setDatabaseListener(
        streamId: Long,
        reference: ArrayDatabaseReference,
        executionStack: List<Data>,
        signalOnly: Boolean = false,
    ): Data? = streamRegistry.setDatabaseListener(
        sessionContext = this,
        streamId = streamId,
        reference = reference,
        executionStack = executionStack,
        signalOnly = signalOnly,
    )

    fun removeDatabaseListener(streamId: Long) {
        streamRegistry.removeDatabaseListener(sessionContext = this, streamId = streamId)
    }

    /**
     * Runs [block] on [sessionScope] as the feeder of the push stream [streamId], ended with that
     * stream ([StreamRegistry.ownStreamJob]): its `EndStream`, a resubscribe of the same id, or the
     * session's end cancels it. ⚠ Started only once bound, so it cannot finish before it is owned.
     * For a stream that stays open; one that ends by itself may still use it.
     */
    fun launchStreamJob(streamId: Long, block: suspend CoroutineScope.() -> Unit): Job =
        sessionScope.launch(start = CoroutineStart.LAZY, block = block).also { job ->
            streamRegistry.ownStreamJob(streamId, job)
            job.start()
        }

    fun withEvaluationScope(
        scope: CoroutineScope,
        runBackgroundInRequestScope: Boolean = false,
        requestSyncLaneId: String? = null,
        requestCancellation: RequestCancellation? = null,
    ): SessionContext {
        return SessionContext(
            // One proxy per graph and one handle per session: a per-request context shares both.
            proxy = proxy,
            clientConnection = clientConnection,
            sessionScope = sessionScope,
            session = session,
            // Share the resolver so its `collectingReferences` scope (set up by
            // `setDatabaseListener` on the parent session) is observable from
            // per-request contexts evaluating the same stream.
            referenceResolver = referenceResolver,
            // Share the stream registry — stream lifecycle (start/listener-fire/end)
            // crosses request boundaries, so the per-stream maps cannot live on a
            // per-request context.
            streamRegistry = streamRegistry,
            // Share the announce state — the announce op executes on a
            // per-request context but records session-scoped state (§6.4).
            sessionAnnouncement = sessionAnnouncement,
            // Forward the session's identity: an operation runs on a per-request context,
            // so a caller-scoped lookup (the Android FD cache) would see `null` without it.
            clientId = clientId,
            evaluationScope = scope,
            runBackgroundInRequestScope = runBackgroundInRequestScope,
            requestSyncLaneId = requestSyncLaneId,
            requestCancellation = requestCancellation,
            // Forward the recorder so per-request contexts (created by
            // `ProxyGateway.call` wrapping the session) keep firing it from
            // the catch-all. Without this, in-flight requests would silently
            // skip diagnostic capture for the duration they're scoped to
            // the per-request context.
            errorEventRecorder = errorEventRecorder,
            initialization = {}, // Don't re-initialize
        )
    }

    /**
     * Reads the contents of an [ArrayDatabaseReference]. **Not** a thin
     * delegate to [Database.getArrayData] — routes through
     * [referenceResolver] so that stream-evaluation scopes
     * ([ReferenceResolver.collectingReferences]) observe every array
     * reference resolved inside the scope. Replacing call sites with
     * `sessionContext.database.getArrayData(...)` would silently break
     * nested-ref discovery in [StreamRegistry.setDatabaseListener]'s
     * `onUpdate` closure.
     *
     * The peer `Database.addToArray` and `removeFromArray` methods are
     * *not* mirrored here — those are pure delegates and call sites use
     * `sessionContext.database.X(...)` directly.
     */
    fun getArrayData(
        reference: ArrayDatabaseReference,
        projection: Projection? = null,
    ): Sequence<Data>? =
        when (val c = requestCancellation) {
            null -> referenceResolver.getArrayData(reference, projection)
            // Into the store too: its read is eager, so the wrapper alone would fire only after it.
            else -> referenceResolver.getArrayData(reference, projection, c::checkpoint)?.checkpointedBy(c)
        }

    /**
     * Windowed variant of [getArrayData] — same routing rule: goes through
     * [referenceResolver] so windowed reads register for stream invalidation
     * exactly like full reads.
     */
    fun getArrayDataWindow(
        reference: ArrayDatabaseReference,
        projection: Projection? = null,
        offset: Int,
        limit: Int,
    ): Sequence<Data>? =
        when (val c = requestCancellation) {
            null -> referenceResolver.getArrayDataWindow(reference, projection, offset, limit)
            else -> referenceResolver.getArrayDataWindow(reference, projection, offset, limit, c::checkpoint)
                ?.checkpointedBy(c)
        }

    /**
     * The array's member hashes without deserialisation — routed through
     * [referenceResolver] so the observed array registers for stream
     * invalidation even when the caller then skips reading it (the by-key
     * search fast path).
     */
    fun getArrayMemberHashes(reference: ArrayDatabaseReference): List<Long>? =
        referenceResolver.getArrayMemberHashes(reference)

    /**
     * Materialises a [CompositeDatabaseReference] — the single-composite analogue
     * of [getArrayData]. Routes through [referenceResolver] for symmetry with the
     * array seam (there is no stream-collector concern for single composites in
     * Phase 1, but the indirection keeps the seam in one place).
     */
    fun getComposite(reference: CompositeDatabaseReference): Data? =
        referenceResolver.getCompositeData(reference)

    fun resolveList(data: Any?): Sequence<Data>? =
        when (val c = requestCancellation) {
            null -> referenceResolver.resolveList(data)
            else -> referenceResolver.resolveList(data, c::checkpoint)?.checkpointedBy(c)
        }

    fun resolveProperty(
        data: Data,
        propertyReference: PropertyTypeReference,
        params: TList<Data>? = null,
    ): Data? = referenceResolver.resolveProperty(this, data, propertyReference, params)

    /** Several properties of one row at once — see [ReferenceResolver.resolveProperties]. */
    fun resolveProperties(
        data: Data,
        propertyReferences: List<PropertyTypeReference>,
    ): List<Data?> = referenceResolver.resolveProperties(this, data, propertyReferences)

    fun resolveDynamicProperty(
        data: Data,
        propertyReference: DynamicPropertyTypeReference,
        params: TList<Data>?,
    ): Data? = referenceResolver.resolveDynamicProperty(this, data, propertyReference, params)

    fun resolveServiceType(
        currentServiceId: String?,
        referencedServiceId: String,
    ): ServiceTypeReference = referenceResolver.resolveServiceType(currentServiceId, referencedServiceId)

    /**
     * Unified resolver for `ServiceDataRelation` — handles both the single-entity
     * case (relation has [DataId.EntityDataId] dataId) and the collection case
     * (relation type is `TList<X>`, no dataId).
     */
    fun resolveServiceData(
        service: ServiceTypeReference,
        ref: Reference,
    ): Data = referenceResolver.resolveServiceData(service, ref)

    /**
     * Phase 4 of `docs/proposals/core-error-channel.md` (Shape A flip): returns
     * `T` directly; typed failure travels as a thrown
     * [org.tenshu.core.TenshuException] up to [LocalTaskExecutor]'s wire-side
     * catch. Background fire-and-forget returns `null` (cast through `T?`).
     * The async path wraps the impl in an [AsyncReference] whose
     * [AsyncReference.asyncCall] resolves to the impl's `Data?` result;
     * unhandled exceptions there propagate the same way.
     */
    @Suppress("UNCHECKED_CAST")
    fun <T : Data?> execute(
        operationId: String,
        caller: Any?,
        params: Map<String, Data>? = null,
        operationContext: OperationContext? = null
    ): T {
        val implementation = implementationFactory(operationId)
            ?: error("No implementation found for operation: $operationId")

        val schema = context.schemaProvider().getSchema(operationId) as? OperationSchema
            ?: error("Schema not found for operation: $operationId")

        return when (implementation) {
            is PureOperationImplementation -> {
                implementation.execute<T>(
                    context = context,
                    implementationFactory = implementationFactory,
                    caller = caller,
                    params = params
                )
            }

            is AsyncOperationImplementation -> {
                // Phase L2: a cancellable request (taskId present →
                // runBackgroundInRequestScope) runs a BackgroundOperation in
                // the request scope and awaits it, like the IoOperation path,
                // so requestJob cancellation reaches it and the result flows
                // back via the TaskHandle. Without a taskId this stays the
                // legacy detached fire-and-forget (StartPairing / pairing).
                if (schema.isBackground() && !runBackgroundInRequestScope) {
                    sessionScope.launch {
                        // `Data?` for the same Kotlin/Native checked-downcast reason as the
                        // awaited branch below — a fire-and-forget op returning nothing must
                        // not blow up the launched coroutine.
                        implementation.execute<Data?>(
                            sessionContext = this@SessionContext,
                            operationContext = operationContext,
                            implementationFactory = implementationFactory,
                            caller = caller,
                            params = params
                        )
                    }
                    null as T
                } else {
                    AsyncReference.create(
                        asyncCall = {
                            val scope =
                                if (evaluationScope?.isActive == true) evaluationScope else sessionScope
                            // A dead session must fail loudly, not silently. `async {}` on a
                            // cancelled scope mints an already-cancelled Deferred whose
                            // `await()` throws CancellationException — which every layer up
                            // (LocalTaskExecutor, viewModelScope) treats as *caller*
                            // cancellation and swallows, so the op appears to hang forever
                            // (the "Registering your realm" incident: ProxyService.onDestroy
                            // quiesced the session while the process lived on).
                            //
                            // ⚠⚠ The liveness question is asked of [sessionScope] SPECIFICALLY,
                            // never of `scope` — the two have opposite lifetimes and only one
                            // of them is an incident. `evaluationScope` is the per-request
                            // scope `LocalTaskExecutor.executeAsyncCancellable` opens with
                            // `coroutineScope { }`; it dies at the end of every request, and
                            // its death is ordinary lifecycle, not teardown. Asking
                            // `!scope.isActive` conflated them, so a request scope dying in
                            // the window between the pre-check and `await()` was reported as
                            // a fatal session teardown — a race the JVM usually wins and
                            // Kotlin/Native consistently loses (it emptied every in-process
                            // reactive read on iOS; see DeadSessionScopeTest). Only the
                            // session's death is a teardown; a request scope ending is just a
                            // cancellation, and it propagates as one.
                            //
                            // Caller cancellation is checked FIRST: during a teardown the
                            // callers riding the same sessionScope are cancelled along with
                            // it, and throwing a non-cancellation exception out of an
                            // already-cancelled coroutine escalates to the uncaught-exception
                            // handler. Only a live caller gets the typed failure.
                            currentCoroutineContext().ensureActive()
                            if (!sessionScope.isActive) throw sessionTornDown()
                            try {
                                // ⚠⚠ `execute<Data?>`, NEVER `execute<Data>`. An op that
                                // returns nothing resolves this to `null`, and on
                                // Kotlin/Native `Deferred<Data>.await()` emits a CHECKED
                                // downcast (`kotlin.native.internal.downcast`) that throws
                                // NullPointerException on it. The JVM erases the same cast,
                                // so this was invisible there while it failed EVERY void
                                // async op on iOS route-1 — a write reported `error/internal`
                                // and the reads that followed were correctly empty, which
                                // reads like a sync bug and is not one.
                                scope.async {
                                    implementation.execute<Data?>(
                                        sessionContext = this@SessionContext,
                                        operationContext = operationContext,
                                        implementationFactory = implementationFactory,
                                        caller = caller,
                                        params = params
                                    )
                                }.await()
                            } catch (e: CancellationException) {
                                currentCoroutineContext().ensureActive()
                                if (!sessionScope.isActive) throw sessionTornDown()
                                throw e
                            }
                        },
                        remainingCallstack = emptyList()
                    ) as T
                }
            }

            is SyncOperationImplementation -> {
                implementation.execute<T>(
                    sessionContext = this,
                    operationContext = operationContext,
                    implementationFactory = implementationFactory,
                    caller = caller,
                    params = params
                )
            }

            else -> error("Unsupported implementation type: ${implementation::class.simpleName}")
        }
    }

    /**
     * Typed failure for an op dispatched after this session's scope died
     * (service teardown while the process lives, e.g. Android's
     * `ProxyService.onDestroy`). Travels as an ordinary [TenshuException] so
     * `LocalTaskExecutor`'s catch-all returns a `TResult.Failure` the caller
     * actually sees — instead of a CancellationException that upstream
     * coroutine machinery silently swallows.
     */
    private fun sessionTornDown() = TenshuException(
        InternalErrorDto(
            internalDetail = "Proxy session torn down — the session scope is no longer active. " +
                "The client must re-resolve its session before retrying."
        )
    )

    @Suppress("UNCHECKED_CAST")
    suspend fun <T : Data?> executeAsync(
        operationId: String,
        caller: Any?,
        params: Map<String, Data>? = null,
        operationContext: OperationContext? = null
    ): T {
        val effectiveContext = if (evaluationScope == null) {
            withEvaluationScope(sessionScope)
        } else {
            this
        }

        // `Data?`, not `Data` — a void op resolves the type argument to `null`, and a
        // non-null pin makes Kotlin/Native emit a checked downcast that throws NPE.
        var result: Data? = effectiveContext.execute<Data?>(
            operationId, caller, params, operationContext
        )

        while (true) {
            if (result is AsyncReference) {
                result = result.asyncCall.await()
            } else {
                return result as T
            }
        }
    }

    fun getDataId(data: Data): DataId? {
        if (data is DataId) return data
        if (data.schema.id.get() == "tenshu/core/proxy/asyncReference") return null
        if (data.schema.isSubtypeOf("tenshu/core/error")) return null

        val typeId = (data as? Entity<*>)?.type?.get() ?: data.id
        val dataIdProvider = traitResolver.getTrait<DataIdProvider<out Data>>(
            typeId = typeId,
            traitId = DataIdProvider.ID
        )

        if (dataIdProvider != null) {
            val traitRequirements = dataIdProvider.traitRequirements.toList()
            val requirement = traitRequirements.find {
                it.schema.isSubtypeOf(DataIdProvider.Requirements.DATA_ID)
            }
                ?: error("DATA_ID requirement not found in provider ${dataIdProvider.schema.id.get()} for $typeId. Available: ${traitRequirements.map { it.schema.id.get() }}")

            return pureOperationRunner.execute<DataId>(requirement, data)
        }

        // Fallback for simple values
        return when (data) {
            is TString -> DataId.StringDataId.create(
                context = context,
                type = data.schema.id.get(),
                keyValue = data.get()
            )

            is TInteger -> DataId.LongDataId.create(
                context = context,
                type = data.schema.id.get(),
                keyValue = data.get()
            )

            else -> null
        }
    }

    /**
     * [syncLaneId] tags this save as belonging to an open task-scoped sync
     * lane (`core-background-processing.md` §10.3 D3): a lane-aware observer
     * (`SyncObserver`) stages the change into the lane's delta batch instead
     * of emitting a per-save `SyncBlock`. `null` (the default, and every
     * existing call site) is the ordinary per-save reactive path. A lane-aware
     * observer may still refuse the lane for one save, before it is written
     * ([LaneAwareDataObserver.admitsToLane]); that save then takes the per-save path.
     */
    fun saveData(data: Data, origin: WriteOrigin = WriteOrigin.USER, syncLaneId: String? = null) {
        // ⭐ A bare composite never clears content (CR-2 §10.12 Q5). A peer's row is applied as written.
        val toSave = if (origin == WriteOrigin.SYNC_INGEST) data else
            storedContentReferences?.keptAcross(data, ::getDataId) ?: data
        // A row authored here keeps its `genericData` slots within their declared sets, which is
        // what bounds the data a peer can be sent. A peer's row is applied as written: it may come
        // from a build whose slot holds more, and the realm fence answers that.
        if (origin != WriteOrigin.SYNC_INGEST) schemaProvider.requireGenericSlotsWithinBounds(toSave)
        if (origin != WriteOrigin.SYNC_INGEST) {
            proxy.localWriteGate?.invoke((toSave as? Entity<*>)?.type?.get() ?: toSave.id)
        }
        // Explicit lane id wins; else the request's own (withTask, TS-3). ⚠⚠ Decided BEFORE the write:
        // a lane-aware observer may refuse the lane because of the row this save replaces, which is
        // unreadable once it lands (CR-2 §10.12 Q7).
        // ⭐ CR-2 B4 (§2.3): and, in the same breath, what each lane-aware observer needs of the row
        // being replaced (the content a save clears), carried to the dispatch as a token.
        // On the proxy's registry, the only one: a save through any context reaches each observer once
        // (`core-session-proxy-context.md` SC-D2).
        val prepared = observers.prepareSave(
            toSave,
            origin,
            syncLaneId ?: requestSyncLaneId,
            // SC-D3: the session, never this context, which is a new object per request.
            source = session,
        )
        // The store comparison is paid only when a SaveOutcomeAwareDataObserver would act on it for
        // this type (`core-deterministic-invalidation.md` §8); otherwise this is the plain save.
        val redundant = if (observers.wantsSaveOutcome(toSave)) {
            !database.saveDataReportingChange(toSave)
        } else {
            database.saveData(toSave)
            false
        }
        observers.onDataSaved(toSave, origin, prepared, redundant)
    }

    /**
     * What a save, delete or drain through this context dispatches: the proxy's store-wide registry.
     * A context has no registry of its own, so whoever saves, each observer is reached once.
     */
    private val observers: ObserverRegistry get() = proxy.observerRegistry

    private val storedContentReferences: org.tenshu.core.common.content.StoredContentReferences?
        get() = proxy.storedContentReferences

    /**
     * The row removal and the observer fanout are ONE transaction — deliberately unlike
     * [saveData], which releases the DB lock before dispatching.
     *
     * A delete's observers do not merely react to it, they *complete* it: `TombstoneRegistry`
     * stamps the entity's short-circuit tombstone from `onDataDeleted`. Dispatching that
     * unlocked leaves a window in which the row is already gone but nothing records that it
     * was deleted, and a concurrent `SyncProcessor` ingest of an older block for the same
     * entity — the relay echoes this device's own pushes back, so one is usually in flight —
     * finds no tombstone, no row, and re-saves it. The row comes back from the dead and the
     * next write at that key fails with `AlreadyExistsError` (the "ghost file" symptom
     * `DeleteAndReuploadFolderSystemTest` guards; see `docs/tech-debt.md`).
     *
     * Holding the lock across the fanout makes "deleted" atomic with "recorded as deleted",
     * so ingest either runs entirely before the delete (its save is then removed by it) or
     * entirely after (it sees the tombstone and drops). The lock is reentrant, so observers
     * that open their own `transaction { }` are unaffected.
     *
     * ⚠⚠ The hold includes every cascade the observers run. A delete that may cascade far (a
     * folder's subtree) calls [drainDeleteCascade] first, or the one transaction outgrows the iOS
     * replica's `HOLD_MAX`.
     */
    fun deleteData(dataId: DataId, origin: WriteOrigin = WriteOrigin.USER) {
        if (origin != WriteOrigin.SYNC_INGEST) proxy.localWriteGate?.invoke(dataId.type.get())
        database.transaction {
            // ⭐ CR-2 B4 (§2.3): the row is still readable here and nowhere after.
            // All inside this one transaction.
            observers.beforeDataDeleted(dataId, origin)
            database.deleteData(dataId)
            observers.onDataDeleted(dataId, origin)
        }
    }

    /**
     * [deleteData] of every one of [dataIds], in order, in **one** transaction, with each relation
     * array they sit in rewritten once rather than once per row.
     *
     * A [BatchDeleteAwareDataObserver] (the relation maintainer) hears the batch once, as soon as its
     * rows are gone; then every other observer hears each row, in order. The same rows go, by the same rules, with the same tombstones.
     *
     * ⚠ For many rows of one owner that share their relations: a file's history is the case. The
     * batch is one transaction, so it is no way to bound a hold; [drainDeleteCascade] is.
     */
    fun deleteAllData(dataIds: List<DataId>, origin: WriteOrigin = WriteOrigin.USER) {
        if (dataIds.isEmpty()) return
        if (origin != WriteOrigin.SYNC_INGEST) {
            // Before the first row goes: a batch is refused whole.
            proxy.localWriteGate?.let { gate -> dataIds.forEach { gate(it.type.get()) } }
        }
        database.transaction {
            for (dataId in dataIds) {
                observers.beforeDataDeleted(dataId, origin)
                database.deleteData(dataId)
            }
            // ⚠⚠ The arrays before any other observer, as a single delete dispatches them. A store that does
            // not roll back keeps what was written: rows gone and still listed would stay listed for good.
            observers.onDataDeletedBatch(dataIds, origin)
            dataIds.forEach { observers.onDataDeletedInBatch(it, origin) }
        }
    }

    /**
     * Runs every [StagedDeleteCascade]'s cascade for [dataId] **ahead of its delete**, each slice
     * of at most [sliceRows] rows and about [sliceTime] in its own transaction, and leaves [dataId]
     * itself in place.
     *
     * ⚠⚠ The time is the bound that matters: a row's own fanout is not counted in [sliceRows], and
     * a slice that outruns `HOLD_MAX` is rolled back, so its retry would fence the same way, for good.
     * [timeSource] is for tests.
     *
     * ⚠⚠ For a delete whose cascade may be big. [deleteData]'s single transaction is right for
     * the row and its bookkeeping, but not for a folder of thousands of files: on the iOS replica
     * that one transaction runs past `HOLD_MAX` and the store fences (see [StagedDeleteCascade]).
     *
     * ⚠ Not atomic with the delete that follows. The caller must already have recorded the delete
     * in a form that refuses late writes into the subtree, as a tombstone does, so that nothing
     * re-enters it between slices.
     */
    fun drainDeleteCascade(
        dataId: DataId,
        origin: WriteOrigin = WriteOrigin.USER,
        sliceRows: Int = DELETE_CASCADE_SLICE_ROWS,
        sliceTime: Duration = DELETE_CASCADE_SLICE_TIME,
        timeSource: TimeSource = TimeSource.Monotonic,
    ) {
        stagedDeleteCascades().forEach { cascade ->
            // The deadline starts inside the transaction: waiting for the lock is not holding it.
            while (database.transaction { cascade.drainAhead(dataId, origin, sliceRows, timeSource.markNow() + sliceTime) } >= sliceRows) Unit
        }
    }

    /**
     * One slice of [drainDeleteCascade], **inside the caller's transaction**: at most [maxRows] rows
     * of [dataId]'s cascade, across every [StagedDeleteCascade].
     *
     * For a caller that is itself working in bounded slices and must spend one budget on both its own
     * rows and the cascades they set off (a superseded folder's reap deleting an old subfolder).
     *
     * @return how many rows it deleted. Fewer than [maxRows] means the cascade is drained; past
     *   [deadline] it returns what was left of [maxRows], as [StagedDeleteCascade.drainAhead] does.
     */
    fun drainDeleteCascadeSlice(dataId: DataId, origin: WriteOrigin, maxRows: Int, deadline: TimeMark? = null): Int {
        var used = 0
        for (cascade in stagedDeleteCascades()) {
            if (used >= maxRows) break
            used += cascade.drainAhead(dataId, origin, maxRows - used, deadline)
        }
        return used
    }

    /** Every [StagedDeleteCascade] a delete through this context would run, on the proxy's registry. */
    private fun stagedDeleteCascades(): List<StagedDeleteCascade> = observers.ofType<StagedDeleteCascade>()
}
