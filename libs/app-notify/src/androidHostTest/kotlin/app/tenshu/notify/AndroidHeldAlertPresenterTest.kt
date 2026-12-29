package app.tenshu.notify

import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowActivityManager
import org.robolectric.shadows.ShadowAlarmManager

/**
 * The holder against Robolectric's alarm and notification managers.
 *
 * ⚠ What a real device does with an alarm (Doze, a restricted app, a force-stop) is not here.
 * `calendar-reminders-fire-in-calendar.md` §7.1 has what a run showed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidHeldAlertPresenterTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val alarms get() = shadowOf(context.getSystemService(AlarmManager::class.java))
    private val notifications get() = shadowOf(context.getSystemService(NotificationManager::class.java))
    private val channel = AlertChannel("tenshu_calendar_reminders", "Event reminders", AlertImportance.HIGH)

    /** ⚠ Real time: the holder works its boot instant out from the real clocks. */
    private var clock = System.currentTimeMillis()
    private val now get() = Instant.fromEpochMilliseconds(clock)

    /** A new instance each time, as after a process restart: nothing is kept in memory. */
    private fun holder() = AndroidHeldAlertPresenter(
        context = context,
        smallIconRes = android.R.drawable.ic_dialog_info,
        lease = 26.hours,
        nowEpochMs = { clock },
    )

    private fun alert(id: String, inMinutes: Int, title: String = "Standup") = ScheduledAlert(
        alert = AppAlert(
            id = id,
            channel = channel,
            title = title,
            body = "in 10 minutes",
            tapPayload = "calendar/occurrence/$id|2026-08-03T09:00",
            actions = listOf(AlertAction("calendar.snooze", "Snooze"), AlertAction("calendar.dismiss", "Dismiss")),
            targetApp = context.packageName,
        ),
        deliverAt = now + inMinutes.minutes,
    )

    /** What a reboot or a force-stop does: the OS forgets the alarms, the record stays. */
    private fun dropAlarms(vararg ids: String) = ids.forEach { id ->
        context.getSystemService(AlarmManager::class.java).cancel(
            PendingIntent.getBroadcast(
                context,
                0,
                Intent(context, HeldAlertReceiver::class.java).setData(HeldAlertReceiver.uriFor(id)),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        )
    }

    @Before
    fun allowEverything() {
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
    }

    @Test
    fun eachHeldAlertHasItsOwnAlarmAtItsOwnTime() {
        holder().replaceScheduled(listOf(alert("a|10@x#1", 10), alert("b|10@x#1", 20)), servedAt = now)

        assertEquals(
            listOf(clock + 10 * 60_000, clock + 20 * 60_000),
            alarms.scheduledAlarms.map { it.triggerAtMs }.sorted(),
        )
        assertEquals(2, holder().heldCount())
    }

    @Test
    fun anAlertThatLeftThePlanLosesItsAlarm() {
        holder().replaceScheduled(listOf(alert("a", 10), alert("b", 20)), servedAt = now)

        holder().replaceScheduled(listOf(alert("b", 20)), servedAt = now)

        assertEquals(listOf(clock + 20 * 60_000), alarms.scheduledAlarms.map { it.triggerAtMs })
        assertEquals(1, holder().heldCount())
    }

    @Test
    fun aFiringInsideTheLeaseIsShown_withTheRecordedTextAndButtons_andForgotten() {
        holder().replaceScheduled(listOf(alert("a|10@x#1", 10, title = "Standup")), servedAt = now)
        holder().startLease(now)

        holder().fire("a|10@x#1")

        val shown = notifications.allNotifications.single()
        assertEquals("Standup", shown.extras.getString("android.title"))
        assertEquals(listOf("Snooze", "Dismiss"), shown.actions.map { it.title.toString() })
        assertEquals(0, holder().heldCount())
    }

    /** With no lease the proxy is showing this reminder. Showing it here too would be a second one. */
    @Test
    fun aFiringWithNoLeaseIsDropped() {
        holder().replaceScheduled(listOf(alert("a", 10)), servedAt = now)

        holder().fire("a")

        assertTrue(notifications.allNotifications.isEmpty())
        assertEquals(0, holder().heldCount())
    }

    @Test
    fun aLeaseFromBeforeTheBootShowsNothing() {
        holder().replaceScheduled(listOf(alert("a", 10)), servedAt = now)
        holder().startLease(now - 3.hours)

        holder().fire("a")

        assertTrue(notifications.allNotifications.isEmpty())
    }

    /**
     * A plan fetched a moment before the alert's time and applied a moment after still lists
     * it. It has fired, so it is no longer held and looks new.
     */
    @Test
    fun anAlertThatHasFiredIsNotSetAgainByAPlanThatStillListsIt() {
        val plan = listOf(alert("a", 1))
        holder().replaceScheduled(plan, servedAt = now)
        holder().startLease(now)
        holder().fire("a")
        dropAlarms("a")

        holder().replaceScheduled(plan, servedAt = now)

        assertTrue(alarms.scheduledAlarms.isEmpty())
        assertEquals(0, holder().heldCount())
        assertEquals(1, notifications.allNotifications.size)
    }

    @Test
    fun theSameReminderMovedToALaterTimeIsHeldAgainAfterItFired() {
        holder().replaceScheduled(listOf(alert("a", 1)), servedAt = now)
        holder().startLease(now)
        holder().fire("a")

        holder().replaceScheduled(listOf(alert("a", 30)), servedAt = now)

        assertEquals(1, holder().heldCount())
    }

    @Test
    fun aFiringForAnUnknownIdDoesNothing() {
        holder().startLease(now)

        holder().fire("gone")

        assertTrue(notifications.allNotifications.isEmpty())
    }

    @Test
    fun restoreSetsFutureAlarmsAgain_andLeavesWhatIsDueForItsReceiver() {
        holder().replaceScheduled(listOf(alert("soon", 5), alert("later", 60)), servedAt = now)
        dropAlarms("soon", "later")
        assertTrue(alarms.scheduledAlarms.isEmpty())
        clock += 10 * 60_000

        holder().restore()

        assertEquals(1, alarms.scheduledAlarms.size)
        assertEquals(2, holder().heldCount())
        holder().startLease(now)
        holder().fire("soon")
        assertEquals(1, notifications.allNotifications.size)
    }

    @Test
    fun restoreForgetsAnAlertTooOldToMatter() {
        holder().replaceScheduled(listOf(alert("old", 5)), servedAt = now)
        clock += 27 * 60 * 60_000L

        holder().restore()

        assertEquals(0, holder().heldCount())
    }

    @Test
    fun theLeaseSurvivesARestart_andCanBeGivenUp() {
        assertNull(holder().leaseStart())
        holder().startLease(now)
        assertEquals(now, holder().leaseStart())
        holder().startLease(null)
        assertNull(holder().leaseStart())
    }

    @Test
    fun itCanDeliverWhenNothingStandsInTheWay() {
        holder().replaceScheduled(listOf(alert("a", 10)), servedAt = now)

        assertTrue(holder().canDeliver())
    }

    @Test
    fun itCannotDeliverWithNotificationsOff() {
        notifications.setNotificationsEnabled(false)

        assertFalse(holder().canDeliver())
    }

    @Test
    fun itCannotDeliverWithoutExactAlarms() {
        ShadowAlarmManager.setCanScheduleExactAlarms(false)

        assertFalse(holder().canDeliver())
    }

    /** ⚠⚠ The case no other party can see: the app answers, its alarms wait. */
    @Test
    fun itCannotDeliverWhileBatteryUseIsRestricted() {
        val activityManager = context.getSystemService(android.app.ActivityManager::class.java)
        (shadowOf(activityManager) as ShadowActivityManager).setBackgroundRestricted(true)

        assertFalse(holder().canDeliver())
    }
}
