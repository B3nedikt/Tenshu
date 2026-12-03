package app.tenshu.photos

import app.tenshu.photos.ui.setup.FeatureOffer
import app.tenshu.photos.ui.setup.FeatureOffer.CatalogEntry
import app.tenshu.photos.ui.setup.FeatureOffer.Inputs
import org.tenshu.core.common.app.SettingsTopic
import org.tenshu.inference.InferenceCapability
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The first-run feature offer (`control-settings-topics.md` §7, ST-3). */
class FeatureOfferTest {

    private val siglip = CatalogEntry("inference.image.siglip", listOf("semanticImageSearch", "contentTagging"), 383_400_000)
    private val pets = CatalogEntry("inference.image.pets", listOf("petRecognition"), 20_000_000)
    private val faces = CatalogEntry("inference.image.faces", listOf("faceClustering"), 30_000_000)

    @Test
    fun offersSearchWithItsSizeAndOpensItsPage() {
        val card = FeatureOffer.card(Inputs(answered = false, catalog = listOf(siglip, pets, faces), installedModelIds = emptySet()))!!

        assertEquals(InferenceCapability.SEMANTIC_IMAGE_SEARCH, card.capability)
        assertEquals("Search photos by description", card.title)
        assertTrue("383 MB" in card.body, card.body)
        assertEquals(SettingsTopic.ModelCapability("semanticImageSearch"), card.topic)
    }

    @Test
    fun facesAreNeverOfferedAndPetsOnlyOnceTheirFlagAllowsIt() {
        // ⚠⚠ With search already installed, only faces and pets remain in the catalog.
        val card = FeatureOffer.card(Inputs(false, listOf(siglip, pets, faces), installedModelIds = setOf(siglip.modelId)))
        if (InferenceCapability.PET_RECOGNITION.offerableInOnboarding) {
            assertEquals(InferenceCapability.PET_RECOGNITION, card?.capability)
        } else {
            assertNull(card, "pets are not offerable yet, and faces never are")
        }
        assertFalse(InferenceCapability.FACE_CLUSTERING in FeatureOffer.COPY, "faces must have no offer copy")
        assertFalse(InferenceCapability.FACE_CLUSTERING.offerableInOnboarding, "faces must never be offerable")
    }

    @Test
    fun searchIsOfferableAndEveryOfferedCapabilityIsOnTheTopicAllowlist() {
        assertTrue(InferenceCapability.SEMANTIC_IMAGE_SEARCH.offerableInOnboarding, "the one offer today must stay offerable")
        FeatureOffer.COPY.keys.filter { it.offerableInOnboarding }.forEach { capability ->
            assertEquals(SettingsTopic.ModelCapability(capability.id), SettingsTopic.parse("models.capability/${capability.id}"))
        }
    }

    @Test
    fun aFailedOrImpossibleReadIsUnknownNeverNotAnswered() {
        // ⚠⚠ The second commit's fix, pinned at last: `readOnceForDevice` answers a failure with the
        // default, `false`, and that brought a dismissed card back whenever Control was slow.
        assertNull(FeatureOffer.answeredFrom(deviceKnown = false, read = false))
        assertNull(FeatureOffer.answeredFrom(deviceKnown = true, read = null))
        assertEquals(false, FeatureOffer.answeredFrom(deviceKnown = true, read = false))
        assertEquals(true, FeatureOffer.answeredFrom(deviceKnown = true, read = true))
        assertNull(FeatureOffer.card(Inputs(answered = null, catalog = listOf(siglip), installedModelIds = emptySet())))
    }

    @Test
    fun onlyAKnownAnswerSettlesTheRun() {
        // ⚠ An unknown read must be tried again later in the run, not latch "no offer" until relaunch.
        assertFalse(FeatureOffer.settles(Inputs(answered = null, catalog = null, installedModelIds = null)))
        assertFalse(FeatureOffer.settles(Inputs(answered = false, catalog = null, installedModelIds = emptySet())))
        assertTrue(FeatureOffer.settles(Inputs(answered = true, catalog = null, installedModelIds = null)))
        assertTrue(FeatureOffer.settles(Inputs(answered = false, catalog = listOf(siglip), installedModelIds = emptySet())))
    }

    @Test
    fun unknownIsNo() {
        assertNull(FeatureOffer.card(Inputs(answered = true, catalog = listOf(siglip), installedModelIds = emptySet())))
        assertNull(FeatureOffer.card(Inputs(answered = false, catalog = null, installedModelIds = emptySet())))
        assertNull(FeatureOffer.card(Inputs(answered = false, catalog = listOf(siglip), installedModelIds = null)))
        // No model in the catalog for it: nothing to download, nothing to offer.
        assertNull(FeatureOffer.card(Inputs(answered = false, catalog = emptyList(), installedModelIds = emptySet())))
        // ⚠ A size the catalog does not know is not a price.
        assertNull(FeatureOffer.card(Inputs(false, listOf(siglip.copy(byteSize = 0)), emptySet())))
    }

    @Test
    fun sizesReadAsWholeMegabytes() {
        assertEquals(383, FeatureOffer.megabytes(383_400_000))
        assertEquals(1, FeatureOffer.megabytes(1_000))
    }

    @Test
    fun severalModelsShowTheLargestAsUpTo() {
        val small = CatalogEntry("inference.image.small", listOf("semanticImageSearch"), 90_000_000)
        val card = FeatureOffer.card(Inputs(false, listOf(siglip, small), emptySet()))!!
        assertTrue("up to 383 MB" in card.body, card.body)
        assertTrue("battery" in card.body, card.body)
    }
}
