package app.tenshu.control.ui.screens.sync

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import app.tenshu.ui.theme.TenshuTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.tenshu.ui.test.NoMotion

/** The words are numbered in the order a screen reader walks the grid: along each row. The words are made up. */
@OptIn(ExperimentalTestApi::class)
class NumberedPhraseTest {

    @Test
    fun theSecondWordStandsBesideTheFirst() =
        runDesktopComposeUiTest(width = 360, height = 1200, effectContext = NoMotion) {
            val words = (1..24).map { "testword$it" }
            setContent { TenshuTheme { NumberedPhrase(words.joinToString(" ")) } }

            val first = onNodeWithContentDescription("Word 1: testword1").getBoundsInRoot()
            val second = onNodeWithContentDescription("Word 2: testword2").getBoundsInRoot()
            assertEquals(first.top, second.top, "word 2 is not on word 1's row")
            assertTrue(second.left > first.left, "word 2 is not after word 1")
        }
}
