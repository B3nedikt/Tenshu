package app.tenshu.photos.ui.screens.search

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.tenshu.photos.data.PhotosRepository
import app.tenshu.photos.model.Photo
import app.tenshu.photos.model.PhotoHit
import app.tenshu.photos.model.PhotoHitSource
import app.tenshu.photos.model.PhotoPlace
import app.tenshu.photos.model.CountrySearchStatus
import app.tenshu.photos.model.CountryTable
import app.tenshu.photos.model.OnlinePlace
import app.tenshu.photos.model.OnlinePlaceLookup
import app.tenshu.photos.model.OnlinePlaceStatus
import app.tenshu.photos.model.onlinePlaceAreas
import app.tenshu.photos.model.onlinePlaceWords
import app.tenshu.photos.model.rankOnlinePlaces
import app.tenshu.photos.settings.PlaceSearchOnlineSettings
import app.tenshu.photos.model.PlaceQuery
import app.tenshu.photos.model.PlaceSearchStatus
import app.tenshu.photos.model.placeQuery
import app.tenshu.photos.model.placesMatching
import app.tenshu.photos.model.SemanticSearchStatus
import app.tenshu.photos.model.TextSearchStatus
import app.tenshu.photos.ui.screens.common.boundedCall
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.tenshu.country.CountryCode
import org.tenshu.country.CountryLookup

/**
 * Search over the Home tab (`photos-app.md` S2): one bar, four sources, one list. The fourth, the
 * words a photo carries, is `photos-embedded-captions.md` §10.
 *
 * ⚠⚠ **Source 1 carries the screen.** Name/path search needs nothing but the chain DSL and works on
 * every device. Labels and semantic search both need a model, and the production backend registry
 * is empty (`inference-service.md` §17) — so on every real device today sources 2 and 3 contribute
 * nothing, and the screen must read as *complete* rather than broken. That is the load-bearing
 * requirement here, not the merge.
 *
 * ⚠⚠ Three answers this state keeps apart, because each looks like the others if you let it
 * (`photos-ios.md` §8.19):
 * - **nothing matched** — every source asked answered, and none had a hit;
 * - **off** — a source cannot run here ([semanticStatus]: a refusal the proxy named, or
 *   [SemanticSearchStatus.NotBuiltHere] on a platform with no index). `photosLike` throws when the
 *   capability is off or no model is installed precisely so a caller cannot collapse "this cannot
 *   run here" into "there is nothing" — the mistake `mia-query-layer.md` §14.1 names;
 * - **could not look** — a source was asked and did not answer ([couldNotLook]): its read failed,
 *   threw, or outlasted its bound. Neither empty nor off, and the only one with a retry.
 */
data class PhotoSearchUiState(
    val query: String = "",
    /** ⚠ The hits of the last query that was ANSWERED — kept on screen under a newer one still running. */
    val hits: List<PhotoHit> = emptyList(),
    val searching: Boolean = false,
    /** Whether a search has ever completed for the current query — so "no results" can wait. */
    val settled: Boolean = false,
    /**
     * What source 3 had to say. ⚠ [SemanticSearchStatus.Unavailable] is **not** an error state for
     * the screen: name search may well have found plenty. It is a note explaining a source that
     * did not contribute.
     */
    val semanticStatus: SemanticSearchStatus = SemanticSearchStatus.Available,
    /** True when the result list was cut at the repository's cap rather than exhausted. */
    val capped: Boolean = false,
    /**
     * The sources that were asked and did not answer. ⚠⚠ Never folded into an empty list: a walk
     * that failed found nothing because it looked at nothing.
     */
    val couldNotLook: Set<PhotoHitSource> = emptySet(),
    /** Whose Settings hold the switch a `noConsent` refusal points at: the view model's, fixed. */
    val modelsSwitch: ModelsSwitchHome = ModelsSwitchHome.CONTROL,
    /** Where *Search inside documents* is switched, for source 4's `noConsent` line: the view model's, fixed. */
    val textSwitch: TextSwitchHome = TextSwitchHome.CONTROL,
    /**
     * What source 3 last ANSWERED on this device — a query's answer or the opening question's —
     * or `null` while nothing has. The idle line's input alone ([PhotoSearchCopy.idle]).
     *
     * ⚠⚠ Not [semanticStatus]. Under [DescriptionSearch.AskThisDevice] that one's seed is
     * [SemanticSearchStatus.Available] before anything was asked — an assumption, not a fact — and
     * it is reset when the bar is emptied, so a query typed next shows only ITS OWN refusal note:
     * a refusal remembered from before (consent since turned on) would be a stale "switched off".
     */
    val semanticKnown: SemanticSearchStatus? = null,
    /**
     * What source 4, the words a photo carries, had to say. ⚠ Like [semanticStatus], a note and not an
     * error: name search may have found plenty. `null` = never asked on this platform.
     */
    val textStatus: TextSearchStatus? = null,
    /**
     * What the place source had to say (`photos-places-map.md` PS-1). ⚠⚠ `null` = not asked, or asked
     * and failed ([couldNotLook] holds [PhotoHitSource.PLACE] then). ⚠⚠ [PlaceSearchStatus.NoSuchPlace]
     * and [PlaceSearchStatus.NoPlaces] are never "nothing matched" (PM-D3): [PhotoSearchLayout] says them.
     */
    val placeStatus: PlaceSearchStatus? = null,
    /**
     * What the country source had to say (`photos-places-map.md` PS-2). ⚠ `null` = not asked, or asked
     * and failed ([couldNotLook] holds [PhotoHitSource.COUNTRY] then). A country the query names
     * silences the place source's "no such place" (PM-D3): it is not a question we could not answer.
     */
    val countryStatus: CountrySearchStatus? = null,
    /**
     * What the online lookup had to say (`photos-feature-onboarding.md` §19). ⚠ `null` = not asked
     * (not submitted, the switch off, nothing to ask), or asked and failed ([couldNotLook] holds
     * [PhotoHitSource.ONLINE_PLACE] then).
     */
    val onlineStatus: OnlinePlaceStatus? = null,
    /**
     * Whether this answer leaves a place question the online lookup could answer: the place words
     * named none of the user's places and no country, and this build can look a name up. ⚠ The offer
     * (*Look it up online*) is drawn from it; whether the switch is on is not part of it.
     */
    val canLookUpOnline: Boolean = false,
) {
    /** ⚠ Empty only once a search has actually settled — never while one is in flight. */
    val isEmpty: Boolean get() = hits.isEmpty() && settled && query.isNotBlank()

    val isIdle: Boolean get() = query.isBlank()

    /**
     * What a tapped result opens the viewer over: the hits **in the order the list shows them**, so
     * swiping walks the results the user is looking at rather than the library behind them.
     */
    val photos: List<Photo> get() = hits.map { it.photo }

    /** Everything both shells draw — see [PhotoSearchLayout]. */
    val layout: PhotoSearchLayout get() = PhotoSearchLayout.of(this)
}

