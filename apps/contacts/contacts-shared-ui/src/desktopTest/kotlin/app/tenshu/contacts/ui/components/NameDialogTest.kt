package app.tenshu.contacts.ui.components

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.text.TextRange
import app.tenshu.ui.theme.TenshuTheme
import kotlin.test.Test
import org.tenshu.ui.test.NoMotion

@OptIn(ExperimentalTestApi::class)
class NameDialogTest {

    @Test
    fun theNameFieldHasFocusWhenTheDialogOpens() = runComposeUiTest(effectContext = NoMotion) {
        setContent {
            TenshuTheme {
                NameDialog(
                    title = "Add a contact",
                    value = "",
                    confirmLabel = "Add",
                    canConfirm = false,
                    onValueChange = {},
                    onConfirm = {},
                    onDismiss = {},
                )
            }
        }

        // The name is all the dialog collects, so the keyboard should not need a tap of its own.
        onNodeWithTag("contact_name_field").assertIsFocused()
    }

    @Test
    fun aNameBeingChangedOpensSelected() = runComposeUiTest(effectContext = NoMotion) {
        setContent {
            TenshuTheme {
                NameDialog(
                    title = "Rename",
                    value = "Ada",
                    confirmLabel = "Save",
                    canConfirm = false,
                    onValueChange = {},
                    onConfirm = {},
                    onDismiss = {},
                )
            }
        }

        onNodeWithTag("contact_name_field").assert(
            SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange(0, 3))
        )
    }
}
