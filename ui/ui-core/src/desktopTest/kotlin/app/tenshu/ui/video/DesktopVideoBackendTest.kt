package app.tenshu.ui.video

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * Which desktop player [isVideoPlaybackSupported] answers from. The players themselves are tested in
 * `:macos-helpers` and `:windows-helpers` on JDK 25; this module's test JVM is 17 and has no FFM.
 */
class DesktopVideoBackendTest {

    @Test
    fun macOsWinsWhereAvFoundationIsReachable() {
        assertEquals(DesktopVideoBackend.MAC, desktopVideoBackend(mac = { true }, windows = { true }))
    }

    @Test
    fun windowsPlaysWhereTheMediaEngineIsPresent() {
        assertEquals(DesktopVideoBackend.WINDOWS, desktopVideoBackend(mac = { false }, windows = { true }))
    }

    @Test
    fun aWindowsWithoutTheMediaEngineHasNoPlayer() {
        // A Windows N edition without the Media Feature Pack, and Linux: the screens offer no player.
        assertEquals(DesktopVideoBackend.NONE, desktopVideoBackend(mac = { false }, windows = { false }))
    }

    @Test
    fun aProbeThatThrowsReadsAsAbsentNotAsAnError() {
        // What a JVM without `java.lang.foreign` does when a bridge is reached: the screen is being built.
        val noFfm = { throw NoClassDefFoundError("java/lang/foreign/Arena") }
        assertEquals(DesktopVideoBackend.WINDOWS, desktopVideoBackend(mac = noFfm, windows = { true }))
        assertEquals(DesktopVideoBackend.NONE, desktopVideoBackend(mac = noFfm, windows = noFfm))
    }

    @Test
    fun onThisTestJvmWithoutFfmTheAnswerIsFalseNotAThrow() {
        // `:ui-core` tests run on JDK 17: both bridges are unreachable, and the real probes must say so quietly.
        if (Runtime.version().feature() >= 22) return
        assertFalse(isVideoPlaybackSupported())
    }
}