/**
 * Whether search by description can run on this platform at all — the SHELL's answer, given once
 * (`photos-ios.md` §8.19).
 */
sealed interface DescriptionSearch {
    /** The proxy on this device answers `photosLike` — with hits, or with its reason. Android, desktop. */
    data object AskThisDevice : DescriptionSearch

    /**
     * No index exists on this platform and nothing here can build one — iOS.
     *
     * ⚠⚠ The source is then **never asked**. The proxy there would answer `noBackend` today, but its
     * `noConsent` names a switch in Control's Settings → Models, which Control-on-iOS does not have:
     * a screen that relied on the order of the proxy's checks to stay honest would start offering a
     * switch nobody can flip the day that order changed. [device] is the shell's noun for itself.
     */
    data class NotBuilt(val device: String) : DescriptionSearch
}

/**
 * Where *Settings → Models* is for the proxy that answers this app's search: the screen a
 * `noConsent` refusal sends the user to. ⚠ A sentence that names a screen which is not there is
 * worse than none.
 */
enum class ModelsSwitchHome {
    /** Control owns the models and their switches (Android, desktop). */
    CONTROL,

    /** This app runs its own proxy and has its own Models screen (Photos on iOS). */
    THIS_APP,
}

/**
 * Where *Search inside documents* is switched on this device: what source 4's `noConsent` line names
 * (`photos-ios-text-search.md` §6). ⚠ Not [ModelsSwitchHome]: on iOS Photos' Models screen holds the
 * model switches, and the text switch is Drive's.
 */
enum class TextSwitchHome {
    /** Control's Settings → Models (Android, desktop). */
    CONTROL,

    /** Drive's Settings → *Search inside documents* (iOS, where Control has no such switch). */
    DRIVE,
}

