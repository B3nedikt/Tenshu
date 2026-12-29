package app.tenshu.ui.layout

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import app.tenshu.ui.chrome.AppBottomSheet
import app.tenshu.ui.chrome.AppDialog
import app.tenshu.ui.chrome.AppSwitchListItem
import app.tenshu.ui.feedback.ErrorBanner
import app.tenshu.ui.storage.RealmStorageBanner
import app.tenshu.ui.theme.TenshuTheme
import kotlin.test.Test
import kotlin.test.assertTrue
import org.tenshu.storage.common.RealmStorageState
import org.tenshu.ui.test.NoMotion

/**
 * The shared chrome at font scale 2.0 in a landscape-phone-sized window: the last line and the
 * button of every surface stay reachable, banners stack their button under the text, and a
 * switch row is one named switch.
 */
@OptIn(ExperimentalTestApi::class)
class LargeTextReachabilityTest {

    private fun ComposeUiTest.setLargeText(content: @Composable () -> Unit) = setContent {
        val density = LocalDensity.current
        CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 2f)) {
            TenshuTheme { content() }
        }
    }

    @Test
    fun scrollingPage_keepsTheLastButtonReachable() =
        runDesktopComposeUiTest(width = SHORT_WIDTH, height = SHORT_HEIGHT, effectContext = NoMotion) {
            setLargeText {
                AppScrollingPage {
                    repeat(8) { Text("Paragraph number ${it + 1} of the page") }
                    Button(onClick = {}) { Text("Continue") }
                }
            }
            onNodeWithText("Continue").performScrollTo().assertIsDisplayed()
        }

    @Test
    fun dialog_bodyScrollsAndTheButtonsStayOnScreen() =
        runDesktopComposeUiTest(width = SHORT_WIDTH, height = SHORT_HEIGHT, effectContext = NoMotion) {
            setLargeText {
                AppDialog(
                    title = "Delete file?",
                    onDismissRequest = {},
                    confirmLabel = "Delete",
                    onConfirm = {},
                    dismissLabel = "Cancel",
                ) {
                    Column {
                        repeat(10) { Text("Line ${it + 1} of a long explanation") }
                        Text("Last line")
                    }
                }
            }
            onNodeWithText("Delete").assertIsDisplayed()
            onNodeWithText("Cancel").assertIsDisplayed()
            onNodeWithText("Last line").performScrollTo().assertIsDisplayed()
        }

    @Test
    fun bottomSheet_scrollsToItsLastRow() =
        runDesktopComposeUiTest(width = SHORT_WIDTH, height = SHORT_HEIGHT, effectContext = NoMotion) {
            setLargeText {
                AppBottomSheet(visible = true, onDismissRequest = {}) {
                    repeat(12) { Text("Action ${it + 1}") }
                    Text("Last action")
                }
            }
            waitForIdle()
            onNodeWithText("Last action").performScrollTo().assertIsDisplayed()
        }

    @Test
    fun errorBanner_putsItsButtonBelowTheTextAtLargeText() =
        runDesktopComposeUiTest(width = 400, height = 800, effectContext = NoMotion) {
            setLargeText {
                ErrorBanner(text = "Can't reach Tenshu Control", actionLabel = "Open", onAction = {})
            }
            assertBelow(button = "Open", text = "Can't reach Tenshu Control")
        }

    @Test
    fun storageBanner_putsItsButtonBelowTheTextAtLargeText() =
        runDesktopComposeUiTest(width = 400, height = 800, effectContext = NoMotion) {
            setLargeText {
                RealmStorageBanner(
                    state = RealmStorageState.NoPlan,
                    text = "Your data stays on this device",
                    actionLabel = "Set up",
                    onManageStorage = {},
                )
            }
            assertBelow(button = "Set up", text = "Your data stays on this device")
        }

    @Test
    fun errorBanner_keepsItsButtonBesideTheTextAtNormalText() =
        runDesktopComposeUiTest(width = 400, height = 800, effectContext = NoMotion) {
            setContent {
                TenshuTheme { ErrorBanner(text = "Offline", actionLabel = "Open", onAction = {}) }
            }
            val text = onNodeWithText("Offline").getBoundsInRoot()
            val button = onNodeWithText("Open").getBoundsInRoot()
            assertTrue(button.left >= text.right, "at normal text the button sits beside the text")
        }

    @Test
    fun switchRow_isOneSwitchNamedByItsHeadline() =
        runDesktopComposeUiTest(width = 400, height = 800, effectContext = NoMotion) {
            var on = false
            setContent {
                TenshuTheme {
                    AppSwitchListItem(headline = "Sync on Wi-Fi only", checked = on, onCheckedChange = { on = it })
                }
            }
            val row = onNode(
                isToggleable() and hasText("Sync on Wi-Fi only") and
                    SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch),
            )
            row.assertIsOff()
            row.performClick()
            assertTrue(on)
        }

    @Test
    fun switchRow_showsItsState() =
        runDesktopComposeUiTest(width = 400, height = 800, effectContext = NoMotion) {
            setContent {
                TenshuTheme { AppSwitchListItem(headline = "Unlock", checked = true, onCheckedChange = {}) }
            }
            onNode(isToggleable() and hasText("Unlock")).assertIsOn()
        }

    private fun ComposeUiTest.assertBelow(button: String, text: String) {
        val textBounds = onNodeWithText(text).getBoundsInRoot()
        val buttonBounds = onNodeWithText(button).getBoundsInRoot()
        assertTrue(
            buttonBounds.top >= textBounds.bottom,
            "the button ($buttonBounds) must sit below the text ($textBounds) at font scale 2",
        )
    }

    private companion object {
        /** A phone in landscape, in dp: density is 1.0 in a desktop test. */
        const val SHORT_WIDTH = 640
        const val SHORT_HEIGHT = 360
    }
}
