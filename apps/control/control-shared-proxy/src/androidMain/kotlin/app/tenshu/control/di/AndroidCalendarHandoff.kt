package app.tenshu.control.di

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.SystemClock
import kotlin.time.Instant
import org.tenshu.calendar.common.reminder.CalendarAlerts
import org.tenshu.calendar.common.reminder.ReminderAlertPlans
import org.tenshu.calendar.proxy.ReminderHolderState
import org.tenshu.calendar.proxy.ReminderPlanSignal
import org.tenshu.core.common.transport.FirstPartySigning

/**
 * What Control can see of the Calendar app from outside
 * (`calendar-reminders-fire-in-calendar.md` §4.3).
 *
 * ⚠ Every read is best-effort and fails towards "cannot hold": Control then shows the reminder
 * itself, which at worst shows it twice.
 */
internal class AndroidCalendarHolderState(private val context: Context) : ReminderHolderState {

    /**
     * Installed, enabled, signed as the first-party Calendar app, and not in the stopped state.
     *
     * ⚠ A stopped app (installed and never opened, or force-stopped) has no alarms and receives
     * no broadcasts, whatever it confirmed before.
     */
    override fun canHold(): Boolean = runCatching {
        val info = context.packageManager.getApplicationInfo(CALENDAR_PACKAGE, 0)
        info.enabled &&
            info.flags and ApplicationInfo.FLAG_STOPPED == 0 &&
            FirstPartySigning.isFirstParty(context.packageManager, CALENDAR_PACKAGE, context.packageName)
    }.getOrDefault(false)

    /**
     * The device's boot or Calendar's last update, whichever is later: both drop an app's alarms.
     *
     * ⚠ The boot instant is the wall clock less the time since boot, so it moves when the clock
     * is set. Unreadable reads as "now", which leaves nothing to the holder.
     */
    override fun alarmsLostAt(): Instant = runCatching {
        val bootedAt = System.currentTimeMillis() - SystemClock.elapsedRealtime()
        val updatedAt = context.packageManager.getPackageInfo(CALENDAR_PACKAGE, 0).lastUpdateTime
        Instant.fromEpochMilliseconds(maxOf(bootedAt, updatedAt))
    }.getOrElse { Instant.fromEpochMilliseconds(System.currentTimeMillis()) }

    private companion object {
        const val CALENDAR_PACKAGE = CalendarAlerts.ANDROID_PACKAGE
    }
}

/**
 * Tells the Calendar app the plan changed: an explicit broadcast to its package, carrying nothing.
 *
 * ⚠ Unprotected, because no permission can be shared between apps signed with different keys.
 * The receiver fetches over its authenticated session and trusts nothing in the broadcast.
 * ⚠ Best-effort. The caller sends it again on every run while Calendar is behind.
 */
internal class AndroidReminderPlanSignal(private val context: Context) : ReminderPlanSignal {

    override fun planChanged() {
        runCatching {
            context.sendBroadcast(
                Intent(ReminderAlertPlans.ACTION_PLAN_CHANGED).setPackage(CalendarAlerts.ANDROID_PACKAGE)
            )
        }
    }
}