class PhotoSearchViewModel(
    private val repository: PhotosRepository,
    private val semanticLimit: Int = SEMANTIC_LIMIT,
    private val descriptionSearch: DescriptionSearch = DescriptionSearch.AskThisDevice,
    private val timeoutMs: Long = SEARCH_TIMEOUT_MS,
    /**
     * What a `noBackend` refusal means on this device, or `null` for the proxy's own line
     * (`ios-on-device-inference.md` §3.2, *What search shows*). iOS answers
     * [SemanticSearchStatus.NotBuiltHere] once this phone was found unsuitable: "there isn't a model
     * yet" would promise one that will never run here.
     *
     * ⚠ Asked when that refusal arrives, never at construction: the answer changes while the screen
     * is up. ⚠ No other refusal passes through it.
     */
    private val onNoBackend: () -> SemanticSearchStatus? = { null },
    private val modelsSwitch: ModelsSwitchHome = ModelsSwitchHome.CONTROL,
    /**
     * Ask source 3 when the screen opens, and again each time it is shown over an empty bar
     * ([screenShown]), so the idle line can say whether search by description runs here before
     * anything is typed (`ios-on-device-inference.md` §1.8). ⚠ The
     * proxy's own answer — its refusals are checked before it embeds anything, so on a device that
     * cannot search it costs one call; on one that can, one query's work, which also warms the text
     * tower for the first real query. ⚠ Off by default: Android and desktop learn from their first
     * query instead. Ignored under [DescriptionSearch.NotBuilt], where nothing is ever asked.
     */
    private val askOnOpen: Boolean = false,
    /**
     * Ask source 4, the words a photo carries (`photos-embedded-captions.md` CAP-D4). On every
     * platform with an index in the answering proxy; iOS Photos has its own (`photos-ios-text-search.md`).
     */
    private val searchText: Boolean = true,
    /** Where source 4's switch is, for its `noConsent` line. */
    private val textSwitch: TextSwitchHome = TextSwitchHome.CONTROL,
    /**
     * The offline country table (`photos-places-map.md` PS-2). ⚠⚠ Loaded when this view model is
     * made, that is when search opens, off the main thread: never by the first keystroke.
     */
    private val countryTable: CountryTable = CountryTable.Bundled,
    /**
     * *Find places by name online* (`photos-feature-onboarding.md` §19): the lookup and this device's
     * switch. ⚠ Both `null` where Photos cannot reach the geocoder (iOS): then nothing is ever sent
     * and nothing is offered.
     */
    private val onlinePlaces: OnlinePlaceLookup? = null,
    private val searchOnline: PlaceSearchOnlineSettings? = null,
    /** The device's language code, for the names the lookup answers in. Read per search. */
    private val language: () -> String = { "en" },
    /** The device's country (ISO alpha-2) or `null`: §19.4's tie-break between candidates. */
    private val deviceCountry: () -> String? = { null },
) : ViewModel() {

    // ⚠⚠ Every field is declared before anything can run (`photos-ios.md` §8.16 note 2): on K/N
    // `viewModelScope` is `Main.immediate`, so a launch started from a constructor or from the first
    // call runs at once, and a field below it is read before it exists — a SIGSEGV with the JVM green.

    /** The bar with nothing in it. ⚠ It already says what this platform cannot do. */
    private val idle = PhotoSearchUiState(
        semanticStatus = when (descriptionSearch) {
            DescriptionSearch.AskThisDevice -> SemanticSearchStatus.Available
            is DescriptionSearch.NotBuilt -> SemanticSearchStatus.NotBuiltHere(descriptionSearch.device)
        },
        modelsSwitch = modelsSwitch,
        textSwitch = textSwitch,
    )

    private val _state = MutableStateFlow(idle)
    val state: StateFlow<PhotoSearchUiState> = _state.asStateFlow()

    /** The search in flight (its debounce included), or `null`. */
    private var job: Job? = null

    /** The trimmed query [job] is for. */
    private var running: String? = null

    /** The trimmed query the hits on screen answer. */
    private var answered: String? = null

    /**
     * Counts every search started. ⚠⚠ A search publishes only while it is still the newest one — the
     * second guard behind cancelling [job], because a repository call does not honour cancellation
     * and its answer can arrive after a newer query was typed.
     */
    private var generation = 0

    /**
     * Counts every answer a search published. ⚠ The opening question ([askOnOpen]) publishes only if
     * none has: a search's answer is newer than it, whichever arrived last.
     */
    private var published = 0

    /** The opening question in flight, or `null`. ⚠ At most one; a query cancels it ([start]). */
    private var opening: Job? = null

    /**
     * The trimmed query the user SUBMITTED (the keyboard's search key, Enter), or `null`. ⚠⚠ The
     * online lookup runs only for this one (§19.2: on submit, never per keystroke): the debounced
     * search behind typing stays offline, so a pause mid-word sends nothing.
     */
    private var submitted: String? = null

    /** The online candidate the user picked from the chips, for [submitted]; `null` for the best one. */
    private var picked: OnlinePlace? = null

    /** The offline part of the answer on screen: the online step re-runs over it, not the sources. */
    private var lastOffline: SearchAnswer? = null

    /**
     * The lookup's answers for this run, by (words, language). ⚠ A query looked up once is never sent
     * again (§19.2): typing it again, re-opening it, a retry of the photo read, a chip.
     */
    private val onlineCache = HashMap<Pair<String, String>, List<OnlinePlace>>()

    /**
     * The country table, loading from the moment search opens (PS-2). ⚠ Started here, with the
     * fields, and not on the first query: the load is tens of milliseconds and belongs to no keystroke.
     */
    private val countries: Deferred<CountryLookup?> = countryTable.warm(viewModelScope)

    init {
        // ⚠⚠ After every field above: on K/N this launch runs at once (`Main.immediate`).
        askOpening()
    }

    fun onQueryChanged(text: String) {
        val wanted = text.trim()
        // ⚠ A submit is for the query it was given: typing on, or back to it, is not a submit.
        if (wanted != submitted) {
            submitted = null
            picked = null
        }
        if (wanted.isEmpty()) {
            abandon()
            answered = null
            // ⚠ The typed text is kept (a bar holding only spaces still shows them); the rest is idle.
            // ⚠⚠ Except what source 3 last answered, which the idle line follows
            // ([PhotoSearchUiState.semanticKnown]); never the note's status, which a next query
            // must answer for itself.
            _state.update { idle.copy(query = text, semanticKnown = it.semanticKnown) }
            return
        }
        // ⚠⚠ The question already answered — a trailing space, or a letter typed and taken back. The
        // answer is on screen and stays there. Un-settling the screen here would run NOTHING (the
        // pipeline drops a query equal to the last one it ran) and leave the spinner up for good:
        // typing "dog" and then a space is enough.
        if (wanted == answered) {
            // ⚠ A quiet re-read of this same answer ([refresh]) is left to finish.
            if (running != wanted) abandon()
            _state.update { it.copy(query = text, searching = false, settled = true) }
            return
        }
        // The question already being asked: let it finish rather than start it again.
        if (wanted == running && job?.isActive == true) {
            _state.update { it.copy(query = text) }
            return
        }
        _state.update {
            it.copy(
                query = text,
                // ⚠ Clearing `settled` on every keystroke is what stops "No photos match" flashing
                // between two letters of a query that will match plenty.
                settled = false,
                searching = true,
            )
        }
        start(wanted, debounce = true)
    }

    fun clear() = onQueryChanged("")

    /**
     * Ask the same question again, now — what "could not look" offers. ⚠ Not debounced (it is a
     * button, not a keystroke), and not a second search beside one already running for this query.
     */
    fun retry() {
        val wanted = _state.value.query.trim()
        if (wanted.isEmpty()) return
        if (wanted == running && job?.isActive == true) return
        _state.update { it.copy(searching = true, settled = false) }
        start(wanted, debounce = false)
    }

    /**
     * Re-read the answer on screen, quietly — the shells call it when the screen comes back from the
     * viewer, where a photograph may have been trashed: a result must not go on citing a photograph
     * that is gone. ⚠ No spinner: the results stay up until the newer answer replaces them. ⚠ Nothing
     * while a search is typed or running — that one is already newer than this would be.
     */
    fun refresh() {
        val wanted = answered ?: return
        if (job?.isActive == true) return
        start(wanted, debounce = false)
    }

    /**
     * The keyboard's search key (Enter on desktop): the user asked this question on purpose. ⚠⚠ The
     * one way the online lookup runs on its own (§19.2), and only with this device's switch on, which
     * the job reads. Answered offline already: only the online step runs, over that answer.
     */
    fun submit() {
        val wanted = _state.value.query.trim()
        if (wanted.isEmpty() || onlinePlaces == null || searchOnline == null) return
        submitted = wanted
        val base = lastOffline
        if (wanted == answered && job?.isActive != true && base != null) {
            val now = _state.value
            // ⚠ Nothing to ask, or asked and answered already: the submit changes nothing.
            if (!base.canLookUpOnline || now.onlineStatus != null) {
                _state.update { it.copy(searching = false, settled = true) }
                return
            }
            _state.update { it.copy(searching = true, settled = false) }
            start(wanted, debounce = false, online = true, base = base)
            return
        }
        _state.update { it.copy(searching = true, settled = false) }
        start(wanted, debounce = false, online = true)
    }

    /**
     * *Look it up online*, under PM-D3's "No place called …" line: the user's yes to this device's
     * switch (the same write the setup sheet and Settings make), then this query, submitted. ⚠ The
     * switch stays on afterwards; Settings is where it is turned off.
     */
    fun lookUpOnline() {
        val switch = searchOnline ?: return
        if (onlinePlaces == null) return
        val wanted = _state.value.query.trim()
        if (wanted.isEmpty()) return
        _state.update { it.copy(searching = true, settled = false, canLookUpOnline = false) }
        viewModelScope.launch {
            val on = try {
                switch.readOrNull() == true || switch.set(true)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                println("PhotoSearchViewModel -> the place search switch could not be written: $t")
                false
            }
            if (!on) println("PhotoSearchViewModel -> the place search switch is not on; nothing is sent")
            // ⚠ Only if the bar still asks this: a query typed meanwhile was not the one the user meant.
            if (_state.value.query.trim() == wanted) submit()
        }
    }

    /**
     * A chip: another candidate the words may mean (Paris, Texas beside Paris, France), read in place
     * of the first one. ⚠ From the cache: nothing is sent again.
     */
    fun pickOnlinePlace(place: OnlinePlace) {
        val wanted = answered ?: return
        val base = lastOffline ?: return
        if (job?.isActive == true) return
        submitted = wanted
        picked = place
        _state.update { it.copy(searching = true, settled = false) }
        start(wanted, debounce = false, online = true, base = base)
    }

    private fun abandon() {
        generation++
        job?.cancel()
        job = null
        running = null
    }

    /**
     * @param online whether the online step may run for this search: the query was submitted.
     * @param base the offline answer to run only the online step over, or `null` to ask every source.
     */
    private fun start(
        wanted: String,
        debounce: Boolean,
        online: Boolean = submitted == wanted,
        base: SearchAnswer? = null,
    ) {
        abandon()
        // ⚠⚠ A real query takes over from the opening question: two `photosLike` calls must not
        // compete for the text tower's first load. Its answer would be the older one anyway.
        opening?.cancel()
        opening = null
        val mine = generation
        running = wanted
        // ⚠⚠ Locals only below (`photos-ios.md` §8.16 note 15): a repository call that never returns
        // keeps its own closure alive for good, and one that captured `this` would keep the view model.
        val repository = repository
        val limit = semanticLimit
        val askSemantic = descriptionSearch == DescriptionSearch.AskThisDevice
        val askText = searchText
        val bound = timeoutMs
        val onNoBackend = onNoBackend
        val countries = countries
        val lookup = onlinePlaces
        val switch = searchOnline
        val ask = if (online && lookup != null && switch != null) {
            OnlineAsk(lookup, switch, onlineCache, language(), deviceCountry(), picked)
        } else {
            null
        }
        val offerable = lookup != null && switch != null
        job = viewModelScope.launch {
            // ⚠⚠ Debounced because source 3 is a **scan**: `photosLike` computes one dot product per
            // indexed photo, per call, by its own KDoc's admission ("not fine to re-read per
            // keystroke"). Source 1 is a full-tree walk. Neither is a per-keystroke cost.
            if (debounce) delay(SEARCH_DEBOUNCE_MS)
            val asPlace = placeQuery(wanted)
            val offline = base ?: lookUp(repository, wanted, limit, askSemantic, askText, bound, onNoBackend, countries)
                .let { it.copy(canLookUpOnline = offerable && wantsOnline(it, asPlace)) }
            // §19: the online step, last, and only for a submitted query whose offline answer left it open.
            val answer = if (ask != null && asPlace != null && offline.canLookUpOnline) {
                withOnline(repository, offline, asPlace, ask, bound)
            } else {
                offline
            }
            // ⚠⚠ Only the newest search publishes: a slow scan for "do" must not overwrite the
            // results for "dog" that the user has since typed.
            if (mine != generation) return@launch
            answered = wanted
            lastOffline = offline
            running = null
            published++
            // ⚠ Its OWN fields, into the latest state (`photos-ios.md` §8.16 note 5) — never a copy of
            // the state as it was when the search began: the bar's text is not this read's to put back.
            _state.update {
                it.copy(
                    hits = answer.hits,
                    searching = false,
                    settled = true,
                    semanticStatus = answer.semanticStatus ?: it.semanticStatus,
                    semanticKnown = answer.semanticStatus ?: it.semanticKnown,
                    capped = answer.capped,
                    couldNotLook = answer.couldNotLook,
                    textStatus = answer.textStatus,
                    placeStatus = answer.placeStatus,
                    countryStatus = answer.countryStatus,
                    onlineStatus = answer.onlineStatus,
                    canLookUpOnline = answer.canLookUpOnline,
                )
            }
        }
    }

    /**
     * The Search screen is in front again — the shells call it on every appearance and when the app
     * comes back to the foreground. ⚠ Asks the opening question again, so a consent switched in
     * Settings → Models, or an index that finished meanwhile, reaches the idle line with nothing
     * typed. ⚠ Only over an empty bar with nothing running, and never a second one beside one in
     * flight; a no-op unless [askOnOpen].
     */
    fun screenShown() {
        if (_state.value.query.isNotBlank() || job?.isActive == true) return
        askOpening()
    }

    /**
     * The opening question: source 3 alone, bounded, its hits dropped — only its status is kept, and
     * only as [PhotoSearchUiState.semanticKnown]: it is no query's answer, so it adds no note.
     * ⚠ "Could not look" is not said for it: nothing was searched for, so nothing can be missing.
     */
    private fun askOpening() {
        if (!askOnOpen || descriptionSearch != DescriptionSearch.AskThisDevice) return
        if (opening?.isActive == true) return
        // ⚠⚠ Locals only, as in `start`.
        val repository = repository
        val bound = timeoutMs
        val onNoBackend = onNoBackend
        val before = published
        opening = viewModelScope.launch {
            val asked: SemanticSearchStatus? = try {
                boundedCall(bound) { repository.searchSemantic(OPENING_QUERY, 1).second }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                println("PhotoSearchViewModel -> the opening question could not be asked: $t")
                null
            }
            // ⚠ Unanswered stays unknown: the idle line keeps its plain sentence.
            val answer: SemanticSearchStatus = asked ?: return@launch
            val status: SemanticSearchStatus = if (answer == NO_BACKEND) onNoBackend() ?: answer else answer
            // ⚠ A search answered meanwhile: its status is the newer one.
            if (published != before) return@launch
            _state.update { it.copy(semanticKnown = status) }
        }
    }

    companion object {
        /**
         * What the opening question asks. ⚠ Any non-blank text: the hits are dropped, and the
         * proxy's refusals do not depend on it.
         */
        internal const val OPENING_QUERY = "photo"

        /** Matches Drive's search bar — long enough to swallow a burst, short enough to feel live. */
        const val SEARCH_DEBOUNCE_MS = 250L

        /** ⚠ Kept small: the op scores every indexed vector and the list is a first look. */
        const val SEMANTIC_LIMIT = 30

        /**
         * How many photos the place source adds, at most (PS-1). ⚠ A place can hold hundreds; past
         * this the list says it was cut, as the name source's does.
         */
        const val PLACE_LIMIT = 60

        /** How many photos the country source adds, at most (PS-2): [PLACE_LIMIT]'s rule. */
        const val COUNTRY_LIMIT = 60

        /** How many photos the online place source adds, at most (§19): [PLACE_LIMIT]'s rule. */
        const val ONLINE_PLACE_LIMIT = 60

        /**
         * The fewest letters worth looking up online. ⚠ Below it a geocoder answers almost anything, and
         * a guess shown as "looked up online" is worse than none.
         */
        const val MIN_ONLINE_LETTERS = 2

        /** How many photos source 4 adds, at most. */
        const val TEXT_LIMIT = 30

        /**
         * The repository's own cap on source 1. ⚠ Duplicated as a constant rather than exposed,
         * because the only thing the view model does with it is decide whether to *say* the list
         * was cut — and a screen that quietly shows 60 of 900 is the dishonest version.
         */
        const val NAME_CAP = 60

        /**
         * How long one source may take before it counts as "could not look". ⚠ Generous: source 1
         * walks the whole tree, and a slow answer is still an answer. It bounds a reply that was
         * LOST, which never comes at all.
         */
        const val SEARCH_TIMEOUT_MS = 60_000L
    }
}

