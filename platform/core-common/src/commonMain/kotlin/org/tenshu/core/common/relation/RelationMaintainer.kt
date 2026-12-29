package org.tenshu.core.common.relation

import org.tenshu.core.Data
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.proxy.BatchDeleteAwareDataObserver
import org.tenshu.core.common.proxy.DataObserver
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.ObserverPhase
import org.tenshu.core.common.proxy.ProxyContext
import org.tenshu.core.common.proxy.SaveOutcomeAwareDataObserver
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.id
import org.tenshu.core.schema.isSubtypeOf
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import org.tenshu.core.entity.getDataIdHash

/**
 * The one [DataObserver] that maintains **every** declared relation
 * (`core-relation-system.md` §9.2, phase R1).
 *
 * Relation membership is not a synced primitive: `SyncBlock`s carry entity data,
 * so each replica derives its relations locally from entity saves. That is what
 * ~30 near-identical hand-written maintainers were doing; this class is the same
 * function of the one parameter that actually differs ([RelationSpec.scope]),
 * driven from registration instead of code.
 *
 * **Membership converges probe-first** (R2b, `core-relation-system.md` §10.4):
 * the array is written only when it disagrees with the truth, so the steady state
 * — a member already present exactly once — writes nothing at all. Before R2b
 * this was a per-relation `MembershipOrder` choice, and the 30-odd relations that
 * chose remove-then-add were not choosing an order so much as inheriting the
 * simplest idempotent idiom; its two visible effects were that a re-saved member
 * jumped to the end of its array, and that the whole array row was rewritten
 * twice per save.
 *
 * The type match is **`isSubtypeOf`**, uniformly. Several of the hand-written
 * copies compared `type.get() != X.ID`, which silently dropped subtypes whose
 * rows key under the supertype anyway.
 *
 * Dispatch is one indexed lookup: [RelationRegistry] indexes specs by declared
 * element type, and the subtype closure of each *concrete* type encountered is
 * memoised here on first sight.
 */
