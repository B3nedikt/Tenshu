package org.tenshu.core.common.schema

import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.id
import org.tenshu.core.collection.list.toList
import org.tenshu.core.core.SchemaProvider
import org.tenshu.core.entity.Entity
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.DataSchema
import org.tenshu.core.schema.Field
import org.tenshu.core.schema.hasTrait
import org.tenshu.core.schema.holds
import org.tenshu.core.schema.isSubtypeOf

/**
 * A row was about to be written with a value its `genericData` slot does not declare
 * ([Field.holds]).
 *
 * For first-party code a programming error: the slot's declaration and the code that writes it
 * ship in one build, and the fix is to add the type to the slot's `of` and bump the **admitted
 * type's** service version (`core-schema-fence-relaxation.md` §3.2). ⚠ A client can also cause
 * it, because `WriteSetting` forwards whatever value its caller sends, and so can re-saving a
 * row a newer peer wrote with a type this build's slot does not hold (§3.9).
 */
class GenericSlotViolation(
    val rowTypeId: String,
    val fieldId: String,
    val valueTypeId: String,
    val holds: Set<String>,
) : IllegalArgumentException(
    "genericData field '$fieldId' of '$rowTypeId' does not hold '$valueTypeId'. It holds: " +
        "${holds.sorted().joinToString()}. To admit the type, add it to the field's `of` and " +
        "bump the admitted type's service version: older devices can then be sent it in this row."
)

/**
 * Whether a value of [valueSchema] may be written into this slot: its own id, an ancestor's, or
 * the id of a trait it carries is in [Field.holds]. A field with no bound admits everything.
 */
fun Field.admits(valueSchema: DataSchema): Boolean {
    val bound = holds ?: return true
    return bound.any { valueSchema.isSubtypeOf(it) || valueSchema.hasTrait(it) }
}

/**
 * Throws [GenericSlotViolation] when one of [row]'s own `genericData` slots carries a value
 * outside its bound.
 *
 * Runs where a row is authored on this device and never where a peer's row is applied: a type a
 * peer widened its slot to is a routine thing to receive, and the realm fence is what answers it.
 *
 * ⚠ Only [row]'s own fields are looked at, not rows nested inside it. That is enough because a
 * composite with a slot is never another composite's field type, which
 * `SchemaDataClassification` reports if it stops being true.
 */
fun SchemaProvider.requireGenericSlotsWithinBounds(row: Data) {
    val rowTypeId = if (row is Entity<*>) row.type.get() else row.id
    val schema = getSchema(rowTypeId) as? CompositeSchema ?: return
    for (field in schema.values.toList()) {
        val bound = field.holds ?: continue
        val fieldId = field.id.get()
        val value: Data = when (row) {
            is Entity<*> -> row.getFieldValue<Data?>(fieldId)
            is Composite ->
                if (field.isOptional.get()) row.getOptionalField(fieldId) else row.getField(fieldId)
            else -> null
        } ?: continue
        val valueSchema = if (value is Entity<*>) getSchema(value.type.get()) else value.schema
        if (valueSchema == null || !field.admits(valueSchema)) {
            throw GenericSlotViolation(
                rowTypeId = rowTypeId,
                fieldId = fieldId,
                valueTypeId = valueSchema?.id?.get() ?: value.id,
                holds = bound,
            )
        }
    }
}
