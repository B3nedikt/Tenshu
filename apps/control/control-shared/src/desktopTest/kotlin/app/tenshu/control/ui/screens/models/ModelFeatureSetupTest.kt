package app.tenshu.control.ui.screens.models

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.tenshu.control.inference.ModelSetup
import app.tenshu.ui.format.LocaleNumbers
import org.junit.Rule
import org.junit.Test
import org.tenshu.inference.InferenceCapability
import org.tenshu.ui.test.NoMotion
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * `photos-feature-onboarding.md` OB-0: the feature page offers the download itself, size first.
 * ⚠⚠ Before it, the page Photos opens had the switch and no download, so a feature switched on
 * there did nothing.
 */
class ModelFeatureSetupTest {

    @get:Rule
    val composeTestRule = createComposeRule(NoMotion)

    private val pets = InferenceCapability.PET_RECOGNITION
    private val detector = ManagedModel("rfdetr", "Cat and dog filter", 29_000_000, listOf(InferenceCapability.FACE_CLUSTERING.id, pets.id))
    private val embedder = ManagedModel("dinov2", "Pet recogniser", 88_000_000, listOf(pets.id))
    private val search = ManagedModel("siglip", "Search", 383_000_000, listOf(InferenceCapability.SEMANTIC_IMAGE_SEARCH.id))

    private val calls = mutableListOf<String>()

    private fun state(
        models: List<ManagedModel>,
        on: Boolean = false,
        read: Boolean = true,
        servesKnown: Boolean = true,
    ): ModelsUiState = ModelsUiState(
        loading = false,
        models = models,
        consents = listOf(CapabilityConsent(pets, realm = on, device = on)),
        consentsRead = read,
    ).copy(serves = if (servesKnown) models.associate { it.modelId to it.capabilityIds } else emptyMap())

    private fun setScreen(state: ModelsUiState) {
        composeTestRule.setContent {
            ModelFeatureScreenContent(
                state = state,
                capability = pets,
                onTurnOnAndDownload = { calls += "turnOnAndDownload:${it.id}" },
                onDownload = { calls += "download:${it.id}" },
                onSetRealmConsent = { c, on -> calls += "realm:${c.id}:$on" },
                onBack = {},
            )
        }
    }

    private fun bytes(n: Long) = LocaleNumbers.bytes(n)

    /** Off here, its models absent: one button, whose label is the cost of both models and no other. */
    @Test
    fun offWithoutItsModelsOffersTurnOnAndDownloadAtTheirSize() {
        setScreen(state(listOf(detector, embedder, search)))

        val label = "Turn on and download · ${bytes(117_000_000)}"
        composeTestRule.onNodeWithText(label).assertIsDisplayed().performClick()

        assertEquals(listOf("turnOnAndDownload:petRecognition"), calls)
    }

    /** On here without its model: the page says nothing happens yet, and offers the download alone. */
    @Test
    fun onWithoutItsModelOffersTheDownload() {
        setScreen(state(listOf(detector.copy(installed = true), embedder), on = true))

        composeTestRule.onNodeWithText(setupButtonText(FeatureSetup.Offer.DOWNLOAD)).assertIsDisplayed()
        composeTestRule.onNodeWithText("Download · ${bytes(88_000_000)}").performClick()

        assertEquals(listOf("download:petRecognition"), calls)
    }

    /** ⚠ Not over the seed: the button waits for the answers like the switch does. */
    @Test
    fun beforeTheAnswersWereReadTheButtonDoesNothing() {
        setScreen(state(listOf(detector, embedder), read = false))

        composeTestRule.onNodeWithText("Turn on and download · ${bytes(117_000_000)}").assertIsNotEnabled()
    }

    /** Everything held: nothing to offer, whether the feature is on or not. */
    @Test
    fun withItsModelsHeldNothingIsOffered() {
        val held = state(listOf(detector.copy(installed = true), embedder.copy(installed = true)))
        assertNull(featureSetup(held, pets, held.consents.single())?.offer)
    }

    /** ⚠⚠ Before the catalog was read nothing is claimed about what the feature needs. */
    @Test
    fun withTheCatalogNotReadNoDownloadIsOffered() {
        val unread = state(listOf(detector, embedder), servesKnown = false)
        assertNull(featureSetup(unread, pets, unread.consents.single()))
    }

    /** A model being fetched is shown with its progress, and is not offered again. */
    @Test
    fun aModelBeingFetchedIsShownAndNotOfferedAgain() {
        val fetching = embedder.row(download = ModelSetup.Download(allowsCellular = false, writtenBytes = 44_000_000, totalBytes = 88_000_000, held = null))
        val base = state(listOf(detector.copy(installed = true), embedder), on = true)
        val listed = base.copy(availability = listed(listOf(detector.copy(installed = true).row(), fetching)))
        setScreen(listed)

        composeTestRule.onNodeWithText(embedder.name).assertIsDisplayed()
        val setup = featureSetup(listed, pets, listed.consents.single())!!
        assertNull(setup.offer)
        assertEquals(listOf("dinov2"), setup.fetching.map { it.modelId })
    }
}
