package app.tenshu.drive.ui.common.search

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import app.tenshu.drive.data.FileIcon
import app.tenshu.drive.data.PictureSearchSource
import app.tenshu.drive.data.DocumentTextSource
import app.tenshu.drive.ui.FakeFilesRepository
import app.tenshu.drive.ui.model.FileUiModel
import app.tenshu.ui.theme.TenshuTheme
import app.tenshu.drive.composeVmTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import app.tenshu.drive.shared.resources.Res
import app.tenshu.drive.shared.resources.search_both_off
import app.tenshu.drive.shared.resources.search_documents_failed
import app.tenshu.drive.shared.resources.search_documents_not_indexed
import app.tenshu.drive.shared.resources.search_documents_off
import app.tenshu.drive.shared.resources.search_documents_unavailable
import app.tenshu.drive.shared.resources.search_pictures_failed
import app.tenshu.drive.shared.resources.search_pictures_no_model
import app.tenshu.drive.shared.resources.search_pictures_no_text_search
import app.tenshu.drive.shared.resources.search_pictures_not_indexed
import app.tenshu.drive.shared.resources.search_pictures_off
import app.tenshu.drive.shared.resources.search_pictures_unavailable
import org.tenshu.inference.ContentSearchUnavailable
import org.tenshu.inference.SemanticSearchUnavailable
import org.tenshu.ui.test.NoMotion

