package app.tenshu.ui.video

import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The composable's own handling of an open, with the platform opener faked. ⚠ A file opens synchronously
 * (Windows' media engine; a Mac without a stream), a stream on another thread — both must reach the player.
 */
@OptIn(ExperimentalTestApi::class)
class DesktopVideoPlayerTest {

    private class FakeSession : DesktopVideoSession {
        var plays = 0
        // ⚠ Fails itself once played, so the composable's frame loop ends and the test can go idle.
        override val failure: String? get() = if (plays > 0) ENDED else null
        override val positionSeconds: Double? = null
        override val durationSeconds: Double? = null
        override val isEnded: Boolean = false
        override fun nextFrame(): ImageBitmap? = null
        override fun play() { plays++ }
        override fun pause() = Unit
        override fun seekTo(seconds: Double) = Unit
        override fun close() = Unit
    }

    @Test
    fun aFileThatOpensAtOnce_isPlayed_notReportedAsUnopenable() = runComposeUiTest {
        val session = FakeSession()
        val states = mutableListOf<VideoPlaybackState>()
        setContent {
            DesktopVideoPlayer(
                source = VideoSource.File("video.mp4"),
                modifier = Modifier,
                onStateChanged = { states += it },
                openFile = { session },
                openStream = { null },
            )
        }
        waitUntil(timeoutMillis = 5_000) { states.any { it is VideoPlaybackState.Failed } }
        assertEquals(listOf<VideoPlaybackState>(VideoPlaybackState.Failed(ENDED)), states, "the open was reported, not the session")
        assertEquals(1, session.plays)
    }

    @Test
    fun aFileThatWouldNotOpen_isReportedOnce() = runComposeUiTest {
        val states = mutableListOf<VideoPlaybackState>()
        setContent {
            DesktopVideoPlayer(
                source = VideoSource.File("video.mp4"),
                modifier = Modifier,
                onStateChanged = { states += it },
                openFile = { null },
                openStream = { null },
            )
        }
        waitUntil(timeoutMillis = 5_000) { states.isNotEmpty() }
        waitForIdle()
        assertEquals(1, states.count { it is VideoPlaybackState.Failed }, "$states")
    }

    private companion object {
        const val ENDED = "the fake session's own failure"
    }
}
