package app.tenshu.drive.ui.common

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import app.tenshu.drive.data.ChangeLostModel
import app.tenshu.drive.data.ChangeLostSummary
import app.tenshu.ui.theme.TenshuTheme
import kotlin.test.Test
import org.tenshu.ui.test.NoMotion

/**
 * The change-lost message names the newest file, counts the rest, and one tap clears them all —
 * the per-notice version made a queue of twelve look like a Dismiss button that did nothing.
 */
@OptIn(ExperimentalTestApi::class)
class ChangeLostMessageTest {

    private val notices = listOf("IMG_0007.HEIC", "IMG_0008.HEIC", "IMG_0006.HEIC")
        .mapIndexed { i, name -> ChangeLostModel(id = "id-$i", fileName = name, path = "/Photos/$name") }

    @Test
    fun oneNoticeReadsAsBefore() = runComposeUiTest(effectContext = NoMotion) {
        setContent {
            TenshuTheme { ChangeLostMessage(ChangeLostSummary.of(notices.take(1), emptySet())!!, onDismiss = {}) }
        }
        onNodeWithText("IMG_0007.HEIC was deleted on another device while your change was waiting").assertIsDisplayed()
        onNodeWithText("Dismiss").assertIsDisplayed()
    }

    @Test
    fun twoNoticesSayOneOtherFile() = runComposeUiTest(effectContext = NoMotion) {
        setContent {
            TenshuTheme { ChangeLostMessage(ChangeLostSummary.of(notices.take(2), emptySet())!!, onDismiss = {}) }
        }
        onNodeWithText(
            "IMG_0007.HEIC and 1 other file were deleted on another device while your changes were waiting",
        ).assertIsDisplayed()
        onNodeWithText("Dismiss all").assertIsDisplayed()
    }

    @Test
    fun oneTapDismissesEveryNotice() = runComposeUiTest(effectContext = NoMotion) {
        setContent {
            var dismissed by remember { mutableStateOf(emptySet<String>()) }
            TenshuTheme {
                ChangeLostSummary.of(notices, dismissed)?.let { summary ->
                    ChangeLostMessage(summary, onDismiss = { dismissed = dismissed + it })
                }
            }
        }
        onNodeWithText(
            "IMG_0007.HEIC and 2 other files were deleted on another device while your changes were waiting",
        ).assertIsDisplayed()

        onNodeWithText("Dismiss all").performClick()
        waitForIdle()

        onNodeWithText("was deleted on another device", substring = true).assertDoesNotExist()
        onNodeWithText("were deleted on another device", substring = true).assertDoesNotExist()
    }
}
