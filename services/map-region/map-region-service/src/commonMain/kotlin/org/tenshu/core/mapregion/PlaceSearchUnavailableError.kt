package org.tenshu.core.mapregion

import org.tenshu.core.TError
import org.tenshu.core.TString
import org.tenshu.core.core.TContext
import org.tenshu.core.core.create
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.composite
import org.tenshu.core.schema.string
import org.tenshu.core.toTString

/**
 * [ForwardGeocode] could not look: Control refused the caller ([REFUSED]: not Photos, or this device's
 * switch is not on) or the geocoder could not be reached ([UNREACHABLE]).
 *
 * ⚠⚠ A failure, never an empty list: an empty list says the name exists nowhere, and the app would
 * tell the user so, and keep that answer, while the truth is that nothing was asked.
 */
interface PlaceSearchUnavailableError : TError {

    override val schema: CompositeSchema get() = Schema

    /** [REFUSED] or [UNREACHABLE]. */
    val reason: TString
        get() = getField(Fields.REASON)

    companion object {
        const val ID = "${MapRegionService.ID}/error/placeSearchUnavailable"

        const val REFUSED = "refused"
        const val UNREACHABLE = "unreachable"

        val Schema: CompositeSchema = composite(
            id = ID,
            parent = TError.Schema,
            fields = {
                string(Fields.REASON)
            },
        )

        fun create(context: TContext, reason: String): PlaceSearchUnavailableError = context.create(
            type = ID,
            fields = listOf(reason.toTString(context)),
        )
    }

    object Fields {
        const val REASON = "$ID/reason"
    }
}
