package app.tenshu.timeline.data.projection

import app.tenshu.timeline.data.projection.TimelineProjection.Kind
import app.tenshu.timeline.data.projection.TimelineProjection.MomentInput
import app.tenshu.timeline.data.projection.TimelineProjection.PlaceInput
import app.tenshu.timeline.data.projection.TimelineProjection.Subject
import app.tenshu.timeline.data.projection.TimelineProjection.TraceInput
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlinx.datetime.DatePeriod
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The rule a windowed feed rests on (`timeline-home-load-performance.md` §7): projecting only the
 * moments inside a window, plus [MARGIN_DAYS] on each cut side, gives every day inside the window
 * exactly what projecting the whole history gives it.
 *
 * It holds because every step of [TimelineProjection.days] looks only at near neighbours: visit
 * fragments merge across ≤ 15 min, station stops fold between legs ≤ 1 min apart, and a movement's
 * endpoints come from visits ≤ 30 min away. A chain of merges can be long, but a day only shows
 * the groups that *start* on it, and a group that starts inside the window has every member it can
 * have inside the window plus margin.
 *
 * ⚠⚠ If this goes red, a projection step started reaching further than a day. Widen the margin to
 * match or make the step local again; never accept a windowed feed that disagrees with a detail.
 */
class WindowedProjectionAgreementTest {

    private val zone = TimeZone.UTC
    private val firstDay = LocalDate(2026, 3, 1)
    private val days = 40

    @Test
    fun theFeedsWindowShowsEachOfItsDaysAsTheWholeHistoryWould() {
        repeat(SEEDS) { seed ->
            val history = History(Random(seed))
            val whole = project(history.moments, history)
            listOf(1, 3, 7, 14, 30).forEach { windowDays ->
                val windowStart = lastDay().minus(DatePeriod(days = windowDays - 1))
                val windowed = project(history.overlapping(startOf(windowStart.minus(DatePeriod(days = MARGIN_DAYS))), Long.MAX_VALUE), history)
                    .filter { it.date >= windowStart }
                assertEquals(
                    whole.filter { it.date >= windowStart }, windowed,
                    "seed $seed, newest $windowDays days: the window disagrees with the whole history",
                )
            }
        }
    }

    @Test
    fun aDayProjectedOnItsOwnWithMarginsMatchesTheFeed() {
        // The detail's rule: `moment(id)` for a row outside the feed's window projects the row's
        // day with a margin on both sides, widened forward by the reach (a stay that starts on the
        // day can run on for days in fragments), and must show what the feed would.
        repeat(SEEDS) { seed ->
            val history = History(Random(seed))
            val whole = project(history.moments, history).associateBy { it.date }
            (0 until days).map { firstDay.plus(DatePeriod(days = it)) }.forEach { day ->
                val from = startOf(day.minus(DatePeriod(days = MARGIN_DAYS)))
                val until = startOf(day.plus(DatePeriod(days = 1 + MARGIN_DAYS))) + FORWARD_REACH_DAYS * DAY_MS
                val alone = project(history.overlapping(from, until), history)
                    .firstOrNull { it.date == day }
                assertEquals(whole[day], alone, "seed $seed, $day projected alone disagrees with the feed")
            }
        }
    }

    @Test
    fun aStayThatBeganLongBeforeTheWindowStillReachesIt() {
        // A stay that began 10 days before the window (past the 7-day lookback the read used to
        // have), and a fragment of it inside the window that the projection merges into it. Read
        // by the derived end, the stay is there and the fragment is not shown on its own; read by
        // starts from a fixed lookback, the stay was cut and the fragment showed as a stay of its
        // own, which the whole history never shows.
        val windowStart = lastDay().minus(DatePeriod(days = 6))
        val began = startOf(windowStart.minus(DatePeriod(days = 10))) + 9 * HOUR_MS
        val home = PlaceInput(id = "home", label = "Home", latE7 = 481_000_000L, lngE7 = 115_000_000L)
        val cafe = PlaceInput(id = "cafe", label = "Cafe", latE7 = 482_000_000L, lngE7 = 115_000_000L)
        fun visit(id: String, at: Long, durMs: Long, p: PlaceInput) = MomentInput(
            id = id, timestampMs = at, kind = Kind.VISIT, title = p.label, durationSec = durMs / 1000,
            subjectKind = Subject.PLACE, subjectId = p.id,
        )
        val endsInside = startOf(windowStart.plus(DatePeriod(days = 2))) + 8 * HOUR_MS
        val histories = mapOf(
            "ended inside the window" to listOf(
                visit("long", began, endsInside - began, home),
                visit("fragment", endsInside + 5 * MIN_MS, HOUR_MS, home),
                visit("later", endsInside + 3 * HOUR_MS, HOUR_MS, cafe),
            ),
            "still running" to listOf(
                visit("long", began, startOf(lastDay()) + 2 * DAY_MS - began, home),
                // Overlaps the long stay: two dwells for one stay, merged.
                visit("fragment", endsInside, HOUR_MS, home),
            ),
        )
        histories.forEach { (case, moments) ->
            val places = listOf(home, cafe)
            fun project(ms: List<MomentInput>) = TimelineProjection.days(
                ms, places, zone = zone, nowMs = startOf(lastDay()) + DAY_MS, traces = emptyList(),
            ).filter { it.date >= windowStart }
            val from = startOf(windowStart.minus(DatePeriod(days = MARGIN_DAYS)))
            val whole = project(moments)
            val windowed = project(overlapping(moments, from, Long.MAX_VALUE))

            assertEquals(whole, windowed, "$case: the window disagrees with the whole history")
            assertTrue(
                windowed.flatMap { it.moments }.none { it.id == "fragment" },
                "$case: the fragment showed on its own; the stay it belongs to was not read",
            )
            // The old read, to show this case has teeth: starts from 7 days before `from`.
            val byStarts = moments.filter { it.timestampMs >= from - 7 * DAY_MS && it.timestampMs + it.durationSec * 1000 > from }
            assertTrue(project(byStarts) != whole, "$case: a fixed lookback would have agreed too")
        }
    }

