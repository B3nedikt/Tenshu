package org.tenshu.timeline.proxy.executor

import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.proxy.executor.SyncOperationImplementation
import org.tenshu.core.entity.Entity
import org.tenshu.core.number.TInteger
import org.tenshu.core.number.toTInteger
import org.tenshu.core.timeline.Moment
import org.tenshu.core.timeline.MomentEndOf

/**
 * [MomentEndOf]: when a moment ends, epoch ms, through [MomentEndOf.endsAtMs].
 *
 * ⚠ Synchronous and store-free on purpose: it runs once per row of a window scan.
 */
internal class MomentEndOfImplementation : SyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        // ⚠ `caller` FIRST (`EventDayOfImplementation`'s reason): inside a dynamic-property template
        // the MOMENT param is the chain's recording placeholder, while `caller` is the row the
        // engine is resolving. The param is the fallback for a direct `moment.endOf()` call.
        val moment = caller as? Composite
            ?: params?.get(MomentEndOf.Params.MOMENT) as? Composite
            ?: error("Parameter ${MomentEndOf.Params.MOMENT} is required")

        val endsAt = MomentEndOf.endsAtMs(
            timestampMs = moment.number(Moment.Fields.TIMESTAMP),
            durationSec = moment.number(Moment.Fields.DURATION_SEC),
        )
        return endsAt.toTInteger(sessionContext.context) as T
    }

    private fun Composite.number(fieldId: String): Long = when (this) {
        is Entity<*> -> getFieldValue<TInteger>(fieldId).get()
        else -> getField<TInteger>(fieldId).get()
    }
}