/** The proxy's "nothing here can run this": `SemanticSearchUnavailable.Reasons.NO_BACKEND`, as the repository carries it. */
private val NO_BACKEND = SemanticSearchStatus.Unavailable("noBackend")

/** What one search came back with. ⚠ [semanticStatus] `null` = source 3 was never asked on this platform. */
private data class SearchAnswer(
    val hits: List<PhotoHit>,
    val semanticStatus: SemanticSearchStatus?,
    val capped: Boolean,
    val couldNotLook: Set<PhotoHitSource>,
    val textStatus: TextSearchStatus?,
    val placeStatus: PlaceSearchStatus?,
    val countryStatus: CountrySearchStatus?,
    val onlineStatus: OnlinePlaceStatus? = null,
    val canLookUpOnline: Boolean = false,
)

/** What the online step needs, gathered as locals (the closure note in `start`). */
private class OnlineAsk(
    val lookup: OnlinePlaceLookup,
    val switch: PlaceSearchOnlineSettings,
    val cache: MutableMap<Pair<String, String>, List<OnlinePlace>>,
    val language: String,
    val deviceCountry: String?,
    val picked: OnlinePlace?,
)

/**
 * Whether [answer] leaves a place question for the online lookup (§19.1 step 2): the place words
 * named none of the user's places (or they have none) AND no country, both sources having answered.
 * ⚠ "No such country" exactly, never a failed table: could not look is not "no such name".
 * ⚠ A bare word may be a file name or a tag ("dog"), so it is a place question only when nothing else
 * found anything; "in …" says it is one.
 */
