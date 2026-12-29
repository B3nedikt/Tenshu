package org.tenshu.timeline.client.impl

import org.tenshu.core.common.impl.OperationDto
import org.tenshu.core.common.impl.OperationRo
import org.tenshu.core.core.TContext
import org.tenshu.core.number.TInteger
import org.tenshu.core.request.RequestChain
import org.tenshu.core.request.roProvider
import org.tenshu.core.schema.toType
import org.tenshu.core.timeline.Moment
import org.tenshu.core.timeline.MomentEndOf

/**
 * Request-object binding for [Moment.EndsAt]'s resolver.
 *
 * ⚠⚠ Not optional plumbing (`EventDayOfRo`'s reason): a dynamic property's template dispatches
 * through the CLIENT module's `roFactory`, so without this every windowed moment read dies with
 * `Operation tenshu/timeline/service/momentEndOf not found`.
 */
internal class MomentEndOfRo(
    requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), MomentEndOf {

    override fun endOf(moment: Moment): TInteger {
        val nextChain = requestChain.addArray(
            OperationDto(
                params = mapOf(MomentEndOf.Params.MOMENT to moment),
                schema = schema,
            )
        )
        return context.roProvider().createRequestObject(TInteger.Schema.toType(), nextChain, context)
    }
}
