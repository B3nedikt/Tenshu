package app.tenshu.photos.ui.setup

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import app.tenshu.ui.theme.TenshuTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import org.tenshu.inference.InferenceCapability
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** `photos-feature-onboarding.md` §22: what Settings calls the features, and what it says of them. */
@OptIn(ExperimentalTestApi::class)
class SettingsRecognitionSectionTest {

    private val job = Job()

    @AfterTest
    fun stop() = job.cancel()

    private class Source : SetupSheetSource {
        override suspend fun inputs() = SetupSheet.Inputs(
            answered = true,
            catalog = listOf(
                SetupSheet.CatalogEntry("siglip", listOf(InferenceCapability.SEMANTIC_IMAGE_SEARCH.id), 380_000_000L),
            ),
            installedModelIds = emptySet(),
            consents = InferenceCapability.entries.associateWith { SetupSheet.Consent(realm = false, device = false) },
        )
        override suspend fun markAnswered() = true
        override suspend fun setUp(capabilities: List<InferenceCapability>, allowsCellular: Boolean) = SetUpOutcome.NotServed
        override suspend fun backUp(videos: Boolean) = true
        override suspend fun progress(): List<SetupProgress>? = emptyList()
        override suspend fun setIndexingPaused(paused: Boolean) = Unit
    }

    @Test
    fun theGroupSaysItIsOnDeviceAndARowSaysWhatItDoes() = runComposeUiTest {
        val state = SetupSheetState(Source(), CoroutineScope(Dispatchers.Default + job))
        setContent { TenshuTheme { SetupFeaturesSection(state = state, opener = null) } }

        waitUntil { onAllNodesWithTag(featuresRowTag(SetupSheet.Feature.SEARCH)).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithText("On-device recognition").assertIsDisplayed()
        onNodeWithText("Objects and scenes", substring = true).assertIsDisplayed()
        onNodeWithText("Search for things like \"beach\" or \"red car\".", substring = true).assertExists()
        onNodeWithText("Off · 380 MB", substring = true).assertExists()
        onNodeWithText("Your photos aren't sent anywhere for this.", substring = true).assertExists()
        // The sheet's titles are read under *Find your photos*, which Settings does not have.
        assertEquals(0, onAllNodesWithText("By what's in them", substring = true).fetchSemanticsNodes().size)
    }
}
