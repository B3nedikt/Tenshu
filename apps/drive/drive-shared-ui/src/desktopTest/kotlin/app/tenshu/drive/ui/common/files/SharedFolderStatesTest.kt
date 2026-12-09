package app.tenshu.drive.ui.common.files

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import app.tenshu.drive.data.FileIcon
import app.tenshu.drive.data.SharedFolderModel
import app.tenshu.drive.ui.common.HorizontalFileItem
import app.tenshu.drive.ui.common.VerticalFileItem
import app.tenshu.drive.ui.model.FileUiModel
import app.tenshu.ui.theme.TenshuTheme
import org.tenshu.ui.test.NoMotion
import kotlin.test.Test

/**
 * `drive-shared-placements.md` §16 in Files: a placed share's row says when it waits for an account or is gone (§4.6),
 * and a folder this account shares carries the owner's badge (§4.8), in the list and in the grid.
 */
@OptIn(ExperimentalTestApi::class)
class SharedFolderStatesTest {

    @Test
    fun aPlacedSharesRow_saysItsState() = runComposeUiTest(effectContext = NoMotion) {
        setContent {
            TenshuTheme {
                SharedPlacementRows(
                    placements = listOf(
                        SharedFolderModel("r1", "Plain", "/"),
                        SharedFolderModel("r2", "Waiting", "/", awaitingAccount = true),
                        SharedFolderModel("r3", "Gone", "/", unavailable = true, awaitingAccount = true),
                    ),
                    onOpen = { _, _ -> },
                )
            }
        }
        onNodeWithText("Shared with you").assertIsDisplayed()
        onNodeWithText("Shared with you. Shows as invited until you create an account").assertIsDisplayed()
        // Gone wins over waiting: there is nothing left to join.
        onNodeWithText("Shared with you. No longer available").assertIsDisplayed()
    }

    private val folder = FileUiModel(
        path = "/Holiday",
        name = "Holiday",
        subLine = "",
        previewIcon = FileIcon.Folder,
        previewBytes = null,
        isFolder = true,
    )

    @Test
    fun aFolderThisAccountShares_carriesTheBadge_inTheList() = runComposeUiTest(effectContext = NoMotion) {
        setContent {
            TenshuTheme {
                HorizontalFileItem(item = folder, isShared = true, onItemClicked = {}, onItemLongClicked = {}, onToggleSelection = {}, onMoreIconClicked = {})
            }
        }
        onNodeWithContentDescription("Shared").assertIsDisplayed()
    }

    @Test
    fun aFolderThisAccountShares_carriesTheBadge_inTheGrid() = runComposeUiTest(effectContext = NoMotion) {
        setContent {
            TenshuTheme {
                VerticalFileItem(item = folder, isShared = true, onItemClicked = {}, onItemLongClicked = {}, onToggleSelection = {}, onMoreIconClicked = {})
            }
        }
        onNodeWithContentDescription("Shared").assertIsDisplayed()
    }

    @Test
    fun anUnsharedFolder_hasNoBadge() = runComposeUiTest(effectContext = NoMotion) {
        setContent {
            TenshuTheme {
                HorizontalFileItem(item = folder, onItemClicked = {}, onItemLongClicked = {}, onToggleSelection = {}, onMoreIconClicked = {})
            }
        }
        onNodeWithContentDescription("Shared").assertDoesNotExist()
    }
}
