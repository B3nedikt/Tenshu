package app.tenshu.control.ui.screens.sync

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.text.AnnotatedString
import app.tenshu.ui.theme.TenshuTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import org.tenshu.ui.test.NoMotion

/**
 * The copyable pairing code beside the QR (threat model T-C-06, T-P-19): it is the same secret as
 * the QR, so a copy must leave the clipboard after its window or when the screen goes, and must not
 * take a later copy of the user's with it.
 */
@OptIn(ExperimentalTestApi::class)
@Suppress("DEPRECATION")
class PairingCodeFieldTest {

    private class FakeClipboard(var content: String? = null) : ClipboardManager {
        override fun getText(): AnnotatedString? = content?.let(::AnnotatedString)
        override fun setText(annotatedString: AnnotatedString) { content = annotatedString.text }
    }

    private val code = "tenshu://join?o=owner&d=MFRGG&k=MFRGGZDF&s=MFRGGZDFMZTWQ2LK"

    @Test
    fun clearOnlyRemovesTheCodeItself() {
        val clipboard = FakeClipboard(code)
        clearPairingCodeFromClipboard(clipboard, code)
        assertEquals("", clipboard.content)

        clipboard.content = "something the user copied later"
        clearPairingCodeFromClipboard(clipboard, code)
        assertEquals("something the user copied later", clipboard.content)
    }

    @Test
    fun copyPutsTheCodeOnTheClipboard_andTheWindowWipesIt() = runComposeUiTest(effectContext = NoMotion) {
        mainClock.autoAdvance = false
        val clipboard = FakeClipboard()
        setContent {
            CompositionLocalProvider(LocalClipboardManager provides clipboard) {
                TenshuTheme { Column { PairingCodeField(code = code) } }
            }
        }
        mainClock.advanceTimeByFrame()
        onNodeWithText("Pairing code").assertIsDisplayed()
        onNodeWithContentDescription("Copy to clipboard").performClick()
        mainClock.advanceTimeByFrame()
        assertEquals(code, clipboard.content)
        onNodeWithText("Copied", substring = true).assertIsDisplayed()

        mainClock.advanceTimeBy(PAIRING_CODE_CLIPBOARD_SECONDS * 1_000L - 1_000)
        assertEquals(code, clipboard.content, "still there inside the window")
        mainClock.advanceTimeBy(2_000)
        assertEquals("", clipboard.content)
    }

    @Test
    fun leavingTheScreenWipesAPendingCopy() = runComposeUiTest(effectContext = NoMotion) {
        mainClock.autoAdvance = false
        val clipboard = FakeClipboard()
        var shown by mutableStateOf(true)
        setContent {
            CompositionLocalProvider(LocalClipboardManager provides clipboard) {
                TenshuTheme { Column { if (shown) PairingCodeField(code = code) } }
            }
        }
        mainClock.advanceTimeByFrame()
        onNodeWithContentDescription("Copy to clipboard").performClick()
        mainClock.advanceTimeByFrame()
        assertEquals(code, clipboard.content)

        shown = false
        mainClock.advanceTimeByFrame()
        assertEquals("", clipboard.content)
    }

    @Test
    fun leavingAfterTheUserCopiedSomethingElseLeavesItAlone() = runComposeUiTest(effectContext = NoMotion) {
        mainClock.autoAdvance = false
        val clipboard = FakeClipboard()
        var shown by mutableStateOf(true)
        setContent {
            CompositionLocalProvider(LocalClipboardManager provides clipboard) {
                TenshuTheme { Column { if (shown) PairingCodeField(code = code) } }
            }
        }
        mainClock.advanceTimeByFrame()
        onNodeWithContentDescription("Copy to clipboard").performClick()
        mainClock.advanceTimeByFrame()
        clipboard.content = "a later copy"

        shown = false
        mainClock.advanceTimeByFrame()
        assertEquals("a later copy", clipboard.content)
    }

    @Test
    fun leavingWithoutCopyingTouchesNothing() = runComposeUiTest(effectContext = NoMotion) {
        mainClock.autoAdvance = false
        val clipboard = FakeClipboard(code)
        var shown by mutableStateOf(true)
        setContent {
            CompositionLocalProvider(LocalClipboardManager provides clipboard) {
                TenshuTheme { Column { if (shown) PairingCodeField(code = code) } }
            }
        }
        mainClock.advanceTimeByFrame()
        shown = false
        mainClock.advanceTimeByFrame()
        assertEquals(code, clipboard.content)
    }
}
