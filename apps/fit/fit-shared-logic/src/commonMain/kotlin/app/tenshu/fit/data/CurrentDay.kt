package app.tenshu.fit.data

import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.plus
import kotlinx.datetime.todayIn

/**
 * The civil date: emitted on collection, then whenever it changes.
 *
 * ⚠⚠ Sleeps until the next midnight **but never longer than a minute**. A single sleep to midnight
 * would miss a time-zone change or a wall-clock correction made during it, and neither has a
 * cross-platform signal. [zone] is a function for the same reason: it is read on every check.
 */
fun calendarDayUpdates(
    clock: Clock = Clock.System,
    zone: () -> TimeZone = ::currentSystemZone,
): Flow<LocalDate> = flow {
    while (true) {
        val currentZone = zone()
        val day = clock.todayIn(currentZone)
        emit(day)
        delay(delayUntilNextCheck(clock, day, currentZone))
    }
}.distinctUntilChanged()

private fun delayUntilNextCheck(clock: Clock, day: LocalDate, zone: TimeZone): Duration {
    val untilMidnight = day.plus(1, DateTimeUnit.DAY).atStartOfDayIn(zone) - clock.now()
    return untilMidnight.coerceIn(1.milliseconds, MAX_CHECK_INTERVAL)
}

private val MAX_CHECK_INTERVAL = 1.minutes

/** The zone the operating system is in now, even if the runtime cached an earlier answer. */
expect fun currentSystemZone(): TimeZone

/**
 * A view model's current day. It moves only while a screen runs [follow], so a backgrounded app
 * does not wake every minute; returning restarts the collection, whose first emission is the date
 * right now.
 */
class CurrentDay(private val repository: FitRepository) {
    private val day = MutableStateFlow(repository.today)
    val value: StateFlow<LocalDate> = day.asStateFlow()

    suspend fun follow() {
        repository.todayUpdates().collect { day.value = it }
    }
}
