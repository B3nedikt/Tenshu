package app.tenshu.drive.ui.common.search

import app.tenshu.drive.data.FileIcon
import app.tenshu.drive.data.FileModel
import app.tenshu.drive.data.PictureSearchResult
import app.tenshu.drive.data.PictureSearchSource
import app.tenshu.drive.data.DocumentTextSource
import app.tenshu.drive.data.DocumentTextResult
import app.tenshu.drive.data.DocumentTextHit
import app.tenshu.drive.ui.FakeFilesRepository
import org.tenshu.viewmodel.test.vmTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The search bar's result wiring: [FilesSearchBarViewModel] feeds the typed
 * query (debounced) into [app.tenshu.drive.data.FilesRepository.searchFiles] and
 * publishes the mapped rows into `uiState.files`. Replaces the pre-wiring stub
 * where the callbacks were empty and `files` was always empty.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FileSearchBarViewModelTest {

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private val report = FileModel.File("/docs/report.pdf", "report.pdf", "1 MB", FileIcon.GenericFile)

    @Test
    fun typingAQuery_populatesResults() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val repo = FakeFilesRepository().apply {
            searchResultsByQuery = mapOf("rep" to listOf(report))
        }
        val vm = vms.own(FilesSearchBarViewModel(repo, PictureSearchSource.NotBuiltHere, DocumentTextSource.NotBuiltHere))

        vm.onQueryChanged("rep")
        advanceUntilIdle() // let the debounce elapse and the search flow emit

        assertEquals("rep", vm.uiState.value.query, "query is reflected in state")
        assertEquals(
            listOf("report.pdf"),
            vm.uiState.value.files.map { it.name },
            "matching row is published to uiState.files",
        )
    }

    @Test
    fun clearingTheQuery_emptiesResults() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val repo = FakeFilesRepository().apply {
            searchResultsByQuery = mapOf("rep" to listOf(report))
        }
        val vm = vms.own(FilesSearchBarViewModel(repo, PictureSearchSource.NotBuiltHere, DocumentTextSource.NotBuiltHere))

        vm.onQueryChanged("rep")
        advanceUntilIdle()
        assertTrue(vm.uiState.value.files.isNotEmpty(), "precondition: has results")

        vm.onQueryChanged("")
        advanceUntilIdle()

        assertTrue(vm.uiState.value.files.isEmpty(), "blank query clears the results")
    }

    @Test
    fun collapsingTheBar_resetsQueryAndResults() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val repo = FakeFilesRepository().apply {
            searchResultsByQuery = mapOf("rep" to listOf(report))
        }
        val vm = vms.own(FilesSearchBarViewModel(repo, PictureSearchSource.NotBuiltHere, DocumentTextSource.NotBuiltHere))

        vm.onActiveChanged(true)
        vm.onQueryChanged("rep")
        advanceUntilIdle()
        assertTrue(vm.uiState.value.files.isNotEmpty(), "precondition: has results")

        vm.onActiveChanged(false)
        advanceUntilIdle()

        assertEquals("", vm.uiState.value.query, "query is cleared on collapse")
        assertTrue(vm.uiState.value.files.isEmpty(), "results are cleared on collapse")
    }

    // ── picture hits (`drive-content-search.md` CS-0) ────────────────────────────────────────

    private val cat = FileModel.File("/pics/IMG_0042.jpg", "IMG_0042.jpg", "2 MB", FileIcon.GenericFile)
    private val catNamed = FileModel.File("/pics/cat.jpg", "cat.jpg", "2 MB", FileIcon.GenericFile)

    private fun found(vararg files: FileModel) =
        PictureSearchSource { _, _ -> PictureSearchResult.Found(files.toList()) }

    @Test
    fun picturesThatLookLikeTheQuery_arePublishedBesideTheNameHits() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val repo = FakeFilesRepository().apply { searchResultsByQuery = mapOf("cat" to listOf(catNamed)) }
        var asked: Pair<String, Int>? = null
        val pictures = PictureSearchSource { query, limit ->
            asked = query to limit
            PictureSearchResult.Found(listOf(cat))
        }
        val vm = vms.own(FilesSearchBarViewModel(repo, pictures, DocumentTextSource.NotBuiltHere))

        vm.onQueryChanged("  cat ")
        advanceUntilIdle()

        assertEquals("cat", asked?.first, "the picture source is asked the trimmed query")
        assertTrue((asked?.second ?: 0) > 0, "and for a bounded number of hits")
        assertEquals(PictureSearchPhase.Found, vm.uiState.value.pictureSearch)
        assertEquals(listOf("cat.jpg"), vm.uiState.value.files.map { it.name })
        assertEquals(listOf("IMG_0042.jpg"), vm.uiState.value.pictureHits.map { it.name })
    }

    @Test
    fun aPictureTheNameSearchAlreadyShows_isOneRowNotTwo() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val repo = FakeFilesRepository().apply { searchResultsByQuery = mapOf("cat" to listOf(catNamed)) }
        val vm = vms.own(FilesSearchBarViewModel(repo, found(catNamed, cat), DocumentTextSource.NotBuiltHere))

        vm.onQueryChanged("cat")
        advanceUntilIdle()

        assertEquals(
            listOf("/pics/IMG_0042.jpg"),
            vm.uiState.value.pictureHits.map { it.path },
            "cat.jpg matched by name and by look; it stays in the name section only",
        )
    }

    @Test
    fun aPictureSearchThatCannotRun_isNotAnEmptyResult() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val refusing = PictureSearchSource { _, _ -> PictureSearchResult.Unavailable("noConsent") }
        val vm = vms.own(FilesSearchBarViewModel(FakeFilesRepository(), refusing, DocumentTextSource.NotBuiltHere))

        vm.onQueryChanged("cat")
        advanceUntilIdle()

        val phase = assertIs<PictureSearchPhase.Unavailable>(vm.uiState.value.pictureSearch)
        assertEquals("noConsent", phase.reason, "the proxy's reason reaches the screen unchanged")
        assertTrue(vm.uiState.value.pictureHits.isEmpty())
    }

    @Test
    fun aFailedPictureSearch_isReportedAsFailed() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val failing = PictureSearchSource { _, _ -> PictureSearchResult.Failed }
        val vm = vms.own(FilesSearchBarViewModel(FakeFilesRepository(), failing, DocumentTextSource.NotBuiltHere))

        vm.onQueryChanged("cat")
        advanceUntilIdle()

        assertEquals(PictureSearchPhase.Failed, vm.uiState.value.pictureSearch)
    }

    @Test
    fun aShellWithoutPictureSearch_saysSo_andTheNameSearchStillWorks() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val repo = FakeFilesRepository().apply { searchResultsByQuery = mapOf("rep" to listOf(report)) }
        val vm = vms.own(FilesSearchBarViewModel(repo, PictureSearchSource.NotBuiltHere, DocumentTextSource.NotBuiltHere))

        vm.onQueryChanged("rep")
        advanceUntilIdle()

        assertEquals(PictureSearchPhase.NotBuiltHere, vm.uiState.value.pictureSearch)
        assertEquals(listOf("report.pdf"), vm.uiState.value.files.map { it.name })
    }

    @Test
    fun aSlowPictureSearch_neverHoldsTheNameResultsBack() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val repo = FakeFilesRepository().apply { searchResultsByQuery = mapOf("cat" to listOf(catNamed)) }
        val answer = CompletableDeferred<PictureSearchResult>()
        val vm = vms.own(FilesSearchBarViewModel(repo, PictureSearchSource { _, _ -> answer.await() }, DocumentTextSource.NotBuiltHere))

        vm.onQueryChanged("cat")
        advanceUntilIdle()

        assertEquals(listOf("cat.jpg"), vm.uiState.value.files.map { it.name }, "names are in")
        assertEquals(PictureSearchPhase.Searching, vm.uiState.value.pictureSearch, "the model is still thinking")

        answer.complete(PictureSearchResult.Found(listOf(cat)))
        advanceUntilIdle()

        assertEquals(listOf("IMG_0042.jpg"), vm.uiState.value.pictureHits.map { it.name })
    }

    @Test
    fun aNewQuery_clearsTheLastQuerysPictures_beforeItsOwnArrive() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val second = CompletableDeferred<PictureSearchResult>()
        val pictures = PictureSearchSource { query, _ ->
            if (query == "cat") PictureSearchResult.Found(listOf(cat)) else second.await()
        }
        val vm = vms.own(FilesSearchBarViewModel(FakeFilesRepository(), pictures, DocumentTextSource.NotBuiltHere))

        vm.onQueryChanged("cat")
        advanceUntilIdle()
        assertEquals(1, vm.uiState.value.pictureHits.size, "precondition: the first query has a hit")

        vm.onQueryChanged("dog")
        advanceUntilIdle()

        assertTrue(vm.uiState.value.pictureHits.isEmpty(), "a cat is not shown under the query \"dog\"")
        assertEquals(PictureSearchPhase.Searching, vm.uiState.value.pictureSearch)
        second.complete(PictureSearchResult.Found(emptyList()))
    }

    @Test
    fun anAnswerForAQueryTheBarHasLeft_isDropped() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val answer = CompletableDeferred<PictureSearchResult>()
        val vm = vms.own(FilesSearchBarViewModel(FakeFilesRepository(), PictureSearchSource { _, _ -> answer.await() }, DocumentTextSource.NotBuiltHere))

        vm.onActiveChanged(true)
        vm.onQueryChanged("cat")
        advanceUntilIdle()
        assertEquals(PictureSearchPhase.Searching, vm.uiState.value.pictureSearch, "precondition: in flight")

        // Collapse, and let the answer land inside the debounce window — before the pipeline has
        // learned the query changed and cancelled the search.
        vm.onActiveChanged(false)
        answer.complete(PictureSearchResult.Found(listOf(cat)))
        runCurrent()

        assertTrue(vm.uiState.value.pictures.isEmpty(), "a collapsed bar must not fill with the old query's pictures")
        assertEquals(PictureSearchPhase.Idle, vm.uiState.value.pictureSearch)
    }

    @Test
    fun anAnswerThatLandsWhileTheUserIsMidEdit_isKept_soTheSearchCannotStickOnSearching() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val answer = CompletableDeferred<PictureSearchResult>()
        val vm = vms.own(FilesSearchBarViewModel(FakeFilesRepository(), PictureSearchSource { _, _ -> answer.await() }, DocumentTextSource.NotBuiltHere))

        vm.onQueryChanged("cat")
        advanceUntilIdle()
        assertEquals(PictureSearchPhase.Searching, vm.uiState.value.pictureSearch, "precondition: in flight")

        // An extra letter, the answer for "cat" lands, and the letter is deleted again — all inside
        // one debounce window. The debounced query is "cat" both before and after, so nothing
        // re-asks: whatever the state is now is what the user is left looking at.
        vm.onQueryChanged("cats")
        answer.complete(PictureSearchResult.Found(listOf(cat)))
        runCurrent()
        vm.onQueryChanged("cat")
        advanceUntilIdle()

        assertEquals(PictureSearchPhase.Found, vm.uiState.value.pictureSearch)
        assertEquals(listOf("IMG_0042.jpg"), vm.uiState.value.pictureHits.map { it.name })
    }

    @Test
    fun reopeningTheBarAndTypingTheSameQueryStraightAway_searchesAgain() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val repo = FakeFilesRepository().apply { searchResultsByQuery = mapOf("cat" to listOf(catNamed)) }
        val vm = vms.own(FilesSearchBarViewModel(repo, found(cat), DocumentTextSource.NotBuiltHere))

        vm.onActiveChanged(true)
        vm.onQueryChanged("cat")
        advanceUntilIdle()
        assertEquals(1, vm.uiState.value.pictureHits.size, "precondition: results are showing")

        // Collapse and retype with no pause: the empty query never gets through the debounce.
        vm.onActiveChanged(false)
        vm.onActiveChanged(true)
        vm.onQueryChanged("cat")
        advanceUntilIdle()

        assertEquals(listOf("cat.jpg"), vm.uiState.value.files.map { it.name }, "the name results came back")
        assertEquals(listOf("IMG_0042.jpg"), vm.uiState.value.pictureHits.map { it.name }, "and so did the pictures")
        assertEquals(PictureSearchPhase.Found, vm.uiState.value.pictureSearch)
    }

    @Test
    fun anAnswerThatLandsAfterTheFieldWasCleared_isDropped() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val answer = CompletableDeferred<PictureSearchResult>()
        val vm = vms.own(FilesSearchBarViewModel(FakeFilesRepository(), PictureSearchSource { _, _ -> answer.await() }, DocumentTextSource.NotBuiltHere))

        vm.onQueryChanged("cat")
        advanceUntilIdle()
        vm.onQueryChanged("")
        answer.complete(PictureSearchResult.Unavailable("noConsent"))
        runCurrent()

        assertEquals(PictureSearchPhase.Searching, vm.uiState.value.pictureSearch, "the refusal for the old query was not applied")
        advanceUntilIdle()
        assertEquals(PictureSearchPhase.Idle, vm.uiState.value.pictureSearch, "and an empty field ends idle, with no note")
    }

    @Test
    fun collapsingTheBar_clearsThePictures() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val vm = vms.own(FilesSearchBarViewModel(FakeFilesRepository(), found(cat), DocumentTextSource.NotBuiltHere))

        vm.onActiveChanged(true)
        vm.onQueryChanged("cat")
        advanceUntilIdle()
        assertEquals(1, vm.uiState.value.pictures.size, "precondition: has a picture hit")

        vm.onActiveChanged(false)
        advanceUntilIdle()

        assertTrue(vm.uiState.value.pictures.isEmpty())
        assertEquals(PictureSearchPhase.Idle, vm.uiState.value.pictureSearch)
    }

    // ── documents by their text (`drive-content-search.md` §15) ──────────────────────────────

    private val invoice = FileModel.File("/docs/scan-17.txt", "scan-17.txt", "4 KB", FileIcon.GenericFile)

    private fun documents(vararg hits: Pair<FileModel, String>) = DocumentTextSource { _, _ ->
        DocumentTextResult.Found(hits.map { (file, snippet) -> DocumentTextHit(file, snippet) })
    }

    @Test
    fun documentsThatContainTheQuery_arePublishedWithTheirPassageAsTheSubline() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val vm = vms.own(
            FilesSearchBarViewModel(
                FakeFilesRepository(),
                PictureSearchSource.NotBuiltHere,
                documents(invoice to "…reference invoice 2024-113 for the order…"),
            ),
        )

        vm.onQueryChanged("2024-113")
        advanceUntilIdle()

        assertEquals(PictureSearchPhase.Found, vm.uiState.value.documentSearch)
        assertEquals(listOf("scan-17.txt"), vm.uiState.value.documentHits.map { it.name })
        assertEquals("…reference invoice 2024-113 for the order…", vm.uiState.value.documentHits.single().subLine)
    }

    /** ⚠ One or two letters are not sent: the index cannot match them, and the proxy would only refuse. */
    @Test
    fun aQueryWithNoWordLongEnough_isNotSentForDocuments() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        var asked = 0
        val counting = DocumentTextSource { _, _ -> asked++; DocumentTextResult.Found(emptyList()) }
        val vm = vms.own(FilesSearchBarViewModel(FakeFilesRepository(), PictureSearchSource.NotBuiltHere, counting))

        vm.onQueryChanged("ab")
        advanceUntilIdle()
        assertEquals(0, asked)
        assertEquals(PictureSearchPhase.Idle, vm.uiState.value.documentSearch)

        vm.onQueryChanged("ab cde")
        advanceUntilIdle()
        assertEquals(1, asked, "a longer word beside a short one is a search")
    }

    @Test
    fun aDocumentSearchThatCannotRun_isNotAnEmptyResult() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val refusing = DocumentTextSource { _, _ -> DocumentTextResult.Unavailable("noConsent") }
        val vm = vms.own(FilesSearchBarViewModel(FakeFilesRepository(), PictureSearchSource.NotBuiltHere, refusing))

        vm.onQueryChanged("invoice")
        advanceUntilIdle()

        assertEquals(PictureSearchPhase.Unavailable("noConsent"), vm.uiState.value.documentSearch)
        assertTrue(vm.uiState.value.documentHits.isEmpty())
    }

    @Test
    fun aDocumentAlreadyShownByName_isNotRepeated() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val named = FileModel.File("/docs/invoice.txt", "invoice.txt", "1 KB", FileIcon.GenericFile)
        val repo = FakeFilesRepository().apply { searchResultsByQuery = mapOf("invoice" to listOf(named)) }
        val vm = vms.own(
            FilesSearchBarViewModel(repo, PictureSearchSource.NotBuiltHere, documents(named to "…invoice…", invoice to "…invoice…")),
        )

        vm.onQueryChanged("invoice")
        advanceUntilIdle()

        assertEquals(listOf("/docs/scan-17.txt"), vm.uiState.value.documentHits.map { it.path })
    }

    @Test
    fun collapsingTheBar_clearsTheDocuments() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val vm = vms.own(FilesSearchBarViewModel(FakeFilesRepository(), PictureSearchSource.NotBuiltHere, documents(invoice to "…")))

        vm.onActiveChanged(true)
        vm.onQueryChanged("invoice")
        advanceUntilIdle()
        assertEquals(1, vm.uiState.value.documents.size, "precondition")

        vm.onActiveChanged(false)
        advanceUntilIdle()

        assertTrue(vm.uiState.value.documents.isEmpty())
        assertEquals(PictureSearchPhase.Idle, vm.uiState.value.documentSearch)
    }

    @Test
    fun aDocumentAlreadyShownAsAPicture_isNotRepeated() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val vm = vms.own(FilesSearchBarViewModel(FakeFilesRepository(), found(cat), documents(cat to "…", invoice to "…")))

        vm.onQueryChanged("catalogue")
        advanceUntilIdle()

        assertEquals(listOf("/docs/scan-17.txt"), vm.uiState.value.documentHits.map { it.path })
    }
}
