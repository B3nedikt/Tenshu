package org.tenshu.calendar.client.impl

import org.tenshu.calendar.Event
import org.tenshu.calendar.EventDayOf
import org.tenshu.core.TBoolean
import org.tenshu.core.common.impl.OperationDto
import org.tenshu.core.common.impl.OperationRo
import org.tenshu.core.core.TContext
import org.tenshu.core.number.TInteger
import org.tenshu.core.request.RequestChain
import org.tenshu.core.request.roProvider
import org.tenshu.core.schema.toType

/**
 * Request-object binding for [Event.StartDay] / [Event.EndDay]'s resolver.
 *
 * ⚠⚠ Not optional plumbing (`FileCategoryOfRo`'s reason): a dynamic property's template dispatches
 * through the CLIENT module's `roFactory`, so without this every window read dies with
 * `Operation tenshu/calendar/service/eventDayOf not found`.
 */
internal class EventDayOfRo(
    requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), EventDayOf {

    override fun dayOf(event: Event, end: TBoolean): TInteger {
        val nextChain = requestChain.addArray(
            OperationDto(
                params = mapOf(EventDayOf.Params.EVENT to event, EventDayOf.Params.END to end),
                schema = schema,
            )
        )
        return context.roProvider().createRequestObject(TInteger.Schema.toType(), nextChain, context)
    }
}
