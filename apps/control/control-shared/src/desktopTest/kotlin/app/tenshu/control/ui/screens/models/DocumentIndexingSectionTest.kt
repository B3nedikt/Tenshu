package app.tenshu.control.ui.screens.models

import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.tenshu.control.inference.LastDocumentPass
import org.junit.Rule
import org.junit.Test
import org.tenshu.inference.InferenceCapability
import org.tenshu.ui.test.NoMotion
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The Models screen's Indexing section with a document pass (`drive-content-search.md` §17): which
 * pass each line means, the document row's own *Index now*, and the one pause. Each state is also
 * rendered to `build/reports/models-documents/` to be looked at.
 */
class DocumentIndexingSectionTest {

    @get:Rule
    val composeTestRule = createComposeRule(NoMotion)

    private fun consents(vararg on: InferenceCapability) =
        ControlModelsCapabilities.features.map { CapabilityConsent(it, realm = it in on, device = it in on) }

    /** Only "Search inside documents" on, no model installed: the case §15.2 named. */
    private fun documentsOnly(documents: DocumentIndexingState?, paused: Boolean = false) =
        ModelsUiState(loading = false, consents = consents(InferenceCapability.TEXT_IN_DOCUMENTS), indexingPaused = paused)
            .copy(documentIndexing = documents)

    private fun setScreen(state: ModelsUiState, onIndexNow: () -> Unit = {}, onIndexDocumentsNow: () -> Unit = {}) {
        composeTestRule.setContent {
            ModelsScreenContent(
                state = state,
                onDownload = {},
                onIndexNow = onIndexNow,
                onIndexDocumentsNow = onIndexDocumentsNow,
                onBack = {},
            )
        }
    }

    private fun count(text: String) = composeTestRule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().size

    private fun render(name: String) {
        val image = composeTestRule.onAllNodes(isRoot())[0].captureToImage().toAwtImage()
        val out = File("build/reports/models-documents").apply { mkdirs() }.resolve("$name.png")
        ImageIO.write(image, "png", out)
        assertTrue(image.width > 100 && image.height > 100, "$name rendered at ${image.width}x${image.height}")
    }

    /** ⚠⚠ §15.2: with only documents on, the photo line must not say "no model, nothing indexed". */
    @Test
    fun withOnlyDocumentsOn_thePhotoLineSaysNoPhotoFeature_andTheDocumentRowSaysWhereItStands() {
        setScreen(documentsOnly(DocumentIndexingState(searchable = 0, passCompleted = false)))

        assertEquals(0, count("No model installed"), "the photo line still blames a model for the document pass")
        composeTestRule.onNodeWithText(NO_PHOTO_FEATURE_ON).assertIsDisplayed()
        composeTestRule.onNodeWithText("Indexing documents").assertIsDisplayed()
        composeTestRule.onNodeWithText("Not indexed yet. $DOCUMENTS_RUN_WHEN").assertIsDisplayed()
        render("documents-only-not-indexed-yet")
    }

    @Test
    fun theDocumentRowsIndexNow_startsTheDocumentPass_notThePhotoPass() {
        var photos = 0
        var documents = 0
        setScreen(documentsOnly(DocumentIndexingState()), onIndexNow = { photos++ }, onIndexDocumentsNow = { documents++ })

        // ⚠ One button: with no photo feature on, the photo pass's press could only refuse.
        val buttons = composeTestRule.onAllNodesWithText("Index now")
        assertEquals(1, buttons.fetchSemanticsNodes().size, "a photo Index now beside \"no photo feature\"")
        buttons[0].assertIsEnabled().performClick()

        assertEquals(1, documents)
        assertEquals(0, photos)
    }

    @Test
    fun aRunningDocumentPass_showsItsPosition_andItsButtonIsNotASecondStart() {
        setScreen(documentsOnly(DocumentIndexingState(indexing = true, done = 3, total = 12, searchable = 1)))

        composeTestRule.onNodeWithText("3 of 12 documents").assertIsDisplayed()
        composeTestRule.onNodeWithText("Index now").assertIsNotEnabled()
        render("documents-running")
    }

    @Test
    fun aDocumentPassWaitingForTheSlot_isLookingForDocuments_notIdle() {
        setScreen(documentsOnly(DocumentIndexingState(indexing = true, total = 0, searchable = 0)))

        composeTestRule.onNodeWithText("Looking for documents…").assertIsDisplayed()
        render("documents-waiting")
    }