    @Test
    fun theGeneratedHistoryExercisesTheStepsThatReachAcrossRows() {
        // Guards the generator: without merges, folds and midnight crossings the agreement above
        // would hold trivially.
        val history = History(Random(1))
        val whole = project(history.moments, history).flatMap { it.moments }
        assertTrue(whole.size < history.moments.size, "nothing merged or folded")
        assertTrue(history.crossesMidnight, "no stay or move crossed midnight")
        assertTrue(history.moments.any { it.durationSec * 1000 > 2 * DAY_MS }, "no stay ran across a whole margin day")
    }

    /**
     * What the repository reads for `[fromMs, untilMs)`: every moment that overlaps it, by its start
     * and its derived end (`Moment.EndsAt`, `timeline-home-load-performance.md` §8.3), with no
     * lookback: however early a moment began, it is read if it reaches the window.
     */
    private fun overlapping(moments: List<MomentInput>, fromMs: Long, untilMs: Long) = moments.filter {
        it.timestampMs < untilMs && it.timestampMs + it.durationSec.coerceAtLeast(0) * 1000 > fromMs
    }

    private fun lastDay() = firstDay.plus(DatePeriod(days = days - 1))
    private fun startOf(day: LocalDate) = day.atStartOfDayIn(zone).toEpochMilliseconds()

    private fun project(moments: List<MomentInput>, history: History) = TimelineProjection.days(
        moments, history.places, zone = zone, nowMs = startOf(lastDay()) + DAY_MS, traces = history.traces,
    )

    /** A seeded history of stays at a few places, linked by walks and multi-leg transit rides. */
    private inner class History(random: Random) {
        val places = (1..6).map { PlaceInput(id = "p$it", label = "Place $it", latE7 = 481_000_000L + it * 1_000_000L, lngE7 = 115_000_000L) }
        val moments = mutableListOf<MomentInput>()
        val traces = mutableListOf<TraceInput>()
        var crossesMidnight = false

        init {
            var t = startOf(firstDay) + 7 * HOUR_MS
            val end = startOf(lastDay()) + DAY_MS - HOUR_MS
            var place = places.random(random)
            var n = 0
            while (t < end) {
                // A stay, sometimes split into fragments a few minutes apart (merged by the projection).
                // Multi-day stays too: a hotel stay imported as one visit is a neighbour of whatever
                // follows it however long ago it began.
                val stayMs = listOf(8 * MIN_MS, 40 * MIN_MS, 3 * HOUR_MS, 14 * HOUR_MS, 30 * HOUR_MS, 3 * DAY_MS).random(random)
                val fragments = if (random.nextInt(3) == 0) 3 else 1
                repeat(fragments) {
                    val d = stayMs / fragments
                    visit(n++, t, d, place)
                    t += d + random.nextLong(0, 5 * MIN_MS)
                }
                // Then a move: a walk, or a ride of two legs around a short station stop.
                if (random.nextBoolean()) {
                    move(n++, t, 15 * MIN_MS, "walk")
                    t += 15 * MIN_MS + random.nextLong(0, 10 * MIN_MS)
                } else {
                    move(n++, t, 12 * MIN_MS, "transit")
                    t += 12 * MIN_MS + 20_000
                    visit(n++, t, 4 * MIN_MS, places.random(random))
                    t += 4 * MIN_MS + 20_000
                    move(n++, t, 18 * MIN_MS, "transit")
                    t += 18 * MIN_MS + random.nextLong(0, 2 * MIN_MS)
                }
                place = places.random(random)
                // Sometimes nothing is recorded for a while.
                if (random.nextInt(5) == 0) t += random.nextLong(HOUR_MS, 10 * HOUR_MS)
            }
        }

        fun overlapping(fromMs: Long, untilMs: Long) = overlapping(moments, fromMs, untilMs)

        private fun visit(n: Int, at: Long, durMs: Long, p: PlaceInput) {
            noteMidnight(at, durMs)
            moments += MomentInput(
                id = "m$n", timestampMs = at, kind = Kind.VISIT, title = p.label, durationSec = durMs / 1000,
                subjectKind = Subject.PLACE, subjectId = p.id,
            )
        }

        private fun move(n: Int, at: Long, durMs: Long, mode: String) {
            noteMidnight(at, durMs)
            val id = "t$n"
            traces += TraceInput(id = id, mode = mode, distanceM = if (mode == "walk") 900 else 6_000)
            moments += MomentInput(
                id = "m$n", timestampMs = at, kind = Kind.MOVEMENT, title = mode, durationSec = durMs / 1000,
                subjectKind = Subject.TRACE, subjectId = id,
            )
        }

        private fun noteMidnight(at: Long, durMs: Long) {
            if ((at / DAY_MS) != ((at + durMs) / DAY_MS)) crossesMidnight = true
        }
    }

    private companion object {
        /** `HOME_WINDOW_MARGIN_DAYS` and `DETAIL_FORWARD_REACH_DAYS` in the repository. */
        const val MARGIN_DAYS = 1
        const val FORWARD_REACH_DAYS = 7
        const val SEEDS = 25
        const val MIN_MS = 60_000L
        const val HOUR_MS = 60 * MIN_MS
        const val DAY_MS = 24 * HOUR_MS
    }
}