private fun wantsOnline(answer: SearchAnswer, query: PlaceQuery?): Boolean {
    if (query == null) return false
    val words = onlinePlaceWords(query) ?: return false
    if (words.count { it.isLetter() } < PhotoSearchViewModel.MIN_ONLINE_LETTERS) return false
    val place = answer.placeStatus
    if (place !is PlaceSearchStatus.NoSuchPlace && place !is PlaceSearchStatus.NoPlaces) return false
    if (answer.countryStatus !is CountrySearchStatus.NoSuchCountry) return false
    return query.anchored || answer.hits.isEmpty()
}

/** One bounded call of the online step: `null` for failed, thrown or not answered in time. */
private suspend fun <T> onlineCall(timeoutMs: Long, what: String, call: suspend () -> T?): T? {
    val reply = try {
        boundedCall(timeoutMs) { Reply(call()) }
    } catch (e: CancellationException) {
        // `lookUp`'s rule: a superseded search stops; a cancellation from the call is a failed call.
        currentCoroutineContext().ensureActive()
        null
    } catch (t: Throwable) {
        println("PhotoSearchViewModel -> $what failed: $t")
        null
    }
    if (reply == null) println("PhotoSearchViewModel -> $what did not answer")
    return reply?.value
}

/** The sources that rank before the online place: a hit from one of them stays ahead of its hits. */
private val BEFORE_ONLINE = setOf(PhotoHitSource.NAME, PhotoHitSource.CAPTION, PhotoHitSource.PLACE, PhotoHitSource.COUNTRY)