class FileSearchBarTest {

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun searchBarRenders() = composeVmTest { vms ->
        setContent {
            TenshuTheme {
                FilesSearchBar(viewModel = vms.own(FilesSearchBarViewModel(FakeFilesRepository(), PictureSearchSource.NotBuiltHere, DocumentTextSource.NotBuiltHere)))
            }
        }

        onNodeWithText("Search").assertExists()
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun tappingAResultRow_invokesOnResultClickedWithThatFile() = runComposeUiTest(effectContext = NoMotion) {
        val folder = FileUiModel("/Reports", "Reports", "3 files", FileIcon.Folder, isFolder = true)
        val file = FileUiModel("/Reports/q3.pdf", "q3.pdf", "1 MB", FileIcon.GenericFile)
        var clicked: FileUiModel? = null

        setContent {
            TenshuTheme {
                FilesSearchBarContent(
                    uiState = FileSearchBarUiState(
                        files = listOf(folder, file),
                        query = "q3",
                        isActive = true, // expand the overlay so the results render
                    ),
                    onQueryChanged = {},
                    onActiveChanged = {},
                    onSearchClicked = {},
                    onResultClicked = { clicked = it },
                )
            }
        }

        onNodeWithText("q3.pdf").performClick()

        assertEquals("/Reports/q3.pdf", clicked?.path, "the tapped row's file is handed to the host")
    }

    // ── picture hits (`drive-content-search.md` CS-0) ────────────────────────────────────────

    private val named = FileUiModel("/pics/cat.jpg", "cat.jpg", "2 MB", FileIcon.GenericFile)
    private val looksLike = FileUiModel("/pics/IMG_0042.jpg", "IMG_0042.jpg", "2 MB", FileIcon.GenericFile)

    @OptIn(ExperimentalTestApi::class)
    private fun render(state: FileSearchBarUiState, onResultClicked: (FileUiModel) -> Unit = {}, check: androidx.compose.ui.test.ComposeUiTest.() -> Unit) =
        runComposeUiTest(effectContext = NoMotion) {
            setContent {
                TenshuTheme {
                    FilesSearchBarContent(
                        uiState = state,
                        onQueryChanged = {},
                        onActiveChanged = {},
                        onSearchClicked = {},
                        onResultClicked = onResultClicked,
                    )
                }
            }
            check()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun pictureHits_renderUnderTheirOwnHeading_andOpenLikeAnyResult() {
        var clicked: FileUiModel? = null
        render(
            FileSearchBarUiState(
                files = listOf(named),
                pictures = listOf(named, looksLike),
                pictureSearch = PictureSearchPhase.Found,
                query = "cat",
                isActive = true,
            ),
            onResultClicked = { clicked = it },
        ) {
            onNodeWithText("Pictures that look like this").assertExists()
            // ⚠ `cat.jpg` matched both ways: exactly one row, or `onNodeWithText` would throw on two.
            onNodeWithText("cat.jpg").assertExists()
            onNodeWithText("IMG_0042.jpg").performClick()
        }
        assertEquals("/pics/IMG_0042.jpg", clicked?.path, "a picture hit opens through the same handler")
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aFailedNameSearch_doesNotThrowAwayThePictures_orTheReasonThereAreNone() {
        render(
            FileSearchBarUiState(
                filesLoad = app.tenshu.liststate.ListLoadPhase.FAILED,
                pictures = listOf(looksLike),
                pictureSearch = PictureSearchPhase.Found,
                query = "cat",
                isActive = true,
            ),
        ) {
            onNodeWithText("Couldn't search right now").assertExists()
            onNodeWithText("Pictures that look like this").assertExists()
            onNodeWithText("IMG_0042.jpg").assertExists()
        }
        render(
            FileSearchBarUiState(
                filesLoad = app.tenshu.liststate.ListLoadPhase.FAILED,
                pictureSearch = PictureSearchPhase.Unavailable(SemanticSearchUnavailable.Reasons.NOT_INDEXED),
                query = "cat",
                isActive = true,
            ),
        ) {
            onNodeWithText("Couldn't search right now").assertExists()
            onNodeWithText("haven't been looked through", substring = true).assertExists()
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun noPictureHits_meansNoHeading() = render(
        FileSearchBarUiState(files = listOf(named), pictureSearch = PictureSearchPhase.Found, query = "cat", isActive = true),
    ) {
        onNodeWithText("Pictures that look like this").assertDoesNotExist()
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aSwitchedOffPictureSearch_saysWhereTheSwitchIs() = render(
        FileSearchBarUiState(
            files = listOf(named),
            pictureSearch = PictureSearchPhase.Unavailable(SemanticSearchUnavailable.Reasons.NO_CONSENT),
            query = "cat",
            isActive = true,
        ),
    ) {
        onNodeWithText("Search photos by description", substring = true).assertExists()
        onNodeWithText("Settings → Models", substring = true).assertExists()
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aShellWithoutPictureSearch_showsNoNote() = render(
        FileSearchBarUiState(files = listOf(named), pictureSearch = PictureSearchPhase.NotBuiltHere, query = "cat", isActive = true),
    ) {
        onNodeWithText("pictures", substring = true, ignoreCase = true).assertDoesNotExist()
    }

    @Test
    fun everyReasonHasItsOwnLine_andAnUnknownOneIsNeverSilent() {
        fun note(reason: String) = pictureSearchNote(PictureSearchPhase.Unavailable(reason))
        assertEquals(Res.string.search_pictures_off, note(SemanticSearchUnavailable.Reasons.NO_CONSENT))
        assertEquals(Res.string.search_pictures_no_model, note(SemanticSearchUnavailable.Reasons.NO_BACKEND))
        assertEquals(Res.string.search_pictures_not_indexed, note(SemanticSearchUnavailable.Reasons.NOT_INDEXED))
        assertEquals(Res.string.search_pictures_no_text_search, note(SemanticSearchUnavailable.Reasons.NO_TEXT_EMBEDDING))
        assertEquals(Res.string.search_pictures_unavailable, note("aReasonFromANewerControl"))
        assertEquals(Res.string.search_pictures_failed, pictureSearchNote(PictureSearchPhase.Failed))
        assertNotNull(note(""), "an empty reason is still a refusal")
        listOf(PictureSearchPhase.Idle, PictureSearchPhase.Searching, PictureSearchPhase.Found, PictureSearchPhase.NotBuiltHere)
            .forEach { assertNull(pictureSearchNote(it), "$it has nothing to say") }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun documentHits_renderUnderTheirOwnHeading_withTheirPassage() = render(
        FileSearchBarUiState(
            documents = listOf(FileUiModel("/docs/scan-17.txt", "scan-17.txt", "…invoice 2024-113 for the order…", FileIcon.GenericFile)),
            documentSearch = PictureSearchPhase.Found,
            query = "2024-113",
            isActive = true,
        ),
    ) {
        onNodeWithText("Documents that mention this").assertExists()
        onNodeWithText("…invoice 2024-113 for the order…").assertExists()
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aSwitchedOffDocumentSearch_saysWhereTheSwitchIs() = render(
        FileSearchBarUiState(
            documentSearch = PictureSearchPhase.Unavailable(ContentSearchUnavailable.Reasons.NO_CONSENT),
            query = "invoice",
            isActive = true,
        ),
    ) {
        onNodeWithText("Search inside documents", substring = true).assertExists()
    }

    @Test
    fun everyDocumentReasonHasALine_andTheTwoThatCannotBeActedOnSayNothing() {
        fun note(reason: String) = documentSearchNote(PictureSearchPhase.Unavailable(reason))
        assertEquals(Res.string.search_documents_off, note(ContentSearchUnavailable.Reasons.NO_CONSENT))
        assertEquals(Res.string.search_documents_not_indexed, note(ContentSearchUnavailable.Reasons.NOT_INDEXED))
        assertEquals(Res.string.search_documents_unavailable, note(ContentSearchUnavailable.Reasons.INDEX_OUT_OF_STEP))
        assertEquals(Res.string.search_documents_unavailable, note("aReasonFromANewerControl"))
        assertNull(note(ContentSearchUnavailable.Reasons.NO_INDEX))
        assertNull(note(ContentSearchUnavailable.Reasons.QUERY_TOO_SHORT))
        assertEquals(Res.string.search_documents_failed, documentSearchNote(PictureSearchPhase.Failed))
    }

    /** Both features start off: a device that has turned on neither is told so once, not twice per search. */
    @Test
    fun whenBothSearchesAreSwitchedOff_thereIsOneLine_notTwo() {
        val off = searchNotes(
            PictureSearchPhase.Unavailable(SemanticSearchUnavailable.Reasons.NO_CONSENT),
            PictureSearchPhase.Unavailable(ContentSearchUnavailable.Reasons.NO_CONSENT),
        )
        assertEquals(listOf(Res.string.search_both_off), off.map { it.second })

        val mixed = searchNotes(
            PictureSearchPhase.Unavailable(SemanticSearchUnavailable.Reasons.NO_BACKEND),
            PictureSearchPhase.Unavailable(ContentSearchUnavailable.Reasons.NO_CONSENT),
        )
        assertEquals(listOf(Res.string.search_pictures_no_model, Res.string.search_documents_off), mixed.map { it.second })
    }
}
