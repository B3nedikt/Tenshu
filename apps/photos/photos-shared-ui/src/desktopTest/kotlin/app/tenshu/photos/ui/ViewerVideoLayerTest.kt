package app.tenshu.photos.ui

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import app.tenshu.photos.model.Photo
import app.tenshu.photos.ui.screens.viewer.PhotoViewerScreen
import app.tenshu.photos.ui.screens.viewer.PhotoViewerUiState
import app.tenshu.photos.ui.screens.viewer.VIEWER_PLAY_TAG
import app.tenshu.photos.ui.screens.viewer.VIEWER_VIDEO_FAILED_TAG
import app.tenshu.photos.ui.screens.viewer.VIEWER_VIDEO_LOADING_TAG
import app.tenshu.photos.ui.screens.viewer.ViewerVideo
import app.tenshu.photos.ui.screens.viewer.ViewerVideoPhase
import app.tenshu.ui.theme.TenshuTheme
import kotlinx.coroutines.flow.emptyFlow
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * What a video page draws over its poster before the player is up (`photos-video-support.md` §18).
 *
 * ⚠ The player itself is not drawn here: on macOS it reaches AVFoundation over `java.lang.foreign`,
 * which this module's test JVM does not have (`VideoPlayback.desktop.kt`).
 */
@OptIn(ExperimentalTestApi::class)
class ViewerVideoLayerTest {

    private val clip = Photo(path = "/Camera/clip.mp4", capturedAtMs = 2_000L, isVideo = true, contentId = "c1")
    private val otherClip = Photo(path = "/Camera/other.mp4", capturedAtMs = 1_000L, isVideo = true, contentId = "c2")
    private val still = Photo(path = "/Camera/a.jpg", capturedAtMs = 1_000L, isVideo = false, contentId = "c3")

    private fun ComposeUiTest.show(state: PhotoViewerUiState, photos: List<Photo> = listOf(state.photo), onPlay: () -> Unit = {}) {
        setContent {
            TenshuTheme {
                PhotoViewerScreen(
                    photos = photos,
                    initialIndex = 0,
                    state = state,
                    loadHero = { _, _, _ -> emptyFlow() },
                    onBack = {},
                    onTrash = {},
                    onPlayVideo = onPlay,
                )
            }
        }
        waitForIdle()
    }

    @Test
    fun `a video this device can play has a play button, and pressing it asks to play`() =
        runDesktopComposeUiTest(width = 800, height = 600) {
            var asked = 0
            show(PhotoViewerUiState(photo = clip, canPlayVideo = true), onPlay = { asked++ })

            onNodeWithTag(VIEWER_PLAY_TAG).performClick()

            assertEquals(1, asked)
        }

    @Test
    fun `a device with no player offers no button`() = runDesktopComposeUiTest(width = 800, height = 600) {
        show(PhotoViewerUiState(photo = clip, canPlayVideo = false))

        onAllNodesWithTag(VIEWER_PLAY_TAG).assertCountEquals(0)
    }

    @Test
    fun `a still has no play button`() = runDesktopComposeUiTest(width = 800, height = 600) {
        show(PhotoViewerUiState(photo = still, canPlayVideo = true))

        onAllNodesWithTag(VIEWER_PLAY_TAG).assertCountEquals(0)
    }

    @Test
    fun `while the video is fetched the button gives way to progress and the bottom bar steps aside`() =
        runDesktopComposeUiTest(width = 800, height = 600) {
            val loading = ViewerVideo(clip.path, ViewerVideoPhase.LOADING, bytesRead = 10, totalBytes = 40)
            show(PhotoViewerUiState(photo = clip, canPlayVideo = true, canFavourite = true, video = loading))

            onNodeWithTag(VIEWER_VIDEO_LOADING_TAG).assertExists()
            onAllNodesWithTag(VIEWER_PLAY_TAG).assertCountEquals(0)
            onAllNodesWithText("Bin").assertCountEquals(0)
        }

    @Test
    fun `the bottom bar is there until play is pressed`() = runDesktopComposeUiTest(width = 800, height = 600) {
        show(PhotoViewerUiState(photo = clip, canPlayVideo = true, canFavourite = true))

        onNodeWithText("Bin").assertExists()
    }

    @Test
    fun `a video that could not be fetched says so, and keeps its play button and its bottom bar`() =
        runDesktopComposeUiTest(width = 800, height = 600) {
            var asked = 0
            val failed = ViewerVideo(clip.path, ViewerVideoPhase.FAILED)
            show(PhotoViewerUiState(photo = clip, canPlayVideo = true, canFavourite = true, video = failed), onPlay = { asked++ })

            // ⚠ Unmerged: the page is one clickable surface (the chrome toggle), which merges its text.
            onNodeWithTag(VIEWER_VIDEO_FAILED_TAG, useUnmergedTree = true).assertExists()
            onNodeWithText("This video couldn't be played.", useUnmergedTree = true).assertExists()
            onNodeWithText("Bin").assertExists()
            onNodeWithTag(VIEWER_PLAY_TAG).performClick()
            assertEquals(1, asked)
        }

    @Test
    fun `a neighbouring video page keeps its own play button while this one loads`() =
        runDesktopComposeUiTest(width = 800, height = 600) {
            val loading = ViewerVideo(clip.path, ViewerVideoPhase.LOADING)
            show(PhotoViewerUiState(photo = clip, canPlayVideo = true, video = loading), photos = listOf(clip, otherClip))

            onAllNodesWithTag(VIEWER_VIDEO_LOADING_TAG).assertCountEquals(1)
            // The neighbour is composed ahead: its button is its own, never this page's progress.
            onAllNodesWithTag(VIEWER_PLAY_TAG).assertCountEquals(1)
        }
}
