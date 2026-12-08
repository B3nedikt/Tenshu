package app.tenshu.fit.ui.screens

import app.tenshu.fit.data.FitRepository
import app.tenshu.fit.data.MockFitRepository
import app.tenshu.fit.data.calendarDayUpdates
import app.tenshu.fit.data.projection.FitProjection
import app.tenshu.fit.model.CategoryId
import app.tenshu.fit.model.CategorySummary
import app.tenshu.fit.model.DailyAggregate
import app.tenshu.fit.model.LastUpdated
import app.tenshu.fit.model.Metric
import app.tenshu.fit.model.SampleLatest
import app.tenshu.fit.model.Source
import app.tenshu.fit.model.Workout
import app.tenshu.fit.ui.screens.browse.BrowseViewModel
import app.tenshu.fit.ui.screens.category.CategoryDetailViewModel
import app.tenshu.fit.ui.screens.history.HistoryViewModel
import app.tenshu.fit.ui.screens.home.HomeViewModel
import app.tenshu.liststate.ListLoadPhase
import app.tenshu.liststate.ListLoadState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import org.tenshu.viewmodel.test.vmTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Crosses midnight with **no data emission**: a process left open overnight sees the clock move and
 * the store stay still, so anything stamped only when data arrives goes stale.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FitMidnightTest {

    private val monday = LocalDate(2026, 11, 23)
    private val tuesday = LocalDate(2026, 11, 24)

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun theDayFlowTicksAtMidnight() = runTest {
        val start = LocalDateTime(2026, 11, 23, 23, 59, 30).toInstant(TimeZone.UTC)
        val clock = schedulerClock(start)
        val days = mutableListOf<LocalDate>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            calendarDayUpdates(clock, { TimeZone.UTC }).collect { days += it }
        }
        assertEquals(listOf(monday), days)

        advanceTimeBy(29.seconds); runCurrent()
        assertEquals(listOf(monday), days, "ticked before midnight")

        advanceTimeBy(2.seconds); runCurrent()
        assertEquals(listOf(monday, tuesday), days)
    }

    @Test
    fun theDayFlowNoticesAZoneChangeWithinAMinute() = runTest {
        // 12:00 UTC on Monday is already Tuesday at UTC+14.
        val clock = schedulerClock(LocalDateTime(2026, 11, 23, 12, 0).toInstant(TimeZone.UTC))
        var zone: TimeZone = TimeZone.UTC
        val days = mutableListOf<LocalDate>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            calendarDayUpdates(clock, { zone }).collect { days += it }
        }

        zone = TimeZone.of("Pacific/Kiritimati")
        advanceTimeBy(1.minutes + 1.seconds); runCurrent()

        assertEquals(listOf(monday, tuesday), days)
    }

    @Test
    fun homeMovesToAnEmptyTodayAtMidnight() = vmTest { vms ->
        val repo = MidnightRepository(MockFitRepository(scope = backgroundScope), monday)
        val vm = vms.own(HomeViewModel(repo))
        follow { vm.followToday() }
        assertEquals(42, vm.uiState.value.today?.activeMinutes)

        repo.day.value = tuesday; runCurrent()

        val state = vm.uiState.value
        assertEquals(DailyAggregate(tuesday, 0, 0, 0, 0), state.today)
        assertEquals(tuesday, state.week.last().date)
        assertEquals(42, state.week[5].activeMinutes, "Monday's figures move one bar left")
    }

    @Test
    fun aFailedHomeDoesNotKeepYesterdayUnderTheTodayHeading() = vmTest { vms ->
        val repo = MidnightRepository(MockFitRepository(scope = backgroundScope), monday)
        val vm = vms.own(HomeViewModel(repo))
        follow { vm.followToday() }

        repo.aggregatesLoad.value = ListLoadState.Failed; runCurrent()
        assertEquals(42, vm.uiState.value.today?.activeMinutes, "same day: last good figures stay")

        repo.day.value = tuesday; runCurrent()
        assertEquals(ListLoadPhase.FAILED, vm.uiState.value.load)
        assertNull(vm.uiState.value.today)
    }

    @Test
    fun historyDayLabelsAndWeekFollowTheClock() = vmTest { vms ->
        val repo = MidnightRepository(MockFitRepository(scope = backgroundScope), monday)
        val vm = vms.own(HistoryViewModel(repo))
        follow { vm.followToday() }
        assertEquals(0, vm.uiState.value.days.first().daysAgo)
        val weekBefore = vm.uiState.value.weekWorkoutCount

        repo.day.value = LocalDate(2026, 11, 30); runCurrent()

        assertEquals(LocalDate(2026, 11, 30), vm.today.value)
        assertEquals(7, vm.uiState.value.days.first().daysAgo)
        assertEquals(0, vm.uiState.value.weekWorkoutCount, "was $weekBefore a week ago")
    }

    @Test
    fun categoryDetailLabelsFollowTheClock() = vmTest { vms ->
        val repo = MidnightRepository(MockFitRepository(scope = backgroundScope), monday)
        val vm = vms.own(CategoryDetailViewModel(CategoryId.Activity, repo))
        follow { vm.followToday() }
        assertEquals(0, vm.uiState.value.entries.first().daysAgo)

        repo.day.value = tuesday; runCurrent()

        assertEquals(1, vm.uiState.value.entries.first().daysAgo)
        assertEquals(Source.HealthConnect, vm.uiState.value.entries.first().source)
    }

    @Test
    fun aLatestReadingAgesAcrossMidnight() = vmTest { vms ->
        val repo = MidnightRepository(MockFitRepository(scope = backgroundScope), monday)
        val vm = vms.own(CategoryDetailViewModel(CategoryId.Body, repo))
        follow { vm.followToday() }
        assertEquals(LastUpdated.Today, vm.uiState.value.latestUpdated)

        repo.day.value = tuesday; runCurrent()

        assertEquals(LastUpdated.DaysAgo(1), vm.uiState.value.latestUpdated)
        assertEquals(1, vm.uiState.value.history.first().daysAgo)
    }

    @Test
    fun browseCardsFollowTheClock() = vmTest { vms ->
        val repo = MidnightRepository(MockFitRepository(scope = backgroundScope), monday)
        val vm = vms.own(BrowseViewModel(repo))
        follow { vm.followToday() }
        fun body() = vm.uiState.value.categories.single { it.id == CategoryId.Body }
        assertEquals(LastUpdated.Today, body().updated)

        repo.day.value = tuesday; runCurrent()

        assertEquals(LastUpdated.DaysAgo(1), body().updated)
    }

    private fun TestScope.follow(follow: suspend () -> Unit) {
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { follow() }
        runCurrent()
    }

    /** Wall clock driven by the test scheduler, so a `delay` and the time it waits for agree. */
    private fun TestScope.schedulerClock(start: Instant) = object : Clock {
        override fun now(): Instant = start + testScheduler.currentTime.milliseconds
    }
}

