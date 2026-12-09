package org.tenshu.file.client.impl

import org.tenshu.core.Data
import org.tenshu.core.common.impl.OperationDto
import org.tenshu.core.common.impl.OperationRo
import org.tenshu.core.core.TContext
import org.tenshu.core.file.system.ReadSharedThumbnail
import org.tenshu.core.request.RequestChain
import org.tenshu.core.request.RequestObject
import org.tenshu.core.request.roProvider
import org.tenshu.core.schema.toType
import org.tenshu.core.toTString

internal class ReadSharedThumbnailRo(
    requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), ReadSharedThumbnail {

    override fun readSharedThumbnail(realmId: String, fileId: String, thumbnailClass: String): RequestObject {
        val nextChain = requestChain.addArray(
            OperationDto(
                params = mapOf(
                    ReadSharedThumbnail.Params.REALM_ID to realmId.toTString(context),
                    ReadSharedThumbnail.Params.FILE_ID to fileId.toTString(context),
                    ReadSharedThumbnail.Params.THUMBNAIL_CLASS to thumbnailClass.toTString(context),
                ),
                schema = schema
            )
        )

        return context.roProvider().createRequestObject<Data>(
            type = Data.Schema.toType(),
            requestChain = nextChain,
            context = context
        ) as RequestObject
    }
}
