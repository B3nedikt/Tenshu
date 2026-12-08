package org.tenshu.sync.client.impl

import org.tenshu.core.common.impl.OperationDto
import org.tenshu.core.common.impl.OperationRo
import org.tenshu.core.common.request.createStreamId
import org.tenshu.core.common.request.streamId
import org.tenshu.core.common.util.toInteger
import org.tenshu.core.core.TContext
import org.tenshu.core.request.RequestChain
import org.tenshu.core.request.RequestObject
import org.tenshu.core.request.roProvider
import org.tenshu.core.schema.OperationSchema
import org.tenshu.core.schema.toType
import org.tenshu.core.toTString
import org.tenshu.sync.ContentFetchProgress

/**
 * Client RO for the [ContentFetchProgress] **stream** op: stamps a fresh `streamId` onto the chain and carries it
 * with the resolve triple, so the proxy pushes [org.tenshu.sync.ContentFetchProgressValue] elements back on it. The
 * `StreamOperation` trait on [ContentFetchProgress.Schema] routes `.asStreamInteractor()` to a stream interactor.
 */
internal class ContentFetchProgressRo(
    requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), ContentFetchProgress {

    override val schema: OperationSchema
        get() = ContentFetchProgress.Schema

    override fun contentFetchProgress(entityType: String, entityKey: String, propertyId: String): RequestObject {
        val streamIdChain = requestChain.createStreamId()
        val streamId = streamIdChain.streamId

        val nextChain = streamIdChain.addArray(
            OperationDto(
                params = mapOf(
                    ContentFetchProgress.Params.ENTITY_TYPE to entityType.toTString(context),
                    ContentFetchProgress.Params.ENTITY_KEY to entityKey.toTString(context),
                    ContentFetchProgress.Params.PROPERTY_ID to propertyId.toTString(context),
                    ContentFetchProgress.Params.STREAM_ID to streamId.toInteger(),
                ),
                schema = schema
            )
        )

        return context.roProvider().createRequestObject<RequestObject>(
            type = ContentFetchProgress.Schema.toType(),
            requestChain = nextChain,
            context = context
        )
    }
}
