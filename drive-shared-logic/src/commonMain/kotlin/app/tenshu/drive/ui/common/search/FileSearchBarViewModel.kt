package app.tenshu.drive.ui.common.search

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.tenshu.drive.data.FileModel
import app.tenshu.drive.data.DocumentTextResult
import app.tenshu.drive.data.DocumentTextSource
import app.tenshu.drive.data.FilesRepository
import app.tenshu.drive.data.searchableInsideDocuments
import app.tenshu.drive.data.PictureSearchResult
import app.tenshu.drive.data.PictureSearchSource
import app.tenshu.drive.ui.model.FileUiModel
import app.tenshu.liststate.ListLoadPhase
import app.tenshu.liststate.ListLoadState
import app.tenshu.drive.ui.model.toUiModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update

/**
 * Search-bar surface. Owns the query/active UI state and, unlike the earlier
 * stub, sources results from [FilesRepository.searchFiles] (case-insensitive
 * name substring across the whole drive). Per-row offline-glyph inputs
 * (`syncRules` / `localDataLoader`) stay hoisted from the host screen — those
 * are device/screen state, not file data (see [FilesSearchBar]).
 *
 * Results are search-as-you-type: [onQueryChanged] feeds a debounced pipeline
 * so a burst of keystrokes triggers a single drive-wide scan, not one per key.
 *
 * The same debounced query also asks [pictureSearch] for pictures that *look like* it
 * (`drive-content-search.md` CS-0). The two answers arrive independently: names never wait for a
 * model.
 *
 * ⚠⚠ [pictureSearch] has no default on purpose. A shell that cannot reach the inference service
 * passes [PictureSearchSource.NotBuiltHere] in so many words; a default would let a forgotten DI
 * argument ship picture search silently switched off.
 */
class FilesSearchBarViewModel(
    private val filesRepository: FilesRepository,
    private val pictureSearch: PictureSearchSource,
    /** Documents by their text (`drive-content-search.md` §15). No default, for [pictureSearch]'s reason. */
    private val documentSearch: DocumentTextSource,
) : ViewModel() {

    val uiState: StateFlow<FileSearchBarUiState> get() = _uiState
    private val _uiState: MutableStateFlow<FileSearchBarUiState> = MutableStateFlow(
        FileSearchBarUiState()
    )

    /**
     * Debounce source — the raw text plus which opening of the bar it belongs to; the pipelines
     * trim + de-dup downstream.
     *
     * ⚠⚠ The generation is what makes "the same query again" a new search after a collapse.
     * Collapsing clears the results at once, but the pipelines only ever see debounced values: a
     * bar reopened and retyped to the previous query within the debounce window would otherwise
     * be de-duplicated away and stay empty.
     */
    private val searchKey: MutableStateFlow<SearchKey> = MutableStateFlow(SearchKey(0, ""))

    @OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
    private val searchPipeline = searchKey
        .debounce(SEARCH_DEBOUNCE_MS)
        .map { it.copy(text = it.text.trim()) }
        .distinctUntilChanged()
        .flatMapLatest { key -> filesRepository.searchFiles(key.text) }
        .onEach { load ->
            _uiState.update { state ->
                when (load) {
                    ListLoadState.Loading -> state.copy(filesLoad = ListLoadPhase.LOADING)
                    ListLoadState.Failed -> state.copy(filesLoad = ListLoadPhase.FAILED)
                    is ListLoadState.Loaded -> state.copy(
                        files = load.items.map(FileModel::toUiModel),
                        filesLoad = ListLoadPhase.LOADED,
                    )
                }
            }
        }
        .launchIn(viewModelScope)

    /**
     * ⚠ Its own pipeline, so a slow model never holds the name results back. `transformLatest`
     * cancels an answer nobody is waiting for any more; each new query first clears the last
     * query's pictures, so they are never shown beside another query's names.
     */
    @OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
    private val picturePipeline = searchKey
        .debounce(SEARCH_DEBOUNCE_MS)
        .map { it.copy(text = it.text.trim()) }
        .distinctUntilChanged()
        .transformLatest { key ->
            if (key.text.isEmpty()) {
                emit(PictureAnswer(key.generation, PictureSearchPhase.Idle))
                return@transformLatest
            }
            emit(PictureAnswer(key.generation, PictureSearchPhase.Searching))
            emit(pictureSearch.search(key.text, PICTURE_LIMIT).toAnswer(key.generation))
        }
        .onEach { answer ->
            _uiState.update { state ->
                // ⚠ An answer the bar is no longer waiting for is dropped: the debounce means this
                // pipeline learns of a collapse or a cleared field up to 250 ms late.
                //
                // ⚠⚠ Judged by generation and emptiness, never by comparing query TEXT. Text
                // comparison drops the answer for "cat" while the field briefly reads "cats", and
                // if the user then deletes the "s" the debounced value is "cat" again, which is
                // de-duplicated — nothing re-asks, and the phase sticks on `Searching` for good.
                val now = searchKey.value
                val stale = answer.generation != now.generation ||
                    (now.text.isBlank() && answer.phase != PictureSearchPhase.Idle)
                if (stale) state
                else state.copy(pictures = answer.pictures, pictureSearch = answer.phase)
            }
        }
        .launchIn(viewModelScope)

    /**
     * Documents that contain the query — the picture pipeline's twin, with one difference: a query
     * with no word long enough for the index is not asked at all, and says nothing.
     */
    @OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
    private val documentPipeline = searchKey
        .debounce(SEARCH_DEBOUNCE_MS)
        .map { it.copy(text = it.text.trim()) }
        .distinctUntilChanged()
        .transformLatest { key ->
            if (!searchableInsideDocuments(key.text)) {
                emit(DocumentAnswer(key.generation, PictureSearchPhase.Idle))
                return@transformLatest
            }
            emit(DocumentAnswer(key.generation, PictureSearchPhase.Searching))
            emit(documentSearch.search(key.text, DOCUMENT_LIMIT).toAnswer(key.generation))
        }
        .onEach { answer ->
            _uiState.update { state ->
                val now = searchKey.value
                val stale = answer.generation != now.generation ||
                    (now.text.isBlank() && answer.phase != PictureSearchPhase.Idle)
                if (stale) state else state.copy(documents = answer.documents, documentSearch = answer.phase)
            }
        }
        .launchIn(viewModelScope)

    fun onQueryChanged(s: String) {
        _uiState.update { it.copy(query = s) }
        searchKey.update { it.copy(text = s) }
    }

    fun onActiveChanged(active: Boolean) {
        _uiState.update { it.copy(isActive = active) }
        // Collapsing the bar clears the query + results so the next open is clean.
        if (!active) {
            searchKey.update { SearchKey(it.generation + 1, "") }
            _uiState.update {
                it.copy(
                    query = "",
                    files = emptyList(),
                    pictures = emptyList(),
                    pictureSearch = PictureSearchPhase.Idle,
                    documents = emptyList(),
                    documentSearch = PictureSearchPhase.Idle,
                )
            }
        }
    }

    fun onSearchClicked(s: String) {
        // IME "search" action. The as-you-type pipeline has usually already run,
        // but keep the query authoritative in case the action fires first.
        _uiState.update { it.copy(query = s) }
        searchKey.update { it.copy(text = s) }
    }

    // Result taps and per-result overflow actions are navigation/host concerns:
    // the host screen hoists them (`FilesSearchBar.onResultClicked` /
    // `onResultMoreClicked`) and reuses the same handlers as its main listing,
    // so this Compose-free VM stays navigator-free.

    private companion object {
        /** Collapse a keystroke burst into one drive-wide scan (each is an IPC traverse). */
        const val SEARCH_DEBOUNCE_MS = 250L

        /** How many picture hits to ask for. A section under the name results, not a gallery. */
        const val PICTURE_LIMIT = 20

        /** How many documents to ask for. */
        const val DOCUMENT_LIMIT = 20
    }
}

