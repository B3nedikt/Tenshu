package app.tenshu.mia.ui.screens.settings

import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import org.tenshu.mia.MiaSource
import app.tenshu.ui.theme.TenshuTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import org.tenshu.ui.test.NoMotion

/** Each source's switch is the whole row, named by the source, so a screen reader says what it grants. */
@OptIn(ExperimentalTestApi::class)
class GrantsCardTest {

    @Test
    fun everySourceIsOneNamedSwitch_andTappingItsNameTurnsItOff() = runComposeUiTest(effectContext = NoMotion) {
        var changed: Pair<MiaSource, Boolean>? = null
        setContent {
            TenshuTheme {
                GrantsCard(GrantsUiState(granted = MiaSource.entries.toSet(), editable = true)) { source, on -> changed = source to on }
            }
        }
        val switches = onAllNodes(isToggleable() and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch))
        assertEquals(MiaSource.entries.size, switches.fetchSemanticsNodes().size, "one switch per source, and no second stop beside it")
        onNode(isToggleable() and hasText("Files")).assertIsOn().performClick()
        assertEquals(MiaSource.FILES to false, changed)
    }
}
