package org.tenshu.sync

import org.tenshu.core.Composite
import org.tenshu.core.TBoolean
import org.tenshu.core.TString
import org.tenshu.core.core.TContext
import org.tenshu.core.core.create
import org.tenshu.core.entity.StringDataIdProviderSchema
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.boolean
import org.tenshu.core.schema.composite
import org.tenshu.core.schema.string
import org.tenshu.core.schema.stringDataId
import org.tenshu.core.schema.timestamp
import org.tenshu.core.time.UnixInstant

/**
 * Whether a folder shared **with** this member is ending because its owner closed their account
 * (`shared-realm-lifecycle.md` §7.2, SL-7): the answer [GetShareAvailability] gives for one realm.
 *
 * ⚠⚠ Not stored and not `Syncable`: the proxy derives it from the relay's `standing` answer and keeps it in memory, so
 * it reshapes nothing and owes no version bump (House Rule 9). It crosses only the app↔Control channel.
 */
interface ShareAvailability : Composite {

    override val schema: CompositeSchema get() = Schema

    val realmId: TString get() = getField(Fields.REALM_ID)

    /**
     * When the folder stops being available, from a commerce-signed closure record this device verified; `0` when it
     * is not ending.
     */
    val erasesAt: UnixInstant get() = getField(Fields.ERASES_AT)

    /**
     * The relay holds nothing for this folder any more. ⚠⚠ Unsigned: the app offers *Remove from this device*, and
     * nothing is ever removed on it alone (decision 12.4).
     */
    val unavailable: TBoolean get() = getField(Fields.UNAVAILABLE)

    companion object {
        const val ID = "tenshu/sync/shareAvailability"

        val DataIdProviderSchema: StringDataIdProviderSchema = stringDataId(
            id = "$ID/dataIdProvider",
            fieldRef = Fields.REALM_ID,
        )

        val Schema: CompositeSchema = composite(
            id = ID,
            traits = listOf(DataIdProviderSchema),
            fields = {
                string(Fields.REALM_ID)
                timestamp(Fields.ERASES_AT)
                boolean(Fields.UNAVAILABLE)
            },
        )

        fun create(context: TContext, realmId: String, erasesAt: Long, unavailable: Boolean): ShareAvailability =
            context.create(type = ID, fields = listOf(realmId, erasesAt, unavailable))
    }

    object Fields {
        const val REALM_ID = "$ID/realmId"
        const val ERASES_AT = "$ID/erasesAt"
        const val UNAVAILABLE = "$ID/unavailable"
    }
}