@OptIn(ExperimentalAtomicApi::class)
class RelationMaintainer(
    private val sessionContext: SessionContext,
    /**
     * The relations to maintain, asked on every save and delete. The store-wide copy
     * ([installRelationMaintainer]) reads [ProxyContext.relationRegistry], which is rebuilt when a
     * schema module registers late (the JS runtime's plugins), so a relation declared after install
     * is maintained from its next save on.
     */
    private val registryOf: () -> RelationRegistry,
) : SaveOutcomeAwareDataObserver, BatchDeleteAwareDataObserver {

    /** Maintains exactly [registry]'s relations, whatever is registered later. */
    constructor(sessionContext: SessionContext, registry: RelationRegistry) :
        this(sessionContext, { registry })

    private class Resolved(val registry: RelationRegistry, val specs: Map<String, List<RelationSpec>>)

    /**
     * `concreteTypeId → matching specs` for one registry, filled lazily, and started again when
     * [registryOf] answers a different registry. Lock-free CAS for the
     * same reason `ObserverRegistry` uses one: observer fanout runs on
     * `Dispatchers.Default` workers, and a racing miss costs one redundant
     * subtype scan, never a wrong answer (the scan is pure).
     */
    private val resolved = AtomicReference<Resolved?>(null)

    /**
     * Only a type some relation keys on can reach the notification [redundant] gates, so only its
     * saves pay the store comparison (`SyncMetadata`, tombstones and other bookkeeping rows do not).
     */
    override fun wantsSaveOutcome(data: Data): Boolean = specsFor(typeIdOf(data)).isNotEmpty()

    private fun typeIdOf(data: Data): String = (data as? Entity<*>)?.type?.get() ?: data.id

    /**
     * [redundant] — every entry the save wrote was already stored byte-identically — silences only
     * the steady-state *notification* below, never a membership write (`core-deterministic-invalidation.md`
     * §8, P1). A redundant save cannot change what the relation resolves to, so re-evaluating every
     * stream over it is pure cost; the relay's echo of this device's own write is the case measured
     * (`SelfEchoRedundancySystemTest`). A peer's write, a rehydrating store's first sight of a row and
     * a slice-snapshot row are never redundant, because the stored row differs or is absent.
     */
    override fun onDataSaved(data: Data, origin: WriteOrigin, redundant: Boolean) {
        val specs = specsFor(typeIdOf(data))
        if (specs.isEmpty()) return

        // The element's identity comes from the registered `DataIdProvider`,
        // including the identity-root type resolution — no per-relation key
        // reader, and no chance of the maintainer keying a row differently from
        // the store that wrote it.
        val elementId = sessionContext.getDataId(data) ?: return

        for (spec in specs) {
            val reference = referenceFor(spec, data) ?: continue
            // Atomic probe-then-repair: two `Dispatchers.Default` workers saving
            // the same entity concurrently could otherwise interleave
            // probe/probe/add/add and leave duplicates in the relation.
            sessionContext.database.transaction {
                when (memberCount(reference, elementId)) {
                    // Steady state — already a member, exactly once. Nothing to
                    // write: the row itself was saved by the `saveData` that got
                    // us here, and membership is unchanged. Readers are still
                    // told, because a re-save that changed the row IS a change to
                    // what the relation resolves to (see
                    // `Database.notifyArrayMemberUpdated`) — and one that changed
                    // nothing is not.
                    1 -> if (!redundant) {
                        sessionContext.database.notifyArrayMemberUpdated(
                            reference,
                            data,
                            origin,
                        )
                    }

                    // A genuinely new member. One write, not the remove-then-add
                    // pair the pre-R2b code did unconditionally — `removeFromArray`
                    // on an absent id rewrites the whole row to produce the row it
                    // just read.
                    0 -> sessionContext.database.addToArray(reference, data)

                    // Duplicated: historical pollution from the era when two
                    // writers maintained one relation. Rebuild, so convergence to
                    // exactly-one is preserved.
                    else -> {
                        sessionContext.database.removeFromArray(reference, elementId)
                        sessionContext.database.addToArray(reference, data)
                    }
                }
            }
        }
    }

    override fun onDataDeleted(dataId: DataId, origin: WriteOrigin) {
        // Only an element's own id can be a relation member; array ids and the
        // like are not. `removeFromArray` no-ops on an absent id, so no
        // membership lookup is needed first.
        if (dataId !is DataId.EntityDataId) return
        val specs = specsFor(dataId.type.get())
        if (specs.isEmpty()) return

        for (spec in specs) {
            val reference = referenceFor(spec, dataId) ?: continue
            sessionContext.database.removeFromArray(reference, dataId)
        }
    }

    /**
     * [onDataDeleted] for a whole batch: each relation array the batch's members sit in loses them
     * all in **one** rewrite, the same members [onDataDeleted] would have removed one by one.
     * Listeners still hear each removed member.
     */
    override fun onDataDeletedBatch(dataIds: List<DataId>, origin: WriteOrigin) {
        val byArray = LinkedHashMap<ArrayDatabaseReference, LinkedHashSet<DataId>>()
        for (dataId in dataIds) {
            if (dataId !is DataId.EntityDataId) continue
            for (spec in specsFor(dataId.type.get())) {
                val reference = referenceFor(spec, dataId) ?: continue
                byArray.getOrPut(reference) { LinkedHashSet() }.add(dataId)
            }
        }
        for ((reference, members) in byArray) {
            sessionContext.database.removeAllFromArray(reference, members.toList())
        }
    }

    /**
     * [element] is the saved row on the save path and the deleted element's own
     * [DataId] on the delete path — see [RelationScope.EntityField]'s KDoc for
     * why the two collapse into one lambda.
     */
    private fun referenceFor(spec: RelationSpec, element: Data): ArrayDatabaseReference? {
        val parent = when (val scope = spec.scope) {
            is RelationScope.Service -> null
            is RelationScope.EntityField -> scope.parentOf(sessionContext, element)
                ?: return null

            is RelationScope.EntityProperty -> scope.parentOf(sessionContext, element)
                ?: return null
        }
        return registryOf().referenceFor(spec, sessionContext.context, parent)
    }

    /**
     * How many times [elementId] appears in [reference]. Prefers the array's own
     * member-hash list (no member deserialisation); `null` there means
     * *unsupported/unknown*, never *empty*, so it falls back to a full read.
     */
    private fun memberCount(reference: ArrayDatabaseReference, elementId: DataId): Int {
        val hash = elementId.getDataIdHash()
        sessionContext.database.getArrayMemberHashes(reference)
            ?.let { hashes -> return hashes.count { it == hash } }
        return sessionContext.database.getArrayData(reference)
            ?.count { sessionContext.getDataId(it)?.getDataIdHash() == hash }
            ?: 0
    }

    private fun specsFor(typeId: String): List<RelationSpec> {
        val registry = registryOf()
        resolved.load()?.takeIf { it.registry === registry }?.specs?.get(typeId)?.let { return it }
        val schema = sessionContext.schemaProvider.getSchema(typeId)
        val matches = if (schema == null) {
            emptyList()
        } else {
            registry.specs.filter { schema.isSubtypeOf(it.elementTypeId) }
        }
        while (true) {
            val current = resolved.load()
            val known = current?.takeIf { it.registry === registry }?.specs ?: emptyMap()
            known[typeId]?.let { return it }
            if (resolved.compareAndSet(current, Resolved(registry, known + (typeId to matches)))) return matches
        }
    }
}

