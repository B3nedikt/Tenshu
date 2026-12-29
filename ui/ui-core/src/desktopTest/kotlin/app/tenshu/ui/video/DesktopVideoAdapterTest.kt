package app.tenshu.ui.video

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The parts of the desktop video adapter that are not a platform player: the end-of-stream edge, the
 * BGRA copy the Windows buffer recycling relies on, and which source a Windows player is given. The
 * session's close on leaving (or on arriving too late) is `DesktopSessionSlotTest`'s.
 */
class DesktopVideoAdapterTest {

    @Test
    fun theEndFiresOnce_onTheEdge() {
        val edge = EndOfStreamEdge()
        assertFalse(edge.reached(false))
        assertTrue(edge.reached(true), "playback reached the end")
        // Play pressed at the end: the restart is asynchronous, so the session reads ended for a while yet.
        assertFalse(edge.reached(true))
        assertFalse(edge.reached(true))
        assertFalse(edge.reached(false), "playing again")
        assertTrue(edge.reached(true), "and the next end fires again")
    }

    @Test
    fun aSessionThatNeverEnds_neverFires() {
        // The Mac's session reads `isEnded = false` throughout.
        val edge = EndOfStreamEdge()
        repeat(100) { assertFalse(edge.reached(false)) }
    }

    /**
     * ⚠⚠ Windows' media engine takes a file, so a Drive video there must be copied to one
     * (`FilePreviewViewModel.loadPersonal`), never handed over as a stream it cannot play. Only checkable
     * off macOS: on a Mac this JVM has no FFM, so the Mac's `true` is not reachable from this module.
     */
    @Test
    fun offMacOs_thereIsNoStreamingPlayer_soAVideoIsCopiedToAFile() {
        if (System.getProperty("os.name").orEmpty().startsWith("Mac")) return
        assertFalse(isStreamingPreviewSupported())
    }

    /**
     * ⚠⚠ The Windows adapter hands a frame's bytes back to the pump right after this conversion, and the pump
     * writes the next picture into them. That is only safe because Skia copies the bytes: if it ever kept a
     * reference instead, the frame on screen would change under Compose.
     */
    @Test
    fun theBitmapIsACopy_soTheBufferCanBeReused() {
        // One opaque red pixel in BGRA, then the buffer is overwritten with blue.
        val bytes = byteArrayOf(0, 0, 0xFF.toByte(), 0xFF.toByte())
        val bitmap = bgraToImageBitmap(1, 1, bytes, 4)
        bytes[0] = 0xFF.toByte()
        bytes[2] = 0
        assertEquals(Color.Red, bitmap.toPixelMap()[0, 0])
    }
}
