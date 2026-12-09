package org.tenshu.ingest.client.impl

import org.tenshu.core.common.impl.OperationDto
import org.tenshu.core.common.impl.OperationRo
import org.tenshu.core.core.TContext
import org.tenshu.core.ingest.CountSecurityScopedFolderMedia
import org.tenshu.core.number.TInteger
import org.tenshu.core.request.RequestChain
import org.tenshu.core.request.RequestObject
import org.tenshu.core.request.roProvider
import org.tenshu.core.schema.toType
import org.tenshu.core.toTString

internal class CountSecurityScopedFolderMediaRo(
    requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), CountSecurityScopedFolderMedia {
    override fun countSecurityScopedFolderMedia(grant: String): RequestObject {
        val nextChain = requestChain.addArray(
            OperationDto(
                params = mapOf(CountSecurityScopedFolderMedia.Params.GRANT to grant.toTString(context)),
                schema = schema,
            ),
        )
        return context.roProvider().createRequestObject(
            type = TInteger.Schema.toType(),
            requestChain = nextChain,
            context = context,
        )
    }
}
