package app.tenshu.ui.map

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import app.tenshu.ui.theme.TenshuTheme
import kotlin.test.Test

/** The Apple Maps election is a consent: its terms must be on screen before the switch is used. */
@OptIn(ExperimentalTestApi::class)
class MapRendererRowTest {

    @Test
    fun theConsentStatesItsDefaultWhatAppleLearnsAndItsScope() = runComposeUiTest {
        setContent { TenshuTheme { MapRendererRow(checked = false, onCheckedChange = {}) } }

        onNodeWithContentDescription("Use Apple Maps").assertIsOff()
        onNodeWithText("Off by default", substring = true).assertExists()
        onNodeWithText("Apple sees which place, trip or workout you open", substring = true).assertExists()
        onNodeWithText("in this app only", substring = true).assertExists()
    }

    @Test
    fun theConsentClaimsOnlyWhatIsTrueWithoutTheElection() = runComposeUiTest {
        setContent { TenshuTheme { MapRendererRow(checked = false, onCheckedChange = {}) } }

        onNodeWithText("never contacts Apple", substring = true).assertExists()
        onNodeWithText("Tenshu's own map data", substring = true).assertExists()
        onNodeWithText("sends nothing", substring = true).assertDoesNotExist()
    }

    @Test
    fun theSwitchReportsTheChoice() = runComposeUiTest {
        var elected by mutableStateOf(false)
        setContent { TenshuTheme { MapRendererRow(checked = elected, onCheckedChange = { elected = it }) } }

        onNodeWithContentDescription("Use Apple Maps").performClick()
        onNodeWithContentDescription("Use Apple Maps").assertIsOn()
    }
}