    /** ⚠⚠ The completed marker: nothing readable after a pass is said as that, not as "not yet". */
    @Test
    fun afterACompletedPassWithNothingReadable_theRowSaysSo_notNotIndexedYet() {
        setScreen(
            documentsOnly(
                DocumentIndexingState(searchable = 0, passCompleted = true, lastPass = LastDocumentPass(notOnDevice = 2, unreadable = 5, awaitingText = 3)),
            ),
        )

        assertEquals(0, count("Not indexed yet"))
        assertEquals(1, count("No documents can be searched"))
        assertEquals(1, count("2 documents aren't stored on this device"))
        assertEquals(1, count("5 documents can't be read on this device"))
        assertEquals(1, count("3 documents will be searchable once their text can be fetched"))
        render("documents-nothing-readable")
    }

    @Test
    fun afterACompletedPass_theRowSaysHowManyCanBeSearched() {
        setScreen(documentsOnly(DocumentIndexingState(searchable = 41, passCompleted = true, lastPass = LastDocumentPass(0, 0))))

        composeTestRule.onNodeWithText("41 documents can be searched. $DOCUMENTS_RUN_WHEN").assertIsDisplayed()
        render("documents-indexed")
    }

    /**
     * ⚠⚠ ONE pause, on a row of its own that says it covers both: the document pass reads the same
     * device preference, and a Pause under the photo line would read as photos only.
     */
    @Test
    fun withADocumentRow_thereIsOnePause_andPausedHidesBothStarts() {
        setScreen(documentsOnly(DocumentIndexingState(), paused = true))

        assertEquals(1, composeTestRule.onAllNodesWithText("Resume").fetchSemanticsNodes().size)
        composeTestRule.onNodeWithText(PAUSE_COVERS_BOTH).assertIsDisplayed()
        assertEquals(0, composeTestRule.onAllNodesWithText("Index now").fetchSemanticsNodes().size)
        render("documents-paused")
    }

    /** Both passes on, a model installed: both rows, each with its own line. */
    @Test
    fun withPhotosAndDocumentsOn_bothRowsShow() {
        setScreen(
            ModelsUiState(
                loading = false,
                models = listOf(ManagedModel("siglip", "Image search", 383_000_000L, installed = true)),
                consents = consents(InferenceCapability.SEMANTIC_IMAGE_SEARCH, InferenceCapability.TEXT_IN_DOCUMENTS),
                indexProgress = IndexProgressState(indexing = true, done = 120, total = 900),
            ).copy(documentIndexing = DocumentIndexingState(searchable = 7, passCompleted = true)),
        )

        composeTestRule.onNodeWithText("120 of 900 photos").assertIsDisplayed()
        composeTestRule.onNodeWithText("7 documents can be searched. $DOCUMENTS_RUN_WHEN").assertIsDisplayed()
        // The photo press is not offered while its pass runs; the document one is.
        composeTestRule.onAllNodesWithText("Index now")[0].assertIsNotEnabled()
        composeTestRule.onAllNodesWithText("Index now")[1].assertIsEnabled()
        render("photos-and-documents")
    }

    /**
     * ⚠⚠ Where there is no document pass (iOS, which shares this screen) the section is what it
     * was: no document row, and the Pause under the photo line.
     */
    @Test
    fun withNoDocumentPass_theSectionIsUnchanged() {
        setScreen(ModelsUiState(loading = false, consents = consents(InferenceCapability.TEXT_IN_DOCUMENTS)))

        assertEquals(0, count("Indexing documents"))
        assertEquals(0, count(PAUSE_COVERS_BOTH))
        composeTestRule.onNodeWithText("Pause").assertIsDisplayed()
        render("no-document-pass")
    }

    /** ⚠ Documents offered but off here: no document row, the old section. */
    @Test
    fun withDocumentsOff_thereIsNoDocumentRow() {
        setScreen(
            ModelsUiState(loading = false, consents = consents(InferenceCapability.SEMANTIC_IMAGE_SEARCH))
                .copy(documentIndexing = DocumentIndexingState()),
        )

        assertEquals(0, count("Indexing documents"))
    }
}
