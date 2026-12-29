package org.tenshu.sync

import org.tenshu.core.Composite
import org.tenshu.core.TString
import org.tenshu.core.core.TContext
import org.tenshu.core.core.create
import org.tenshu.core.entity.CompositeDataIdProvider
import org.tenshu.core.entity.StringDataIdProviderSchema
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.composite
import org.tenshu.core.schema.string
import org.tenshu.core.schema.stringDataId

/**
 * Which services this device **holds** (`core-schema-fence-relaxation.md` §4.6): another device
 * wrote them at a version this build cannot read, so their new rows wait for an update and this
 * device does not write them. Everything else keeps syncing.
 *
 * One row, written by the proxy when the held set changes. Stored on this device and never
 * synced. ⚠ Not [SchemaFenceStatus], and it must not borrow that row's meaning: a fence says a
 * realm has stopped pulling, and an app built before this row shows nothing for a hold, which
 * is right for it.
 *
 * ⚠ Read positionally by apps of other versions over IPC, like every status row: the shape is
 * frozen. A change is a new composite id.
 */
interface SchemaHoldStatus : Composite {

    val key: TString
        get() = getField(Field.KEY)

    /** The held service ids, sorted and joined by [SERVICE_ID_SEPARATOR]; empty when nothing is held. */
    val heldServiceIds: TString
        get() = getField(Field.HELD_SERVICE_IDS)

    companion object {
        const val ID = "tenshu/sync/schema/holdStatus"

        /** The one row's key. */
        const val SINGLETON_KEY = "current"

        /** Never occurs inside a service id. */
        const val SERVICE_ID_SEPARATOR = ","

        val Schema: CompositeSchema = composite(
            id = ID,
            parent = Composite.Schema,
            traits = listOf(SchemaHoldStatusDataIdProvider.Schema),
            fields = {
                string(Field.KEY)
                string(Field.HELD_SERVICE_IDS)
            },
        )

        fun create(context: TContext, heldServiceIds: Collection<String>): SchemaHoldStatus = context.create(
            type = ID,
            fields = listOf(SINGLETON_KEY, heldServiceIds.sorted().joinToString(SERVICE_ID_SEPARATOR)),
        )
    }

    object Field {
        const val KEY = "$ID/key"
        const val HELD_SERVICE_IDS = "$ID/heldServiceIds"
    }
}

/** The held service ids as a list: the read side of [SchemaHoldStatus.heldServiceIds]. */
fun SchemaHoldStatus.heldServices(): List<String> =
    heldServiceIds.get().split(SchemaHoldStatus.SERVICE_ID_SEPARATOR).filter { it.isNotBlank() }

/** Identity of the single [SchemaHoldStatus] row, keyed on [SchemaHoldStatus.Field.KEY]. */
interface SchemaHoldStatusDataIdProvider : CompositeDataIdProvider<SchemaHoldStatus> {

    override val schema: StringDataIdProviderSchema
        get() = Schema

    companion object {
        const val ID = "tenshu/sync/schema/holdStatus/dataIdProvider"

        val Schema: StringDataIdProviderSchema = stringDataId(id = ID, fieldRef = SchemaHoldStatus.Field.KEY)
    }
}
