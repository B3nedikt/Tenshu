package org.tenshu.calendar.proxy.impl

import org.tenshu.calendar.Event
import org.tenshu.calendar.EventDayOf
import org.tenshu.calendar.EventDays
import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.TBoolean
import org.tenshu.core.TString
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.proxy.executor.SyncOperationImplementation
import org.tenshu.core.entity.Entity
import org.tenshu.core.number.toTInteger

/**
 * [EventDayOf]: an event's start or end local date as an epoch day, through [EventDays].
 *
 * ⚠ Synchronous and store-free on purpose: it runs once per row of a window scan.
 */
internal class EventDayOfImplementation : SyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        // ⚠ `caller` FIRST (`FileCategoryOfImplementation`'s reason): inside a dynamic-property
        // template the EVENT param is the chain's recording placeholder, while `caller` is the row
        // the engine is resolving. The param is the fallback for a direct `event.dayOf(…)` call.
        val event = caller as? Composite
            ?: params?.get(EventDayOf.Params.EVENT) as? Composite
            ?: error("Parameter ${EventDayOf.Params.EVENT} is required")
        val end = (params?.get(EventDayOf.Params.END) as? TBoolean)?.get() ?: false

        val start = event.text(Event.Field.START_LOCAL)
        val day = if (end) EventDays.endDay(start, event.text(Event.Field.END_LOCAL)) else EventDays.startDay(start)
        return day.toTInteger(sessionContext.context) as T
    }

    private fun Composite.text(fieldId: String): String = when (this) {
        is Entity<*> -> getFieldValue<TString>(fieldId).get()
        else -> getField<TString>(fieldId).get()
    }
}
