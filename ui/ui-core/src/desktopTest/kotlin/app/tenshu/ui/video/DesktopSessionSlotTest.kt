package app.tenshu.ui.video

import androidx.compose.ui.graphics.ImageBitmap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** A stream opens on another thread, so its session can arrive after the screen is gone. */
class DesktopSessionSlotTest {

    private class FakeSession : DesktopVideoSession {
        var closes = 0
        override val failure: String? = null
        override val positionSeconds: Double? = null
        override val durationSeconds: Double? = null
        override val isEnded: Boolean = false
        override fun nextFrame(): ImageBitmap? = null
        override fun play() = Unit
        override fun pause() = Unit
        override fun seekTo(seconds: Double) = Unit
        override fun close() { closes++ }
    }

    @Test
    fun aSessionThatArrivesAfterTheScreenIsGone_isClosed_notKept() {
        val slot = DesktopSessionSlot()
        val late = FakeSession()
        slot.dispose()
        slot.offer(late)
        assertEquals(1, late.closes)
        assertNull(slot.session)
    }

    @Test
    fun aSessionInTheSlot_isClosedOnceWhenTheScreenGoes() {
        val slot = DesktopSessionSlot()
        val session = FakeSession()
        slot.offer(session)
        assertSame(session, slot.session)
        slot.dispose()
        slot.dispose()
        assertEquals(1, session.closes)
    }

    @Test
    fun anOpenThatFailed_isSettledWithNoSession_soTheScreenCanSaySo() {
        val slot = DesktopSessionSlot()
        assertFalse(slot.settled, "still opening: the spinner stays")
        slot.offer(null)
        assertTrue(slot.settled)
        assertNull(slot.session)
    }
}