/**
 * Installs the single store-wide [RelationMaintainer] on this context's proxy, idempotently: the
 * "one observer, registered once" of §9.2. `ClientRegistry` installs it before any session exists;
 * every migrated `init<X>Service()` still calls this and finds that copy, so a save through any
 * session, through the proxy caller, or by ingest reaches exactly one maintainer.
 */
fun SessionContext.installRelationMaintainer() {
    proxy.installRelationMaintainer()
}

/**
 * Installs the single store-wide [RelationMaintainer] on this proxy, first in dispatch order
 * ([ObserverPhase.RELATION_MAINTENANCE]), unless one is there. It reads through [ProxyContext.caller]
 * and asks [ProxyContext.relationRegistry] per save, so it outlives every session and sees relations
 * registered after it was installed.
 */
fun ProxyContext.installRelationMaintainer() {
    val proxy = this
    observerRegistry.addIfAbsent(
        phase = ObserverPhase.RELATION_MAINTENANCE,
        present = { it is RelationMaintainer },
        create = { RelationMaintainer(proxy.caller) { proxy.relationRegistry } },
    )
}

/**
 * The [ArrayDatabaseReference] a **service** relation's members live in, derived
 * from the same [RelationSpec] the [RelationMaintainer] writes through — so a
 * reader and the writer cannot disagree about `isEntity` or `elementSchemaId`
 * (`core-relation-system.md` §9.2 / D4). Replaces the hand-built
 * `ArrayDatabaseReference(DataId.RelationDataId.create(…), isEntity = …,
 * elementSchemaId = …)` triples that used to sit at every reader.
 *
 * ⚠ **Fails loudly** on an undeclared [relationId]. The alternative — returning
 * `null` and letting the caller read an empty array — is exactly the failure
 * mode this helper exists to remove: a typo'd or unregistered id would read as
 * "the relation is empty", which is indistinguishable from the truth at the call
 * site and silently wrong.
 */
fun SessionContext.relationReference(relationId: String): ArrayDatabaseReference {
    val spec = relationRegistry.serviceRelationSpec(relationId)
        ?: error(
            "No relation declared for '$relationId'. A service relation is declared on its " +
                "service schema — `serviceDataRelation(id, type, maintained = true)`; " +
                "without that it has no maintenance entry and no reference to derive."
        )
    return relationRegistry.referenceFor(spec, context)
        ?: error("Relation '$relationId' resolved to no array reference")
}
