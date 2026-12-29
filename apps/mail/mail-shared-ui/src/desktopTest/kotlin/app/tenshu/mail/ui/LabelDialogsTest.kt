package app.tenshu.mail.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import app.tenshu.mail.model.MailLabelInfo
import app.tenshu.ui.theme.TenshuTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.tenshu.mail.MailLabel
import org.tenshu.ui.test.NoMotion

/** "Label as…", rendered: only the boxes the user changed act, and *Also archive* rides along. */
@OptIn(ExperimentalTestApi::class)
class LabelDialogsTest {

    private fun label(id: String) = MailLabelInfo(
        labelId = id, kind = MailLabel.Kind.LABEL, parentId = "", name = "Label $id", color = "#1E88E5", notify = true, order = 0,
    )

    @Test
    fun only_the_changed_boxes_act_and_also_archive_is_passed_on() = runComposeUiTest(effectContext = NoMotion) {
        var applied: Triple<Set<String>, Set<String>, Boolean>? = null
        setContent {
            TenshuTheme {
                LabelAsDialog(
                    labels = listOf(label("a"), label("b"), label("c")),
                    initial = setOf("a", "b"),
                    offerArchive = true,
                    onApply = { add, remove, archive -> applied = Triple(add, remove, archive) },
                    onDismiss = {},
                )
            }
        }
        onNodeWithTag("label-as-archive").assertIsOff()
        onNodeWithTag("label-as-b").performClick()
        onNodeWithTag("label-as-c").performClick()
        onNodeWithTag("label-as-archive").performClick()
        onNodeWithTag("label-as-archive").assertIsOn()
        onNodeWithTag("label-as-apply").performClick()
        waitForIdle()
        assertEquals(Triple(setOf("c"), setOf("b"), true), applied, "a was left alone, so it is neither added nor removed")
    }

    /** Each choice is one control named by its words, so a screen reader says what it changes. */
    @Test
    fun every_choice_is_one_named_control() = runComposeUiTest(effectContext = NoMotion) {
        setContent {
            TenshuTheme {
                LabelAsDialog(labels = listOf(label("a")), initial = emptySet(), offerArchive = true, onApply = { _, _, _ -> }, onDismiss = {})
            }
        }
        onNode(isToggleable() and hasText("Also archive")).assertExists().assertIsOff()
        val row = onNode(isToggleable() and hasText("Label a")).assertExists().fetchSemanticsNode()
        assertTrue(row.boundsInRoot.height >= 48f, "the label's row is only ${row.boundsInRoot.height} px tall")
        onNode(isToggleable() and hasText("Label a")).assertIsOff().performClick()
        onNode(isToggleable() and hasText("Label a")).assertIsOn()
        assertEquals(2, onAllNodes(isToggleable()).fetchSemanticsNodes().size, "a box or switch of its own would be a second, unnamed stop")
    }

    @Test
    fun the_archive_switch_is_not_offered_where_archiving_makes_no_sense() = runComposeUiTest(effectContext = NoMotion) {
        setContent {
            TenshuTheme {
                LabelAsDialog(labels = listOf(label("a")), initial = emptySet(), offerArchive = false, onApply = { _, _, _ -> }, onDismiss = {})
            }
        }
        onNodeWithTag("label-as-a").assertExists()
        assertTrue(onAllNodesWithTagCount("label-as-archive") == 0)
    }

    private fun androidx.compose.ui.test.ComposeUiTest.onAllNodesWithTagCount(tag: String) =
        onAllNodes(androidx.compose.ui.test.hasTestTag(tag)).fetchSemanticsNodes().size

    @Test
    fun a_new_label_opens_on_its_name() = runComposeUiTest(effectContext = NoMotion) {
        setContent {
            TenshuTheme {
                LabelEditorDialog(kind = MailLabel.Kind.LABEL, existing = null, parents = emptyList(), onSave = { _, _, _, _ -> }, onDismiss = {})
            }
        }
        onNodeWithTag("label-editor-name").assertIsFocused()
    }

    /** Editing is as often for the colour or to delete, so the keyboard is not raised unasked. */
    @Test
    fun an_existing_label_does_not_open_on_its_name() = runComposeUiTest(effectContext = NoMotion) {
        setContent {
            TenshuTheme {
                LabelEditorDialog(kind = MailLabel.Kind.LABEL, existing = label("a"), parents = emptyList(), onSave = { _, _, _, _ -> }, onDismiss = {})
            }
        }
        onNodeWithTag("label-editor-name").assertIsNotFocused()
    }
}
