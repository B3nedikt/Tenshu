package org.tenshu.timeline.client.impl

import org.tenshu.core.TBoolean
import org.tenshu.core.common.impl.OperationDto
import org.tenshu.core.common.impl.OperationRo
import org.tenshu.core.core.TContext
import org.tenshu.core.request.RequestChain
import org.tenshu.core.request.roProvider
import org.tenshu.core.schema.toType
import org.tenshu.core.timeline.MovementTrace
import org.tenshu.core.timeline.ResolveTransitStops
import org.tenshu.core.timeline.TransitStops

internal class ResolveTransitStopsRo(
    requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), ResolveTransitStops {

    override fun resolveTransitStops(trace: MovementTrace, allowGeocoding: TBoolean): TransitStops {
        val nextChain = requestChain.addArray(
            OperationDto(
                params = mapOf(
                    ResolveTransitStops.Params.TRACE to trace,
                    ResolveTransitStops.Params.ALLOW_GEOCODING to allowGeocoding,
                ),
                schema = schema,
            )
        )
        @Suppress("UNCHECKED_CAST")
        return context.roProvider()
            .createRequestObject(TransitStops.Schema.toType(), nextChain, context) as TransitStops
    }
}
