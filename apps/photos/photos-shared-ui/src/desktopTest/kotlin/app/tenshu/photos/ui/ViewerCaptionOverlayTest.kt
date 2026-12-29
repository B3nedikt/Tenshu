package app.tenshu.photos.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import app.tenshu.photos.model.Photo
import app.tenshu.photos.ui.screens.viewer.PhotoViewerScreen
import app.tenshu.photos.ui.screens.viewer.PhotoViewerUiState
import app.tenshu.photos.ui.screens.viewer.VIEWER_CAPTION_TAG
import app.tenshu.ui.theme.TenshuTheme
import kotlinx.coroutines.flow.emptyFlow
import org.tenshu.ui.test.NoMotion
import kotlin.test.Test
import kotlin.test.assertEquals

/** The caption over the photo and the ⋯ item that switches it (`photos-embedded-captions.md` CAP-D5). */
@OptIn(ExperimentalTestApi::class)
class ViewerCaptionOverlayTest {

    private val photo = Photo("/Photos/a.jpg", 0L, isVideo = false)

    private fun screen(state: PhotoViewerUiState, onToggleCaptions: () -> Unit = {}): @Composable () -> Unit = {
        TenshuTheme {
            PhotoViewerScreen(
                photos = listOf(photo),
                initialIndex = 0,
                state = state,
                loadHero = { _, _, _ -> emptyFlow() },
                onBack = {},
                onToggleInfo = {},
                onToggleCaptions = onToggleCaptions,
            )
        }
    }

    @Test
    fun theCaptionIsDrawnOverThePhoto_whileSwitchedOn() = runComposeUiTest(effectContext = NoMotion) {
        setContent(screen(PhotoViewerUiState(photo = photo, captionsShown = true, pageCaption = "Harbour at dusk")))
        onNodeWithTag(VIEWER_CAPTION_TAG).assertTextEquals("Harbour at dusk")
    }

    /** ⚠ A caption left over from the switch's last state is never drawn once it is off. */
    @Test
    fun switchedOff_nothingIsDrawn() = runComposeUiTest(effectContext = NoMotion) {
        setContent(screen(PhotoViewerUiState(photo = photo, captionsShown = false, pageCaption = "Harbour at dusk")))
        onNodeWithTag(VIEWER_CAPTION_TAG).assertDoesNotExist()
    }

    /** ⚠ About shows the same caption; drawn twice would be the panel's words over its own. */
    @Test
    fun hiddenWhileAboutIsOpen() = runComposeUiTest(effectContext = NoMotion) {
        setContent(screen(PhotoViewerUiState(photo = photo, infoOpen = true, captionsShown = true, pageCaption = "Lake")))
        onNodeWithTag(VIEWER_CAPTION_TAG).assertDoesNotExist()
    }

    @Test
    fun theMenuItemSaysWhatItWillDo_andSwitchesIt() = runComposeUiTest(effectContext = NoMotion) {
        var state by mutableStateOf(PhotoViewerUiState(photo = photo))
        var toggles = 0
        setContent {
            screen(state, onToggleCaptions = { toggles++; state = state.copy(captionsShown = !state.captionsShown) })()
        }

        onNodeWithContentDescription("More").performClick()
        onNodeWithText("Show captions").performClick()
        assertEquals(1, toggles)

        onNodeWithContentDescription("More").performClick()
        onNodeWithText("Hide captions").assertExists()
    }
}
