package org.tenshu.sync.client.impl

import org.tenshu.core.Data
import org.tenshu.core.common.impl.OperationDto
import org.tenshu.core.common.impl.OperationRo
import org.tenshu.core.core.TContext
import org.tenshu.core.request.RequestChain
import org.tenshu.core.request.RequestObject
import org.tenshu.core.request.roProvider
import org.tenshu.core.schema.OperationSchema
import org.tenshu.core.schema.toType
import org.tenshu.core.toTString
import org.tenshu.sync.PlaceSharedRealm

internal class PlaceSharedRealmRo(
    override val requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), PlaceSharedRealm {

    override val schema: OperationSchema
        get() = PlaceSharedRealm.Schema

    override fun placeSharedRealm(realmId: String, parentPath: String?, name: String?): RequestObject {
        val params = buildMap<String, Data> {
            put(PlaceSharedRealm.Params.REALM_ID, realmId.toTString(context))
            // ⚠ Both absent means "remove": an absent optional is the removal, never a blank string.
            if (parentPath != null) put(PlaceSharedRealm.Params.PARENT_PATH, parentPath.toTString(context))
            if (name != null) put(PlaceSharedRealm.Params.NAME, name.toTString(context))
        }
        val nextChain = requestChain.addArray(OperationDto(params = params, schema = schema))
        @Suppress("UNCHECKED_CAST")
        return context.roProvider().createRequestObject<Data>(
            type = Data.Schema.toType(),
            requestChain = nextChain,
            context = context,
        ) as RequestObject
    }
}
