package app.tenshu.control.ui.screens.settings

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BackgroundRunPromptTest {

    @Test
    fun asksOnceOnHomeOnARestrictivePhone() {
        assertTrue(shouldAskToRunInBackground(active = true, restrictiveMaker = true, answered = false))
    }

    @Test
    fun neverAgainOnceAnswered() {
        assertFalse(shouldAskToRunInBackground(active = true, restrictiveMaker = true, answered = true))
    }

    /** Stock Android starts Control for a bind by itself; asking there would be noise. */
    @Test
    fun neverOnStockAndroid() {
        assertFalse(shouldAskToRunInBackground(active = true, restrictiveMaker = false, answered = false))
    }

    /** Not over a lock, a pairing request or another screen. */
    @Test
    fun waitsUntilHomeIsInFront() {
        assertFalse(shouldAskToRunInBackground(active = false, restrictiveMaker = true, answered = false))
    }
}
