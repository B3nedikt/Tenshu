package org.tenshu.core.common.proxy

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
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
     * Forwarded to every minted [ExecutionContext] so `LocalTaskExecutor`'s
     * catch-all can persist diagnostic [org.tenshu.logging.ErrorEvent]s
     * (`docs/proposals/core-error-channel.md`). `null` ⇒ no recorder; the
     * catch-all just wraps and returns.
     */
    private val errorEventRecorder: ErrorEventRecorder? = null,
    private val initialization: ExecutionContext.() -> Unit = {},
    /**
     * Fired once per **newly minted** client session (not on a cache hit /
     * same-identity rebind), after the session's [ExecutionContext] is created
     * and `init()`-ed. The handshake-triggered app-registration writer hooks
     * here (`org.tenshu.core.common.app.proxy.appRegistrationTrigger`,
     * `docs/tracks/track-a-control-apps.md` A4); kept as a generic callback so
     * `ClientRegistry` stays free of the app-registration feature. Default is a
     * no-op (test / JS registries that don't register apps). Must not throw —
     * it runs on the binder/socket thread inside [getExecutionContext].
     */
    private val onSessionEstablished: (clientId: String, context: ExecutionContext) -> Unit = { _, _ -> },
    /**
     * Opt in to the proxy's own **system session** — one [ExecutionContext] belonging to no client,
     * for subsystems whose lifetime is the *process* rather than any app's binding
     * (`drive-upload-progress.md` P7). See [systemContext].
     *
     * ⚠ **Off by default, deliberately.** The system session runs [initialization] like any other,
     * so switching it on adds one more full pass of whatever a host's initialisation does. That is
     * free for a host whose initialisation is idempotent and cheap, and decidedly not free for one
     * that stands up a scheduler per pass — so each host opts in once it has checked, rather than
     * inheriting it from a core default. It also keeps every existing caller (JS runtime, system
     * tests, plain test registries) byte-for-byte unchanged.
     *
     * Every context this registry mints carries the choice
     * ([ExecutionContext.hostMintsSystemSession]), so a host's initialisation can tell the context
     * that owns the process's work from an app's ([ExecutionContext.ownsProcessWork]).
     */
    val mintSystemSession: Boolean = false,
    /**
     * One step of a wait for the system session's mint, for a host where the thread inside that
     * initialisation can be stopped by something only the waiting thread can lift. Called again
     * and again while another thread holds the mint, so it must pause briefly and return.
     *
     * ⚠⚠ iOS binds it (Control): a worker inside the initialisation parks at the shared store's
     * gate when the process loses its protection, and the gate is reopened from the main thread.
     * A main thread blocked on the mint would never reopen it. With this set, no thread blocks
     * on the mint: each waits in steps, and the main thread's step asks for the protection
     * itself, as its own refused access would. `null`: a waiter blocks, which is right for a host
     * whose initialisation never waits on another thread.
     */
    val systemMintWait: (() -> Unit)? = null,
    /**
     * Runs once on [proxy], before the first session of this registry is published
     * (`core-session-proxy-context.md` SC0's install point). No host binds it yet; it is where
     * store-wide observers go once the proxy has an observer registry (the design doc's SC1).
     *
     * ⚠ It runs lazily, on the first mint, never at construction: like [initialization], a host's
     * hook resolves DI collaborators, and running it while this registry's own singleton is still
     * being built is a re-entrancy trap.
     *
     * ⚠⚠ It must not reach a session of this registry: no session exists yet, and minting one from
     * inside it would publish that session before the install point has finished. Such a re-entry
     * throws. Work it needs to execute runs on [ProxyContext.caller].
     *
     * ⚠ A throw is not remembered: the lookup that ran it fails with that throw, nothing is
     * published, and the next lookup runs it again, on a host with a system session too (it is kept
     * out of that session's failure latch and its store-refusal handling). It is never
     * [systemMintWait]-aware either, so a hook that waits on another thread is not supported here.
     *
     * ⚠⚠ **So a failed run is not a unit yet, and a hook must not launch work on
     * [ProxyContext.scope].** The scope is the registry's, not the run's: what a failed run launched
     * stays alive, and the next run installs on top of it. Nor is there a stale-waiter rule like the
     * system mint's: a thread waiting on the install point while it throws runs it again at once,
     * and leftovers that re-enter this registry would drive run after run with no request behind
     * them. Both are owed (the design doc's SC-D6) before any host binds a hook that launches or can
     * fail.
     */
    private val proxyInitialization: ProxyContext.() -> Unit = {},
) {
    companion object {
        /**
         * Client id of the proxy's own [systemContext]. Not an app id and can never collide with
         * one: real ids are package names, which cannot contain `/`.
         */
        const val SYSTEM_CLIENT_ID = "tenshu/proxy/system"

        /** How often [shutdownAndJoin] looks again for a system initialisation to have ended. */
        private const val SYSTEM_MINT_POLL_MS = 10L

        /** How far a failure's cause chain is followed; a bound, in case it loops. */
        private const val MAX_CAUSE_DEPTH = 16
    }

    private data class ClientSession(
        val context: ExecutionContext,
        val identity: Any?,
        val sessionScope: CoroutineScope
    )

    /**
     * Session bookkeeping held as an immutable map behind an [AtomicReference]
     * and mutated copy-on-write (see [update] / [remove] / [drain]). The maps
     * are read on the binder/socket thread ([getExecutionContext]) and snapshot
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
     * [ExecutionContext.destroy]) was deferred because the client still had a detached Layer-2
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
     * [shutdownAndJoin] cancel it after every session, the system session included.
     */
    val proxy: ProxyContext = ProxyContext(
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

    /** Held while [proxyInitialization] runs; see [ensureProxyInitialised]. */
    private val proxyInitLock = reentrantLock()

    /** Set once [proxyInitialization] has returned; the lock-free path of [ensureProxyInitialised]. */
    private val proxyInitialised = AtomicReference(false)

    /** Whether [proxyInitialization] is running; read under [proxyInitLock] to refuse a re-entry. */
    private var proxyInitRunning = false

    /**
     * Runs [proxyInitialization] on [proxy] if it has not run, once per registry. Called first
     * thing in [mintSession], so it has returned before any session is built, let alone published.
     * A caller on another thread waits for it.
     *
     * ⚠ [systemContext] calls it too, before it takes [systemMintLock]: inside the system mint its
     * throw would be caught and latched as the system session's failure, for good.
     */
    private fun ensureProxyInitialised() {
        if (proxyInitialised.load()) return
        proxyInitLock.withLock {
            if (proxyInitialised.load()) return
            check(!proxyInitRunning) {
                "The proxy's initialisation reached a session of its own registry; it runs before any session exists"
            }
            proxyInitRunning = true
            try {
                // ⚠⚠ Before any session is built, let alone published, and before the host's hook.
                // A session is reachable to callers from `publish` on, while its own hook has not
                // run yet; a save served in that window must still be added to its relation, or the
                // row is written and stays invisible for good, since nothing re-observes it
                // (`ContactsLocalRuntimeTest` loses rows exactly this way). Store-wide, so every
                // session's saves, the proxy caller's and ingest's reach this one copy.
                proxy.installRelationMaintainer()
                proxy.proxyInitialization()
            } finally {
                proxyInitRunning = false
            }
            proxyInitialised.store(true)
        }
    }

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

    /**
     * The proxy's own session — one [ExecutionContext] belonging to **no client**
     * (`drive-upload-progress.md` P7). Proxy-owned subsystems whose lifetime is the *process*, not
     * any app's binding, run here: the sync engine (`SyncEngineHolder`).
     *
     * ## Why a session that belongs to no client
     *
     * Run per client session, `initSyncService` puts the sync scheduler on whichever app happened
     * to connect first, and it **dies when that app disconnects**: the runtime cannot outlive its
     * context, and every client context belongs to a client. Handing the scheduler a
     * longer-lived *scope* does not help — `destroy()` clears the observer/stream registries and
     * `quiesceSessions` destroys every session's context, and the teardown KDoc on
     * [ExecutionContext] names the sync scheduler as the exact thing that must not outlive them.
     * The lifetime that has to differ is the **context's**.
     *
     * ## Lifecycle
     *
     * Created lazily on first use (never at construction — [initialization] resolves DI
     * collaborators, and running it while this registry's own singleton is still being built is a
     * re-entrancy trap), kept **out of [clients]** so [unregisterClient] and [quiesceSessions]
     * cannot reach it, and destroyed only by [shutdown] / [shutdownAndJoin], after every client
     * session. So it survives every app disconnect and every service teardown that keeps the
     * process alive — which is precisely the window a client-owned sync engine dies in.
     *
     * ⚠ [onSessionEstablished] is deliberately **not** fired for it: that hook writes an app
     * registration, and the proxy is not an app.
     */
    private val systemSession = AtomicReference<ClientSession?>(null)

    /**
     * The system session's context, minting it on first call. Returns `null` once the registry is
     * [closed], so a late caller degrades rather than resurrecting proxy loops against dropped
     * collaborators.
     *
     * ⚠⚠ **The mint and its initialisation are one critical section** ([systemMintLock]). A
     * session is published before its initialisation runs ([mintSession]), so without the lock a
     * second thread would be handed the system session while its hook was still running, mint its
     * own client session and run that session's hook to the end first. Process-scoped subsystems
     * elect on whichever context initialises first (`SyncEngineHolder`), so the sync engine
     * would land on a client. A caller on another thread therefore waits here until the system
     * session's initialisation has returned.
     *
     * ⚠ The lock is reentrant because the hook re-enters on its own thread ([mintSession]'s
     * KDoc): that caller gets the session whose initialisation it is inside, which is the only
     * answer that does not deadlock. So the guarantee is for other threads; work the hook starts
     * synchronously on its own thread is not held back.
     *
     * ⚠ It blocks, and it is held for one whole initialisation. The same threads already block
     * for the runtime build (`SyncEngineHolder.electionLock`); this is that wait, moved earlier.
     *
     * ⚠⚠ **An initialisation that throws is final for this registry, unless the store refused it
     * (below).** The half-built session is unpublished and torn down, and this call and every
     * later one throws, so [getExecutionContext] throws for every app too. Handing the
     * half-built session out instead would be silent: an app's first request would fail at the
     * runtime refusal and its second would be served by a session with no sync observer, whose
     * saves are never sealed. It is not tried again either, because work the failed hook started
     * on other threads is waiting on this lock and would each run the hook once more, back to
     * back.
     *
     * ⚠⚠ **Two failures are not final, both the store's, and both only iOS's shared store
     * throws.**
     *
     * **A fence** ([StoreHandleFenced]: the not-ready stand-in, a fenced handle). Such a graph can
     * save nothing, its host has stopped it or is about to, and it is replaced by a rebuilt graph
     * with a registry of its own, or stays the process's stand-in. Until then its ops must go on
     * answering (reads absent, writes a typed refusal), from callers that do not expect the
     * session lookup to throw. So the half-built system session is torn down, and **from then on
     * this registry is a host without a system session, in every respect**: this answers `null`,
     * no system session is minted again, and every context minted afterwards carries
     * `hostMintsSystemSession = false` ([hostsSystemSession]). Each client's initialisation meets
     * the same refusal, which its first caller sees, and its session stays published for the
     * callers after it.
     * ⚠ **The invariant this rests on: a fence is for good for this registry's store.** It holds
     * by the store's contract. If a store ever served again after a fence, a client's
     * initialisation would run to its end and build the sync engine on that client's session,
     * which is what a host without a system session does. That is why the contexts are minted
     * with the flag off: with it on, that initialisation would be refused the runtime and leave
     * a published session with no sync observer, whose saves are never sealed.
     *
     * **A refusal that may lift** ([RetryableStoreRefusal]: an admission deferred, an unverified
     * `-wal` reset, a closed gate, a failed statement). Nothing was fenced, so no rebuild follows
     * and nothing but a later attempt can recover. The half-built system session is torn down,
     * **this call throws the store's own refusal, and the next call mints again** on a new
     * context. No client session is minted meanwhile: without a system session its
     * initialisation could not be given a runtime. ⚠ So every call throws until a mint succeeds
     * or meets a fence, and each attempt runs the initialisation up to the access that is
     * refused. A second attempt finds what the first left on the process: singletons it filled
     * are filled again from the new context, and a runtime the first attempt built and published
     * is dead with its scope, which `initSyncService` replaces when the context owns the
     * process's work.
     * ⚠⚠ **Only a caller that arrives after the failed attempt tries again.** One that was
     * already waiting for the mint while the attempt ran is thrown that attempt's refusal and
     * mints nothing ([lastRefusedAttempt]). Those waiters are mostly the failed attempt's own
     * work (a collector the initialisation launched, reading through the in-process client): if
     * each of them minted, the initialisation would run again and again with no request behind
     * it, each run leaving the next one's waiter.
     */
    fun systemContext(): ExecutionContext? {
        if (!mintSystemSession || closed.load() || systemRefusedByStore.load()) return null
        if (systemInitialised.load()) return systemSession.load()?.context
        // The install point first, outside the mint's lock and its catch: a throw from it is the
        // install point's, which the next lookup runs again, and must not be latched below as the
        // system session's failure. Under its own lock, so it never runs twice at once.
        ensureProxyInitialised()
        // Read before the wait: an attempt that fails while this caller waits is not its to repeat.
        val refusedBefore = lastRefusedAttempt.load()
        return holdingSystemMint {
            if (closed.load() || systemRefusedByStore.load()) return@holdingSystemMint null
            systemInitFailure.load()?.let { throw systemInitFailed(it) }
            // Published and not yet initialised: this thread is inside the hook. Published and
            // initialised: another thread finished while this one waited for the lock.
            systemSession.load()?.let { return@holdingSystemMint it.context }
            lastRefusedAttempt.load()?.let { if (it !== refusedBefore) throw it.refusal }
            // Published inside mintSession, before initialisation runs. Deliberately NOT into
            // `clients`: keeping it out is what stops unregisterClient / quiesceSessions from
            // tearing the proxy's own session down when an app disconnects.
            val minted = try {
                mintSession(
                    clientId = SYSTEM_CLIENT_ID,
                    sessionIdentity = SYSTEM_CLIENT_ID,
                    connectionFactory = { SystemClientConnection() },
                    publish = { if (systemSession.compareAndSet(null, it)) null else systemSession.load() },
                )
            } catch (failure: Throwable) {
                val refusal = failure.storeRefusal()
                when (refusal) {
                    StoreRefusal.FENCED -> {
                        systemRefusedByStore.store(true)
                        println("TenshuProxy -> the proxy's own session was not initialised, the store's handle is fenced (${failure.message}); this registry serves without one until its graph is rebuilt")
                    }
                    StoreRefusal.MAY_LIFT -> {
                        lastRefusedAttempt.store(RefusedAttempt(failure))
                        println("TenshuProxy -> the proxy's own session was not initialised, the store refused for now (${failure::class.simpleName}: ${failure.message}); the next request tries again")
                    }
                    null -> {
                        systemInitFailure.store(failure)
                        println("TenshuProxy -> ERROR the proxy's own session failed to initialise; every request fails until the process restarts: ${failure.stackTraceToString()}")
                    }
                }
                systemSession.exchange(null)?.let {
                    it.sessionScope.cancel("The system session's initialisation failed")
                    it.context.destroy()
                }
                when (refusal) {
                    StoreRefusal.FENCED -> return@holdingSystemMint null
                    StoreRefusal.MAY_LIFT -> throw failure
                    null -> throw systemInitFailed(failure)
                }
            }
            systemInitialised.store(true)
            minted.session.context
        }
    }

    /**
     * Held for the system session's mint and the whole of its initialisation; see [systemContext].
     * Teardown takes it too, so it never tears down a session whose hook is still running.
     */
    private val systemMintLock = reentrantLock()

    /**
     * Runs [block] holding [systemMintLock]. With [systemMintWait] the lock is never blocked on:
     * the caller waits in the host's steps, so a thread the holder depends on is not parked here.
     */
    private inline fun <T> holdingSystemMint(block: () -> T): T {
        val step = systemMintWait
        if (step == null) systemMintLock.lock() else while (!systemMintLock.tryLock()) step()
        try {
            return block()
        } finally {
            systemMintLock.unlock()
        }
    }

    /** What the system session's initialisation threw, once it has; see [systemContext]. */
    private val systemInitFailure = AtomicReference<Throwable?>(null)

    /**
     * Set when the system session's initialisation met a fenced store; see [systemContext]. From
     * then on this registry has no system session and mints none.
     */
    private val systemRefusedByStore = AtomicReference(false)

    /**
     * Whether this registry mints a system session now: the host's choice, until a fenced store
     * took it back. What every context it mints is told, and what a teardown that spares the
     * process's own session asks.
     */
    private val hostsSystemSession: Boolean get() = mintSystemSession && !systemRefusedByStore.load()

    /** One attempt at the system mint that the store refused for now, with what it threw. */
    private class RefusedAttempt(val refusal: Throwable)

    /**
     * The last attempt the store refused for now. A caller compares it across its wait for the
     * mint: a different one means an attempt failed meanwhile, and the caller is thrown its
     * refusal; see [systemContext].
     */
    private val lastRefusedAttempt = AtomicReference<RefusedAttempt?>(null)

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

    private fun systemInitFailed(cause: Throwable) = IllegalStateException(
        "The proxy's own session failed to initialise, so no session can be served until the process restarts",
        cause,
    )

    /** Set once the system session's initialisation has returned; the lock-free path of [systemContext]. */
    private val systemInitialised = AtomicReference(false)

    /**
     * Streams open across every live **client** session, summed.
     *
     * For a consumer that outlives the sessions and has to know whether any app is watching: the
     * sync scheduler polls faster while one is, and it runs on the system session, whose own
     * stream registry never has a client's stream in it.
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

    fun getExecutionContext(clientId: String, sessionIdentity: Any? = null): ExecutionContext {
        check(!closed.load()) {
            "ClientRegistry is shut down — no new client sessions can be minted"
        }
        // Ensure the proxy's own session exists AND is initialised before any client's. Ordering
        // is load-bearing: process-scoped subsystems elect on whichever context initialises first
        // (`SyncEngineHolder`), so the system session must win that race — otherwise the runtime
        // lands on a client session again and the system session buys nothing. A caller on
        // another thread waits here for the system session's initialisation.
        systemContext()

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
     * Build one session — connection, scope, context, initialisation — shared by client sessions
     * and the [systemContext].
     *
     * ⚠ [publish] runs **before** [ExecutionContext.runInitialization] and that ordering is
     * load-bearing for both callers: the initialisation hook starts background work that re-enters
     * this registry, so a session that is not yet visible gets minted a second time. For a client
     * that is a parallel session nothing cancels; for the system session it is unbounded
     * recursion — `systemContext()` → initialise → `getExecutionContext` → `systemContext()` →
     * `StackOverflowError`.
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
        // sessionScope (e.g. `ExecutionContext.sessionScope.launch { }` for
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

        val context = ExecutionContext(
            proxy = proxy,
            clientConnection = clientConnection,
            sessionScope = sessionScope,
            // One handle per minted session, shared by its per-request contexts.
            session = Session(clientId),
            // The attested identity this session belongs to — see ExecutionContext.clientId.
            clientId = clientId,
            errorEventRecorder = errorEventRecorder,
            initialization = initialization,
            hostMintsSystemSession = hostsSystemSession,
        )
        context.init()
        val session = ClientSession(context, sessionIdentity, sessionScope)
        // Register BEFORE running the initialization hook. The hook starts
        // background work that re-enters this method for the same clientId (the
        // in-process `SessionAwareLocalTaskExecutor` session provider); with the
        // session not yet in `clients` that re-entry would mint a second, parallel
        // session whose background loops nothing ever cancels. See
        // [ExecutionContext.runInitialization].
        // ⚠⚠ And the publish must be a compare-and-set, because the re-entrant case above is not the
        // only way to mint twice. `getExecutionContext` is check-then-act with no lock — the KDoc on
        // `systemContext` records the assumption that one thread is the only caller — and the
        // in-process client (`SessionAwareLocalTaskExecutor`) calls it from whichever thread runs
        // the op. Two concurrent FIRST calls for one clientId can both see no session and both
        // mint; with a plain `put` the second overwrites the first, so the session that already ran
        // the platform init hook — and therefore owns the sync scheduler and the schedule drain
        // loop, via `SyncEngineHolder` — is reachable from nothing. `shutdownAndJoin` quiesces
        // only the published one; the orphan's loops outlive the Koin app and throw
        // `NullPointerException: null cannot be cast to … DataFactory` / `ClosedScopeException`
        // every tick until the JVM exits. So the loser is cancelled and destroyed before it runs
        // any initialisation, and its caller gets the winner.
        // ⚠ The winner is returned as-is; whether the loser may USE it is the caller's decision —
        // `getExecutionContext` shares it only when the identities match, and replaces it otherwise.
        publish(session)?.let { winner ->
            sessionScope.cancel("Lost the session mint race for '$clientId' to a concurrent first call")
            context.destroy()
            return Minted(winner, fresh = false)
        }
        if (countStreams) countStreamsOf(session)
        context.runInitialization()
        return Minted(session, fresh = true)
    }

    /**
     * [clientId]'s connection **if it already has a session**, minting nothing
     * (`control-cross-app-open.md` TT-1b).
     *
     * ⚠⚠ **The non-minting half is the whole point.** [getExecutionContext] creates a session —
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
            // running and references this session's ExecutionContext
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
        // getExecutionContext from adding a session we'd then miss.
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
        // getExecutionContext mutates `clients` while `valuesToArray` copies it.
        (clients.drain().values + deferredTeardown.drain().values.flatten()).forEach {
            it.sessionScope.cancel("Registry shutdown")
            it.context.destroy()
        }
        // The proxy's own session goes LAST: process-scoped subsystems live on it (the sync
        // runtime), and tearing it down before the client sessions could pull the registries out
        // from under work those sessions are still unwinding.
        takeSystemSession()?.let {
            it.sessionScope.cancel("Registry shutdown")
            it.context.destroy()
        }
        // The proxy's scope after every session: it is the graph's lifetime (SC-D5).
        endProxy()
        fallbackDetachScope.cancel("Registry shutdown")
    }

    /**
     * Unpublishes the system session for teardown. Under [systemMintLock], so a mint whose
     * initialisation is still running on another thread finishes first and is then torn down,
     * instead of being left running with nothing holding it. Call with [closed] already set.
     */
    private fun takeSystemSession(): ClientSession? = systemMintLock.withLock {
        systemInitialised.store(false)
        systemSession.exchange(null)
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
     * The system session is never among them: the sync engine on it keeps running, and a
     * session minted afterwards finds it.
     *
     * [processClientId] is the id of the host's own in-process client (Control's UI). ⚠⚠ On a
     * host that mints a system session its session stays, for two reasons. It is not one of the
     * service's: no binding holds it. And the system session's own collectors read through it
     * (the sync constraint gate and the background-sync registration follow the realm's
     * preferences over the in-process client). A stream opened in process is not opened again
     * when its session is replaced, so ending that session here would leave those collectors on
     * their last value for the rest of the process, while the runtime they steer runs on.
     * Ignored on a host without a system session, and once a fenced store took this registry's
     * back ([systemContext]): there the runtime may sit on that very session and this teardown is
     * what stops it.
     */
    suspend fun quiesceSessionsAndJoin(processClientId: String? = null) {
        val kept = processClientId?.takeIf { hostsSystemSession }
        (clients.drainExcept(kept).values + deferredTeardown.drain().values.flatten()).forEach { it.context.quiesce() }
    }

    /**
     * Suspend counterpart to [shutdown] that **quiesces** each session — cancels
     * its [CoroutineScope] *and joins it* (via [ExecutionContext.quiesce]) before
     * disposing the context — so no background loop / observer is still ticking
     * when the caller proceeds to drop DI singletons (`stopKoin`) or exit the
     * process. Closes the teardown race the synchronous [shutdown] only narrows
     * (cancellation there is fire-and-forget). Use this from contexts that can
     * suspend (tests, app/JS shutdown); [shutdown] stays for paths that can't.
     *
     * The system session is quiesced too, and last, as in [shutdown]: the sync engine's loops run
     * on its scope, so this returns only once they have completed.
     */
    suspend fun shutdownAndJoin() {
        closed.store(true)
        // Same atomic-drain-then-snapshot as [shutdown]: draining to immutable
        // snapshots removes the `clients.values + deferredTeardown.values` race.
        quiesceSessionsAndJoin()
        // Waits for a running system initialisation by suspending, not by blocking on the lock:
        // a caller's timeout can end a suspension, and cannot end a thread parked on a lock. The
        // lock is taken and released on one thread, with no suspension in between.
        while (!systemMintLock.tryLock()) delay(SYSTEM_MINT_POLL_MS)
        val system = try {
            systemInitialised.store(false)
            systemSession.exchange(null)
        } finally {
            systemMintLock.unlock()
        }
        system?.context?.quiesce()
        // The proxy's scope after every session, joined like theirs.
        proxy.scope.coroutineContext[Job]?.cancelAndJoin()
        endProxy()
        fallbackDetachScope.cancel("Registry shutdown")
    }
}
