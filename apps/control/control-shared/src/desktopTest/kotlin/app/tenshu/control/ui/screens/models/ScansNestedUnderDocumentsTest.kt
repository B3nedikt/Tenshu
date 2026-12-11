package app.tenshu.control.ui.screens.models

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Rule
import org.junit.Test
import org.tenshu.inference.InferenceCapability
import org.tenshu.ui.test.NoMotion
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `drive-content-search.md` CS5-D22: *Read text in scans and images* is offered wherever there is a
 * document index, opened from *Search inside documents* rather than listed beside it, and said as
 * finding what other devices read where this device cannot read scans itself.
 */
class ScansNestedUnderDocumentsTest {

    @get:Rule
    val composeTestRule = createComposeRule(NoMotion)

    private val documents = InferenceCapability.TEXT_IN_DOCUMENTS
    private val scans = InferenceCapability.TEXT_IN_IMAGES

    private fun capabilities(readsHere: Boolean) =
        ControlModelsCapabilities.copy(features = ControlModelsCapabilities.features + scans, readsTextInImagesHere = readsHere)

    private fun state(
        documentsConsent: CapabilityConsent = CapabilityConsent(documents, realm = true, device = true),
        scansConsent: CapabilityConsent = CapabilityConsent(scans),
        readsHere: Boolean = false,
        others: Map<InferenceCapability, List<OtherDeviceConsent>> = emptyMap(),
        capabilities: ModelsCapabilities = capabilities(readsHere),
    ) = ModelsUiState(
        capabilities = capabilities,
        consents = listOf(documentsConsent, scansConsent),
        otherDevices = others,
        otherDevicesKnown = true,
        consentsRead = true,
    )

    @Test
    fun theDocumentsScreenOpensTheScansScreen() {
        val opened = mutableListOf<InferenceCapability>()
        composeTestRule.setContent {
            ModelFeatureScreenContent(state = state(), capability = documents, onOpenFeature = { opened += it }, onBack = {})
        }
        composeTestRule.onNodeWithText("Scans and images").assertIsDisplayed()
        composeTestRule.onNodeWithText(consentHeadline(scans)).performClick()
        assertEquals(listOf(scans), opened)
    }

    /** ⚠⚠ Hidden only where neither feature holds any yes; a stored scans yes stays reachable. */
    @Test
    fun theNestedRow_isShownWhileEitherFeatureHoldsAYes() {
        assertEquals(scans, nestedFeature(documents, state())?.capability)
        val allOff = CapabilityConsent(documents)
        assertNull(nestedFeature(documents, state(documentsConsent = allOff)), "nothing on: nothing to read into")
        assertEquals(
            scans,
            nestedFeature(documents, state(documentsConsent = allOff, scansConsent = CapabilityConsent(scans, device = true)))?.capability,
            "a lingering scans yes",
        )
        assertEquals(
            scans,
            nestedFeature(
                documents,
                state(documentsConsent = allOff, others = mapOf(scans to listOf(OtherDeviceConsent("mac", "Mac", allowed = true)))),
            )?.capability,
            "another device's scans yes",
        )
        assertNull(nestedFeature(documents, state(capabilities = ControlModelsCapabilities)), "not offered: no row")
        // ⚠ With a scans yes stored, so only the screen decides.
        val scansOn = state(scansConsent = CapabilityConsent(scans, realm = true, device = true))
        assertNull(nestedFeature(scans, scansOn), "only the documents screen holds it")
        assertNull(nestedFeature(InferenceCapability.SEMANTIC_IMAGE_SEARCH, scansOn))
    }

    @Test
    fun theFeaturesList_doesNotListScansBesideDocuments() {
        val listed = topLevelConsents(state().consents).map { it.capability }
        assertEquals(listOf(documents), listed)
    }

