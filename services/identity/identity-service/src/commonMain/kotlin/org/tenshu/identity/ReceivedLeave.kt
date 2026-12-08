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
 * An owner's record of a verified leave notice it has not yet acted on (`shared-realm-lifecycle.md` §6.1).
 *
 * ⚠⚠ The mailbox pickup is destructive. A notice is saved here, verified, **before** the removal it triggers runs, so
 * a removal that has to wait (another owner device's rotation still syncing) or fails offline is tried again on the
 * next poll rather than lost. Deleted once the member's signed revocation is recorded.
 *
 * Keyed `"$realmId/$memberId"`: never `::`, which would route it into the share. `Syncable`, so any owner device can
 * finish it.
 */
interface ReceivedLeave : Composite {

    override val schema: CompositeSchema get() = Schema

    val compositeKey: TString get() = getField(Fields.COMPOSITE_KEY)

    val realmId: TString get() = getField(Fields.REALM_ID)

    val memberId: TString get() = getField(Fields.MEMBER_ID)

    /** When the member signed the notice, by the member's clock. Shown, never trusted for ordering. */
    val leftAt: UnixInstant get() = getField(Fields.LEFT_AT)

    companion object {
        const val ID = "tenshu/identity/receivedLeave"

        fun compositeKey(realmId: String, memberId: String): String = "$realmId/$memberId"

        val DataIdProviderSchema: StringDataIdProviderSchema = stringDataId(
            id = "$ID/dataIdProvider",
            fieldRef = Fields.COMPOSITE_KEY,
        )

        val Schema: CompositeSchema = composite(
            id = ID,
            traits = listOf(DataIdProviderSchema, Syncable(SyncStrategy.Eager)),
            fields = {
                string(Fields.COMPOSITE_KEY)
                string(Fields.REALM_ID)
                string(Fields.MEMBER_ID)
                timestamp(Fields.LEFT_AT)
            },
        )

        fun create(context: TContext, realmId: String, memberId: String, leftAt: Long): ReceivedLeave = context.create(
            type = ID,
            fields = listOf(compositeKey(realmId, memberId), realmId, memberId, leftAt),
        )
    }

    object Fields {
        const val COMPOSITE_KEY = "$ID/compositeKey"
        const val REALM_ID = "$ID/realmId"
        const val MEMBER_ID = "$ID/memberId"
        const val LEFT_AT = "$ID/leftAt"
    }
}