/**
 * Serves one day's data while its clock moves. ⚠ [categories] reads [today] when it emits, as
 * `FitProjectionRepository.categories` does: that stamp is the defect under test.
 */
private class MidnightRepository(
    private val delegate: FitRepository,
    start: LocalDate,
) : FitRepository by delegate {
    val day = MutableStateFlow(start)
    private val row = DailyAggregate(start, 8_000, 5_000, 900, 42)
    val aggregatesLoad = MutableStateFlow<ListLoadState<DailyAggregate>>(ListLoadState.Loaded(listOf(row)))
    private val weight = SampleLatest(
        metric = Metric.Weight,
        value = 74.0,
        unit = "kg",
        time = LocalDateTime(start.year, start.month, start.day, 8, 0),
        source = Source.HealthConnect,
    )

    override val today: LocalDate get() = day.value
    override fun todayUpdates(): Flow<LocalDate> = day
    override fun aggregates(): Flow<ListLoadState<DailyAggregate>> = aggregatesLoad
    override fun workouts(): Flow<List<Workout>> = delegate.workouts().map { rows ->
        rows.take(1).map { it.copy(start = LocalDateTime(row.date.year, row.date.month, row.date.day, 7, 0)) }
    }
    override fun sampleHistory(metric: Metric): Flow<List<SampleLatest>> =
        MutableStateFlow(if (metric == Metric.Weight) listOf(weight) else emptyList())
    override fun categories(): Flow<ListLoadState<CategorySummary>> = flow {
        emit(
            ListLoadState.Loaded(
                FitProjection.categories(
                    listOf(row), emptyList(), emptyList(), emptyList(), listOf(weight), emptyList(), today,
                ),
            ),
        )
    }
}
