package org.tenshu.photo.client.impl

import org.tenshu.core.Data
import org.tenshu.core.common.impl.OperationDto
import org.tenshu.core.common.impl.OperationRo
import org.tenshu.core.core.TContext
import org.tenshu.core.request.RequestChain
import org.tenshu.core.request.RequestObject
import org.tenshu.core.request.roProvider
import org.tenshu.core.schema.toType
import org.tenshu.core.toTString
import org.tenshu.photo.SetPhotoCaption

internal class SetPhotoCaptionRo(
    requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), SetPhotoCaption {

    override fun setPhotoCaption(contentId: String, text: String): RequestObject {
        val params = buildMap<String, Data> {
            put(SetPhotoCaption.Params.CONTENT_ID, contentId.toTString(context))
            put(SetPhotoCaption.Params.TEXT, text.toTString(context))
        }
        val nextChain = requestChain.addArray(OperationDto(params = params, schema = schema))
        return context.roProvider().createRequestObject(
            type = Data.Schema.toType(),
            requestChain = nextChain,
            context = context,
        )
    }
}
