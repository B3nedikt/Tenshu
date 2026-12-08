package org.tenshu.identity

import org.tenshu.core.Composite
import org.tenshu.core.TString
import org.tenshu.core.core.TContext
import org.tenshu.core.core.create
import org.tenshu.core.entity.StringDataIdProviderSchema
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.composite
import org.tenshu.core.schema.string
import org.tenshu.core.schema.stringDataId
import org.tenshu.core.schema.timestamp
import org.tenshu.core.time.UnixInstant
import org.tenshu.core.trait.SyncStrategy
import org.tenshu.core.trait.Syncable

/**
 * The owner's record that a shared realm's **re-seal pass** finished for one key (`shared-realm-lifecycle.md` §5.6,
 * SL-3): every live `SharedFile` row was re-emitted under that key, and every live manifest has a key-scoped copy
 * sealed under it. Any owner device that holds the realm's current key and finds no row naming it runs the pass,
 * so a pass one device began, or a rotation an older app made, is finished by another.
 *
 * Written only when a pass completes. ⚠ A row naming another key means "not done for the current key", never
 * "done": two owner devices may race, and the loser simply runs an idempotent pass again.
 *
 * `Syncable(Eager)` in the owner's **personal** realm, keyed by [realmId] (⚠ never `::`, which routes a row into the
 * shared realm), with [keyId] = `sha256(owner's wrapped Kr)`, as `RealmKeyGeneration` keys it.
 */
interface RealmRewrap : Composite {

    override val schema: CompositeSchema get() = Schema

    val realmId: TString get() = getField(Fields.REALM_ID)

    /** The key the finished pass re-sealed under. */
    val keyId: TString get() = getField(Fields.KEY_ID)

    /** That key's generation (`RealmKeyGeneration`), for reading the log; the pass is matched on [keyId]. */
    val keyGeneration: UnixInstant get() = getField(Fields.KEY_GENERATION)

    companion object {
        const val ID = "tenshu/identity/realmRewrap"

        val DataIdProviderSchema: StringDataIdProviderSchema = stringDataId(
            id = "$ID/dataIdProvider",
            fieldRef = Fields.REALM_ID,
        )

        val Schema: CompositeSchema = composite(
            id = ID,
            traits = listOf(DataIdProviderSchema, Syncable(SyncStrategy.Eager)),
            fields = {
                string(Fields.REALM_ID)
                string(Fields.KEY_ID)
                timestamp(Fields.KEY_GENERATION)
            },
        )

        fun create(context: TContext, realmId: String, keyId: String, keyGeneration: Long): RealmRewrap =
            context.create(type = ID, fields = listOf(realmId, keyId, keyGeneration))
    }

    object Fields {
        const val REALM_ID = "$ID/realmId"
        const val KEY_ID = "$ID/keyId"
        const val KEY_GENERATION = "$ID/keyGeneration"
    }
}
