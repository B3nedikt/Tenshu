package app.tenshu.photos.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import app.tenshu.photos.model.Photo
import app.tenshu.photos.ui.screens.viewer.PhotoViewerScreen
import app.tenshu.photos.ui.screens.viewer.PhotoViewerUiState
import app.tenshu.ui.theme.TenshuTheme
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlin.test.Test

/**
 * A page that drew nothing says **why**: "not downloaded" only when this device does not hold the
 * bytes. A HEIC on a Windows PC without the codec is on disk, and calling it not downloaded sent the
 * user looking for a sync problem that did not exist (`desktop-windows-port.md` §3.10).
 */
@OptIn(ExperimentalTestApi::class)
class ViewerUnopenablePhotoTest {

    private val photo = Photo(path = "/Backup/PC/IMG_0421.JPG", capturedAtMs = 1_000L, isVideo = false)

    private fun showsAfterNothingDrew(holds: Boolean, loaded: kotlinx.coroutines.flow.Flow<ByteArray>, text: String) =
        runDesktopComposeUiTest(width = 800, height = 600) {
            setContent {
                TenshuTheme {
                    PhotoViewerScreen(
                        photos = listOf(photo),
                        initialIndex = 0,
                        state = PhotoViewerUiState(photo = photo),
                        loadHero = { _, _, _ -> loaded },
                        onBack = {},
                        holdsBytes = { holds },
                    )
                }
            }
            // ⚠ The decode runs on `Dispatchers.Default`, which `waitForIdle` does not wait for.
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
            onNodeWithText(text).assertExists()
        }

    @Test
    fun `a photo held here that nothing decodes says so, not that it is not downloaded`() =
        showsAfterNothingDrew(
            holds = true,
            loaded = flowOf("not an image".encodeToByteArray()),
            text = "This photo is on this device, but its format can't be opened here.",
        )

    @Test
    fun `a photo held here with no render at all says so too`() =
        showsAfterNothingDrew(holds = true, loaded = emptyFlow(), text = "This photo is on this device, but its format can't be opened here.")

    @Test
    fun `a photo not held here is still not downloaded`() =
        showsAfterNothingDrew(holds = false, loaded = emptyFlow(), text = "This photo hasn't been downloaded to this device yet.")
}
