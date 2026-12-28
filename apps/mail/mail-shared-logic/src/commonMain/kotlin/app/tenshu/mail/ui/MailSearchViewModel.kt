package app.tenshu.mail.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.tenshu.mail.data.MailRepository
import app.tenshu.mail.model.MailSearch
import app.tenshu.mail.model.MailSearchEntry
import app.tenshu.mail.model.MailSearchFilter
import app.tenshu.mail.model.MailSearchResult
import app.tenshu.mail.model.MailThreads
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update

enum class MailSearchPhase {
    /** No query: the screen shows the folder, not results. */
    IDLE,

    /** The query has no answer yet. Results, if any, are still those of an earlier query. */
    SEARCHING,

    /** [MailSearchUiState.results] answer [MailSearchUiState.query]. */
    ANSWERED,
}

data class MailSearchUiState(
    /** What is in the field, as typed. */
    val query: String = "",
    /** Newest first. ⚠ The answer to [answeredQuery], which is not always [query]: see [phase]. */
    val results: List<MailSearchResult> = emptyList(),
    /** The query, trimmed, that [results] answer; `null` before the first answer. */
    val answeredQuery: String? = null,
    /** The chips chosen under the field. They narrow a query and never search on their own. */
    val filters: Set<MailSearchFilter> = emptySet(),
    /** The chips [results] answer. */
    val answeredFilters: Set<MailSearchFilter> = emptySet(),
    /**
     * Whether the search screen is open: on a phone it covers the list, from the moment the
     * field is tapped, before anything is typed. It stays open while a result is read.
     */
    val expanded: Boolean = false,
    /** This device's recent searches, newest first, offered while the field is empty. */
    val recent: List<String> = emptyList(),
) {
    /** Whether the screen shows results (or their absence) in place of the folder. */
    val active: Boolean get() = query.isNotBlank()

    val phase: MailSearchPhase
        get() = when {
            !active -> MailSearchPhase.IDLE
            answeredQuery == query.trim() && answeredFilters == filters -> MailSearchPhase.ANSWERED
            else -> MailSearchPhase.SEARCHING
        }
}

/**
 * The search field and its results (`docs/proposals/mail-private-email-service.md` §3.9, *Search*).
 *
 * The field is debounced: a burst of keystrokes is one answer. While the field is not empty the
 * view model holds **one** subscription to [MailRepository.searchable], so refining a query reads
 * no body again, and a message that arrives, moves or is deleted changes the results. With the
 * field empty nothing is read: the bodies are read only while a search stands.
 *
 * A result's people leave out the user's own addresses ([MailRepository.ownAddresses],
 * [MailThreads.withoutUser]), as the list's rows do.
 *
 * The chips ([MailSearchFilter]) narrow the query, and changing them is a new question like a
 * changed query. [recent] keeps what was searched, on this device only ([MailRecentSearches]): a
 * search is remembered when it is submitted ([onSearch]) or one of its results is opened
 * ([onResultOpened]), never per keystroke.
 *
 * ⚠ Device-local: [MailRepository.searchable] reads the user's own rows through Control, and the
 * matching ([MailSearch]) runs here, on [compute]. Nothing is sent anywhere.
 */