/**
 * The online step (§19.1 steps 2 to 4) over [base]: reads the switch, looks the place words up (once
 * per run, [OnlineAsk.cache]), and reads the photos inside each candidate's area in §19.4's order.
 *
 * ⚠⚠ Only [query]'s place words are sent, never the whole query, never a coordinate. ⚠ The switch is
 * read here, per search: off or unknown sends nothing and leaves the offer up.
 */
private suspend fun withOnline(
    repository: PhotosRepository,
    base: SearchAnswer,
    query: PlaceQuery,
    ask: OnlineAsk,
    timeoutMs: Long,
): SearchAnswer {
    val on = onlineCall(timeoutMs, "the place search switch") { ask.switch.readOrNull() }
    if (on != true) return base
    val failed = base.copy(couldNotLook = base.couldNotLook + PhotoHitSource.ONLINE_PLACE, canLookUpOnline = false)
    // ⚠⚠ Never `query.name`: that is every word of an unanchored query ("dog in Lisbon with Anna").
    val words = onlinePlaceWords(query) ?: return base
    val key = words.lowercase() to ask.language
    val candidates = ask.cache[key]
        ?: onlineCall(timeoutMs, "${PhotoHitSource.ONLINE_PLACE}") { ask.lookup.lookUp(words, ask.language) }
            ?.also { ask.cache[key] = it }
        ?: return failed
    if (candidates.isEmpty()) return base.copy(onlineStatus = OnlinePlaceStatus.NotFound(words), canLookUpOnline = false)

    val ranked = rankOnlinePlaces(candidates, ask.deviceCountry)
    val first = ask.picked?.takeIf { it in ranked }
    val ordered = if (first != null) listOf(first) + (ranked - first) else ranked
    var chosen: OnlinePlace? = null
    var chosenRead: app.tenshu.photos.model.AreaPhotos? = null
    val withPhotos = mutableListOf<OnlinePlace>()
    for (place in ordered) {
        // ⚠ The chosen one is read in full; the rest only to know whether they hold a photo (a chip).
        val limit = if (chosen == null) PhotoSearchViewModel.ONLINE_PLACE_LIMIT else 1
        val read = onlineCall(timeoutMs, "the photos in ${place.label}") {
            repository.photosInBoxes(onlinePlaceAreas(place), limit)
        } ?: return failed
        if (read.hits.isEmpty()) continue
        if (chosen == null) {
            chosen = place
            chosenRead = read
        }
        withPhotos += place
    }
    if (chosen == null || chosenRead == null) {
        val best = ordered.first()
        return base.copy(onlineStatus = OnlinePlaceStatus.NoPhotosThere(best.name, best.country), canLookUpOnline = false)
    }

    // One row per photo, as `lookUp` merges: a photo the name source found too carries both.
    val label = chosen.label
    val found = chosenRead.hits
    val foundPaths = found.map { it.path }.toSet()
    val existing = base.hits.map { hit ->
        if (hit.photo.path in foundPaths) {
            hit.copy(sources = hit.sources + PhotoHitSource.ONLINE_PLACE, matchedOnlinePlace = hit.matchedOnlinePlace ?: label)
        } else {
            hit
        }
    }
    val known = base.hits.map { it.photo.path }.toSet()
    val fresh = found.filter { it.path !in known }
        .map { PhotoHit(it, setOf(PhotoHitSource.ONLINE_PLACE), matchedOnlinePlace = label) }
    // After the offline sources' hits, before a model's.
    val at = existing.indexOfFirst { hit -> hit.sources.none { it in BEFORE_ONLINE } }.let { if (it < 0) existing.size else it }
    return base.copy(
        hits = existing.take(at) + fresh + existing.drop(at),
        capped = base.capped || !chosenRead.complete,
        onlineStatus = OnlinePlaceStatus.Matched(chosen.name, chosen.country, withPhotos - chosen, cut = !chosenRead.complete),
        canLookUpOnline = false,
    )
}

