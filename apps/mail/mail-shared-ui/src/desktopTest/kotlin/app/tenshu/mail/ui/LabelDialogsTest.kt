package app.tenshu.mail.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.onNodeWithTag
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
}
