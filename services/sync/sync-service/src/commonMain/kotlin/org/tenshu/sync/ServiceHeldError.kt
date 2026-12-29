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
 * A write was refused because its type belongs to a service this device is holding: another
 * device has written that service's rows at a version this build cannot read, so they wait for
 * an update and this device's copy is read-only until then
 * (`core-schema-fence-relaxation.md` §4.11).
 */
interface ServiceHeldError : TError {

    override val schema: CompositeSchema
        get() = Schema

    /** The held service the refused type belongs to. */
    val serviceId: TString
        get() = getField(Fields.SERVICE_ID)

    companion object {
        const val ID = "${SyncService.ID}/error/serviceHeld"

        val Schema: CompositeSchema = composite(
            id = ID,
            parent = TError.Schema,
            fields = { string(Fields.SERVICE_ID) },
        )

        fun create(context: TContext, serviceId: String): ServiceHeldError = context.create(
            type = ID,
            fields = listOf(serviceId.toTString(context)),
        )
    }

    object Fields {
        const val SERVICE_ID = "$ID/serviceId"
    }
}
