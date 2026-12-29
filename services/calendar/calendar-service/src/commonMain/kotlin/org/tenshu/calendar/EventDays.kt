package org.tenshu.calendar

import kotlinx.datetime.LocalDate

/**
 * An event's local dates as epoch days, so a calendar window is a numeric `inRange` read in the
 * store (`timeline-home-load-performance.md` §12). The parse behind [EventDayOf].
 */
object EventDays {

    /** A start that does not parse: before every window, so the row is never hidden by one. */
    const val UNKNOWN_START: Long = Int.MIN_VALUE.toLong()

    /** An end that cannot be placed: after every window, for the same reason. */
    const val UNKNOWN_END: Long = Int.MAX_VALUE.toLong()

    /** The local date of [startLocal], or [UNKNOWN_START]. */
    fun startDay(startLocal: String): Long = dayOf(startLocal) ?: UNKNOWN_START

    /**
     * The local date of [endLocal], never before [startDay]. An end that does not parse is the
     * start's day when the start parses (the resolver gives such a row no length either), else
     * [UNKNOWN_END].
     */
    fun endDay(startLocal: String, endLocal: String): Long {
        val start = dayOf(startLocal) ?: return UNKNOWN_END
        return maxOf(start, dayOf(endLocal) ?: start)
    }

    /** The date half of an ISO local date or date-time (`2026-08-05` or `2026-08-05T09:00`). */
    private fun dayOf(local: String): Long? =
        runCatching { LocalDate.parse(local.trim().take(10)).toEpochDays().toLong() }.getOrNull()
}
