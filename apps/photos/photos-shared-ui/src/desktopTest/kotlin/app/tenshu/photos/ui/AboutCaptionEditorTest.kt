package app.tenshu.photos.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.v2.runComposeUiTest
import app.tenshu.photos.data.ExifReadResult
import app.tenshu.photos.model.Photo
import app.tenshu.photos.model.UserCaption
import app.tenshu.photos.ui.screens.viewer.ABOUT_CAPTION_TAG
import app.tenshu.photos.ui.screens.viewer.ABOUT_EDIT_CAPTION_TAG
import app.tenshu.photos.ui.screens.viewer.ABOUT_FILE_CAPTION_TAG
import app.tenshu.photos.ui.screens.viewer.CAPTION_FIELD_TAG
import app.tenshu.photos.ui.screens.viewer.PhotoViewerScreen
import app.tenshu.photos.ui.screens.viewer.PhotoViewerUiState
import app.tenshu.ui.theme.TenshuTheme
import kotlinx.coroutines.flow.emptyFlow
import org.tenshu.core.file.MediaMetadata
import org.tenshu.ui.test.NoMotion
import kotlin.test.Test
import kotlin.test.assertEquals

/** The caption the user writes, in the About sheet (`photos-embedded-captions.md` CAP-5a, CAP-D6). */
@OptIn(ExperimentalTestApi::class)
class AboutCaptionEditorTest {

    private val photo = Photo("/Photos/a.jpg", 0L, isVideo = false, contentId = "c-a")

    private fun screen(
        user: UserCaption?,
        file: String? = null,
        onSave: ((Photo, String, (Boolean) -> Unit) -> Unit)? = { _, _, done -> done(true) },
    ): @Composable () -> Unit = {
        TenshuTheme {
            PhotoViewerScreen(
                photos = listOf(photo),
                initialIndex = 0,
                state = PhotoViewerUiState(
                    photo = photo,
                    infoOpen = true,
                    exif = ExifReadResult.Read(MediaMetadata(description = file)),
                    userCaption = user,
                ),
                loadHero = { _, _, _ -> emptyFlow() },
                onBack = {},
                onToggleInfo = {},
                onSaveCaption = onSave,
            )
        }
    }

    @Test
    fun theUsersCaption_withTheFilesUnderIt() = runComposeUiTest(effectContext = NoMotion) {
        setContent(screen(UserCaption.Written("Lake Bled"), file = "IMG_0042"))
        waitUntil { onAllNodes(androidx.compose.ui.test.hasTestTag(ABOUT_CAPTION_TAG), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag(ABOUT_CAPTION_TAG, useUnmergedTree = true).assertTextEquals("Lake Bled")
        onNodeWithTag(ABOUT_FILE_CAPTION_TAG, useUnmergedTree = true).assertTextEquals("In the file: IMG_0042")
        onNodeWithTag(ABOUT_EDIT_CAPTION_TAG).assertTextEquals("Edit caption")
    }

    @Test
    fun addingOne_savesWhatWasTyped() = runComposeUiTest(effectContext = NoMotion) {
        val saved = mutableListOf<String>()
        setContent(screen(UserCaption.None, onSave = { _, text, done -> saved += text; done(true) }))
        waitUntil { onAllNodes(androidx.compose.ui.test.hasTestTag(ABOUT_EDIT_CAPTION_TAG)).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag(ABOUT_EDIT_CAPTION_TAG).assertTextEquals("Add a caption").performClick()
        onNodeWithTag(CAPTION_FIELD_TAG).performTextReplacement("Harbour at dusk")
        onNodeWithText("Save").performClick()

        assertEquals(listOf("Harbour at dusk"), saved)
        onNodeWithTag(CAPTION_FIELD_TAG).assertDoesNotExist()
    }

    /** ⚠ A save that did not land keeps the editor open and says so: closing would read as saved. */
    @Test
    fun aFailedSave_staysOpenAndSaysSo() = runComposeUiTest(effectContext = NoMotion) {
        setContent(screen(UserCaption.Written("Lake"), onSave = { _, _, done -> done(false) }))
        waitUntil { onAllNodes(androidx.compose.ui.test.hasTestTag(ABOUT_EDIT_CAPTION_TAG)).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag(ABOUT_EDIT_CAPTION_TAG).performClick()
        onNodeWithText("Remove").performClick()

        onNodeWithText("The caption couldn't be saved.").assertExists()
        onNodeWithTag(CAPTION_FIELD_TAG).assertExists()
    }

    /** ⚠⚠ Not offered over a caption that could not be read: a save could replace it unseen. */
    @Test
    fun noEditor_overAnUnreadableCaption() = runComposeUiTest(effectContext = NoMotion) {
        setContent(screen(UserCaption.Unreadable, file = "IMG_0042"))
        waitUntil { onAllNodes(androidx.compose.ui.test.hasTestTag(ABOUT_CAPTION_TAG), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag(ABOUT_EDIT_CAPTION_TAG).assertDoesNotExist()
    }
}