class MailSearchViewModel(
    private val repository: MailRepository,
    /** Where the matching runs: it folds every message, so not on the UI thread. */
    private val compute: CoroutineContext = Dispatchers.Default,
    private val recent: MailRecentSearches = InMemoryMailRecentSearches(),
) : ViewModel() {

    private val _uiState = MutableStateFlow(MailSearchUiState(recent = recent.recent.value))
    val uiState: StateFlow<MailSearchUiState> = _uiState.asStateFlow()

    /**
     * The query and which clearing of the field it belongs to.
     *
     * ⚠⚠ The generation is what makes "the same query again" a new search after [clear]. Clearing
     * empties the results at once, but the pipeline sees only debounced values: a field cleared
     * and retyped to the same text inside the debounce window would otherwise be de-duplicated
     * and stay empty (`drive-content-search.md` §11.3 found this in Drive).
     */
    private val key = MutableStateFlow(Key(0, "", emptySet()))

    init {
        @OptIn(FlowPreview::class)
        val debounced = key.debounce(DEBOUNCE_MS)
            .map { it.copy(text = it.text.trim()) }
            .stateIn(viewModelScope, SharingStarted.Eagerly, Key(0, "", emptySet()))

        @OptIn(ExperimentalCoroutinesApi::class)
        val mailbox = debounced.map { it.text.isNotEmpty() }
            .distinctUntilChanged()
            .flatMapLatest { searching -> if (searching) repository.searchable() else flowOf(null) }

        // The user's own addresses, empty until read: a result names the people, never the user.
        val own = repository.ownAddresses().stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

        combine(debounced, mailbox, own) { key, entries, own -> if (entries == null || key.text.isEmpty()) null else Question(key, entries, own) }
            .filterNotNull()
            .map { (key, entries, own) ->
                val results = MailSearch.results(entries, key.text, key.filters)
                    .map { it.copy(conversation = MailThreads.withoutUser(it.conversation, own)) }
                Answer(key, results)
            }
            .flowOn(compute)
            .onEach { answer ->
                // ⚠ An answer for a field that has since been cleared is dropped: the debounce means
                // the pipeline learns of the clearing up to DEBOUNCE_MS late, and the mailbox may
                // re-emit in that window.
                val now = key.value
                if (now.generation == answer.key.generation && now.text.isNotBlank()) {
                    _uiState.update {
                        it.copy(results = answer.results, answeredQuery = answer.key.text, answeredFilters = answer.key.filters)
                    }
                }
            }
            .launchIn(viewModelScope)

        recent.recent.onEach { list -> _uiState.update { it.copy(recent = list) } }.launchIn(viewModelScope)
    }

    /**
     * A changed query keeps the last results on screen until its own arrive, so the list does not
     * flash empty on every keystroke; [MailSearchUiState.phase] says they are not its answer yet.
     */
    fun onQueryChanged(query: String) {
        if (query.isBlank()) {
            clear(query)
            return
        }
        key.update { it.copy(text = query) }
        // Typing is searching: the search screen is open from the first character.
        _uiState.update { it.copy(query = query, expanded = true) }
    }

    /** Turns [filter] on, or off if it is on. */
    fun toggleFilter(filter: MailSearchFilter) {
        val filters = _uiState.value.filters.let { if (filter in it) it - filter else it + filter }
        key.update { it.copy(filters = filters) }
        _uiState.update { it.copy(filters = filters) }
    }

    /** Opens the search screen, or closes it, which also empties the field. */
    fun setExpanded(expanded: Boolean) {
        if (expanded) _uiState.update { it.copy(expanded = true) } else clear()
    }

    /**
     * Closes the docked search's panel and leaves a typed search standing, its results in the
     * list. With the field empty it is [clear].
     */
    fun collapse() {
        if (_uiState.value.query.isEmpty()) clear() else _uiState.update { it.copy(expanded = false) }
    }

    /** The user submitted the field (the keyboard's search key): it is remembered. */
    fun onSearch() = recent.add(_uiState.value.query)

    /** A result was opened: the search that found it is remembered. */
    fun onResultOpened() = recent.add(_uiState.value.query)

    /** Runs a recent search again. */
    fun searchAgain(query: String) {
        onQueryChanged(query)
        recent.add(query)
    }

    /** Takes [query] off the recent searches. */
    fun forgetRecent(query: String) = recent.remove(query)

    /** Empties the recent searches. */
    fun clearRecent() = recent.clear()

    /** Empties the field, the chips and the results at once, and closes the search screen. */
    fun clear() = reset(query = "", keepScreen = false)

    /** The field was typed empty: the results go, the screen and its chips stay. */
    private fun clear(query: String) = reset(query, keepScreen = true)

    private fun reset(query: String, keepScreen: Boolean) {
        val previous = _uiState.value
        val filters = if (keepScreen) previous.filters else emptySet()
        key.update { Key(it.generation + 1, "", filters) }
        _uiState.value = MailSearchUiState(
            query = query,
            filters = filters,
            expanded = keepScreen && previous.expanded,
            recent = previous.recent,
        )
    }

    private data class Key(val generation: Int, val text: String, val filters: Set<MailSearchFilter>)

    private data class Question(val key: Key, val entries: List<MailSearchEntry>, val own: Set<String>)

    private class Answer(val key: Key, val results: List<MailSearchResult>)

    companion object {
        const val DEBOUNCE_MS = 250L
    }
}
