package app.tenshu.ui.map

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import app.tenshu.ui.theme.TenshuTheme
import kotlin.test.Test
import kotlin.test.assertEquals

/** The first-use map question (control-settings-topics.md §7a): a consent, so its terms are pinned. */
@OptIn(ExperimentalTestApi::class)
class MapChoiceCardTest {

    @Test
    fun itNamesTheAppTheTradeAndTheScope() = runComposeUiTest {
        setContent { TenshuTheme { MapChoiceCard(appName = "Fit", onAnswer = {}) } }

        onNodeWithText("Which map should Fit use?").assertExists()
        onNodeWithText("Apple sees which places, trips and workouts you open", substring = true).assertExists()
        onNodeWithText("This applies in this app only.", substring = true).assertExists()
    }

    /** T-MR-03: Tenshu Maps streams until a region is downloaded, so it is never called private or offline outright. */
    @Test
    fun tenshuMapsIsNeverCalledPrivateOrOfflineWhileItStreams() = runComposeUiTest {
        setContent { TenshuTheme { MapChoiceCard(appName = "Fit", onAnswer = {}) } }

        onNodeWithText("Our map server sees only the rough area", substring = true).assertExists()
        onNodeWithText("Works offline after a download.", substring = true).assertExists()
        onNodeWithText("fully private", substring = true, ignoreCase = true).assertDoesNotExist()
    }

    @Test
    fun eachAnswerSaysWhichMap_andDecideLaterSaysNeither() {
        val cases = listOf(MAP_CHOICE_TENSHU_TAG to false, MAP_CHOICE_APPLE_TAG to true, MAP_CHOICE_LATER_TAG to null)
        for ((tag, expected) in cases) {
            runComposeUiTest {
                val answers = mutableListOf<Boolean?>()
                setContent { TenshuTheme { MapChoiceCard(appName = "Fit", onAnswer = { answers += it }) } }
                onNodeWithTag(tag).performClick()
                assertEquals(listOf(expected), answers, tag)
            }
        }
    }
}
