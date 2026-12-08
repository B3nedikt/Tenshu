package org.tenshu.mia.client.impl

import org.tenshu.core.TByteArray
import org.tenshu.core.common.impl.OperationDto
import org.tenshu.core.common.impl.OperationRo
import org.tenshu.core.core.TContext
import org.tenshu.core.number.toTInteger
import org.tenshu.core.request.RequestChain
import org.tenshu.core.request.RequestObject
import org.tenshu.core.request.roProvider
import org.tenshu.core.schema.toType
import org.tenshu.core.toTString
import org.tenshu.mia.PreviewMiaHit

internal class PreviewMiaHitRo(
    requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), PreviewMiaHit {

    override fun previewMiaHit(typeId: String, key: String, width: Int, height: Int): RequestObject {
        val nextChain = requestChain.addArray(
            OperationDto(
                params = mapOf(
                    PreviewMiaHit.Params.TYPE_ID to typeId.toTString(context),
                    PreviewMiaHit.Params.KEY to key.toTString(context),
                    PreviewMiaHit.Params.WIDTH to width.toLong().toTInteger(context),
                    PreviewMiaHit.Params.HEIGHT to height.toLong().toTInteger(context),
                ),
                schema = schema,
            )
        )
        return context.roProvider().createRequestObject(
            type = TByteArray.Schema.toType(),
            requestChain = nextChain,
            context = context,
        )
    }
}
