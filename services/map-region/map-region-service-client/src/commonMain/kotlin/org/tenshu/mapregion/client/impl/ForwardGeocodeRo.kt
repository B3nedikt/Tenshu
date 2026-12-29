package org.tenshu.mapregion.client.impl

import org.tenshu.core.Data
import org.tenshu.core.common.impl.OperationDto
import org.tenshu.core.common.impl.OperationRo
import org.tenshu.core.core.TContext
import org.tenshu.core.mapregion.ForwardGeocode
import org.tenshu.core.number.toTInteger
import org.tenshu.core.request.RequestChain
import org.tenshu.core.request.RequestObject
import org.tenshu.core.request.roProvider
import org.tenshu.core.schema.OperationSchema
import org.tenshu.core.schema.toType
import org.tenshu.core.toTString

/**
 * Client stub for [ForwardGeocode]. Erases the return to `Data` like `RailLinesInRo`: the concrete
 * `TList<PlaceCandidate>` is materialised from the wire response by the DTO factory registered in
 * `mapRegionServiceCommonModule` at `execute()` time.
 */
internal class ForwardGeocodeRo(
    requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), ForwardGeocode {

    override val schema: OperationSchema get() = ForwardGeocode.Schema

    override fun forwardGeocode(words: String, language: String, limit: Long): RequestObject {
        val nextChain = requestChain.addArray(
            OperationDto(
                params = mapOf(
                    ForwardGeocode.Params.WORDS to words.toTString(context),
                    ForwardGeocode.Params.LANGUAGE to language.toTString(context),
                    ForwardGeocode.Params.LIMIT to limit.toTInteger(context),
                ),
                schema = schema
            )
        )
        @Suppress("UNCHECKED_CAST")
        return context.roProvider().createRequestObject<Data>(
            type = Data.Schema.toType(),
            requestChain = nextChain,
            context = context
        ) as RequestObject
    }
}
