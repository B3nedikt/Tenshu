package app.tenshu.fit.ui

import app.tenshu.fit.ui.screens.record.ActivityChips
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.semantics.SemanticsActions
import app.tenshu.fit.model.ActivityType
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import app.tenshu.fit.data.MockFitRepository
import app.tenshu.fit.data.MockRecordingEngine
import app.tenshu.fit.desktopComposeVmTest
import app.tenshu.fit.ui.components.STAT_GRID_CELL_TAG
import app.tenshu.fit.ui.components.StatGrid
import app.tenshu.fit.ui.components.StatGridCell
import app.tenshu.fit.ui.components.statGridColumns
import app.tenshu.fit.ui.screens.profile.ProfileScreen
import app.tenshu.fit.ui.screens.profile.ProfileViewModel
import app.tenshu.fit.ui.screens.record.RecordLiveScreen
import app.tenshu.fit.ui.screens.record.RecordViewModel
import app.tenshu.ui.theme.TenshuTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Fit on a short window (a phone on its side) at the largest text: the live timer and its
 * controls stay on screen, the stats grid keeps its rows even, and every profile row is a full
 * touch target.
 */
@OptIn(ExperimentalTestApi::class)
class FitLargeTextTest {

    @Composable
    private fun LargeText(content: @Composable () -> Unit) {
        val density = LocalDensity.current
        CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 2f)) { content() }
    }

    @Test
    fun theLiveTimerAndItsControlsFitASidewaysPhone() = desktopComposeVmTest(width = 800, height = SHORT_HEIGHT) { vms ->
        val engine = MockRecordingEngine(
            MockFitRepository(),
            scope = vms.ownScope(CoroutineScope(SupervisorJob() + Dispatchers.Default)),
        )
        val vm = vms.own(RecordViewModel(engine))
        vm.start()
        vm.pause()
        setContent { LargeText { RecordLiveScreen(viewModel = vm) } }

        waitUntil { onAllNodesWithText("0:00").fetchSemanticsNodes().isNotEmpty() }
        // Unmerged: the metrics pane is one clickable node, whose bounds say nothing about the timer.
        val timer = onNodeWithText("0:00", useUnmergedTree = true).assertIsDisplayed().getBoundsInRoot()
        assertTrue(timer.height >= 40.dp, "the timer keeps a readable height: $timer")
        assertTrue(timer.bottom.value <= SHORT_HEIGHT, "the timer is inside the window: $timer")

        val finish = onNodeWithText("Finish").assertIsDisplayed().getBoundsInRoot()
        val resume = onNodeWithText("Resume").assertIsDisplayed().getBoundsInRoot()
        assertTrue(finish.bottom.value <= SHORT_HEIGHT && resume.bottom.value <= SHORT_HEIGHT, "controls on screen: $finish $resume")
        assertTrue(finish.left >= timer.right, "the controls stand beside the timer: $finish vs $timer")
    }

    @Test
    fun everyLiveReadingKeepsItsShareOfAnUprightPhone() = desktopComposeVmTest(width = 411, height = 800) { vms ->
        val engine = MockRecordingEngine(
            MockFitRepository(),
            scope = vms.ownScope(CoroutineScope(SupervisorJob() + Dispatchers.Default)),
        )
        val vm = vms.own(RecordViewModel(engine))
        vm.start()
        vm.pause()
        setContent { LargeText { RecordLiveScreen(viewModel = vm) } }

        waitUntil { onAllNodesWithText("0:00", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        // A third each of the 379 dp inside the row's padding: none may push the next one along.
        val distance = onNodeWithText("DISTANCE", useUnmergedTree = true).assertIsDisplayed().getBoundsInRoot()
        assertTrue(distance.right <= 143.dp, "the first reading takes more than its share: $distance")
        val steps = onNodeWithText("STEPS", useUnmergedTree = true).assertIsDisplayed().getBoundsInRoot()
        assertTrue(steps.left >= 268.dp, "the last reading has less than its share: $steps")
    }

    @Test
    fun theChosenActivityIsScrolledIntoView() = desktopComposeVmTest(width = 379, height = 800) { _ ->
        setContent { LargeText { TenshuTheme { ActivityChips(ActivityType.Other, onSelect = {}) } } }
        waitForIdle()
        val name = onNodeWithText("Other", useUnmergedTree = true).assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(name.right <= 379.dp, "the chosen activity is cut off: $name")
    }

    @Test
    fun theActivityNamesStayWhole() = desktopComposeVmTest(width = 379, height = 800) { _ ->
        setContent { LargeText { TenshuTheme { ActivityChips(ActivityType.Running, onSelect = {}) } } }
        for (name in listOf("Run", "Walk", "Ride", "Strength", "Other")) {
            val layouts = mutableListOf<TextLayoutResult>()
            onNodeWithText(name, useUnmergedTree = true).performScrollTo().assertIsDisplayed().fetchSemanticsNode()
                .config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
            assertEquals(1, layouts.single().lineCount, "$name is broken over lines")
        }
    }

    @Test
    fun theStatGridGoesToTwoColumnsWhenNarrowOrLarge() {
        assertEquals(3, statGridColumns(400.dp, 1f))
        // A 360 dp phone gives the grid 328 dp inside the screen's own padding.
        assertEquals(3, statGridColumns(328.dp, 1f))
        assertEquals(2, statGridColumns(288.dp, 1f))
        assertEquals(2, statGridColumns(400.dp, 2f))
    }

    @Test
    fun cellsInARowAreEquallyTall() = desktopComposeVmTest(width = 360, height = 800) { _ ->
        setContent {
            LargeText {
                TenshuTheme {
                    StatGrid(
                        listOf(
                            StatGridCell("5.2", "km", "Distance"),
                            StatGridCell("41", null, "Average heart rate over the whole session"),
                            StatGridCell("3", "min", "Time"),
                        ),
                    )
                }
            }
        }
        // Two to a row at this width and size: the first two cells share a row and are as tall
        // as each other, though one label wraps to several lines.
        val cells = onAllNodesWithTag(STAT_GRID_CELL_TAG).fetchSemanticsNodes().map { it.boundsInRoot }
        assertEquals(cells[0].top, cells[1].top, "the cells share one row: $cells")
        assertEquals(cells[0].height, cells[1].height, "the cells in a row are equally tall: $cells")
        // In two columns the unit sits under its number, not squeezed beside it.
        val number = onNodeWithText("5.2").getBoundsInRoot()
        val unit = onNodeWithText("km").getBoundsInRoot()
        assertTrue(unit.top >= number.bottom, "the unit is on its own line: number $number, unit $unit")
    }

    @Test
    fun everyProfileRowIsAFullTouchTarget() = desktopComposeVmTest(width = 640, height = SHORT_HEIGHT) { vms ->
        val vm = vms.own(ProfileViewModel(MockFitRepository()))
        setContent { TenshuTheme { ProfileScreen(viewModel = vm) } }

        waitUntil { onAllNodesWithText("Name").fetchSemanticsNodes().isNotEmpty() }
        val row = onNodeWithText("Name").performScrollTo().getBoundsInRoot()
        assertTrue(row.height >= 48.dp, "the Name row is at least 48 dp tall: $row")
    }

    private companion object {
        /** A phone on its side, less its status and navigation bars. */
        const val SHORT_HEIGHT = 312
    }
}
