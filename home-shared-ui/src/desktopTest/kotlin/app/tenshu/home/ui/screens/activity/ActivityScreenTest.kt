package app.tenshu.home.ui.screens.activity

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.tenshu.home.data.MockHomeActivityRepository
import app.tenshu.home.model.ActivityEvent
import app.tenshu.home.model.ActivityKind
import app.tenshu.home.model.CurrentDay
import app.tenshu.home.model.formatTimeOfDay
import app.tenshu.ui.theme.TenshuTheme
import kotlin.test.Test
import kotlin.time.Clock
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import app.tenshu.home.composeVmTest

/**
 * Compose-render coverage for the Activity tab: the seeded feed renders under day headers,
 * and the Voice filter chip narrows the list to Mia's interactions.
 */
@OptIn(ExperimentalTestApi::class)
class ActivityScreenTest {

    @Test
    fun seededFeedRendersAndVoiceFilterNarrowsIt() = composeVmTest { vms ->
        val vm = vms.own(ActivityViewModel(MockHomeActivityRepository()))
        setContent {
            TenshuTheme {
                ActivityScreen(viewModel = vm)
            }
        }

        waitUntil {
            onAllNodesWithText("Balcony door", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        // The seed spans two days, so a Today header is present.
        onNodeWithText("Today", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithText("Person detected", useUnmergedTree = true).assertIsDisplayed()

        onNodeWithText("Voice", useUnmergedTree = true).performClick()

        waitUntil {
            onAllNodesWithText("Balcony door", useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
        }
        waitUntil {
            onAllNodesWithText("Mia", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun crossingMidnightRelabelsTheFeedsDays() = composeVmTest { vms ->
        val zone = TimeZone.UTC
        val event = ActivityEvent(
            id = "late",
            at = LocalDateTime(2026, 11, 21, 23, 30).toInstant(zone),
            kind = ActivityKind.Device,
            title = "Balcony door",
            detail = "Opened",
        )
        val vm = vms.own(ActivityViewModel(MockHomeActivityRepository(listOf(event))))
        val currentDay = mutableStateOf(CurrentDay(LocalDate(2026, 11, 21), zone))
        setContent {
            TenshuTheme {
                ActivityScreen(viewModel = vm, currentDay = currentDay)
            }
        }
        waitUntil {
            onAllNodesWithText("Today", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }

        currentDay.value = CurrentDay(LocalDate(2026, 11, 22), zone)

        waitUntil {
            onAllNodesWithText("Yesterday", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithText("Today", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun aTimeZoneChangeMovesTheRowsTimeAndDay() = composeVmTest { vms ->
        val berlin = TimeZone.of("Europe/Berlin")
        val tokyo = TimeZone.of("Asia/Tokyo")
        val at = LocalDateTime(2026, 11, 21, 20, 0).toInstant(berlin)
        val event = ActivityEvent("late", at, ActivityKind.Device, "Balcony door", "Opened")
        val vm = vms.own(ActivityViewModel(MockHomeActivityRepository(listOf(event))))
        val currentDay = mutableStateOf(CurrentDay(LocalDate(2026, 11, 21), berlin))
        setContent {
            TenshuTheme {
                ActivityScreen(viewModel = vm, currentDay = currentDay)
            }
        }
        val berlinTime = formatTimeOfDay(at, berlin)
        waitUntil {
            onAllNodesWithText(berlinTime, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }

        currentDay.value = CurrentDay(LocalDate(2026, 11, 22), tokyo)

        val tokyoTime = formatTimeOfDay(at, tokyo)
        waitUntil {
            onAllNodesWithText(tokyoTime, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithText(berlinTime, useUnmergedTree = true).assertDoesNotExist()
        onNodeWithText("Today", useUnmergedTree = true).assertIsDisplayed()
    }

    /** The real `rememberCurrentDay` must settle, or every test rendering this screen would hang. */
    @Test
    fun theLiveDaySourceShowsTodaysEvents() = composeVmTest { vms ->
        val now = Clock.System.now()
        val event = ActivityEvent("now", now, ActivityKind.Device, "Balcony door", "Opened")
        val vm = vms.own(ActivityViewModel(MockHomeActivityRepository(listOf(event))))
        setContent {
            TenshuTheme {
                ActivityScreen(viewModel = vm)
            }
        }
        waitUntil {
            onAllNodesWithText("Balcony door", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithText("Today", useUnmergedTree = true).assertIsDisplayed()
    }
}
