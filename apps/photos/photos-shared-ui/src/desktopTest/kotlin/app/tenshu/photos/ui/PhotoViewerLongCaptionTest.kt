package app.tenshu.photos.ui

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import app.tenshu.photos.data.ExifReadResult
import app.tenshu.photos.model.Photo
import app.tenshu.photos.ui.screens.viewer.PhotoViewerScreen
import app.tenshu.photos.ui.screens.viewer.PhotoViewerUiState
import app.tenshu.ui.theme.TenshuTheme
import kotlinx.coroutines.flow.emptyFlow
import org.tenshu.core.file.MediaMetadata
import org.tenshu.ui.test.NoMotion
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * A long caption makes the About panel taller than the part of it on screen (CAP-2).
 *
 * ⚠⚠ The panel is viewport-tall and rises only part of the way, so its bottom strip is always below
 * the window. Scrolled to its end, the last row must land ABOVE the window's edge, not in that strip.
 */
@OptIn(ExperimentalTestApi::class)
class PhotoViewerLongCaptionTest {

    @Test
    fun theLastRowOfALongSheetCanBeScrolledOnScreen() = runComposeUiTest(effectContext = NoMotion) {
        val path = "/Backup/Phone/Camera/IMG_0042.jpeg"
        val caption = (1..80).joinToString("\n") { "Line $it of a caption somebody wrote at length" }
        setContent {
            TenshuTheme {
                val photo = Photo(path, 0L, isVideo = false)
                PhotoViewerScreen(
                    photos = listOf(photo),
                    initialIndex = 0,
                    state = PhotoViewerUiState(
                        photo = photo,
                        infoOpen = true,
                        exif = ExifReadResult.Read(MediaMetadata(description = caption, lensModel = "The last lens row")),
                    ),
                    loadHero = { _, _, _ -> emptyFlow() },
                    onBack = {},
                    onToggleInfo = {},
                )
            }
        }
        waitUntil { onAllNodesWithText("The last lens row").fetchSemanticsNodes().isNotEmpty() }
        waitForIdle()

        // To the end of the panel's own scroll, whatever its length.
        // ⚠ The panel's VERTICAL scroll, in the unmerged tree: the page is one clickable node that
        // merges every text in it, and the pager is a scroller too.
        onNode(
            hasScrollAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange),
            useUnmergedTree = true,
        ).performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 1_000_000f) }
        waitForIdle()

        val window = onRoot().getBoundsInRoot()
        val scroller = onNode(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange),
            useUnmergedTree = true,
        ).fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        // ⚠ It scrolled: a row already on screen before any scroll proves nothing about the end.
        assertTrue(scroller.value() > 0f, "the panel did not scroll at all")
        // ⚠ Bounds in root are clipped to what is drawn, so a row left in the hidden strip comes back
        // empty or cut, never as a rectangle past the window.
        val row = onNodeWithText("The last lens row", useUnmergedTree = true).getBoundsInRoot()
        assertTrue(
            row.bottom - row.top >= 10.dp && row.bottom <= window.bottom,
            "the last row is not fully on screen after scrolling to the end: $row in $window",
        )
    }
}
