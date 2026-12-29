package org.tenshu.sync.common

import org.tenshu.core.Composite
import org.tenshu.core.TByteArray
import org.tenshu.core.TString
import org.tenshu.core.core.TContext
import org.tenshu.core.core.create
import org.tenshu.core.entity.StringDataIdProviderSchema
import org.tenshu.core.number.TInteger
import org.tenshu.core.number.toTInteger
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.byteArray
import org.tenshu.core.schema.composite
import org.tenshu.core.schema.int
import org.tenshu.core.schema.string
import org.tenshu.core.schema.stringDataId
import org.tenshu.core.toTByteArray
import org.tenshu.core.toTString

/**
 * One block this device pulled and set aside, because this build cannot read it yet or because
 * it belongs to a service that is held (`core-schema-fence-relaxation.md` §4.4). The rows of
 * [org.tenshu.sync.SyncService.Collections.HELD_BLOCKS] are the **ledger**: the cursor has moved
 * past these blocks, so this row is the only copy this device will ever be served.
 *
 * Device-local and never synced. The block is kept as received, ciphertext and envelope, so a
 * replay opens it exactly as a fresh pull would. ⚠ A serialized copy, not a nested block: a
 * nested composite with an identity is stored as its own row, under the block's own key.
 */
interface HeldBlock : Composite {

    override val schema: CompositeSchema
        get() = Schema

    /** `<realm key>/<block id>`: a block pulled twice (a crash before the cursor moved) is one row. */
    val key: TString
        get() = getField(Fields.KEY)

    /** The shared realm's owner id, empty for the personal realm. */
    val realm: TString
        get() = getField(Fields.REALM)

    /** Arrival order within the store. Replay walks a realm's rows in this order. */
    val order: TInteger
        get() = getField(Fields.ORDER)

    /**
     * Why it waits: the ids this build was behind on or was holding when the block arrived,
     * [SERVICE_ID_SEPARATOR]-delimited and sorted. [BEHIND_A_FENCE] alone for a block that arrived
     * after its realm had stopped being read.
     */
    val services: TString
        get() = getField(Fields.SERVICES)

    /** The `SyncBlock` as received, serialized. */
    val blockBytes: TByteArray
        get() = getField(Fields.BLOCK_BYTES)

    companion object {
        const val ID = "tenshu/sync/heldBlock"

        const val SERVICE_ID_SEPARATOR = ","

        /** Not a service id: every real one is a path. */
        const val BEHIND_A_FENCE = "*"

        val DataIdProviderSchema: StringDataIdProviderSchema = stringDataId(
            id = "$ID/dataIdProvider",
            fieldRef = Fields.KEY,
        )

        val Schema: CompositeSchema = composite(
            id = ID,
            traits = listOf(DataIdProviderSchema),
            fields = {
                string(Fields.KEY)
                string(Fields.REALM)
                int(Fields.ORDER)
                string(Fields.SERVICES)
                byteArray(Fields.BLOCK_BYTES)
            },
        )

        fun keyOf(realmId: String?, blockId: String): String = realmId.orEmpty() + "/" + blockId

        fun create(
            context: TContext,
            realmId: String?,
            blockId: String,
            order: Long,
            services: Collection<String>,
            blockBytes: ByteArray,
        ): HeldBlock = context.create(
            type = ID,
            fields = listOf(
                keyOf(realmId, blockId).toTString(context),
                realmId.orEmpty().toTString(context),
                order.toTInteger(context),
                services.sorted().joinToString(SERVICE_ID_SEPARATOR).toTString(context),
                blockBytes.toTByteArray(context),
            ),
        )
    }

    object Fields {
        const val KEY = "$ID/key"
        const val REALM = "$ID/realm"
        const val ORDER = "$ID/order"
        const val SERVICES = "$ID/services"
        const val BLOCK_BYTES = "$ID/blockBytes"
    }
}

/** The ids of [HeldBlock.services], as a set. */
fun HeldBlock.serviceIds(): Set<String> =
    services.get().split(HeldBlock.SERVICE_ID_SEPARATOR).filter { it.isNotBlank() }.toSet()
