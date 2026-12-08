package org.tenshu.identity.client.impl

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
import org.tenshu.identity.DismissEndedShare

internal class DismissEndedShareRo(
    override val requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), DismissEndedShare {

    override val schema: OperationSchema
        get() = DismissEndedShare.Schema

    override fun dismissEndedShare(realmId: String): RequestObject {
        val nextChain = requestChain.addArray(
            OperationDto(
                params = mapOf(DismissEndedShare.Params.REALM_ID to realmId.toTString(context)),
                schema = schema,
            ),
        )
        return context.roProvider().createRequestObject<Data>(
            type = Data.Schema.toType(),
            requestChain = nextChain,
            context = context,
        ) as RequestObject
    }
}
