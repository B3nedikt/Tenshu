package app.tenshu.home.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant

/** Drives [currentDayUpdates] on virtual time, so the clock and `delay` advance together. */
@OptIn(ExperimentalCoroutinesApi::class)
class CurrentDayTest {

    private val berlin = TimeZone.of("Europe/Berlin")
    private val saturday = LocalDate(2026, 11, 21)
    private val sunday = LocalDate(2026, 11, 22)

    private fun TestScope.clockFrom(start: Instant) = object : Clock {
        override fun now(): Instant = start + currentTime.milliseconds
    }

    @Test
    fun it_emits_the_new_day_at_midnight_and_not_before() = runTest {
        val start = LocalDateTime(2026, 11, 21, 23, 59, 30).toInstant(berlin)
        val seen = mutableListOf<CurrentDay>()
        val job = launch { currentDayUpdates(clockFrom(start)) { berlin }.collect { seen += it } }

        runCurrent()
        assertEquals(listOf(CurrentDay(saturday, berlin)), seen)

        advanceTimeBy(29_999)
        runCurrent()
        assertEquals(1, seen.size, "still the 21st a millisecond before midnight")

        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(CurrentDay(saturday, berlin), CurrentDay(sunday, berlin)), seen)
        job.cancel()
    }

    @Test
    fun it_does_not_emit_the_same_day_twice() = runTest {
        val noon = LocalDateTime(2026, 11, 21, 12, 0).toInstant(berlin)
        val seen = mutableListOf<CurrentDay>()
        val job = launch { currentDayUpdates(clockFrom(noon)) { berlin }.collect { seen += it } }

        advanceTimeBy(6.hours)
        runCurrent()

        assertEquals(listOf(CurrentDay(saturday, berlin)), seen)
        job.cancel()
    }

    @Test
    fun a_zone_change_that_moves_the_date_is_noticed_within_a_minute() = runTest {
        // 20:00 in Berlin is already 04:00 on the 22nd in Tokyo.
        val evening = LocalDateTime(2026, 11, 21, 20, 0).toInstant(berlin)
        val tokyo = TimeZone.of("Asia/Tokyo")
        var zone = berlin
        val seen = mutableListOf<CurrentDay>()
        val job = launch { currentDayUpdates(clockFrom(evening)) { zone }.collect { seen += it } }
        runCurrent()

        zone = tokyo
        advanceTimeBy(1.minutes)
        runCurrent()

        assertEquals(listOf(CurrentDay(saturday, berlin), CurrentDay(sunday, tokyo)), seen)
        job.cancel()
    }

    /** ⚠ The feed's row times depend on the zone even when the date stays the same. */
    @Test
    fun a_zone_change_on_the_same_date_is_still_emitted() = runTest {
        val noon = LocalDateTime(2026, 11, 21, 12, 0).toInstant(berlin)
        val london = TimeZone.of("Europe/London")
        var zone = berlin
        val seen = mutableListOf<CurrentDay>()
        val job = launch { currentDayUpdates(clockFrom(noon)) { zone }.collect { seen += it } }
        runCurrent()

        zone = london
        advanceTimeBy(1.minutes)
        runCurrent()

        assertEquals(listOf(CurrentDay(saturday, berlin), CurrentDay(saturday, london)), seen)
        job.cancel()
    }
}
