package app.tenshu.fit.ui.screens.profile

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.text.TextRange
import app.tenshu.fit.model.Units
import app.tenshu.ui.theme.TenshuTheme
import kotlin.test.Test
import org.tenshu.ui.test.NoMotion

@OptIn(ExperimentalTestApi::class)
class ProfileNameDialogTest {

    @Test
    fun theNameOpensFocusedAndSelected() = runComposeUiTest(effectContext = NoMotion) {
        setContent {
            TenshuTheme { NameDialog(current = "Ada", onDismiss = {}, onSave = {}) }
        }

        onNodeWithTag(PROFILE_NAME_FIELD_TAG).assertIsFocused()
        onNodeWithTag(PROFILE_NAME_FIELD_TAG).assert(
            SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange(0, 3))
        )
    }

    /** A selection is drawn in an unfocused field too, so only the field that has focus opens with one. */
    @Test
    fun onlyTheFirstOfTwoHeightFieldsOpensSelected() = runComposeUiTest(effectContext = NoMotion) {
        setContent {
            TenshuTheme { HeightDialog(currentCm = 180, units = Units.Imperial, onDismiss = {}, onSave = {}) }
        }

        val fields = onAllNodes(hasSetTextAction())
        fields[0].assertIsFocused()
        fields[0].assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange(0, 1)))
        fields[1].assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange.Zero))
    }
}