/** The place source's reply: its hits and what it found out about the query (PS-1). */
private class PlaceAnswer(val hits: List<Pair<Photo, PhotoPlace>>, val status: PlaceSearchStatus)

/**
 * The place source: the user's places, those the query names, then the photos taken there.
 * `null` when either read failed: could not look, never "no such place".
 *
 * ⚠ The photos are read only when a place matched, and only around it ([PhotosRepository.photosAtPlaces]);
 * a query naming no place costs the places read alone, a few hundred small rows.
 */
private suspend fun searchPlaces(repository: PhotosRepository, query: PlaceQuery, limit: Int): PlaceAnswer? {
    val places = repository.placesRead() ?: return null
    // ⚠⚠ A Photos-only user: no Timeline, so no places. Said, never answered as "no match" (PM-D3).
    if (places.isEmpty()) return PlaceAnswer(emptyList(), PlaceSearchStatus.NoPlaces(query))
    val matched = placesMatching(places, query)
    if (matched.isEmpty()) return PlaceAnswer(emptyList(), PlaceSearchStatus.NoSuchPlace(query))
    val read = repository.photosAtPlaces(matched, places, limit) ?: return null
    return PlaceAnswer(
        read.hits,
        PlaceSearchStatus.Matched(matched.map { it.label }.distinct(), cut = !read.complete),
    )
}

/** The country source's reply: its hits (each with its ISO code) and what it found out (PS-2). */
private class CountryAnswer(val hits: List<Pair<Photo, String>>, val status: CountrySearchStatus)

/**
 * The country source: the countries the query names, then the photos taken in them. `null` when the
 * table could not be built or the photos could not be read: could not look.
 *
 * ⚠ The photos are read only when a country matched, and only inside its boxes
 * ([PhotosRepository.photosInCountries]). A query that names none costs one map lookup: `countriesNamed`
 * matches whole names, so typing "Portu" reads nothing.
 */
private suspend fun searchCountries(
    table: Deferred<CountryLookup?>,
    repository: PhotosRepository,
    query: PlaceQuery,
    limit: Int,
): CountryAnswer? {
    val lookup = table.await() ?: return null
    val codes = app.tenshu.photos.model.countriesNamed(lookup, query)
    if (codes.isEmpty()) return CountryAnswer(emptyList(), CountrySearchStatus.NoSuchCountry(query))
    val read = repository.photosInCountries(codes.toSet(), lookup, limit) ?: return null
    // ⚠ English, for the notes: they are the shared copy's sentences, which are English (the badge is not).
    val names = codes.map { lookup.nameIn(CountryCode(it), "en") ?: it }
    return CountryAnswer(read.hits, CountrySearchStatus.Matched(codes, names, cut = !read.complete))
}

/** A source's reply. ⚠ A wrapper, because `null` inside it means "the read failed" and no reply means "timed out". */
private class Reply<T>(val value: T?)

/**
 * Asks the sources, in order, each bounded: name, the user's captions, the user's places, countries, tag, the words a photo carries, then "looks like".
 *
 * ⚠ Sequential, not concurrent. Each source is a scan of the whole library, and running three at
 * once on a phone competes for the one proxy that has to serve the feed too. The ordering also
 * matches how they are merged: the cheapest and most certain first.
 *
 * ⚠⚠ A top-level function over its parameters, never a method: see the closure note in `start`.
 */
