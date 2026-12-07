package app.tenshu.ui.theme

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LinuxColorSchemeTest {
    @Test
    fun readOneAnswers() {
        assertEquals(true, colorSchemePreference("(<uint32 1>,)\n"))
        assertEquals(false, colorSchemePreference("(<uint32 2>,)\n"))
        assertNull(colorSchemePreference("(<uint32 0>,)\n"))
    }

    @Test
    fun theOlderReadAnswersOneLevelDeeper() {
        assertEquals(true, colorSchemePreference("(<<uint32 1>>,)\n"))
        assertEquals(false, colorSchemePreference("(<<uint32 2>>,)\n"))
        assertNull(colorSchemePreference("(<<uint32 0>>,)\n"))
    }

    @Test
    fun settingChangedLines() {
        val prefix = "/org/freedesktop/portal/desktop: org.freedesktop.portal.Settings.SettingChanged ('org.freedesktop.appearance', 'color-scheme', "
        assertEquals(true, colorSchemePreference("$prefix<uint32 1>)"))
        assertEquals(false, colorSchemePreference("$prefix<uint32 2>)"))
    }

    @Test
    fun anErrorIsNoPreference() {
        assertNull(colorSchemePreference("Error: GDBus.Error:org.freedesktop.portal.Error.NotFound: Requested setting not found"))
        assertNull(colorSchemePreference(""))
    }
}
