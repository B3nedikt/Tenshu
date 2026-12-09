package app.tenshu.drive.ui.common

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runComposeUiTest
import app.tenshu.drive.ui.common.addfile.AddFileBottomSheet
import app.tenshu.ui.theme.TenshuTheme
import kotlin.test.Test
import kotlin.test.assertEquals

/** SL-8's D3 and D4 in Drive's add sheet. */
@OptIn(ExperimentalTestApi::class)
class AddFileBottomSheetTest {

    /** D3: *Create > File* did nothing (a TODO), so it is not offered; *Upload > File* still is. */
    @Test
    fun createFile_isNotOffered() = runComposeUiTest {
        setContent { TenshuTheme { AddFileBottomSheet({}, {}, {}, {}) } }
        assertEquals(1, onAllNodesWithText("File").fetchSemanticsNodes().size, "only Upload > File")
    }

    /** D4: a tap anywhere along a row takes, not only on its icon and label. */
    @Test
    fun aTapAtTheFarEndOfARow_takes() = runComposeUiTest {
        var images = 0
        setContent { TenshuTheme { AddFileBottomSheet({}, {}, {}, onUploadImages = { images++ }) } }
        val rootWidth = onRoot().fetchSemanticsNode().size.width.toFloat()
        val label = onNodeWithText("Images").fetchSemanticsNode()
        // Beyond the label, near the sheet's right edge (inside its padding).
        val x = rootWidth * 0.9f - label.positionInRoot.x
        onNodeWithText("Images").performTouchInput { click(androidx.compose.ui.geometry.Offset(x, centerY)) }
        waitForIdle()
        assertEquals(1, images)
    }
}
