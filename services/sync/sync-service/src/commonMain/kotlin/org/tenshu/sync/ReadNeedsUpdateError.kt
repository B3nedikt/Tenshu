package org.tenshu.sync

import org.tenshu.core.TError
import org.tenshu.core.TString
import org.tenshu.core.core.TContext
import org.tenshu.core.core.create
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.composite
import org.tenshu.core.schema.string
import org.tenshu.core.toTString

/**
 * A read the user asked for (a file opened, a stream started) found only data this build cannot
 * read: another device wrote it at a newer version, and it waits for an update
 * (`core-schema-fence-relaxation.md` §4.15). The answer to "why did nothing arrive".
 */
interface ReadNeedsUpdateError : TError {

    override val schema: CompositeSchema
        get() = Schema

    /** The services that are ahead, sorted and joined by [SERVICE_ID_SEPARATOR]. */
    val serviceIds: TString
        get() = getField(Fields.SERVICE_IDS)

    companion object {
        const val ID = "${SyncService.ID}/error/readNeedsUpdate"

        /** Never occurs inside a service id. */
        const val SERVICE_ID_SEPARATOR = ","

        val Schema: CompositeSchema = composite(
            id = ID,
            parent = TError.Schema,
            fields = { string(Fields.SERVICE_IDS) },
        )

        fun create(context: TContext, serviceIds: Collection<String>): ReadNeedsUpdateError = context.create(
            type = ID,
            fields = listOf(serviceIds.sorted().joinToString(SERVICE_ID_SEPARATOR).toTString(context)),
        )
    }

    object Fields {
        const val SERVICE_IDS = "$ID/serviceIds"
    }
}

/** The services that are ahead, as a list: the read side of [ReadNeedsUpdateError.serviceIds]. */
fun ReadNeedsUpdateError.aheadServices(): List<String> =
    serviceIds.get().split(ReadNeedsUpdateError.SERVICE_ID_SEPARATOR).filter { it.isNotBlank() }
