package org.tenshu.core.common.schema

import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.TConstant
import org.tenshu.core.TValue
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.toList
import org.tenshu.core.entity.Entity
import org.tenshu.core.id
import org.tenshu.core.reference.Reference

/**
 * Every composite/entity type id **contained** in [value] — its own type plus
 * every type reachable through its fields, list elements and (for entities)
 * relation property values, recursively.
 *
 * This is the schema walk `core-schema-evolution.md` §4.1.3 calls for: "the
 * epoch bump follows contained types, not the owning entity", because a
 * positional payload can embed foreign-service composites (the `genericData`
 * precedent — a preference row holding a sync-service `SyncPolicy`), so a
 * lagging reader must be fenced for the service whose *bytes* it would garble,
 * not for the written entity's nominal owner.
 *
 * Deliberately a **read-only id collector**, not a second copy of
 * [org.tenshu.core.common.schema.migration.PayloadUpcaster]'s walk: that one is
 * a value *transform* (per-type migration chains in, rebuilt values or a drop
 * verdict out, keyed on one prepared window). Only the recursion *shape* is
 * shared — entity fields + relation values, list elements, composite fields
 * (which is how generic `Data` slots are reached without naming them),
 * scalars/references left alone. Folding them into one traversal would mean
 * parameterising the transform's `ValueOutcome` machinery over a collector,
 * which buys nothing and couples the epoch to the migration overlay.
 *
 * Values handed here are already materialised (they came off a completed
 * `saveData`), so nothing lazy is forced: a `DatabaseReference` is a plain
 * [Data] that is neither [Composite] nor [TList] and contributes nothing.
 *
 * @param includeScalar also collect the id of each constant and value in the graph that this
 *   accepts. A block stamp wants the ones a service owns, since a reader that does not know one
 *   cannot parse past it; the realm epoch wants none, and stays on composite types.
 * @param maxDepth a defensive bound; real value graphs are a handful of levels
 *   deep, and a self-referential value would otherwise recurse forever.
 * @param onCutShort called when the bound stopped the walk above a value, so the answer may
 *   lack ids. A caller that must not under-name (a block stamp, the hold) widens its answer.
 */
fun containedTypeIds(
    value: Data,
    maxDepth: Int = CONTAINED_TYPE_IDS_MAX_DEPTH,
    includeScalar: ((String) -> Boolean)? = null,
    onCutShort: (() -> Unit)? = null,
): Set<String> {
    val ids = LinkedHashSet<String>()
    collectContainedTypeIds(value, ids, maxDepth, includeScalar, onCutShort)
    return ids
}

/** How deep [containedTypeIds] walks a value unless told otherwise. */
const val CONTAINED_TYPE_IDS_MAX_DEPTH: Int = 32

private fun collectContainedTypeIds(
    value: Data,
    into: MutableSet<String>,
    depth: Int,
    scalars: ((String) -> Boolean)?,
    onCutShort: (() -> Unit)?,
) {
    if (value is Reference) return
    // A scalar has no shape, but its type id is on the wire wherever a slot, list or union
    // holds it, and a constant's wherever it appears. Nothing lies below it, so it is read at
    // any depth.
    if (value is TConstant || value is TValue) {
        if (scalars != null && scalars(value.id)) into += value.id
        return
    }
    if (depth <= 0) {
        onCutShort?.invoke()
        return
    }
    when (value) {

        is Entity<*> -> {
            into += value.type.get()
            value.fields.values.forEach { collectContainedTypeIds(it, into, depth - 1, scalars, onCutShort) }
            // Relation property values are separately emitted as their own
            // blocks by `SyncObserver.processSavedData`, so their types are
            // part of what this write puts on the wire. Already-materialised
            // here (the observer reads the same map), never re-resolved.
            value.properties.values.forEach { collectContainedTypeIds(it, into, depth - 1, scalars, onCutShort) }
        }

        is TList<*> -> value.toList().forEach { element ->
            element?.let { collectContainedTypeIds(it, into, depth - 1, scalars, onCutShort) }
        }

        is Composite -> {
            val schema = value.schema
            into += schema.id.get()
            schema.values.toList().forEach { field ->
                val fieldId = field.id.get()
                val fieldValue: Data? = if (field.isOptional.get()) {
                    value.getOptionalField(fieldId)
                } else {
                    value.getField(fieldId)
                }
                fieldValue?.let { collectContainedTypeIds(it, into, depth - 1, scalars, onCutShort) }
            }
        }

        else -> Unit
    }
}