/** The raw query and the opening of the bar it was typed into. */
private data class SearchKey(val generation: Int, val text: String)

/** One answer of the picture pipeline, tagged with the opening of the bar it answers. */
private class PictureAnswer(
    val generation: Int,
    val phase: PictureSearchPhase,
    val pictures: List<FileUiModel> = emptyList(),
)

private fun PictureSearchResult.toAnswer(query: Int): PictureAnswer = when (this) {
    is PictureSearchResult.Found ->
        PictureAnswer(query, PictureSearchPhase.Found, files.map(FileModel::toUiModel))
    is PictureSearchResult.Unavailable -> PictureAnswer(query, PictureSearchPhase.Unavailable(reason))
    PictureSearchResult.Failed -> PictureAnswer(query, PictureSearchPhase.Failed)
    PictureSearchResult.NotBuiltHere -> PictureAnswer(query, PictureSearchPhase.NotBuiltHere)
}

/** One answer of the document pipeline, tagged with the opening of the bar it answers. */
private class DocumentAnswer(
    val generation: Int,
    val phase: PictureSearchPhase,
    val documents: List<FileUiModel> = emptyList(),
)

private fun DocumentTextResult.toAnswer(generation: Int): DocumentAnswer = when (this) {
    // ⚠ The passage replaces the row's size-and-date line: it is why the row is here.
    is DocumentTextResult.Found -> DocumentAnswer(
        generation,
        PictureSearchPhase.Found,
        hits.map { hit -> hit.file.toUiModel().copy(subLine = hit.snippet) },
    )
    is DocumentTextResult.Unavailable -> DocumentAnswer(generation, PictureSearchPhase.Unavailable(reason))
    DocumentTextResult.Failed -> DocumentAnswer(generation, PictureSearchPhase.Failed)
    DocumentTextResult.NotBuiltHere -> DocumentAnswer(generation, PictureSearchPhase.NotBuiltHere)
}
