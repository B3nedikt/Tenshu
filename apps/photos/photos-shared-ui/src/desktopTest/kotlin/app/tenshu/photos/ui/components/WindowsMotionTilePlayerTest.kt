package app.tenshu.photos.ui.components

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import app.tenshu.photos.model.MotionTurn
import app.tenshu.windows.Mp4Fixtures
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Windows grid player against real Media Foundation (`photos-video-support.md` §17.4): the decode
 * it plays from, and [MotionTilePlayer]'s contract — `onFinished` **exactly once per turn, always**,
 * and never for a turn the rotation took away.
 *
 * ⚠ FFM: runs in `desktopFfmTest`, on JDK 25 (gradle/ffm-tests.gradle.kts). Self-skips off Windows.
 */
@OptIn(ExperimentalTestApi::class)
class WindowsMotionTilePlayerTest {

    private fun assumeWindows() = assumeTrue("needs Windows: Media Foundation", WindowsMotionClips.isSupported)

    @Test
    fun theClipDecodesToEveryFrameFromZero() {
        assumeWindows()
        val frames = assertNotNull(WindowsMotionClips.decode(Mp4Fixtures.H264))
        assertEquals(20, frames.size)
        assertEquals(0L, frames.first().timestampUs)
        assertEquals(2_000_000L, WindowsMotionClips.endUs(frames), "the last frame holds for one pitch")
    }

    /** A grey [width] × [height] clip of [count] frames at 12 fps, made by the mint's own encoder. */
    private fun clipOf(count: Int, width: Int, height: Int): ByteArray {
        val frames = (0 until count).map { i ->
            app.tenshu.windows.MfH264Mp4Writer.I420Frame(ByteArray(width * height * 3 / 2) { 128.toByte() }, i * 1_000_000L / 12)
        }
        val encoded = app.tenshu.windows.MfH264Mp4Writer.encode(frames, width, height, frameRate = 12, bitrateBps = 400_000)
        return assertNotNull((encoded as? app.tenshu.windows.MfVideoFrameExtractor.Decode.Done)?.value, "encoded: $encoded")
    }

    /**
     * ⚠⚠ A clip is a peer's bytes, so the player's caps sit near the real spec (36 frames at 256 px):
     * the earlier 120 frames at up to 1024 px allowed about half a gigabyte of pixels per turn.
     */
    @Test
    fun theDecodeCapsSitNearTheClipSpec() {
        assumeWindows()
        val spec = assertNotNull(WindowsMotionClips.decode(clipOf(36, 256, 144)), "the MOTION shape plays")
        assertEquals(36, spec.size)
        spec.forEach { it.close() }
        assertNull(WindowsMotionClips.decode(clipOf(36, 640, 360)), "past the 512 px long edge")
        assertNull(WindowsMotionClips.decode(clipOf(60, 256, 144)), "past 48 frames")
        assertNull(WindowsMotionClips.decode(clipOf(40, 512, 512)), "past 4 MP in all")
    }

    @Test
    fun whatIsNotAClipDecodesToNothing() {
        assumeWindows()
        assertNull(WindowsMotionClips.decode("not a clip".repeat(64).encodeToByteArray()))
        assertNull(WindowsMotionClips.decode(ByteArray(0)))
    }

    /**
     * ⚠ Finishes by playing to its end — the clip's 2 s — and not by the ceiling, which a player whose
     * frame loop never ended would also reach.
     */
    @Test
    fun aClipThatPlaysFinishesOnceAtItsOwnEnd() = runDesktopComposeUiTest {
        assumeWindows()
        var finished = 0
        mainClock.autoAdvance = false
        setContent {
            WindowsMotionTilePlayer(MotionTurn(path = "/a.mp4", clip = Mp4Fixtures.H264, serial = 1), { finished++ }, Modifier)
        }
        // The decode runs in real time; step the frame clock until the first frame is up.
        val deadline = System.nanoTime() + 15_000_000_000L
        while (onAllNodesWithTag(WINDOWS_MOTION_FRAME_TAG).fetchSemanticsNodes().isEmpty()) {
            // wall-clock: Windows decodes in real time; this only ends a decode that never delivers.
            check(System.nanoTime() < deadline) { "no frame shown within 15 s" }
            mainClock.advanceTimeByFrame()
            // wall-clock: lets that decode run between two looks; nothing is concluded from its length.
            Thread.sleep(20)
        }
        // ⚠ What is drawn, not only that a node exists: the fixture's first frame is red over blue.
        val painted = onAllNodesWithTag(WINDOWS_MOTION_FRAME_TAG).onFirst().captureToImage().toPixelMap()
        val top = painted[painted.width / 2, painted.height / 4]
        val bottom = painted[painted.width / 2, painted.height * 3 / 4]
        assertTrue(top.red > top.green && top.red > top.blue && top.alpha > 0.9f, "the top paints red, got $top")
        assertTrue(bottom.blue > bottom.red && bottom.blue > bottom.green, "the bottom paints blue, got $bottom")
        // The fixture is 2 s long: still playing short of it, finished just past it — not at the ceiling.
        mainClock.advanceTimeBy(1_700)
        assertEquals(0, finished, "still playing at 1.7 s of a 2 s clip")
        mainClock.advanceTimeBy(600)
        assertEquals(1, finished, "finished at the clip's own end")
        mainClock.advanceTimeBy(MOTION_TURN_CEILING_MS)
        assertEquals(1, finished, "exactly once")
    }

    /** ⚠⚠ D20: a turn that cannot play still ends — or the rotation stalls on it. */
    @Test
    fun aClipThatCannotPlayStillFinishesOnce() = runDesktopComposeUiTest {
        assumeWindows()
        var finished = 0
        setContent {
            WindowsMotionTilePlayer(MotionTurn(path = "/b.mp4", clip = ByteArray(4_096) { 7 }, serial = 1), { finished++ }, Modifier)
        }
        waitUntil(timeoutMillis = 15_000) { finished > 0 }
        mainClock.advanceTimeBy(MOTION_TURN_CEILING_MS)
        waitForIdle()
        assertEquals(1, finished)
    }

    /**
     * A turn the rotation takes away (a hand-over, the tile scrolled off, the window hidden) reports
     * nothing — taken while its decode is in flight, and while it plays.
     */
    @Test
    fun aTurnTakenAwayReportsNothing() = runDesktopComposeUiTest {
        assumeWindows()
        var finished = 0
        var holding by mutableStateOf(true)
        setContent {
            if (holding) {
                WindowsMotionTilePlayer(MotionTurn(path = "/c.mp4", clip = Mp4Fixtures.H264, serial = 1), { finished++ }, Modifier)
            }
        }
        waitForIdle() // the effect has started: the decode is under way or done, playback not over
        holding = false
        waitForIdle()
        // wall-clock: a real decode that was not interrupted would land in this window.
        Thread.sleep(1_000)
        mainClock.advanceTimeBy(MOTION_TURN_CEILING_MS * 2)
        waitForIdle()
        assertEquals(0, finished)
    }
}
