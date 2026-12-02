package org.tenshu.sync.proxy

import kotlinx.coroutines.CoroutineScope
import kotlinx.atomicfu.locks.ReentrantLock
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.isActive
import org.tenshu.core.common.proxy.ClientRegistry
import org.tenshu.core.common.proxy.ExecutionContext

/**
 * Process-wide handle to the **one** sync engine, so a second client session reuses it instead of
 * standing up a rival (`drive-upload-progress.md` P3; `docs/tech-debt.md` *"Every client session
 * runs its own SyncScheduler"*).
 *
 * ## What was wrong
 *
 * `ClientRegistry` mints one `ExecutionContext` per **client app** and runs the platform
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
 * ## Why the observers stay per-session
 *
 * `ExecutionContext.observerRegistry` is a per-context default, not a shared instance, so a
 * `DataObserver` only ever sees saves made through **its own** context. A single process-wide
 * `SyncObserver` would therefore stop observing six of the seven apps' writes — silently. The
 * observers are the one genuinely per-session part of the sync service; everything else (scheduler,
 * processor, registries, health/status writers, the one-shot startup repairs) is process work that
 * was only per-session because it was bundled into the same function.
 *
 * So the split is: **N observers, one runtime.** This holder carries the runtime plus the shared
 * pieces a later session needs in order to build its own observer against the same queues
 * ([wakeSignal], and the registries on [components]).
 */
class SyncEngineHolder {

    /**
     * The one runtime, or `null` until the context that owns the process's work builds it. Set by
     * `initSyncService` and read by every later session. Set again only to replace a dead one that
     * a system session built ([checkMayBuild]).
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
     * - The context must own the process's work (`ExecutionContext.ownsProcessWork`): on a host that
     *   mints a system session, that session alone. `ClientRegistry.systemContext` initialises it
     *   before any client's hook can get here, so an app's session reaching the build means that
     *   ordering broke, or the system session's own initialisation threw before this call.
     * - A runtime already published, and dead, is replaced only if a system session built it. Its
     *   context is torn down while the graph lives in one case: its initialisation was refused by
     *   the store for now, and the next request mints it again (`ClientRegistry.systemContext`). No
     *   client session is minted while there is no system session, so nothing outlived that
     *   runtime holding its registries. ⚠⚠ Reached on iOS Control: not dead code.
     * - A dead runtime an app's session built is never replaced. That session ended while the graph
     *   lives, so other sessions may hold that runtime's tombstone registry and session list, and
     *   the strand pass of a new runtime could ask neither of them about a save under way. No
     *   production host reaches it: a route-1 graph has one session, which ends with the graph and
     *   its holder. ⚠ That includes iOS Control after a fence, whose client contexts own the
     *   process's work: if the store served again, against its contract, and the client that built
     *   the runtime then ended, the next client is refused here and its session stays published
     *   with no sync observer. The fence being for good is what keeps that unreachable.
     */
    fun checkMayBuild(context: ExecutionContext) {
        val published = engine
        check(context.ownsProcessWork) {
            "initSyncService: the sync engine of this process belongs to the proxy's system session, and " +
                "session '${context.clientId}' reached the build with " +
                (if (published == null) "no runtime published" else "the published runtime dead") +
                ". Refusing to build one on an app's session."
        }
        if (published == null) return
        check(published.builderClientId == ClientRegistry.SYSTEM_CLIENT_ID) {
            "initSyncService: the sync engine built on session '${published.builderClientId}' is dead, and " +
                "session '${context.clientId}' reached the build. A runtime is replaced only after the system " +
                "session that built it was torn down; refusing to replace one an app's session built."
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
     * On a host that mints a system session the registry's mint lock already serialises the build
     * (`ClientRegistry.systemContext`), and every client's hook reads [engine] after it. This lock
     * is what a host without one has: its sessions' hooks run concurrently, and it is also what
     * makes [engine] as published visible to them.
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
     * `ExecutionContext.clientId` of the context the runtime was built on, whose observers its
     * ingest writes fire: `ClientRegistry.SYSTEM_CLIENT_ID` on a host that mints a system
     * session, otherwise the app whose session initialised first. `null` for a context minted
     * outside a registry.
     */
    val builderClientId: String? = null,
) {
    /**
     * Whether this runtime is still running. A dead one is never handed to a session: its scheduler
     * no longer ticks. Only a system session minted again replaces it ([SyncEngineHolder.checkMayBuild]).
     */
    fun isAlive(): Boolean = scope.isActive
}
