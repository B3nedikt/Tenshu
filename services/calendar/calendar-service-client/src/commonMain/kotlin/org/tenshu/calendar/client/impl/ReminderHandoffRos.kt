package org.tenshu.calendar.client.impl

import org.tenshu.calendar.ActOnReminderAlert
import org.tenshu.calendar.ConfirmReminderHandoff
import org.tenshu.calendar.PlannedReminderAlerts
import org.tenshu.calendar.ReminderAlertPlan
import org.tenshu.core.TBoolean
import org.tenshu.core.common.impl.OperationDto
import org.tenshu.core.common.impl.OperationRo
import org.tenshu.core.core.TContext
import org.tenshu.core.request.RequestChain
import org.tenshu.core.request.RequestObject
import org.tenshu.core.request.roProvider
import org.tenshu.core.schema.toType
import org.tenshu.core.toTString

internal class PlannedReminderAlertsRo(
    requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), PlannedReminderAlerts {

    override fun plannedReminderAlerts(): RequestObject {
        val nextChain = requestChain.addArray(OperationDto(params = emptyMap(), schema = schema))
        return context.roProvider().createRequestObject(
            type = ReminderAlertPlan.Schema.toType(),
            requestChain = nextChain,
            context = context,
        )
    }
}

internal class ConfirmReminderHandoffRo(
    requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), ConfirmReminderHandoff {

    override fun confirmReminderHandoff(revision: String): RequestObject {
        val nextChain = requestChain.addArray(
            OperationDto(
                params = mapOf(ConfirmReminderHandoff.Params.REVISION to revision.toTString(context)),
                schema = schema,
            )
        )
        return context.roProvider().createRequestObject(
            type = TBoolean.Schema.toType(),
            requestChain = nextChain,
            context = context,
        )
    }
}

internal class ActOnReminderAlertRo(
    requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), ActOnReminderAlert {

    override fun actOnReminderAlert(tapPayload: String, actionId: String): RequestObject {
        val nextChain = requestChain.addArray(
            OperationDto(
                params = mapOf(
                    ActOnReminderAlert.Params.TAP_PAYLOAD to tapPayload.toTString(context),
                    ActOnReminderAlert.Params.ACTION_ID to actionId.toTString(context),
                ),
                schema = schema,
            )
        )
        return context.roProvider().createRequestObject(
            type = TBoolean.Schema.toType(),
            requestChain = nextChain,
            context = context,
        )
    }
}
