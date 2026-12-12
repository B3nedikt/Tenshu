package org.tenshu.core.common.proxy

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.tenshu.core.PureOperationRunner
import org.tenshu.core.common.proxy.db.RetryableStoreRefusal
import org.tenshu.core.common.proxy.db.StoreHandleFenced
import org.tenshu.core.common.relation.installRelationMaintainer
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.core.TContext
import org.tenshu.core.trait.TraitResolver
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Predicate `ProxyGateway` installs on `ClientRegistry` so the registry can
 * ask "does this client still have a *detached* Layer-2 task in flight?"
 * before tearing a session down. See the Option-A note in
 * `docs/proposals/core-background-processing.md` (§ "Known gap — L2-LIVE is
 * necessary but not sufficient").
 */
typealias InFlightProbe = (clientId: String) -> Boolean

@OptIn(ExperimentalAtomicApi::class)
class ClientRegistry(
    private val database: Database,
    val traitResolver: TraitResolver,
    val implementationFactory: OperationImplementationFactory,
    var clientConnectionFactory: (clientId: String) -> ClientConnection,
    val materializer: CallstackMaterializer,
    val pureOperationRunner: PureOperationRunner,
    val baseContext: TContext,
    val serviceScope: CoroutineScope? = null,
    /**
     * Forwarded to every minted [SessionContext] so `LocalTaskExecutor`'s
     * catch-all can persist diagnostic [org.tenshu.logging.ErrorEvent]s
     * (`docs/proposals/core-error-channel.md`). `null` ⇒ no recorder; the
     * catch-all just wraps and returns.
     */
    private val errorEventRecorder: ErrorEventRecorder? = null,
    /**
     * The session hook: runs on every session this registry mints, once, after the session is
     * published (see [mintSession]). What is genuinely one session's goes here (its part in the
     * proxy's sync engine, the recorder it reports through); the process's own work is
     * [proxyInitialization], which has returned before the first session is built.
     */
    private val initialization: SessionContext.() -> Unit = {},
    private val onSessionEstablished: (clientId: String, context: SessionContext) -> Unit = { _, _ -> },
    /**
     * One step of a wait for an attempt at [proxyInitialization], for a host where the thread inside
     * that attempt can be stopped by something only the waiting thread can lift. Called again and
     * again while another thread holds the attempt, so it must pause briefly and return.
     *
     * ⚠⚠ iOS binds it (Control): a worker inside the attempt parks at the shared store's gate when
     * the process loses its protection, and the gate is reopened from the main thread. A main thread
     * blocked on the attempt would never reopen it. With this set, no thread blocks on the attempt:
     * each waits in steps, and the main thread's step asks for the protection itself, as its own
     * refused access would. `null`: a waiter blocks, which is right for a host whose initialisation
     * never waits on another thread.
     */
    val proxyInitWait: (() -> Unit)? = null,
    /**
     * The process's own work: runs on [proxy] before the first session of this registry is
     * published, once per registry while it succeeds (`core-session-proxy-context.md` SC-D6). Every
     * host binds it: the service wiring, the sync engine, schedules, holders and the consumers an
     * OS-woken worker reads, all built on [ProxyContext.caller].
     *
     * ⚠ It runs lazily, on the first mint, never at construction: like [initialization], a host's
     * hook resolves DI collaborators, and running it while this registry's own singleton is still
     * being built is a re-entrancy trap.
     *
     * ⚠⚠ It must not reach a session of this registry on its own thread: no session exists yet, and
     * minting one from inside it would publish that session before the install point has finished.
     * Such a re-entry throws, and is a failure of the run like any other (below). Work it needs to
     * execute runs on [ProxyContext.caller]. Work it starts on another thread that reaches a session
     * waits until the run has returned.
     *
     * ⚠⚠ **A run is an attempt, and a failed attempt is thrown away whole**
     * (`core-session-proxy-context.md` SC-D6): its [ProxyContext] is cancelled and destroyed, so
     * what it launched on [ProxyContext.scope] ends and what it registered on the proxy's observer
     * registry is gone, and a fresh one takes its place for the next attempt. No session is built
     * before an attempt succeeds, so no context ever holds a discarded proxy. What happens next
     * depends on the failure:
     * - **The store refused it for now** ([RetryableStoreRefusal]): this call throws the store's own
     *   refusal, and a caller that arrives afterwards tries again. One that was already waiting for
     *   the attempt is thrown its refusal and starts nothing ([lastRefusedProxyAttempt]).
     * - **The store is fenced** ([StoreHandleFenced]): the registry serves sessions without the
     *   proxy's work. The fresh proxy gets only its relation maintainer, and nothing runs this hook
     *   again, so no sync engine runs in this graph: the store refuses every write for good, so
     *   there is nothing to seal, and its host rebuilds the graph (iOS Control) or keeps it as the
     *   process's stand-in. That rests on a fence being for good for this registry's store.
     * - **Anything else is final**: this call and every later one throws.
     * A waiter waits in [proxyInitWait]'s steps when a host binds one, so no thread blocks on it.
     */
    private val proxyInitialization: ProxyContext.() -> Unit = {},
) {
    companion object {
        /**
         * Client id of the proxy caller ([ProxyContext.caller]), the identity of work no app asked
         * for. Not an app id and can never collide with one: real ids are package names, which
         * cannot contain `/`.
         */
        const val SYSTEM_CLIENT_ID = "tenshu/proxy/system"

        /** How often [shutdownAndJoin] looks again for an attempt at the proxy's initialisation to have ended. */
        private const val PROXY_INIT_POLL_MS = 10L

        /** How far a failure's cause chain is followed; a bound, in case it loops. */
        private const val MAX_CAUSE_DEPTH = 16
    }

    private data class ClientSession(
        val context: SessionContext,
        val identity: Any?,
        val sessionScope: CoroutineScope
    ) {
        /** Completes when this session's hook has returned or thrown ([mintSession]). */
        val initialized: CompletableJob = Job()
    }

    /**
     * Session bookkeeping held as an immutable map behind an [AtomicReference]
     * and mutated copy-on-write (see [update] / [remove] / [drain]). The maps
     * are read on the binder/socket thread ([getSessionContext]) and snapshot
     * on the teardown thread ([shutdown] / [shutdownAndJoin] / [clear]); a plain
     * `mutableMapOf` would let those interleave, so a mutation could race the
     * `clients.values + deferredTeardown.values` snapshot and throw
     * `ArrayIndexOutOfBoundsException` from inside `LinkedHashMap.valuesToArray`. Same
     * lock-free `AtomicReference<immutable>` copy-on-write idiom as
     * `ProxyGateway.inFlightKeys` / `ObserverRegistry`.
     */
    private val clients = AtomicReference<Map<String, ClientSession>>(emptyMap())

    /**
     * Sessions whose teardown ([CoroutineScope.cancel] +
     * [SessionContext.destroy]) was deferred because the client still had a detached Layer-2
     * task running when [unregisterClient]/[clear] was called. They are no
     * longer in [clients] (a rebind mints a fresh session), but their
     * resources are kept alive until the in-flight task drains — see
     * [drainDeferredTeardown], called by `ProxyGateway` when a client's last
     * detached task deregisters. Keyed by clientId, holding EVERY session
     * deferred for that client until then. ⚠ Not only the most recent: the
     * probe is per client, not per session, so an older deferred session may
     * still be the one serving the detached task the probe reports — replacing
     * it would leave it alive and reachable from nothing, and destroying it early
     * would tear its registries and connection out from under that task,
     * which is exactly what deferral exists to prevent.
     */
    private val deferredTeardown = AtomicReference<Map<String, List<ClientSession>>>(emptyMap())

    /**
     * Installed by `ProxyGateway` so this registry can ask, before tearing a
     * session down, whether that client still has a detached (taskId-carrying)
     * Layer-2 request in flight. `null` ⇒ tear down immediately (no detached
     * tasks exist, e.g. plain test registries). Option A of
     * `docs/proposals/core-background-processing.md`.
     */
    var inFlightProbe: InFlightProbe? = null

    /**
     * The scope a detached Layer-2 `requestJob` is parented to so a
     * per-client `sessionScope.cancel()` (one client unbinding) does not
     * cancel it, while a full proxy shutdown ([clear]) still does. Prefer the
     * injected [serviceScope]; when absent (test registries / no service
     * scope) fall back to a registry-owned [SupervisorJob] that [clear]
     * cancels — so detached tasks still cannot leak past a full shutdown.
     */
    private val fallbackDetachScope: CoroutineScope by lazy {
        CoroutineScope(SupervisorJob())
    }
    val detachScope: CoroutineScope get() = serviceScope ?: fallbackDetachScope

    /**
     * What every context this registry mints shares (`core-session-proxy-context.md` SC-D1), one
     * per registry. Its scope (SC-D5) is a child of [serviceScope] when there is one, and an orphan
     * this registry owns otherwise; either way no session's end touches it, and [shutdown] /
     * [shutdownAndJoin] cancel it after every session.
     *
     * ⚠ The same object for the life of the registry unless an attempt at [proxyInitialization]
     * fails: that attempt's proxy is discarded and a fresh one published ([ensureProxyInitialised]).
     * No session exists before an attempt succeeds, so every context ever minted holds the proxy
     * that is published here.
     */
    val proxy: ProxyContext get() = proxyRef.load()

    private val proxyRef = AtomicReference(newProxy())

    private fun newProxy() = ProxyContext(
        context = baseContext,
        database = database,
        traitResolver = traitResolver,
        implementationFactory = implementationFactory,
        pureOperationRunner = pureOperationRunner,
        materializer = materializer,
        scope = serviceScope?.let { parent ->
            CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
        } ?: CoroutineScope(SupervisorJob()),
        errorEventRecorder = errorEventRecorder,
    )

    /** Held while an attempt at [proxyInitialization] runs; see [ensureProxyInitialised]. */
    private val proxyInitLock = reentrantLock()

    /** Set once an attempt has succeeded, or met a fence; the lock-free path of [ensureProxyInitialised]. */
    private val proxyInitialised = AtomicReference(false)

    /** Whether an attempt is running; read under [proxyInitLock] to refuse a re-entry. */
    private var proxyInitRunning = false

    /** What an attempt threw that is final for this registry; see [proxyInitialization]. */
    private val proxyInitFailure = AtomicReference<Throwable?>(null)

    /**
     * The last attempt the store refused for now. A caller compares it across its wait: a different
     * one means an attempt failed meanwhile, and the caller is thrown its refusal; see
     * [proxyInitialization].
     */
    private val lastRefusedProxyAttempt = AtomicReference<RefusedAttempt?>(null)

    /**
     * Runs an attempt at [proxyInitialization] if none has succeeded, once per registry while
     * attempts succeed (its failures: see [proxyInitialization]). Called first thing in
     * [mintSession], so it has returned before any session is built, let alone published.
     */
    private fun ensureProxyInitialised() {
        if (proxyInitialised.load()) return
        proxyInitFailure.load()?.let { throw proxyInitFailed(it) }
        // Read before the wait: an attempt that fails while this caller waits is not its to repeat.
        val refusedBefore = lastRefusedProxyAttempt.load()
        holdingProxyInit {
            if (proxyInitialised.load()) return
            // A caller that passed the registry's `closed` check before a shutdown took this lock
            // must not run an attempt on the proxy that shutdown has just ended.
            check(!closed.load()) { "ClientRegistry is shut down; the proxy's initialisation does not run" }
            proxyInitFailure.load()?.let { throw proxyInitFailed(it) }
            lastRefusedProxyAttempt.load()?.let { if (it !== refusedBefore) throw it.refusal }
            check(!proxyInitRunning) {
                "The proxy's initialisation reached a session of its own registry; it runs before any session exists"
            }
            proxyInitRunning = true
            val attempt = proxy
            try {
                // ⚠⚠ Before any session is built, let alone published, and before the host's hook.
                // A session is reachable to callers from `publish` on, while its own hook has not
                // run yet; a save served in that window must still be added to its relation, or the
                // row is written and stays invisible for good, since nothing re-observes it
                // (`ContactsLocalRuntimeTest` loses rows exactly this way). Store-wide, so every
                // session's saves, the proxy caller's and ingest's reach this one copy.
                attempt.installRelationMaintainer()
                attempt.proxyInitialization()
            } catch (failure: Throwable) {
                val refusal = failure.storeRefusal()
                discardProxyAttempt(attempt)
                when (refusal) {
                    StoreRefusal.FENCED -> {
                        proxy.installRelationMaintainer()
                        proxyInitialised.store(true)
                        println("TenshuProxy -> the proxy's initialisation met a fenced store (${failure.message}); this registry serves sessions without the proxy's work until its graph is rebuilt")
                        return
                    }
                    StoreRefusal.MAY_LIFT -> {
                        lastRefusedProxyAttempt.store(RefusedAttempt(failure))
                        println("TenshuProxy -> the proxy's initialisation was refused by the store for now (${failure::class.simpleName}: ${failure.message}); the next request tries again")
                        throw failure
                    }
                    null -> {
                        proxyInitFailure.store(failure)
                        println("TenshuProxy -> ERROR the proxy's initialisation failed; every request fails until the process restarts: ${failure.stackTraceToString()}")
                        throw proxyInitFailed(failure)
                    }
                }
            } finally {
                proxyInitRunning = false
            }
            proxyInitialised.store(true)
        }
    }

    /**
     * Ends a failed attempt's proxy (its scope, so what it launched; its caller) and publishes a
     * fresh one, with an empty observer registry, for the next attempt.
     */
    private fun discardProxyAttempt(attempt: ProxyContext) {
        attempt.scope.cancel("The proxy's initialisation failed")
        attempt.destroy()
        // ⚠ Not once the registry is closed: shutdown ends only the proxy it finds published, so a
        // fresh one published after it would never be ended.
        if (!closed.load()) proxyRef.compareAndSet(attempt, newProxy())
    }

    /**
     * Runs [block] holding [proxyInitLock]. With [proxyInitWait] the lock is never blocked on: the
     * caller waits in the host's steps, so a thread the holder depends on is not parked here.
     */
    private inline fun <T> holdingProxyInit(block: () -> T): T {
        val step = proxyInitWait
        if (step == null) proxyInitLock.lock() else while (!proxyInitLock.tryLock()) step()
        try {
            return block()
        } finally {
            proxyInitLock.unlock()
        }
    }

    private fun proxyInitFailed(cause: Throwable) = IllegalStateException(
        "The proxy's initialisation failed, so no session can be served until the process restarts",
        cause,
    )

    /** Cancels [proxy]'s scope and disposes its caller: the last step of a final teardown. */
    private fun endProxy() {
        proxy.scope.cancel("Registry shutdown")
        proxy.destroy()
    }

    /**
     * Copy-on-write helpers over the session maps. Each retries its CAS until it
     * wins against any concurrent mutation, so reads ([AtomicReference.load]) and
     * the teardown snapshot never observe a half-mutated map. [drain] atomically
     * swaps in an empty map and returns what was there, giving teardown a stable
     * snapshot that can't grow under it.
     */
    private fun <V> AtomicReference<Map<String, V>>.update(key: String, value: V) {
        while (true) {
            val current = load()
            if (compareAndSet(current, current + (key to value))) return
        }
    }

    /**
     * Publish [session] under [key] only if nothing is there yet; returns the session that is
     * already published, or `null` when [session] won. This is what makes a **mint** atomic and
     * not merely its publish — see [mintSession]'s race note.
     */
    private fun <V> AtomicReference<Map<String, V>>.putIfAbsent(key: String, value: V): V? {
        while (true) {
            val current = load()
            current[key]?.let { return it }
            if (compareAndSet(current, current + (key to value))) return null
        }
    }

    /**
     * Park [session] for [drainDeferredTeardown], alongside any session already parked for
     * [clientId]. ⚠ Appended, never replaced: the earlier one may still be serving the detached
     * task the in-flight probe reports, so it is neither dropped (alive and reachable from nothing
     * — the orphan shape [mintSession]'s race note describes) nor torn down early (its registries
     * and connection pulled out from under that task). All of them go together when the client's
     * last in-flight task drains.
     */
    private fun deferTeardown(clientId: String, session: ClientSession) {
        while (true) {
            val current = deferredTeardown.load()
            val parked = current[clientId].orEmpty()
            if (session in parked) return
            if (deferredTeardown.compareAndSet(current, current + (clientId to parked + session))) return
        }
    }

    private fun <V> AtomicReference<Map<String, V>>.remove(key: String): V? {
        while (true) {
            val current = load()
            val removed = current[key] ?: return null
            if (compareAndSet(current, current - key)) return removed
        }
    }

    private fun <V> AtomicReference<Map<String, V>>.drain(): Map<String, V> {
        while (true) {
            val current = load()
            if (compareAndSet(current, emptyMap())) return current
        }
    }

    /** [drain], leaving the entry under [kept] (if any) published; returns what was taken out. */
    private fun <V> AtomicReference<Map<String, V>>.drainExcept(kept: String?): Map<String, V> {
        if (kept == null) return drain()
        while (true) {
            val current = load()
            val staying = current.filterKeys { it == kept }
            if (compareAndSet(current, staying)) return current - kept
        }
    }

    /**
     * Set by the *final* teardown paths ([shutdown] / [shutdownAndJoin]) —
     * after them the process is exiting (or the test world is being disposed),
     * so minting a fresh session would resurrect background loops against
     * dropped collaborators. [quiesceSessionsAndJoin] deliberately does NOT
     * set it: an Android `ProxyService.onDestroy` quiesces the sessions while
     * the process (and this registry) lives on to serve re-binds and the
     * in-process client.
     */
    private val closed = AtomicReference(false)

    /** One attempt at the proxy's initialisation that the store refused for now, with what it threw. */
    private class RefusedAttempt(val refusal: Throwable)

    /** How the store refused, when it did. */
    private enum class StoreRefusal { FENCED, MAY_LIFT }

    /**
     * Whether this throw, or a cause of it, is the store's refusal, and which. A fence anywhere
     * in the chain wins: it is the one that is for good.
     */
    private fun Throwable.storeRefusal(): StoreRefusal? {
        val chain = generateSequence(this) { it.cause }.take(MAX_CAUSE_DEPTH).toList()
        return when {
            chain.any { it is StoreHandleFenced } -> StoreRefusal.FENCED
            chain.any { it is RetryableStoreRefusal } -> StoreRefusal.MAY_LIFT
            else -> null
        }
    }

    /**
     * Streams open across every live **client** session, summed.
     *
     * For a consumer that outlives the sessions and has to know whether any app is watching: the
     * sync scheduler polls faster while one is, and it is built on the proxy caller, whose own
     * stream registry never has a client's stream in it. Every host feeds it to the scheduler.
     *
     * A session parked in [deferredTeardown] still counts: its streams are still open. The figure
     * follows each session's count from a collector on that session's scope, so it settles a
     * dispatch later than the registries it sums.
     */
    val clientStreamCount: StateFlow<Int> get() = _clientStreamCount.asStateFlow()
    private val _clientStreamCount = MutableStateFlow(0)

    /** Adds [session]'s open streams to [clientStreamCount] until its scope ends. */
    private fun countStreamsOf(session: ClientSession) {
        session.sessionScope.launch(start = CoroutineStart.UNDISPATCHED) {
            var counted = 0
            try {
                session.context.streamRegistry.activeStreamCount.collect { now ->
                    val delta = now - counted
                    counted = now
                    _clientStreamCount.update { it + delta }
                }
            } finally {
                val last = counted
                counted = 0
                _clientStreamCount.update { it - last }
            }
        }
    }

    fun getSessionContext(clientId: String, sessionIdentity: Any? = null): SessionContext {
        check(!closed.load()) {
            "ClientRegistry is shut down — no new client sessions can be minted"
        }
        while (true) {
            val existingSession = clients.load()[clientId]
            if (existingSession != null) {
                if (existingSession.identity == sessionIdentity) {
                    return existingSession.context
                }

                // Identity changed (e.g. new PID on Android), unregister old client
                unregisterClient(clientId)
            }

            val minted = mintSession(
                clientId = clientId,
                sessionIdentity = sessionIdentity,
                connectionFactory = { clientConnectionFactory(clientId) },
                publish = { clients.putIfAbsent(clientId, it) },
                countStreams = true,
            )
            if (minted.fresh) {
                // A concurrent caller with a DIFFERENT identity may have displaced this session
                // while it was initialising — it takes the replace route below. Never hand a
                // displaced session to our caller: go round again, which is what its next call
                // would have done anyway. ⚠ The test is PUBLICATION, not liveness: a displacement
                // that found in-flight work parks the session in `deferredTeardown` with its scope
                // still active, to be cancelled under us later. ⚠ Two transports that keep
                // claiming one clientId under different identities displace each other on every
                // call; that is the sequential re-bind rule, not something this loop adds.
                if (clients.load()[clientId] !== minted.session) continue
                // Once per session, not once per caller: a caller that lost the mint race is handed
                // the winner's session, whose establishment the winner already announced.
                onSessionEstablished(clientId, minted.session.context)
                return minted.session.context
            }
            // Lost the race. The winner is only ours to share if it is OUR transport: a session
            // carries its connection, so handing an Android re-bind or a replaced socket the other
            // identity's session would answer its requests on the wrong channel. A different
            // identity takes the same route a sequential re-bind takes — replace it — by going
            // round again, where the top of the loop unregisters the winner and mints afresh.
            if (minted.session.identity == sessionIdentity) return minted.session.context
        }
    }

    /** What [mintSession] handed back: the session to use, and whether this call created it. */
    private class Minted(val session: ClientSession, val fresh: Boolean)

    /**
     * Build one session — connection, scope, context, initialisation — after the proxy's
     * initialisation has succeeded ([ensureProxyInitialised]).
     *
     * ⚠ [publish] runs **before** [SessionContext.runInitialization] and that ordering is
     * load-bearing: the session hook may start background work that re-enters this registry, so a
     * session that is not yet visible would be minted a second time, a parallel session nothing
     * cancels.
     */
    private fun mintSession(
        clientId: String,
        sessionIdentity: Any?,
        connectionFactory: () -> ClientConnection,
        /**
         * Publish the freshly built session, or answer with the one that is **already** published
         * under this id. ⚠⚠ Must be atomic (`putIfAbsent`, not `put`): two concurrent first calls
         * for one id both reach here with nothing published, and a plain put let the second
         * silently overwrite the first — see the race note below.
         */
        publish: (ClientSession) -> ClientSession?,
        /** Whether the session's open streams count towards [clientStreamCount]: a client's do. */
        countStreams: Boolean = false,
    ): Minted {
        ensureProxyInitialised()
        val clientConnection = connectionFactory()
        // SupervisorJob is *parented* to the serviceScope's Job so a
        // `serviceScope.cancel()` cascades into every launch made on this
        // sessionScope (e.g. `SessionContext.sessionScope.launch { }` for
        // stream observer fanout). Without the parent linkage the new
        // SupervisorJob is an orphan: cancelling the serviceScope drops its
        // own Job but leaves the session coroutines running, which is what
        // produced the SystemTest cross-test interference where a paired-
        // device convergence test would time out only when run after the
        // pairing test (the orphaned scheduler coroutines from the prior
        // test starved `Dispatchers.Default` workers).
        val sessionScope = serviceScope?.let { parent ->
            CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
        } ?: CoroutineScope(SupervisorJob())

        val context = SessionContext(
            proxy = proxy,
            clientConnection = clientConnection,
            sessionScope = sessionScope,
            // One handle per minted session, shared by its per-request contexts.
            session = Session(clientId),
            // The attested identity this session belongs to — see SessionContext.clientId.
            clientId = clientId,
            errorEventRecorder = errorEventRecorder,
            initialization = initialization,
        )
        context.init()
        val session = ClientSession(context, sessionIdentity, sessionScope)
        // Register BEFORE running the initialization hook. The hook starts
        // background work that re-enters this method for the same clientId (the
        // in-process `SessionAwareLocalTaskExecutor` session provider); with the
        // session not yet in `clients` that re-entry would mint a second, parallel
        // session whose background loops nothing ever cancels. See
        // [SessionContext.runInitialization].
        // ⚠⚠ And the publish must be a compare-and-set, because the re-entrant case above is not the
        // only way to mint twice. `getSessionContext` is check-then-act with no lock, and the
        // in-process client (`SessionAwareLocalTaskExecutor`) calls it from whichever thread runs
        // the op. Two concurrent FIRST calls for one clientId can both see no session and both
        // mint; with a plain `put` the second overwrites the first, so the session that already ran
        // its hook, and holds its part of the sync engine, is reachable from nothing. `shutdownAndJoin` quiesces
        // only the published one; the orphan's loops outlive the Koin app and throw
        // `NullPointerException: null cannot be cast to … DataFactory` / `ClosedScopeException`
        // every tick until the JVM exits. So the loser is cancelled and destroyed before it runs
        // any initialisation, and its caller gets the winner.
        // ⚠ The winner is returned as-is; whether the loser may USE it is the caller's decision —
        // `getSessionContext` shares it only when the identities match, and replaces it otherwise.
        publish(session)?.let { winner ->
            sessionScope.cancel("Lost the session mint race for '$clientId' to a concurrent first call")
            context.destroy()
            return Minted(winner, fresh = false)
        }
        if (countStreams) countStreamsOf(session)
        try {
            context.runInitialization()
        } finally {
            session.initialized.complete()
        }
        return Minted(session, fresh = true)
    }

    /**
     * [clientId]'s published session once its hook has run, minting nothing; `null` when it has none.
     *
     * ⚠ [getSessionContext] hands out a session from its publication on, which comes before its
     * hook ([mintSession]): a caller that finds the session another thread is still minting gets
     * it with the hook running or not yet started. That is by design for serving requests; this is
     * for a reader that needs what the hook set up, such as the session's part in the sync engine.
     */
    suspend fun awaitInitializedSession(clientId: String): SessionContext? {
        val session = clients.load()[clientId] ?: return null
        session.initialized.join()
        return session.context
    }

    /**
     * [clientId]'s connection **if it already has a session**, minting nothing
     * (`control-cross-app-open.md` TT-1b).
     *
     * ⚠⚠ **The non-minting half is the whole point.** [getSessionContext] creates a session —
     * and therefore an `AndroidClientConnection` that binds — for any id it is handed, so asking
     * it *"is the handler running?"* would make the answer yes by asking. This reads the map and
     * stops.
     *
     * ⚠ A non-null connection means a session exists, **not** that the app's process is alive:
     * the transport reports its own liveness (`AndroidClientConnection.isConnected`), and a send
     * into a dead binder queues rather than throwing. Callers that need "will this actually
     * arrive" must ask the connection, not this.
     */
    fun connectionFor(clientId: String): ClientConnection? =
        clients.load()[clientId]?.context?.clientConnection

    fun unregisterClient(clientId: String) {
        val session = clients.remove(clientId) ?: return
        if (inFlightProbe?.invoke(clientId) == true) {
            // Option A: a detached Layer-2 task for this client is still
            // running and references this session's SessionContext
            // (streamRegistry / clientConnection). Re-parenting the job is
            // not enough — cancelling the sessionScope or destroying the
            // context here would tear those resources out from under the
            // running task. Defer both until the task drains
            // (drainDeferredTeardown, driven by ProxyGateway).
            deferTeardown(clientId, session)
            return
        }
        session.sessionScope.cancel("Client unregistered")
        session.context.destroy()
    }

    fun clear() {
        // Drain atomically first: deferring some sessions must not skip tearing
        // down the rest, and the swap-to-empty stops a concurrent
        // getSessionContext from adding a session we'd then miss.
        clients.drain().forEach { (clientId, session) ->
            if (inFlightProbe?.invoke(clientId) == true) {
                deferTeardown(clientId, session)
            } else {
                session.sessionScope.cancel("Registry cleared")
                session.context.destroy()
            }
        }
    }

    /**
     * Called by `ProxyGateway` when a client's last detached Layer-2 task
     * deregisters: if that session's teardown was deferred (it had in-flight
     * work when [unregisterClient]/[clear] ran), perform it now. Idempotent —
     * an unknown / already-drained clientId is a no-op.
     */
    fun drainDeferredTeardown(clientId: String) {
        val sessions = deferredTeardown.remove(clientId) ?: return
        sessions.forEach { session ->
            session.sessionScope.cancel("Deferred teardown after in-flight tasks drained")
            session.context.destroy()
        }
    }

    /**
     * Full proxy/service shutdown. Unlike [unregisterClient] (the routine client unbind,
     * where detached Layer-2 tasks intentionally outlive the binding — [clear] is not
     * on that path and has no production caller), this
     * tears everything down unconditionally and cancels the fallback detach
     * scope, so no detached task can leak past process shutdown when no
     * external [serviceScope] was injected. When a [serviceScope] *was*
     * injected its owner cancels it directly; this still drops any sessions
     * (active or deferred) and their contexts.
     */
    fun shutdown() {
        closed.store(true)
        // Drain both maps atomically before iterating — a `+` snapshot over two
        // plain mutable maps throws AIOOBE when a concurrent
        // getSessionContext mutates `clients` while `valuesToArray` copies it.
        (clients.drain().values + deferredTeardown.drain().values.flatten()).forEach {
            it.sessionScope.cancel("Registry shutdown")
            it.context.destroy()
        }
        // The proxy's scope after every session: it is the graph's lifetime (SC-D5), and the
        // process's work runs on it (the sync engine), so ending it before the sessions could pull
        // the registries out from under work those sessions are still unwinding. After an attempt
        // still running on another thread, so the proxy it ends is the one published last.
        holdingProxyInit { endProxy() }
        fallbackDetachScope.cancel("Registry shutdown")
    }

    /**
     * Quiesce the sessions of the service's clients — cancel **and join** their background
     * work, then dispose the contexts — while keeping the registry **open** for fresh
     * sessions. This is the Android `ProxyService.onDestroy` teardown: the
     * *service* is going away but the *process* may live on, and both the
     * re-binding Binder clients and the in-process local client
     * ([SessionAwareLocalTaskExecutor]) must be able to mint new sessions
     * afterwards. The final teardown paths ([shutdown] / [shutdownAndJoin])
     * additionally [closed] the registry so nothing can resurrect background
     * loops after the DI world is dropped.
     *
     * The proxy's work is never among them: the sync engine runs on the proxy, which keeps
     * running, and a session minted afterwards attaches to it.
     *
     * [processClientId] is the id of the host's own in-process client (Control's UI), whose session
     * stays, for two reasons. It is not one of the service's: no binding holds it. And collectors
     * the proxy's initialisation started read through it (Android's sync constraint gate and its
     * background-sync registration follow the realm's preferences over the in-process client, as
     * a stream, and a stream needs a session with a connection, which the proxy caller does not
     * have). A stream opened in process is not opened again when its session is replaced, so
     * ending that session here would leave those collectors on their last value for the rest of
     * the process, while the engine they steer runs on.
     */
    suspend fun quiesceSessionsAndJoin(processClientId: String? = null) {
        val kept = processClientId
        (clients.drainExcept(kept).values + deferredTeardown.drain().values.flatten()).forEach { it.context.quiesce() }
    }

    /**
     * Suspend counterpart to [shutdown] that **quiesces** each session — cancels
     * its [CoroutineScope] *and joins it* (via [SessionContext.quiesce]) before
     * disposing the context — so no background loop / observer is still ticking
     * when the caller proceeds to drop DI singletons (`stopKoin`) or exit the
     * process. Closes the teardown race the synchronous [shutdown] only narrows
     * (cancellation there is fire-and-forget). Use this from contexts that can
     * suspend (tests, app/JS shutdown); [shutdown] stays for paths that can't.
     *
     * The proxy's scope is quiesced too, and last, as in [shutdown]: the sync engine's loops run on
     * it, so this returns only once they have completed.
     */
    suspend fun shutdownAndJoin() {
        closed.store(true)
        // Same atomic-drain-then-snapshot as [shutdown]: draining to immutable
        // snapshots removes the `clients.values + deferredTeardown.values` race.
        quiesceSessionsAndJoin()
        // The proxy's scope after every session, joined like theirs, and after an attempt still
        // running, so the proxy it ends is the one published last. Waited for by suspending, not by
        // blocking on the lock: a caller's timeout can end a suspension, and cannot end a thread
        // parked on a lock. The lock is taken and released on one thread, with no suspension between.
        while (!proxyInitLock.tryLock()) delay(PROXY_INIT_POLL_MS)
        val last = try { proxy } finally { proxyInitLock.unlock() }
        last.scope.coroutineContext[Job]?.cancelAndJoin()
        last.scope.cancel("Registry shutdown")
        last.destroy()
        fallbackDetachScope.cancel("Registry shutdown")
    }
}