    /** CS5-D22: where this device reads no pixels, every sentence says it finds what others read. */
    @Test
    fun aDeviceThatCannotReadScans_isToldItFindsWhatOthersRead() {
        val description = featureDescription(scans, readsTextInImagesHere = false)
        for (claim in listOf("can't read them itself", "your other devices read", "Needs Search inside documents", "Nothing is downloaded", "deletes that text")) {
            assertTrue(claim in description, "$claim: $description")
        }
        assertFalse("Each device you allow reads" in description, description)
        assertFalse("battery" in thisDeviceSupportingText(CapabilityConsent(scans), readsTextInImagesHere = false))
        assertTrue("other devices read" in thisDeviceSupportingText(CapabilityConsent(scans), readsTextInImagesHere = false))
        assertTrue("other devices read" in thisDeviceSupportingText(CapabilityConsent(scans, realm = true, device = true), readsTextInImagesHere = false))
        assertTrue("finds them again" in thisDeviceSupportingText(CapabilityConsent(scans, device = true), readsTextInImagesHere = false))
        assertFalse("read from them" in turnOffText(scans, everywhere = false, readsTextInImagesHere = false))
        assertTrue("deletes that text" in turnOffText(scans, everywhere = false, readsTextInImagesHere = false))
        // ⚠ Without the document index here an on does nothing, and says so.
        val onHere = CapabilityConsent(scans, realm = true, device = true)
        assertTrue("only while Search inside documents" in thisDeviceSupportingText(onHere, readsTextInImagesHere = false, documentsHere = false))
        assertTrue("reads them only while" in thisDeviceSupportingText(onHere, readsTextInImagesHere = true, documentsHere = false))
        assertTrue("other devices read" in thisDeviceSupportingText(onHere, readsTextInImagesHere = false, documentsHere = true))
        // A device that reads them is told what it was before.
        assertTrue("Each device you allow reads" in featureDescription(scans, readsTextInImagesHere = true))
        assertTrue("battery" in thisDeviceSupportingText(CapabilityConsent(scans), readsTextInImagesHere = true))
        // Only the scans feature changes its words.
        assertEquals(thisDeviceSupportingText(CapabilityConsent(documents)), thisDeviceSupportingText(CapabilityConsent(documents), readsTextInImagesHere = false))
        for (text in listOf(description, thisDeviceSupportingText(CapabilityConsent(scans), false), turnOffText(scans, false, false))) {
            assertFalse("—" in text, "no em dash in public copy: $text")
        }
    }

    @Test
    fun theScansScreen_drawsTheWordsForThisDevice() {
        composeTestRule.setContent {
            ModelFeatureScreenContent(state = state(readsHere = false), capability = scans, onBack = {})
        }
        composeTestRule.onNodeWithText(featureDescription(scans, readsTextInImagesHere = false)).assertIsDisplayed()
        composeTestRule.onNodeWithText(thisDeviceSupportingText(CapabilityConsent(scans), readsTextInImagesHere = false)).assertIsDisplayed()
    }

    /**
     * ⚠⚠ `drive-content-search.md` §26.6 — the scans switch by hand, with *Search inside documents* off
     * on this device: scans are read into the document index, so an on alone would read nothing under
     * a switch that said *On*. The switch asks first, naming the prerequisite and its cost, and the
     * yes is the one call that writes both.
     */
    @Test
    fun theScansSwitchWithDocumentsOffHereAsksToTurnBothOn() {
        val realm = mutableListOf<Pair<InferenceCapability, Boolean>>()
        val turnedOn = mutableListOf<InferenceCapability>()
        composeTestRule.setContent {
            ModelFeatureScreenContent(
                state = state(documentsConsent = CapabilityConsent(documents, realm = true), readsHere = true),
                capability = scans,
                onSetRealmConsent = { c, on -> realm += c to on },
                onTurnOn = { turnedOn += it },
                onBack = {},
            )
        }
        composeTestRule.onNodeWithText("This device").performClick()
        composeTestRule.onNodeWithText(alsoTurnsOnText(documents, readsTextInImagesHere = true)).assertIsDisplayed()
        assertEquals(emptyList(), realm + turnedOn.map { it to true }, "nothing is written before the yes")

        composeTestRule.onNodeWithText("Turn on").performClick()
        assertEquals(listOf(scans), turnedOn)
        assertEquals(emptyList(), realm, "the scans switch was not written on its own")
    }

    @Test
    fun cancellingTheScansQuestionWritesNothing() {
        val calls = mutableListOf<String>()
        composeTestRule.setContent {
            ModelFeatureScreenContent(
                state = state(documentsConsent = CapabilityConsent(documents)),
                capability = scans,
                onSetRealmConsent = { c, on -> calls += "realm:${c.id}:$on" },
                onTurnOn = { calls += "on:${it.id}" },
                onBack = {},
            )
        }
        composeTestRule.onNodeWithText("This device").performClick()
        composeTestRule.onNodeWithText("Cancel").performClick()
        assertEquals(emptyList(), calls)
    }

    /** ⚠ Only what is off: with documents on here, the switch asks nothing, and still goes through `turnOn`. */
    @Test
    fun theScansSwitchWithDocumentsOnHereAsksNothing() {
        val calls = mutableListOf<String>()
        composeTestRule.setContent {
            ModelFeatureScreenContent(
                state = state(),
                capability = scans,
                onSetRealmConsent = { c, on -> calls += "realm:${c.id}:$on" },
                onTurnOn = { calls += "on:${it.id}" },
                onBack = {},
            )
        }
        composeTestRule.onNodeWithText("This device").performClick()
        assertEquals(listOf("on:${scans.id}"), calls)
        composeTestRule.onNodeWithText("Turn on").assertDoesNotExist()
    }

    @Test
    fun theScansQuestionSaysWhatItAlsoTurnsOn() {
        for (readsHere in listOf(true, false)) {
            val text = alsoTurnsOnText(documents, readsHere)
            assertTrue("\"${consentHeadline(documents)}\"" in text, text)
            assertTrue(featureDescription(documents, readsHere) in text, "and what it costs: $text")
            assertFalse("—" in text, "no em dash in public copy: $text")
        }
    }
}
