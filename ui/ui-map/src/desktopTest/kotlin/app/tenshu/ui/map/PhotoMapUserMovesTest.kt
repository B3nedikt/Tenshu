package app.tenshu.ui.map

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.click
import androidx.compose.ui.test.down
import androidx.compose.ui.test.moveBy
import androidx.compose.ui.test.up
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * ⚠⚠ What counts as the user moving the photo map (`photos-places-map.md` PM-3, PM-4): the pointer rules
 * ([trackPhotoMapUserMoves]) and the settle reporting ([ReportPhotoMapUserMoves]) that both renderers use
 * now, the Android one with touch. A move is what the list follows and what may attach a stream (§5),
 * so a tap, or the engine settling the opening camera, must never be one.
 */
@OptIn(ExperimentalTestApi::class)
class PhotoMapUserMovesTest {

    private val opening = PhotoMapCamera(43.77, 11.25, 9.0)
    private val moved = PhotoMapCamera(41.90, 12.50, 9.0)

    /** Whether [latch] has seen input: only then does a camera that differs from [opening] come back. */
    private fun marked(latch: PhotoMapGestureLatch): Boolean {
        latch.onCameraSeen(opening)
        return latch.onCamera(moved) != null
    }

    private fun touchSurface(latch: PhotoMapGestureLatch) = @androidx.compose.runtime.Composable {
        Box(Modifier.size(300.dp, 300.dp).testTag(SURFACE).trackPhotoMapUserMoves(latch))
    }

    @Test
    fun aDragIsAMove() = runComposeUiTest {
        val latch = PhotoMapGestureLatch()
        setContent { touchSurface(latch)() }
        onNodeWithTag(SURFACE).performTouchInput { swipe(Offset(150f, 150f), Offset(60f, 90f), 200L) }
        waitForIdle()
        assertTrue(marked(latch))
    }

    @Test
    fun aPinchIsAMove() = runComposeUiTest {
        val latch = PhotoMapGestureLatch()
        setContent { touchSurface(latch)() }
        onNodeWithTag(SURFACE).performTouchInput {
            pinch(Offset(140f, 150f), Offset(40f, 150f), Offset(160f, 150f), Offset(260f, 150f), 200L)
        }
        waitForIdle()
        assertTrue(marked(latch))
    }

    @Test
    fun aDoubleTapIsAMove() = runComposeUiTest {
        val latch = PhotoMapGestureLatch()
        setContent { touchSurface(latch)() }
        onNodeWithTag(SURFACE).performTouchInput { doubleClick(Offset(150f, 150f)) }
        waitForIdle()
        assertTrue(marked(latch))
    }

    /** ⚠ A tap, on the map or its chrome, moves nothing: it must not open the list or the stream. */
    @Test
    fun aSingleTapIsNotAMove() = runComposeUiTest {
        val latch = PhotoMapGestureLatch()
        setContent { touchSurface(latch)() }
        onNodeWithTag(SURFACE).performTouchInput { click(Offset(150f, 150f)) }
        waitForIdle()
        assertTrue(!marked(latch))
    }

    /** ⚠⚠ A finger's tap carries a few pixels of movement on a phone: that is still not a move. */
    @Test
    fun aTapWithAFewPixelsOfJitterIsNotAMove() = runComposeUiTest {
        val latch = PhotoMapGestureLatch()
        setContent { touchSurface(latch)() }
        onNodeWithTag(SURFACE).performTouchInput {
            down(Offset(150f, 150f))
            moveBy(Offset(2f, 1f))
            moveBy(Offset(-1f, 2f))
            up()
        }
        waitForIdle()
        assertTrue(!marked(latch))
    }

    /** ⚠ The engine may hand the opening camera back off by float error: still not a move. */
    @Test
    fun theOpeningCameraHandedBackByTheEngineIsNotAMove() {
        val latch = PhotoMapGestureLatch()
        latch.onCameraSeen(opening)
        latch.onUserInput()
        val handedBack = opening.copy(centerLatitude = opening.centerLatitude + 1e-9, zoom = opening.zoom + 1e-6)
        assertNull(latch.onCamera(handedBack))
        assertNotNull(latch.onCamera(moved))
    }

    @Test
    fun theEngineSettlingTheOpeningCameraIsNeverReported() = runComposeUiTest {
        val latch = PhotoMapGestureLatch()
        var camera by mutableStateOf(opening)
        val reports = mutableListOf<PhotoMapCamera>()
        setContent {
            ReportPhotoMapUserMoves(latch, { camera }, 400.0, 300.0) { c, _, _ -> reports += c }
        }
        // The engine frames and settles on its own: no input, so nothing counts.
        camera = opening.copy(zoom = 9.2)
        mainClock.advanceTimeBy(PHOTO_MAP_SETTLE_MS * 3)
        waitForIdle()
        assertTrue(reports.isEmpty(), "reported $reports with no user input")
    }

    /** ⚠⚠ Input alone is not a move: a tap's jitter must not report, or stream, the opening view. */
    @Test
    fun inputThatLeavesTheCameraWhereItWasReportsNothing() = runComposeUiTest {
        val latch = PhotoMapGestureLatch()
        var camera by mutableStateOf(opening)
        val reports = mutableListOf<PhotoMapCamera>()
        setContent {
            ReportPhotoMapUserMoves(latch, { camera }, 400.0, 300.0) { c, _, _ -> reports += c }
        }
        waitForIdle()
        latch.onUserInput()
        mainClock.advanceTimeBy(PHOTO_MAP_SETTLE_MS * 3)
        waitForIdle()
        assertTrue(reports.isEmpty(), "reported $reports for a camera that never moved")
    }

    @Test
    fun aUserMoveIsReportedOnceItSettles_withTheMapsSize() = runComposeUiTest {
        val latch = PhotoMapGestureLatch()
        var camera by mutableStateOf(opening)
        val reports = mutableListOf<Triple<PhotoMapCamera, Double, Double>>()
        mainClock.autoAdvance = false
        setContent {
            ReportPhotoMapUserMoves(latch, { camera }, 400.0, 300.0) { c, w, h -> reports += Triple(c, w, h) }
        }
        mainClock.advanceTimeByFrame()
        latch.onUserInput()
        camera = moved
        mainClock.advanceTimeBy(PHOTO_MAP_SETTLE_MS / 2)
        assertTrue(reports.isEmpty(), "reported before the camera settled")
        mainClock.advanceTimeBy(PHOTO_MAP_SETTLE_MS)
        assertEquals(listOf(Triple(moved, 400.0, 300.0)), reports)
    }

    @Test
    fun theLatchWithoutInputLetsNothingThrough() {
        val latch = PhotoMapGestureLatch()
        latch.onCameraSeen(opening)
        assertNull(latch.onCamera(moved))
        latch.onUserInput()
        assertNotNull(latch.onCamera(moved))
    }

    private companion object {
        const val SURFACE = "surface"
    }
}
