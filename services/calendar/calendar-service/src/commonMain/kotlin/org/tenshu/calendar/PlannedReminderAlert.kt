package org.tenshu.calendar

import org.tenshu.core.Composite
import org.tenshu.core.TString
import org.tenshu.core.core.TContext
import org.tenshu.core.core.create
import org.tenshu.core.number.TInteger
import org.tenshu.core.number.toTInteger
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.composite
import org.tenshu.core.schema.int
import org.tenshu.core.schema.string
import org.tenshu.core.toTString

/**
 * One alert the Calendar app may hold on this device: what to show, and when
 * (`calendar-reminders-fire-in-calendar.md` §12.1).
 *
 * ⚠ Never stored and never synced. It exists only inside [ReminderAlertPlan], so it is API
 * shape: it carries no `DataIdProvider` and no `Syncable` trait.
 *
 * The channel and the Snooze and Dismiss buttons are not here. Both sides read them from
 * `CalendarAlerts`.
 */
interface PlannedReminderAlert : Composite {

    override val schema: CompositeSchema get() = Schema

    /** Stable across re-plans, so a changed alert replaces its own copy. */
    val alertId: TString get() = getField(Field.ALERT_ID)

    /** Final text. Already redacted at plan time for a sensitive calendar. */
    val title: TString get() = getField(Field.TITLE)

    val body: TString get() = getField(Field.BODY)

    /** Names the occurrence. Handed back on a tap and to [ActOnReminderAlert]. */
    val tapPayload: TString get() = getField(Field.TAP_PAYLOAD)

    val fireAtEpochMs: TInteger get() = getField(Field.FIRE_AT_EPOCH_MS)

    companion object {
        const val ID = "tenshu/calendar/plannedReminderAlert"

        val Schema: CompositeSchema = composite(
            id = ID,
            parent = Composite.Schema,
            fields = {
                string(Field.ALERT_ID)
                string(Field.TITLE)
                string(Field.BODY)
                string(Field.TAP_PAYLOAD)
                int(Field.FIRE_AT_EPOCH_MS)
            },
        )

        fun create(
            context: TContext,
            alertId: String,
            title: String,
            body: String,
            tapPayload: String,
            fireAtEpochMs: Long,
        ): PlannedReminderAlert = context.create(
            type = ID,
            fields = listOf(
                alertId.toTString(context),
                title.toTString(context),
                body.toTString(context),
                tapPayload.toTString(context),
                fireAtEpochMs.toTInteger(context),
            ),
        )
    }

    object Field {
        const val ALERT_ID = "$ID/alertId"
        const val TITLE = "$ID/title"
        const val BODY = "$ID/body"
        const val TAP_PAYLOAD = "$ID/tapPayload"
        const val FIRE_AT_EPOCH_MS = "$ID/fireAtEpochMs"
    }
}
