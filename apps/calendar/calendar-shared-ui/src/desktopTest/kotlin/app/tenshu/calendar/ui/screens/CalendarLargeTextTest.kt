package app.tenshu.calendar.ui.screens

import kotlinx.datetime.LocalDateTime
import app.tenshu.calendar.model.MonthCellEvent
import org.tenshu.calendar.common.recurrence.ResolvedOccurrence
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.tenshu.calendar.ui.CalendarView
import app.tenshu.calendar.model.CalendarDateFormat
import app.tenshu.calendar.model.DaySchedule
import app.tenshu.calendar.model.MonthGrid
import app.tenshu.ui.theme.TenshuTheme
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.tenshu.ui.test.NoMotion

/**
 * The month and the day grid at twice the text size, on a phone on its side: the month's rows keep
 * room for their day numbers and scroll, and an hour label is never cut off.
 */
@OptIn(ExperimentalTestApi::class)
class CalendarLargeTextTest {

    @Composable
    private fun LargeText(content: @Composable () -> Unit) {
        CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f), content = content)
    }

    @Test
    fun inLandscapeAtLargeText_theMonthScrollsToItsLastWeek() {
        runDesktopComposeUiTest(width = 800, height = 360, effectContext = NoMotion) {
            setContent {
                TenshuTheme {
                    LargeText {
                        Box(Modifier.fillMaxSize()) {
                            MonthGridView(
                                grid = MonthGrid.of(year = 2027, month = 5),
                                today = null,
                                selectedDate = null,
                                eventsByDate = emptyMap(),
                                onSelectDate = {},
                                onOpen = {},
                            )
                        }
                    }
                }
            }
            // "31" is in the sixth week only (see MonthGridFillsWindowTest's fixture).
            val last = onNodeWithText("31", useUnmergedTree = true).performScrollTo().assertIsDisplayed()
            val number = last.getBoundsInRoot()
            assertTrue(number.bottom.value <= 360f, "the last week ends at ${number.bottom}, past the window")
        }
    }

    @Test
    fun uprightAtLargeText_aDaysEventDotsStillShow() {
        val day = LocalDate(2027, 5, 12)
        val event = MonthCellEvent(
            occurrence = ResolvedOccurrence(
                eventId = "e", calendarId = "work", recurrenceId = "", title = "Dentist", location = "", notes = "",
                startLocal = LocalDateTime(day, LocalTime(9, 0)), endLocal = LocalDateTime(day, LocalTime(10, 0)),
                zoneId = "Europe/Berlin", allDay = false, isOverridden = false, recurrenceRule = "",
            ),
            colorArgb = 0xFF336699.toInt(),
        )
        runDesktopComposeUiTest(width = 360, height = 800, effectContext = NoMotion) {
            setContent {
                TenshuTheme {
                    LargeText {
                        MonthGridView(
                            grid = MonthGrid.of(year = 2027, month = 5),
                            today = null,
                            selectedDate = null,
                            eventsByDate = mapOf(day to listOf(event)),
                            onSelectDate = {},
                            onOpen = {},
                        )
                    }
                }
            }
            val tallest = onAllNodesWithTag(MONTH_DOTS_TAG, useUnmergedTree = true).fetchSemanticsNodes().maxOf { it.size.height }
            assertTrue(tallest >= 4, "the event's dot is squeezed to $tallest px")
        }
    }

    @Test
    fun aMonthThatScrolls_opensOnTheChosenDay() {
        runDesktopComposeUiTest(width = 800, height = 360, effectContext = NoMotion) {
            setContent {
                TenshuTheme {
                    LargeText {
                        MonthGridView(
                            grid = MonthGrid.of(year = 2027, month = 5),
                            today = null,
                            selectedDate = LocalDate(2027, 5, 31),
                            eventsByDate = emptyMap(),
                            onSelectDate = {},
                            onOpen = {},
                        )
                    }
                }
            }
            waitForIdle()
            val number = onNodeWithText("31", useUnmergedTree = true).assertIsDisplayed().getBoundsInRoot()
            assertTrue(number.bottom.value <= 360f, "the chosen day is off screen at ${number.bottom}")
        }
    }

    private fun ComposeUiTest.assertOneWholeLine(vararg names: String) {
        for (name in names) {
            val layouts = mutableListOf<TextLayoutResult>()
            onNodeWithText(name, useUnmergedTree = true).fetchSemanticsNode().config
                .getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
            val layout = layouts.single()
            assertTrue(layout.lineCount == 1 && !layout.isLineEllipsized(0), "$name is broken or cut off")
        }
    }

    @Test
    fun uprightAtLargeText_theWeeksDayNamesStayWhole() {
        val week = (0..6).map { DaySchedule(date = LocalDate(2027, 5, 10 + it), allDay = emptyList(), timed = emptyList()) }
        runDesktopComposeUiTest(width = 411, height = 800, effectContext = NoMotion) {
            setContent {
                TenshuTheme {
                    LargeText {
                        TimeGridView(
                            schedules = week,
                            calendars = emptyList(),
                            today = null,
                            nowMinute = null,
                            onOpen = {},
                            onCreateAt = { _, _ -> },
                        )
                    }
                }
            }
            waitForIdle()
            assertOneWholeLine("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
        }
    }

    @Test
    fun uprightAtLargeText_theViewNamesStayWhole() {
        runDesktopComposeUiTest(width = 411, height = 800, effectContext = NoMotion) {
            setContent {
                TenshuTheme {
                    LargeText {
                        ViewSwitcher(CalendarView.MONTH, onSelectView = {}, Modifier.fillMaxWidth().padding(horizontal = 8.dp))
                    }
                }
            }
            waitForIdle()
            assertOneWholeLine("Month", "Week", "Day", "Agenda")
        }
    }

    @Test
    fun atLargeText_anHourLabelFitsTheRuler() {
        val date = LocalDate(2027, 5, 12)
        runDesktopComposeUiTest(width = 800, height = 360, effectContext = NoMotion) {
            setContent {
                TenshuTheme {
                    LargeText {
                        Box(Modifier.fillMaxSize()) {
                            TimeGridView(
                                schedules = listOf(DaySchedule(date = date, allDay = emptyList(), timed = emptyList())),
                                calendars = emptyList(),
                                today = date,
                                nowMinute = null,
                                onOpen = {},
                                onCreateAt = { _, _ -> },
                            )
                        }
                    }
                }
            }
            waitForIdle()
            val label = onNodeWithText(CalendarDateFormat.shortTime(LocalTime(13, 0)), useUnmergedTree = true)
            val layouts = mutableListOf<TextLayoutResult>()
            label.fetchSemanticsNode().config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
            assertTrue(layouts.isNotEmpty(), "no text layout for the 13:00 label")
            assertFalse(layouts.first().hasVisualOverflow, "the 13:00 label is cut off by the ruler")
        }
    }
}
