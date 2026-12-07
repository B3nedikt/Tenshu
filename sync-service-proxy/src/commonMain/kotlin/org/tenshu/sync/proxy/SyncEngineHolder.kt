package org.tenshu.sync.proxy

import kotlinx.coroutines.CoroutineScope
import kotlinx.atomicfu.locks.ReentrantLock
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.isActive
import org.tenshu.core.common.proxy.ClientRegistry
import org.tenshu.core.common.proxy.SessionContext

/**
 * Process-wide handle to the **one** sync engine, so a second client session reuses it instead of
 * standing up a rival (`drive-upload-progress.md` P3; `docs/tech-debt.md` *"Every client session
 * runs its own SyncScheduler"*).
 *
 * ## What was wrong
 *
 * `ClientRegistry` mints one `SessionContext` per **client app** and runs the platform
 * initialisation on each, so `initSyncService` ran once per connected app: seven first-party apps
 * meant seven `SyncScheduler`s polling, draining and pulling in one Control process, seven
 * `SyncHealthHolder`s publishing into the *same* single-row status relations, and — since the
 * plane split — seven drains competing over the same `PENDING_CONTENT_EMITS` journal, so a
 * deferred file could upload several times.
 *
 * The rows are last-writer-wins, and a freshly built holder publishes `SyncHealthFigures()`
 * **defaults** before its first tick corrects them, which is why the status banner flickered and
 * dropped correct verdicts with no bug in the derivation itself.
 *
 * ## One SyncObserver, a part per session
 *
 * Every observer sits on the proxy's registry, which every save reaches whichever context made it.
 * The `SyncObserver` is one too, and keeps what is genuinely per session (held saves, emit waits,
 * task lanes; `core-session-proxy-context.md` §3) in a part per session inside it. A later session
 * that reuses the runtime attaches its part ([SyncEngine.components]); everything else (scheduler, processor,
 * registries, health/status writers, the one-shot startup repairs) is process work, one per runtime.
 */
class SyncEngineHolder {

    /**
     * The one runtime, or `null` until the proxy's initialisation builds it on the proxy caller.
     * Set by `initSyncService`. Set again only to replace a dead one the proxy caller built
     * ([checkMayBuild]).
     */
    var engine: SyncEngine? = null

    /**
     * Whether a runtime this holder publishes runs the stranded-row pass ([StrandApply]). A
     * build-time choice of the host, read when a runtime is built; a wiring with no holder never
     * runs it.
     *
     * ⚠⚠ A host turns it off when another PROCESS writes the same store: the pass can ask this
     * process's sessions whether a write is under way, and nobody else's.
     */
    var strandApplyEnabled: Boolean = true

    /**
     * Throws unless [context] may build this holder's runtime. Call under [electing], with no live
     * runtime published.
     *
     * - No runtime published: any context may build. In production that is the proxy caller, inside
     *   the proxy's initialisation (`core-session-proxy-context.md` SC-D6); no host's session hook
     *   builds one.
     * - A runtime already published, and dead, is replaced only if the proxy caller built it
     *   ([ClientRegistry.SYSTEM_CLIENT_ID]). It is dead while the graph lives in one case: an attempt
     *   at the proxy's initialisation built it and then failed (the store refused it for now), so the
     *   attempt's scope was cancelled and the next attempt builds again. No session is minted before
     *   an attempt succeeds, so nothing outlived that runtime holding its registries.
     *   ⚠⚠ Reached on iOS Control: not dead code.
     * - A dead runtime an app's session built (a test wiring, or a host that calls `initSyncService`
     *   from a session) is never replaced. That session ended while the graph lives, so other sessions
     *   may hold that runtime's tombstone registry and session list, and the strand pass of a new
     *   runtime could ask neither of them about a save under way.
     */
    fun checkMayBuild(context: SessionContext) {
        val published = engine ?: return
        check(published.builderClientId == ClientRegistry.SYSTEM_CLIENT_ID) {
            "initSyncService: the sync engine built on session '${published.builderClientId}' is dead, and " +
                "session '${context.clientId}' reached the build. A runtime is replaced only when the proxy " +
                "caller built it; refusing to replace one an app's session built."
        }
        println("SyncProxy -> the sync engine built on session '${published.builderClientId}' is dead; rebuilding it on session '${context.clientId}'")
    }

    /**
     * Held for a session's whole check → build → publish (`initSyncService`, via [electing]).
     *
     * ⚠⚠ The check and the publish are ~500 lines apart, and sessions do not arrive one at a time:
     * when Control restarts, every running app rebinds at once, each on its own binder thread. Before
     * this lock each one checked [engine] before the first had published it and built its own.
     * Measured 2026-10-30: five schedulers in one Control process, overwriting the one status row each
     * tick (a forced "Upload over cellular" read *Waiting for Wi-Fi* for the whole upload), each with
     * its own emit-key table. `SyncEngineElectionConcurrencyTest` pins it.
     *
     * The registry's attempt lock already serialises the build in production (it runs once, in the
     * proxy's initialisation). This lock is what a caller outside that has (tests, a wiring that
     * builds from sessions, whose hooks run concurrently), and it is also what makes [engine] as
     * published visible to them.
     *
     * Safe to block on: the build takes no lock of its own before the database's, and nothing that
     * holds the database lock mints a session. ⚠ Reentrant so that a nested election on the same
     * thread duplicates rather than deadlocks Control — nothing nests one today; if something ever
     * does, the inner call finds no runtime yet and builds its own.
     */
    internal val electionLock: ReentrantLock = reentrantLock()
}

/**
 * Run [block] — `initSyncService`'s whole body — as one election: no other session can check
 * [SyncEngineHolder.engine] between this one's check and its publish. No holder, no election.
 */
internal inline fun <T> SyncEngineHolder?.electing(block: () -> T): T =
    if (this == null) block() else electionLock.withLock(block)

/**
 * The process-scoped half of the sync service — everything a second client session must **reuse**
 * rather than rebuild. See [SyncEngineHolder] for why this half exists.
 *
 * @property components the built runtime, as returned to the first caller.
 * @property wakeSignal shared with every session's `SyncObserver` so a user-originated enqueue on
 *   any client still shortcuts the one scheduler's poll interval.
 */
class SyncEngine(
    val components: SyncProxyComponents,
    val wakeSignal: SyncWakeSignal,
    /**
     * The scope the runtime's loops run on. Read only through [isAlive]: a cancelled scope means
     * the context that built this runtime was torn down and its scheduler is no longer ticking.
     */
    private val scope: CoroutineScope,
    /**
     * `SessionContext.clientId` of the context the runtime was built on:
     * `ClientRegistry.SYSTEM_CLIENT_ID` for the proxy caller, which is every host's. `null` for a
     * context minted outside a registry.
     */
    val builderClientId: String? = null,
) {
    /**
     * Whether this runtime is still running. A dead one is never handed to a session: its scheduler
     * no longer ticks. Only the proxy's next attempt replaces it ([SyncEngineHolder.checkMayBuild]).
     */
    fun isAlive(): Boolean = scope.isActive
}
