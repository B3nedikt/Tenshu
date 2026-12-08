package app.tenshu.calendar.model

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

/** Drives [todayUpdates] on virtual time, so the clock and `delay` advance together. */
@OptIn(ExperimentalCoroutinesApi::class)
class TodayUpdatesTest {

    private val berlin = TimeZone.of("Europe/Berlin")
    private val lateEvening = LocalDateTime(2026, 11, 21, 23, 59, 30).toInstant(berlin)

    private fun TestScope.clockFrom(start: Instant) = object : Clock {
        override fun now(): Instant = start + currentTime.milliseconds
    }

    @Test
    fun it_emits_the_new_day_at_midnight_and_not_before() = runTest {
        val seen = mutableListOf<LocalDate>()
        val job = launch { todayUpdates(clockFrom(lateEvening)) { berlin }.collect { seen += it } }

        runCurrent()
        assertEquals(listOf(LocalDate(2026, 11, 21)), seen)

        advanceTimeBy(29_999)
        runCurrent()
        assertEquals(1, seen.size, "still the 21st a millisecond before midnight")

        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(LocalDate(2026, 11, 21), LocalDate(2026, 11, 22)), seen)
        job.cancel()
    }

    @Test
    fun it_does_not_emit_the_same_day_twice() = runTest {
        val noon = LocalDateTime(2026, 11, 21, 12, 0).toInstant(berlin)
        val seen = mutableListOf<LocalDate>()
        val job = launch { todayUpdates(clockFrom(noon)) { berlin }.collect { seen += it } }

        advanceTimeBy(6.hours)
        runCurrent()

        assertEquals(listOf(LocalDate(2026, 11, 21)), seen)
        job.cancel()
    }

    @Test
    fun it_notices_a_time_zone_change_within_a_minute() = runTest {
        // 20:00 in Berlin is already 04:00 on the 22nd in Tokyo.
        val evening = LocalDateTime(2026, 11, 21, 20, 0).toInstant(berlin)
        var zone = berlin
        val seen = mutableListOf<LocalDate>()
        val job = launch { todayUpdates(clockFrom(evening)) { zone }.collect { seen += it } }
        runCurrent()

        zone = TimeZone.of("Asia/Tokyo")
        advanceTimeBy(1.minutes)
        runCurrent()

        assertEquals(listOf(LocalDate(2026, 11, 21), LocalDate(2026, 11, 22)), seen)
        job.cancel()
    }
}
