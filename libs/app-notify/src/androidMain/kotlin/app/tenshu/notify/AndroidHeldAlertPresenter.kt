package app.tenshu.notify

import android.app.ActivityManager
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationManagerCompat
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * Holds scheduled alerts as this app's own exact alarms and posts each when it fires
 * (`calendar-reminders-fire-in-calendar.md` §4.2).
 *
 * The Android side of the seam Apple platforms already use: there the OS holds the schedule,
 * here this class does, with one alarm per alert and a record ([HeldAlertStore]) complete
 * enough to set them again.
 *
 * ⚠⚠ **It posts only under a lease** ([HeldAlertRules.mayPost]). Something else on the device
 * shows whatever this app does not stand behind, and that side decides by the same rule. An
 * alarm that fires outside the lease is dropped here, because it is being shown there.
 *
 * @param lease how long a confirmation stands. Must be the other side's value.
 * @param nowEpochMs the clock, passed in like every other "now" at a composition root.
 */
class AndroidHeldAlertPresenter(
    context: Context,
    smallIconRes: Int,
    private val lease: Duration,
    private val nowEpochMs: () -> Long,
) : SchedulingNotificationPresenter, HeldAlerts {
    private val context = context.applicationContext
    private val poster = AndroidNotificationPresenter(this.context, smallIconRes)
    private val store = HeldAlertStore(this.context)
    private val alarms get() = context.getSystemService(AlarmManager::class.java)

    override fun canPost(): Boolean = poster.canPost()

    override fun post(alert: AppAlert) = poster.post(alert)

    override fun cancel(ids: Collection<String>) = poster.cancel(ids)

    /** With no serve time: a plain reconcile, which may cancel an alert that is due. */
    override fun replaceScheduled(alerts: List<ScheduledAlert>) =
        replaceScheduled(alerts, servedAt = Instant.DISTANT_PAST)

    @Synchronized
    override fun replaceScheduled(alerts: List<ScheduledAlert>, servedAt: Instant) {
        val diff = HeldAlertRules.reconcile(alerts, store.all(), servedAt)
        // An alert that has fired is not held any more, so it looks new. It is not set again.
        val schedule = diff.schedule.filterNot(store::hasFired)
        // ⚠ The record first, in one write that is on disk when it returns, and the alarms
        // after. An alarm with no record fires into nothing; a record with no alarm is put
        // right by the next process start.
        store.replace(removed = diff.cancel, added = schedule)
        diff.cancel.forEach { alarms.cancel(alarmIntent(it)) }
        schedule.forEach { scheduled ->
            // ⚠ The channel exists from the moment an alert on it is held, not from the first
            // post: [canDeliver] asks the OS whether the user blocked it, and the OS can only
            // answer for a channel it has.
            poster.ensureChannel(scheduled.alert.channel)
            setAlarm(scheduled)
        }
    }

    /**
     * Sets every future alarm again from the record.
     *
     * Run at each process start: a reboot, an update and a force-stop all drop this app's
     * alarms, and a process start is the one thing all three are followed by.
     *
     * ⚠⚠ **Touches nothing that is already due.** The process may have been started by the
     * very alarm whose entry is due, and its receiver runs after this. An alert that came due
     * while the alarms were gone is not posted from here either: it is outside the lease's
     * protection, and the other side shows it.
     */
    @Synchronized
    fun restore() {
        val now = Instant.fromEpochMilliseconds(nowEpochMs())
        val held = store.all()
        held.filter { it.deliverAt > now }.forEach(::setAlarm)
        store.prune(ids = held.filter { it.deliverAt + lease < now }.map { it.id }, now = now)
    }

    /**
     * The alarm for [id] fired: shows the alert if the lease covers it, and forgets it either way.
     *
     * ⚠ Reads the record and nothing else. No call leaves this process, so an alert is shown
     * whether or not anything else on the device is reachable at that moment.
     */
    @Synchronized
    fun fire(id: String) {
        val scheduled = store.get(id) ?: return
        val covered = HeldAlertRules.mayPost(
            leaseStart = store.leaseStart(),
            deliverAt = scheduled.deliverAt,
            alarmsLostAt = alarmsLostAt(),
            lease = lease,
            margin = HeldAlertRules.LEASE_MARGIN,
        )
        // ⚠ Forgotten whether or not the post throws: nothing fires an entry a second time.
        try {
            if (covered) poster.post(scheduled.alert)
        } finally {
            store.fired(scheduled, forgetAfter = scheduled.deliverAt + lease)
        }
    }

    /**
     * Notifications on, no held alert's channel blocked, exact alarms allowed, and battery use
     * not restricted.
     *
     * ⚠⚠ The last one is not a formality. A restricted app's alarms wait until something else
     * brings its process up, while everything else about it still works (§7.1), so nothing
     * outside this app can tell.
     */
    override fun canDeliver(): Boolean {
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return false
        val channels = store.all().mapTo(mutableSetOf()) { it.alert.channel.id }
        if (channels.any { manager.getNotificationChannelCompat(it)?.importance == NotificationManagerCompat.IMPORTANCE_NONE }) {
            return false
        }
        if (!exactAlarmsAllowed()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            context.getSystemService(ActivityManager::class.java).isBackgroundRestricted
        ) {
            return false
        }
        return true
    }

    override fun leaseStart(): Instant? = store.leaseStart()

    override fun startLease(at: Instant?) = store.startLease(at)

    /** How many alerts are held. For the shell's decision to ask for the notification permission. */
    fun heldCount(): Int = store.all().size

    /**
     * The later of the device's boot and this app's last update: the last moment the OS may
     * have dropped the alarms. The other side computes the same instant for this package.
     */
    private fun alarmsLostAt(): Instant {
        val bootedAt = System.currentTimeMillis() - SystemClock.elapsedRealtime()
        val updatedAt = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        }.getOrDefault(0L)
        return Instant.fromEpochMilliseconds(maxOf(bootedAt, updatedAt))
    }

    private fun exactAlarmsAllowed(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarms.canScheduleExactAlarms()

    /**
     * ⚠ Inexact when exact alarms are not allowed, and not skipped. [canDeliver] is false
     * then, so no new lease starts, but one already running still makes this app the only one
     * that shows the alert. Late is the better failure.
     */
    private fun setAlarm(scheduled: ScheduledAlert) {
        val at = scheduled.deliverAt.toEpochMilliseconds()
        val intent = alarmIntent(scheduled.id)
        runCatching {
            if (exactAlarmsAllowed()) {
                alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent)
            } else {
                alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent)
            }
        }
    }

    /**
     * ⚠ The id rides in the data URI, not in an extra: a `PendingIntent`'s identity ignores
     * extras, so every alert would otherwise share one alarm.
     */
    private fun alarmIntent(id: String): PendingIntent = PendingIntent.getBroadcast(
        context,
        0,
        Intent(context, HeldAlertReceiver::class.java).setData(HeldAlertReceiver.uriFor(id)),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
}
