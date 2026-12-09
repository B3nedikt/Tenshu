package app.tenshu.calendar.model

import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.plus
import kotlinx.datetime.todayIn

/**
 * The current civil date: emitted on collection, then whenever it changes.
 *
 * ⚠⚠ Sleeps until the next midnight **but never longer than [MAX_CHECK_INTERVAL]**. A single sleep
 * to midnight would miss a time-zone change or a wall-clock correction made during it, and neither
 * has a cross-platform signal.
 *
 * ⚠ [zone] is a function because the zone can change while this runs; it is read on every check.
 */
fun todayUpdates(
    clock: Clock = Clock.System,
    zone: () -> TimeZone = { TimeZone.currentSystemDefault() },
): Flow<LocalDate> = flow {
    while (true) {
        val currentZone = zone()
        val today = clock.todayIn(currentZone)
        emit(today)
        delay(delayUntilNextCheck(clock, today, currentZone))
    }
}.distinctUntilChanged()

private fun delayUntilNextCheck(clock: Clock, today: LocalDate, zone: TimeZone): Duration {
    val untilMidnight = today.plus(1, DateTimeUnit.DAY).atStartOfDayIn(zone) - clock.now()
    return untilMidnight.coerceIn(1.milliseconds, MAX_CHECK_INTERVAL)
}

private val MAX_CHECK_INTERVAL = 1.minutes
