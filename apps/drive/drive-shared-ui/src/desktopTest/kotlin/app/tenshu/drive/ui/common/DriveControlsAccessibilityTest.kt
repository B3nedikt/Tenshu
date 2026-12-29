package app.tenshu.drive.ui.common

import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import app.tenshu.drive.data.FileIcon
import app.tenshu.drive.ui.contacts.SasConfirmPanel
import app.tenshu.drive.ui.model.FileUiModel
import app.tenshu.ui.theme.TenshuTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.tenshu.ui.test.NoMotion

/** Drive's small controls have names a screen reader can say and targets a finger can hit. */
@OptIn(ExperimentalTestApi::class)
class DriveControlsAccessibilityTest {

    private val file = FileUiModel(
        path = "/report.pdf", name = "report.pdf", subLine = "", previewIcon = FileIcon.Pdf, previewBytes = null,
    )

    private fun isSwitch(name: String) =
        isToggleable() and hasText(name) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)

    @Test
    fun a_row_in_selection_says_whether_it_is_selected() = runDesktopComposeUiTest(effectContext = NoMotion) {
        setContent {
            TenshuTheme {
                androidx.compose.foundation.layout.Column {
                    HorizontalFileItem(file, isSelectionMode = true, isSelected = true, onItemClicked = {}, onItemLongClicked = {}, onToggleSelection = {}, onMoreIconClicked = {})
                    HorizontalFileItem(file.copy(path = "/b.pdf", name = "b.pdf"), isSelectionMode = true, isSelected = false, onItemClicked = {}, onItemLongClicked = {}, onToggleSelection = {}, onMoreIconClicked = {})
                }
            }
        }
        onNode(hasContentDescription("Selected"), useUnmergedTree = true).assertExists()
        onNode(hasContentDescription("Not selected"), useUnmergedTree = true).assertExists()
    }

    @Test
    fun a_rows_more_button_is_a_full_size_touch_target() = runDesktopComposeUiTest(effectContext = NoMotion) {
        setContent {
            TenshuTheme {
                HorizontalFileItem(file, onItemClicked = {}, onItemLongClicked = {}, onToggleSelection = {}, onMoreIconClicked = {})
            }
        }
        // Drawn at the full icon-button size, and a 48 dp target. Compose widens a small node's
        // hit area on its own, so the drawn size is what tells a real button from a bare icon.
        val node = onNodeWithContentDescription("More actions for report.pdf").fetchSemanticsNode()
        val drawn = node.boundsInRoot
        assertTrue(drawn.width >= 40f && drawn.height >= 40f, "the more button is drawn at ${drawn.width} x ${drawn.height}")
        val touch = node.touchBoundsInRoot
        assertTrue(touch.width >= 48f && touch.height >= 48f, "the more button's target is ${touch.width} x ${touch.height}")
    }

    @Test
    fun the_selection_sheet_names_its_handle_and_its_offline_switch() = runDesktopComposeUiTest(effectContext = NoMotion) {
        var offline = false
        var closed = false
        setContent {
            TenshuTheme {
                MultiSelectBottomSheet(
                    selectedPaths = setOf("/a"),
                    isOffline = offline,
                    shareEnabled = false,
                    onShare = {},
                    onShareLink = {},
                    onDelete = {},
                    onMove = {},
                    onOfflineToggled = { offline = it },
                    onClose = { closed = true },
                )
            }
        }
        val handle = onNode(hasContentDescription("Close") and hasClickAction()).assertExists()
        val bounds = handle.fetchSemanticsNode().boundsInRoot
        assertTrue(bounds.width >= 48f && bounds.height >= 48f, "the handle's target is ${bounds.width} x ${bounds.height}")
        handle.performClick()
        assertTrue(closed)
        onNode(isSwitch("Make available offline")).assertIsOff().performClick()
        assertEquals(true, offline)
    }

    @Test
    fun the_selection_sheet_reports_the_height_it_shows_collapsed() = runDesktopComposeUiTest(effectContext = NoMotion) {
        var peek = 0f
        setContent {
            TenshuTheme {
                MultiSelectBottomSheet(
                    selectedPaths = setOf("/a"), isOffline = false, shareEnabled = false, onShare = {}, onShareLink = {},
                    onDelete = {}, onMove = {}, onOfflineToggled = {}, onClose = {},
                    onPeekHeightChanged = { peek = it.value },
                )
            }
        }
        waitForIdle()
        val share = onNode(hasText("Share link") and hasClickAction()).fetchSemanticsNode().boundsInRoot
        assertTrue(peek >= share.bottom, "the peek ($peek) must reach past the first row of actions (${share.bottom})")
    }

    @Test
    fun the_code_confirmation_is_one_named_checkbox() = runDesktopComposeUiTest(effectContext = NoMotion) {
        var confirmed = false
        setContent {
            TenshuTheme { SasConfirmPanel(sas = "123456", peerFingerprint = "abcd", confirmed = confirmed, onConfirmedChange = { confirmed = it }) }
        }
        onNode(isToggleable() and hasText("The codes match")).assertIsOff().performClick()
        assertTrue(confirmed)
    }
}
