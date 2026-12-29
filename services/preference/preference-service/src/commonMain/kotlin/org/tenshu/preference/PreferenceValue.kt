package org.tenshu.preference

import org.tenshu.core.schema.ConstantSchema
import org.tenshu.core.trait.TraitSchema
import org.tenshu.core.schema.constant
import org.tenshu.core.schema.trait
import org.tenshu.core.trait.Trait

/**
 * Marker for a type that may be stored as a preference value ([Setting.value]), beside the
 * primitives the slot names itself.
 *
 * The type's owner opts in, so this module never names a type of a service that depends on it:
 *  - a **composite** places [Schema] in its `traits`;
 *  - a **constant family** takes [ConstantRoot] as the parent of its root, because a constant
 *    carries no traits.
 *
 * ⚠⚠ Opting a type in makes it synced data: older devices can then be sent it in a preference
 * row. Bump the **opting type's** service version in the same change
 * (`core-schema-fence-relaxation.md` §3.2). The shape baseline reports the new class, and for a
 * constant family the changed parent.
 */
interface PreferenceValue : Trait {
    companion object {
        const val ID = "tenshu/preference/value"

        val Schema: TraitSchema = trait(id = ID)

        const val CONSTANT_ID = "$ID/constant"

        /** The root every constant family usable as a preference value descends from. */
        val ConstantRoot: ConstantSchema = constant(CONSTANT_ID)
    }
}
