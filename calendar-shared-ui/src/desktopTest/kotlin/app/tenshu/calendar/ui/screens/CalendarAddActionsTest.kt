package app.tenshu.calendar.ui.screens

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import app.tenshu.calendar.ui.external.DeviceKind
import app.tenshu.ui.theme.TenshuTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import org.tenshu.ui.test.NoMotion

@OptIn(ExperimentalTestApi::class)
class CalendarAddActionsTest {

    private val calls = mutableListOf<String>()

    private fun actions(canCopy: Boolean = true) = CalendarAddActions(
        onNew = { calls += "new" },
        onSubscribe = { calls += "subscribe" },
        onCopyFromDevice = if (canCopy) ({ calls += "copy" }) else null,
        deviceKind = DeviceKind.MAC,
    )

    @Test
    fun phoneSheet_namesEveryOption_andOpeningItCopiesNothing() {
        runDesktopComposeUiTest(width = 400, height = 800, effectContext = NoMotion) {
            setContent { TenshuTheme { CalendarAddFab(actions()) } }
            onNodeWithContentDescription("Add calendar").performClick()
            waitForIdle()

            onNodeWithText("New calendar").assertIsDisplayed()
            onNodeWithText("Subscribe to a calendar").assertIsDisplayed()
            onNodeWithText("Copy a calendar from this Mac").assertIsDisplayed()
        }
        // ⚠⚠ Copying reads real system calendars, so showing the option must not start it.
        assertEquals(emptyList(), calls)
    }

    @Test
    fun phoneSheet_copyRunsOnlyFromItsOwnRow() {
        runDesktopComposeUiTest(width = 400, height = 800, effectContext = NoMotion) {
            setContent { TenshuTheme { CalendarAddFab(actions()) } }
            onNodeWithContentDescription("Add calendar").performClick()
            waitForIdle()
            onNodeWithText("Copy a calendar from this Mac").performClick()
            waitForIdle()
        }
        assertEquals(listOf("copy"), calls)
    }

    @Test
    fun desktopMenu_reachesEveryOption() {
        for ((label, expected) in listOf(
            "New calendar" to "new",
            "Subscribe to a calendar" to "subscribe",
            "Copy a calendar from this Mac" to "copy",
        )) {
            calls.clear()
            runDesktopComposeUiTest(width = 1000, height = 700, effectContext = NoMotion) {
                setContent { TenshuTheme { CalendarAddMenuButton(actions()) } }
                onNodeWithContentDescription("Add calendar").performClick()
                waitForIdle()
                onNodeWithText(label).performClick()
                waitForIdle()
            }
            assertEquals(listOf(expected), calls)
        }
    }

    @Test
    fun aDeviceWithNoCalendarStore_isNotOfferedTheCopy() {
        runDesktopComposeUiTest(width = 1000, height = 700, effectContext = NoMotion) {
            setContent { TenshuTheme { CalendarAddMenuButton(actions(canCopy = false)) } }
            onNodeWithContentDescription("Add calendar").performClick()
            waitForIdle()

            onNodeWithText("New calendar").assertIsDisplayed()
            onNodeWithText("Copy a calendar from this Mac").assertDoesNotExist()
        }
    }

    /** ⚠ The stored value of a subscribed calendar has alpha 0, and must still draw. */
    @Test
    fun aStoredColourWithNoAlpha_drawsOpaque_withItsRgbIntact() {
        val colour = calendarColor(0xF4B400)

        assertEquals(1f, colour.alpha)
        assertEquals(calendarColor(0xFFF4B400.toInt()), colour)
    }
}
