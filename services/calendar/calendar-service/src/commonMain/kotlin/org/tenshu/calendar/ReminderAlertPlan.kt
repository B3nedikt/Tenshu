package org.tenshu.calendar

import org.tenshu.core.Composite
import org.tenshu.core.TString
import org.tenshu.core.collection.list.SimpleTList
import org.tenshu.core.collection.list.TList
import org.tenshu.core.core.TContext
import org.tenshu.core.core.create
import org.tenshu.core.number.TInteger
import org.tenshu.core.number.toTInteger
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.composite
import org.tenshu.core.schema.int
import org.tenshu.core.schema.list
import org.tenshu.core.schema.string
import org.tenshu.core.toTString

/**
 * The alerts ahead of now, and the revision a confirmation must name
 * (`calendar-reminders-fire-in-calendar.md` §12.1).
 *
 * ⚠ Never stored and never synced: the return of [PlannedReminderAlerts] and nothing else.
 */
interface ReminderAlertPlan : Composite {

    override val schema: CompositeSchema get() = Schema

    /**
     * Opaque. A caller compares it for equality and hands it back to [ConfirmReminderHandoff],
     * nothing else. How it is derived is not part of the contract.
     */
    val revision: TString get() = getField(Field.REVISION)

    /**
     * When this plan was produced. ⚠ A holder never cancels an alert due at or before it: the
     * plan no longer lists an alert that is firing this instant, and nobody has shown it yet.
     */
    val servedAtEpochMs: TInteger get() = getField(Field.SERVED_AT_EPOCH_MS)

    val alerts: TList<PlannedReminderAlert> get() = getField(Field.ALERTS)

    companion object {
        const val ID = "tenshu/calendar/reminderAlertPlan"

        val Schema: CompositeSchema = composite(
            id = ID,
            parent = Composite.Schema,
            fields = {
                string(Field.REVISION)
                int(Field.SERVED_AT_EPOCH_MS)
                list(Field.ALERTS, of = PlannedReminderAlert.Schema)
            },
        )

        fun create(
            context: TContext,
            revision: String,
            servedAtEpochMs: Long,
            alerts: List<PlannedReminderAlert>,
        ): ReminderAlertPlan = context.create(
            type = ID,
            fields = listOf(
                revision.toTString(context),
                servedAtEpochMs.toTInteger(context),
                SimpleTList(alerts),
            ),
        )
    }

    object Field {
        const val REVISION = "$ID/revision"
        const val SERVED_AT_EPOCH_MS = "$ID/servedAtEpochMs"
        const val ALERTS = "$ID/alerts"
    }
}
