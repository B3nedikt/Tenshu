package app.tenshu.fit.ui.screens

import app.tenshu.fit.data.FitRepository
import app.tenshu.fit.data.MockFitRepository
import app.tenshu.fit.model.DailyAggregate
import app.tenshu.fit.ui.screens.home.HomeViewModel
import app.tenshu.liststate.ListLoadState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus
import org.tenshu.viewmodel.test.vmTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** Home's Today and week bars are calendar days; the store only holds days that have data. */
@OptIn(ExperimentalCoroutinesApi::class)
class HomeCalendarDaysTest {

    private val today = LocalDate(2026, 11, 22)

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun aDayWithoutDataIsAnEmptyToday_notTheLastDayThatHadData() = vmTest { vms ->
        val repo = repository(day(daysAgo = 3, minutes = 55))

        val state = vms.own(HomeViewModel(repo)).uiState.value

        assertEquals(DailyAggregate(today, 0, 0, 0, 0), state.today)
    }

    @Test
    fun theWeekIsTheLastSevenCalendarDays_withGapsAsZero() = vmTest { vms ->
        val repo = repository(
            day(daysAgo = 20, minutes = 99),
            day(daysAgo = 6, minutes = 10),
            day(daysAgo = 2, minutes = 20),
        )

        val week = vms.own(HomeViewModel(repo)).uiState.value.week

        assertEquals((6 downTo 0).map { today.minus(DatePeriod(days = it)) }, week.map { it.date })
        assertEquals(listOf(10, 0, 0, 0, 20, 0, 0), week.map { it.activeMinutes })
    }

    @Test
    fun theDeltaComparesCalendarWeeks() = vmTest { vms ->
        val repo = repository(
            // Outside both windows: counted as "the previous week" when weeks were row counts.
            day(daysAgo = 30, minutes = 500),
            day(daysAgo = 8, minutes = 100),
            day(daysAgo = 1, minutes = 150),
        )

        assertEquals(50, vms.own(HomeViewModel(repo)).uiState.value.weekDeltaPercent)
    }

    private fun day(daysAgo: Int, minutes: Int) =
        DailyAggregate(today.minus(DatePeriod(days = daysAgo)), 1_000, 500, 100, minutes)

    private fun kotlinx.coroutines.test.TestScope.repository(vararg days: DailyAggregate): FitRepository =
        object : FitRepository by MockFitRepository(scope = backgroundScope) {
            override val today: LocalDate = this@HomeCalendarDaysTest.today
            override fun aggregates() = MutableStateFlow<ListLoadState<DailyAggregate>>(ListLoadState.Loaded(days.toList()))
        }
}