private suspend fun lookUp(
    repository: PhotosRepository,
    query: String,
    semanticLimit: Int,
    askSemantic: Boolean,
    askText: Boolean,
    timeoutMs: Long,
    onNoBackend: () -> SemanticSearchStatus?,
    countries: Deferred<CountryLookup?>,
): SearchAnswer {
    val couldNotLook = LinkedHashSet<PhotoHitSource>()
    // ⚠ After the first source that did not ANSWER in time, the rest are not asked: a lost reply
    // means the proxy is not serving, and each further source would hold the screen one more bound
    // and leave one more scan that may still run (the Trash's rule, `photos-ios.md` §8.17 note 13).
    var unanswered = false

    suspend fun <T> ask(source: PhotoHitSource, call: suspend () -> T?): T? {
        if (unanswered) {
            couldNotLook += source
            return null
        }
        val reply = try {
            boundedCall(timeoutMs) { Reply(call()) }
        } catch (e: CancellationException) {
            // ⚠⚠ A superseded search stops here (`runCatchingCancellable`'s rule) — but a
            // cancellation thrown by the CALL, with this search still wanted, is a failed read: let
            // through, it would end the search without publishing and leave the spinner up for good.
            currentCoroutineContext().ensureActive()
            Reply<T>(null)
        } catch (t: Throwable) {
            // ⚠ A dropped connection reaches a client as a THROW (`photos-ios.md` §8.18 note 4).
            println("PhotoSearchViewModel -> $source could not look: $t")
            Reply<T>(null)
        }
        if (reply == null) {
            println("PhotoSearchViewModel -> $source did not answer in ${timeoutMs}ms")
            unanswered = true
        }
        val value = reply?.value
        if (value == null) couldNotLook += source
        return value
    }

    val byName = ask(PhotoHitSource.NAME) { repository.searchByNameRead(query) }
    // CAP-6: the captions the user wrote. No index and no consent, so asked on every platform.
    val byCaption = ask(PhotoHitSource.CAPTION) { repository.searchUserCaptions(query, PhotoSearchViewModel.TEXT_LIMIT) }
    // PS-1: the user's own places. No index, no model and never the online geocoder (PM-D2).
    val byPlace = placeQuery(query)?.let { asked ->
        ask(PhotoHitSource.PLACE) { searchPlaces(repository, asked, PhotoSearchViewModel.PLACE_LIMIT) }
    }
    // PS-2: the countries the query names, offline. ⚠ Asked for every query the place source reads,
    // anchored or bare: "Portugal" and "in Portugal" are the same question.
    val asPlace = placeQuery(query)
    val byCountry = asPlace?.let { asked ->
        ask(PhotoHitSource.COUNTRY) { searchCountries(countries, repository, asked, PhotoSearchViewModel.COUNTRY_LIMIT) }
    }
    val byLabel = ask(PhotoHitSource.LABEL) { repository.searchByLabelRead(query) }
    // ⚠ Before source 3: one index query, cheaper than a scan of every vector.
    val byText = if (askText) ask(PhotoHitSource.TEXT) { repository.searchText(query, PhotoSearchViewModel.TEXT_LIMIT) } else null
    val textStatus = when {
        !askText -> null
        // ⚠ Asked and not answered is `Failed`, never `Unavailable`: that arm names a cause.
        byText == null -> TextSearchStatus.Failed
        else -> byText.second.also { if (it == TextSearchStatus.Failed) couldNotLook += PhotoHitSource.TEXT }
    }
    val semantic = if (askSemantic) ask(PhotoHitSource.SEMANTIC) { repository.searchSemantic(query, semanticLimit) } else null
    val semanticStatus = when {
        !askSemantic -> null
        // ⚠ Asked and not answered is `Failed`, never `Unavailable`: that arm names a cause.
        semantic == null -> SemanticSearchStatus.Failed
        semantic.second == NO_BACKEND -> onNoBackend() ?: semantic.second
        else -> semantic.second.also { if (it == SemanticSearchStatus.Failed) couldNotLook += PhotoHitSource.SEMANTIC }
    }

    // ⚠⚠ One row per photo, carrying every source that found it. Three sources over one library
    // agree often, and a list that repeats a photograph once per source reads as a broken search
    // rather than a thorough one.
    val merged = LinkedHashMap<String, PhotoHit>()
    fun add(path: String, hit: PhotoHit) {
        val existing = merged[path]
        merged[path] = if (existing == null) hit else existing.copy(
            sources = existing.sources + hit.sources,
            matchedLabel = existing.matchedLabel ?: hit.matchedLabel,
            matchedText = existing.matchedText ?: hit.matchedText,
            matchedPlace = existing.matchedPlace ?: hit.matchedPlace,
            matchedCountry = existing.matchedCountry ?: hit.matchedCountry,
            matchedOnlinePlace = existing.matchedOnlinePlace ?: hit.matchedOnlinePlace,
        )
    }

    // Insertion order is the result order: name matches lead (checkable at a glance), then labels
    // (they name the word a model chose), then the ranked "looks like" hits.
    byName.orEmpty().forEach { add(it.path, PhotoHit(it, setOf(PhotoHitSource.NAME))) }
    byCaption.orEmpty().forEach { (photo, marked) ->
        add(photo.path, PhotoHit(photo, setOf(PhotoHitSource.CAPTION), matchedText = marked))
    }
    byPlace?.hits.orEmpty().forEach { (photo, place) ->
        add(photo.path, PhotoHit(photo, setOf(PhotoHitSource.PLACE), matchedPlace = place))
    }
    // PS-2: after the place (a place says more about a photo than its country), before a model's tag.
    byCountry?.hits.orEmpty().forEach { (photo, code) ->
        add(photo.path, PhotoHit(photo, setOf(PhotoHitSource.COUNTRY), matchedCountry = code))
    }
    byLabel.orEmpty().forEach { (photo, label) ->
        add(photo.path, PhotoHit(photo, setOf(PhotoHitSource.LABEL), matchedLabel = label))
    }
    byText?.first.orEmpty().forEach { (photo, snippet) ->
        add(photo.path, PhotoHit(photo, setOf(PhotoHitSource.TEXT), matchedText = snippet))
    }
    semantic?.first.orEmpty().forEach { add(it.path, PhotoHit(it, setOf(PhotoHitSource.SEMANTIC))) }

    return SearchAnswer(
        hits = merged.values.toList(),
        semanticStatus = semanticStatus,
        capped = byName.orEmpty().size >= PhotoSearchViewModel.NAME_CAP ||
            (byPlace?.status as? PlaceSearchStatus.Matched)?.cut == true ||
            (byCountry?.status as? CountrySearchStatus.Matched)?.cut == true,
        couldNotLook = couldNotLook,
        textStatus = textStatus,
        placeStatus = byPlace?.status,
        countryStatus = byCountry?.status,
    )
}
