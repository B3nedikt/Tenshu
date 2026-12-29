package org.tenshu.core.common.proxy

import org.tenshu.core.TenshuException
import org.tenshu.core.PureOperationRunner
import org.tenshu.core.common.content.StoredContentReferences
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.relation.RelationRegistry
import org.tenshu.core.core.TContext
import org.tenshu.core.core.schemaProvider
import org.tenshu.core.core.SchemaProvider
import org.tenshu.core.trait.TraitResolver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * What a proxy graph has once, whichever app is calling (`core-session-proxy-context.md` SC-D1):
 * the store, the base [TContext], the trait resolver, the operation factory, the runners, the
 * derived registries, a scope with the graph's lifetime, and the caller the proxy's own work runs
 * as.
 *
 * One published per [ClientRegistry] ([ClientRegistry.proxy]; replaced only when an attempt at the
 * proxy's initialisation fails, before any session exists) and shared by every context that
 * registry mints and by every per-request context derived from those. [SessionContext] holds it
 * as [SessionContext.proxy] and forwards the members that moved here, so code reaching them
 * through a context is unchanged. A context built outside a registry builds a private one.
 *
 * Its [observerRegistry] is the store-wide one: every save, delete and cascade drain dispatches it,
 * through whichever context they were made.
 */
@OptIn(ExperimentalAtomicApi::class)
class ProxyContext(
    val context: TContext,
    val database: Database,
    val traitResolver: TraitResolver,
    val implementationFactory: OperationImplementationFactory,
    val pureOperationRunner: PureOperationRunner,
    val materializer: CallstackMaterializer,
    /**
     * The graph's lifetime (SC-D5). A registry builds it as a child of its `serviceScope`, or of
     * a fallback it owns, and cancels it after every session in `shutdown` / `shutdownAndJoin`;
     * no session's end touches it. Work for no app runs here, and it is [caller]'s session scope.
     */
    val scope: CoroutineScope,
    /**
     * The diagnostic sink [caller] starts with. `null` on every production host: Control's hosts
     * build their recorder on [caller] inside the proxy's initialisation (it saves through a
     * context) and assign it to [caller]; each session's hook copies it from there.
     */
    val errorEventRecorder: ErrorEventRecorder? = null,
    /**
     * Whether this proxy was built privately for one context outside a registry (the secondary
     * [SessionContext] constructor), so that context's [SessionContext.destroy] disposes it.
     */
    internal val ownedByOneContext: Boolean = false,
) {
    /**
     * The observers every save reaches once, whoever made it: through any app's session, through
     * [caller], or by ingest (`core-session-proxy-context.md` SC-D2). [SessionContext.saveData],
     * `deleteData` and the cascade drains dispatch it, in [ObserverPhase] order; a context has no
     * registry of its own. Store-wide observers are installed once, by the registry's install point
     * or idempotently ([ObserverRegistry.addIfAbsent]) from an init hook.
     */
    val observerRegistry: ObserverRegistry = ObserverRegistry()

    /**
     * Registers [observer] on [observerRegistry] at [phase] for as long as [lifetime] runs: it is
     * removed as soon as [lifetime]'s Job is cancelled (at once, if it already is). For an observer
     * that belongs to something shorter than the graph, such as a sync engine that can die and be
     * rebuilt: without the removal a rebuilt engine's copy would sit beside the dead one's, and
     * every save would reach both.
     *
     * ⚠⚠ On cancellation, not completion. A cancelled engine is dead to the rebuild gate at once
     * (`SyncEngine.isAlive` reads `isActive`), while its Job completes only once its children have
     * unwound, and the synchronous teardown paths cancel without joining. A rebuild in that window
     * would otherwise find the dead copy still registered.
     *
     * ⚠ [lifetime] must have a Job: one without could never be removed.
     */
    @OptIn(InternalCoroutinesApi::class)
    fun addStoreWideObserver(observer: DataObserver, phase: ObserverPhase, lifetime: CoroutineScope) {
        val job = requireNotNull(lifetime.coroutineContext[Job]) {
            "A store-wide observer's lifetime needs a Job, or it is never removed: $observer"
        }
        observerRegistry.add(observer, phase)
        job.invokeOnCompletion(onCancelling = true, invokeImmediately = true) { observerRegistry.remove(observer) }
    }

    val schemaProvider: SchemaProvider get() = context.schemaProvider()

    private val relationRegistryCache = AtomicReference<CachedRelationRegistry?>(null)

    private class CachedRelationRegistry(
        val provider: SchemaProvider,
        val generation: Int,
        val registry: RelationRegistry,
    )

    /**
     * Every declared relation's spec, indexed; see [SessionContext.relationRegistry].
     *
     * One per [SchemaRegistry.generation]: a module registered after first use (the JS runtime's
     * late plugins) moves the generation and the next read rebuilds, so a relation it declares is
     * seen. A provider that is not a [SchemaRegistry] declares no relations and never changes.
     *
     * ⚠ Racy by design and harmlessly so, like `ContentDeclarationsCache`: two threads missing
     * together both build, and either result is the same answer.
     */
    val relationRegistry: RelationRegistry
        get() {
            val provider = schemaProvider
            val generation = (provider as? SchemaRegistry)?.generation ?: 0
            relationRegistryCache.load()?.let {
                if (it.provider === provider && it.generation == generation) return it.registry
            }
            return RelationRegistry.from(provider).also {
                relationRegistryCache.store(CachedRelationRegistry(provider, generation, it))
            }
        }

    /**
     * Keeps a stored row's content slots across a save of a bare composite (CR-2 §10.12 Q5).
     * `null` when the schema provider is not a [SchemaRegistry]. Generation-aware by itself (it
     * reads through a `ContentDeclarationsCache`), so one per graph is enough.
     */
    val storedContentReferences: StoredContentReferences? by lazy {
        (schemaProvider as? SchemaRegistry)?.let { StoredContentReferences(it, database, context) }
    }

    /**
     * Asked before every local save and delete, with the type being written, and refuses by
     * throwing. Never asked for a row a peer's block is being applied from. `null` refuses nothing.
     * Sync installs the one gate there is: a held service is read-only on this device
     * (`core-schema-fence-relaxation.md` §4.11).
     */
    var localWriteGate: ((typeId: String) -> Unit)?
        get() = localWriteGateRef.load()
        set(value) = localWriteGateRef.store(value)

    private val localWriteGateRef = AtomicReference<((typeId: String) -> Unit)?>(null)

    /**
     * Whether [localWriteGate] would refuse a local write of [typeId] now.
     *
     * For a writer nobody asked for (a scheduled refresh, a seed, a sweep): it asks before it
     * starts and skips the run, where writing would fail the run at its first row and a read of
     * the frozen rows would be taken for the truth (`docs/agent.md`, *Writers nobody asked for*).
     * A write somebody asked for does not ask: it writes, and the refusal is its answer.
     */
    fun refusesLocalWrite(typeId: String): Boolean {
        val gate = localWriteGate ?: return false
        return try {
            gate(typeId)
            false
        } catch (refusal: TenshuException) {
            true
        }
    }

    private val callerRef = AtomicReference<SessionContext?>(null)

    /**
     * The context the proxy's own work executes on (SC-D7): no app's. Its client id is
     * [ClientRegistry.SYSTEM_CLIENT_ID], its connection connects nothing, its session scope is
     * [scope], it has no [Session], and no registry lists or counts it. The registry's
     * `proxyInitialization` runs the host's process work on it (SC-D6), and no session hook ever
     * runs on it. A failing operation on it is recorded through its own
     * [SessionContext.errorEventRecorder]: [errorEventRecorder] to begin with, and on Control's
     * hosts the recorder the proxy's initialisation builds on it.
     *
     * Its saves reach [observerRegistry] like any session's.
     */
    val caller: SessionContext
        get() {
            callerRef.load()?.let { return it }
            val built = SessionContext(
                proxy = this,
                clientConnection = SystemClientConnection(),
                sessionScope = scope,
                session = null,
                clientId = ClientRegistry.SYSTEM_CLIENT_ID,
                errorEventRecorder = errorEventRecorder,
            )
            return if (callerRef.compareAndSet(null, built)) built else callerRef.load()!!
        }

    /**
     * Disposes [caller], if it was ever built, and drops every store-wide observer. Called by the
     * owning registry once [scope] is cancelled, after every session.
     */
    internal fun destroy() {
        callerRef.load()?.destroy()
        observerRegistry.clear()
    }
}
