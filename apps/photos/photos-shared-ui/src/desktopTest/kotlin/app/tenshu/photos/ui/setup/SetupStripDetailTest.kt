package app.tenshu.photos.ui.setup

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import org.tenshu.inference.FeatureSetupState.Phases
import org.tenshu.inference.IndexPassRefused
import org.tenshu.inference.InferenceCapability
import kotlin.test.Test

/** `photos-feature-onboarding.md` §4: an indexing line counts, and says what it waits for when it cannot. */
@OptIn(ExperimentalTestApi::class)
class SetupStripDetailTest {

    private fun indexing(reason: String = "", done: Long = 0, total: Long = 0) =
        SetupProgress(InferenceCapability.SEMANTIC_IMAGE_SEARCH, Phases.INDEXING, reason, 0, 0, done, total)

    @Test
    fun anIndexingLineCountsOrSaysWhatItWaitsFor() = runComposeUiTest {
        setContent {
            Column {
                Text(detail(indexing(done = 412, total = 3120)))
                Text(detail(indexing()))
                Text(detail(indexing(reason = IndexPassRefused.Reasons.NO_BACKEND)))
                Text(detail(indexing(reason = IndexPassRefused.Reasons.NOT_READY)))
            }
        }

        onNodeWithText("Indexing 412 of 3120").assertExists()
        onNodeWithText("Indexing your photos").assertExists()
        onNodeWithText("Preparing the model").assertExists()
        onNodeWithText("Waiting: too warm or low on power").assertExists()
    }

    /** A running pass is counted, whatever this feature's own pass still waits for. */
    @Test
    fun aCountWinsOverAReason() = runComposeUiTest {
        setContent { Text(detail(indexing(reason = IndexPassRefused.Reasons.NOT_READY, done = 1, total = 2))) }

        onNodeWithText("Indexing 1 of 2").assertExists()
    }
}
