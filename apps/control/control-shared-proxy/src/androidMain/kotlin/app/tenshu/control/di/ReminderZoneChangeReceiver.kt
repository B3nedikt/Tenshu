package app.tenshu.control.di

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.tenshu.calendar.DeliverDueReminders
import org.tenshu.sync.proxy.enqueuePunctualOp

/**
 * Plans the calendar reminders again when the device's time zone changes.
 *
 * An event with no zone of its own ("09:00 wherever I am") is read in the device's zone, so its
 * reminder moves when the zone does. The wake that was armed, and every alarm the Calendar app
 * holds, are absolute instants worked out in the old zone.
 *
 * One run of [DeliverDueReminders] plans in the zone the device has now, arms the next wake,
 * and signals the Calendar app, whose confirmed plan no longer matches.
 *
 * ⚠⚠ It shows a reminder the change moved behind now only inside the op's short allowance.
 * One moved further back is shown by nobody (`calendar-reminders-fire-in-calendar.md` §12.7).
 *
 * ⚠ Queued as work and not run here: a receiver has seconds and the proxy may not be up.
 */
class ReminderZoneChangeReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_TIMEZONE_CHANGED) return
        enqueuePunctualOp(context.applicationContext, DeliverDueReminders.ID)
    }
}
