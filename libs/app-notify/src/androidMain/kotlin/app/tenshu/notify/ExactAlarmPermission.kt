package app.tenshu.notify

import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings

/**
 * Reading and requesting Android's user-granted exact-alarm permission,
 * `SCHEDULE_EXACT_ALARM`.
 *
 * ⚠⚠ **Nothing calls this.** `PunctualAlarmScheduler` reads
 * `canScheduleExactAlarms()` itself and sets an inexact alarm when it is false,
 * and no screen asks the user for the permission. Control's own alarms are
 * therefore inexact on a device where the user never granted it: a window of
 * 45 minutes was seen for an alarm an hour out
 * (`calendar-reminders-fire-in-calendar.md` §7.2).
 *
 * ## Whose alarms this is about
 *
 * Control's: routines, and a calendar reminder Control shows because the
 * Calendar app does not hold it. The Calendar app's own reminders do not need
 * it. Calendar declares `USE_EXACT_ALARM`, which Play reserves for apps whose
 * core function is alarms or calendars and which is granted at install. Control
 * is not such an app, so it can only have the version the user grants.
 *
 * ⚠ Ask in context. The permission lives in a Settings screen, not a dialog,
 * so a request is a trip out of the app, and a user sent there at launch has
 * no idea what they are being asked for.
 */
object ExactAlarmPermission {

    /** Whether the OS will honour an *exact* alarm from this app right now. */
    fun isGranted(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val alarms = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        return alarms?.canScheduleExactAlarms() ?: false
    }

    /**
     * Whether asking is even possible — false below Android 12, where the
     * permission does not exist and exact alarms are simply allowed.
     *
     * ⚠ Distinct from [isGranted] returning `true`, and a caller must not
     * conflate them: "already granted" and "cannot be asked" look the same at
     * the API and mean opposite things in a UI. Showing "Allow exact alarms" to
     * someone on Android 11 is offering a setting that does not exist.
     */
    fun isRequestable(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    /**
     * The intent that opens the OS screen where the user can grant it.
     *
     * ⚠ Returns `null` below Android 12 rather than a no-op intent, so a caller
     * cannot accidentally launch nothing and leave the user staring at an
     * unchanged screen.
     *
     * ⚠⚠ Requires `FLAG_ACTIVITY_NEW_TASK` when launched from a non-activity
     * context, which is the usual case here — the decision to ask is made deep
     * in a settings screen or a service, not in an `Activity` that happens to be
     * foreground.
     */
    fun requestIntent(context: Context): Intent? {
        if (!isRequestable()) return null
        return Intent(
            Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
            // ⚠ The package uri targets *this* app's entry. Without it the
            // intent opens the global list and the user has to find us in it.
            Uri.fromParts("package", context.packageName, null),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
