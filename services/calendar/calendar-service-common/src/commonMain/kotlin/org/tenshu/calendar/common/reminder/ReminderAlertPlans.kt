package org.tenshu.calendar.common.reminder

import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant
import org.tenshu.core.common.util.sha256

/**
 * Names for one firing of a reminder and for a set of them, shared by whatever records that a
 * firing was delivered or handed to another app (`calendar-reminders-fire-in-calendar.md` §4).
 */
object ReminderAlertPlans {

    /**
     * How long a confirmation lets the proxy leave an alert to the app that holds it.
     *
     * ⚠ Longer than a day on purpose: the holder confirms again once a day, and a lease of
     * exactly a day would lapse between two of those.
     */
    val LEASE: Duration = 26.hours

    /**
     * The Android broadcast that tells the holder the plan changed. It carries nothing.
     *
     * ⚠ Not protected by a permission and cannot be: each first-party app has its own signing
     * key. A receiver treats it as a hint to fetch, never as data.
     */
    const val ACTION_PLAN_CHANGED = "app.tenshu.calendar.action.REMINDER_PLAN_CHANGED"

    /**
     * Which firing this is: the reminder on its occurrence, at its instant.
     *
     * ⚠ The instant is part of it, so a snooze's re-alert is a new firing and is shown again.
     * ⚠ The text is not, so an edit to the event's title does not show a reminder twice.
     */
    fun deliveryKey(due: DueReminder): String = "${due.key}#${due.fireAt.toEpochMilliseconds()}"

    /**
     * Everything a holder shows for this firing: id, title, body, tap payload and instant.
     * Two firings with the same fingerprint look the same on screen.
     */
    fun fingerprint(due: DueReminder): String {
        val alert = CalendarAlerts.scheduledAlert(due)
        return digest(
            listOf(
                alert.id,
                alert.alert.title,
                alert.alert.body,
                alert.alert.tapPayload,
                alert.deliverAt.toEpochMilliseconds().toString(),
            )
        )
    }

    /**
     * The revision handed out for [planned]. An unchanged plan keeps its revision, in whatever
     * order it is listed.
     *
     * ⚠ The proxy's own choice. A holder compares revisions and hands one back, and never
     * computes or parses one.
     */
    fun revisionOf(planned: List<DueReminder>): String = digest(planned.map(::fingerprint).sorted())

    /**
     * Whether a firing at [fireAt] may be left to the holder that confirmed it.
     *
     * @param fingerprint what would be shown for the firing now.
     * @param held what the holder confirmed for it, or null when it confirmed nothing.
     * @param alarmsLostAt the last instant the holder's alarms may have been dropped by the OS.
     *
     * ⚠ The lease is measured against [fireAt], not against now: what matters is whether the
     * holder still stood by its confirmation when the firing came due.
     * ⚠⚠ A confirmation from before [alarmsLostAt] never holds, **even for a firing that came
     * due before the loss**. "The alarm was live at that moment" would need the device to have
     * been up then, and a phone that was off over the firing looks exactly the same from here:
     * booted after it. The holder showed nothing, and reading that as held shows it to nobody.
     * The caller remembers a firing it has left to the holder, which is what keeps one that
     * was shown on time from being shown again after a reboot.
     */
    fun isHeld(
        fingerprint: String,
        held: HeldAlert?,
        fireAt: Instant,
        alarmsLostAt: Instant,
        lease: Duration = LEASE,
    ): Boolean =
        held != null &&
            held.fingerprint == fingerprint &&
            held.confirmedAt + lease >= fireAt &&
            held.confirmedAt >= alarmsLostAt

    /** ⚠ Each part is length-prefixed, so no two different lists join to the same bytes. */
    private fun digest(parts: List<String>): String {
        val joined = buildString { parts.forEach { append(it.length).append(':').append(it) } }
        return sha256(joined.encodeToByteArray()).take(DIGEST_BYTES).joinToString("") { byte ->
            (byte.toInt() and 0xFF).toString(16).padStart(2, '0')
        }
    }

    /** ⚠ A change detector, not a security boundary: sixteen bytes is ample. */
    private const val DIGEST_BYTES = 16
}

/** What a holder confirmed for one firing: what it shows, and when it said so. */
data class HeldAlert(val fingerprint: String, val confirmedAt: Instant)

/** One firing of a plan that was served: its key, what it shows, when it fires, and when its record may go. */
data class ServedAlert(val deliveryKey: String, val fingerprint: String, val fireAt: Instant, val keepUntil: Instant)
