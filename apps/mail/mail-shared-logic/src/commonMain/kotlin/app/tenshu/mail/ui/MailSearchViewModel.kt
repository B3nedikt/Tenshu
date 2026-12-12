package app.tenshu.mail.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.tenshu.mail.data.MailRepository
import app.tenshu.mail.model.MailSearch
import app.tenshu.mail.model.MailSearchEntry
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
) {
    /** Whether the screen shows results (or their absence) in place of the folder. */
    val active: Boolean get() = query.isNotBlank()

    val phase: MailSearchPhase
        get() = when {
            !active -> MailSearchPhase.IDLE
            answeredQuery == query.trim() -> MailSearchPhase.ANSWERED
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
 * ⚠ Device-local: [MailRepository.searchable] reads the user's own rows through Control, and the
 * matching ([MailSearch]) runs here, on [compute]. Nothing is sent anywhere.
 */
class MailSearchViewModel(
    private val repository: MailRepository,
    /** Where the matching runs: it folds every message, so not on the UI thread. */
    private val compute: CoroutineContext = Dispatchers.Default,
) : ViewModel() {

    private val _uiState = MutableStateFlow(MailSearchUiState())
    val uiState: StateFlow<MailSearchUiState> = _uiState.asStateFlow()

    /**
     * The query and which clearing of the field it belongs to.
     *
     * ⚠⚠ The generation is what makes "the same query again" a new search after [clear]. Clearing
     * empties the results at once, but the pipeline sees only debounced values: a field cleared
     * and retyped to the same text inside the debounce window would otherwise be de-duplicated
     * and stay empty (`drive-content-search.md` §11.3 found this in Drive).
     */
    private val key = MutableStateFlow(Key(0, ""))

    init {
        @OptIn(FlowPreview::class)
        val debounced = key.debounce(DEBOUNCE_MS)
            .map { it.copy(text = it.text.trim()) }
            .stateIn(viewModelScope, SharingStarted.Eagerly, Key(0, ""))

        @OptIn(ExperimentalCoroutinesApi::class)
        val mailbox = debounced.map { it.text.isNotEmpty() }
            .distinctUntilChanged()
            .flatMapLatest { searching -> if (searching) repository.searchable() else flowOf(null) }

        // The user's own addresses, empty until read: a result names the people, never the user.
        val own = repository.ownAddresses().stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

        combine(debounced, mailbox, own) { key, entries, own -> if (entries == null || key.text.isEmpty()) null else Question(key, entries, own) }
            .filterNotNull()
            .map { (key, entries, own) ->
                val results = MailSearch.results(entries, key.text)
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
                    _uiState.update { it.copy(results = answer.results, answeredQuery = answer.key.text) }
                }
            }
            .launchIn(viewModelScope)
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
        _uiState.update { it.copy(query = query) }
    }

    /** Empties the field and the results at once. */
    fun clear() = clear("")

    private fun clear(query: String) {
        key.update { Key(it.generation + 1, "") }
        _uiState.value = MailSearchUiState(query = query)
    }

    private data class Key(val generation: Int, val text: String)

    private data class Question(val key: Key, val entries: List<MailSearchEntry>, val own: Set<String>)

    private class Answer(val key: Key, val results: List<MailSearchResult>)

    companion object {
        const val DEBOUNCE_MS = 250L
    }
}
