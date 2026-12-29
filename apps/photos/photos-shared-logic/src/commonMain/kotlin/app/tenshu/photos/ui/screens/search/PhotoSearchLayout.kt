package app.tenshu.photos.ui.screens.search

import app.tenshu.photos.model.CountrySearchStatus
import app.tenshu.photos.model.OnlinePlace
import app.tenshu.photos.model.OnlinePlaceStatus
import app.tenshu.photos.model.placeLabel
import app.tenshu.photos.model.PhotoHit
import app.tenshu.photos.model.PhotoHitSource
import app.tenshu.photos.model.PhotoPlace
import app.tenshu.photos.model.PlaceQuery
import app.tenshu.photos.model.PlaceSearchStatus
import app.tenshu.photos.model.SemanticSearchStatus
import app.tenshu.photos.model.TextSearchStatus

/**
 * The Search screen as both shells draw it (`photos-app.md` S2, `photos-ios.md` §8.19).
 *
 * ⚠⚠ Decided here, drawn there (PIO-D2). Which of the screen's states is showing, the note above
 * the results, when a retry is offered and every sentence lived inside Compose's `PhotoSearchScreen`;
 * the iOS screen would have held a second copy, and nothing iOS compiles in the cloud.
 *
 * ⚠⚠ The states it keeps apart: **type to search** ([Body.Idle]), **searching**, **results**,
 * **nothing matched** ([Body.Empty]), **could not look** ([Body.CouldNotLook], with a retry), and —
 * beside whichever of those is showing, never instead of it — **off** ([notes]): a source that
 * cannot run here. A refusal from one source is a footnote on a working screen, not an error state.
 */
data class PhotoSearchLayout(
    /**
     * Why a source did not contribute, above the body. ⚠ "Off" lines stay up while a newer search
     * runs — they are true of the device, not of a query, and a line that came and went with every
     * keystroke would shake the list. "Could not look" lines belong to one answer and wait for it.
     */
    val notes: List<String>,
    val body: Body,
    /**
     * Whether [PhotoSearchCopy.RETRY] is offered beside the [notes] — some source could not look, but
     * there are results on screen. ⚠ [Body.CouldNotLook] carries its own retry; never both.
     */
    val retryInNotes: Boolean,
    /**
     * The setup page the "off" note can send the user to, or `null` (`control-settings-topics.md`
     * ST-2). ⚠ Set only while that note is showing, so a button never floats without its reason.
     */
    val setup: org.tenshu.core.common.app.SettingsTopic? = null,
    /**
     * Whether *Look it up online* is offered (`photos-feature-onboarding.md` §19.1): the place words
     * named no place of the user's and no country, and nothing was looked up online for them yet.
     * ⚠ Offered with the switch off (the button turns it on) and on (a query typed but not submitted).
     */
    val lookUpOnline: Boolean = false,
    /** The other places the words may mean, each with photos, for the user to pick (§19.4). */
    val onlineChoices: List<OnlinePlace> = emptyList(),
) {
    /** Whether there is a setup page to offer. ⚠ For Swift, which does not see [setup]'s type. */
    val hasSetup: Boolean get() = setup != null

    /** The feature [setup] opens, for a shell that navigates in-app (iOS). */
    val setupCapability: org.tenshu.inference.InferenceCapability?
        get() = app.tenshu.photos.ui.setup.ModelSetup.capabilityOf(setup)

    sealed interface Body {
        /** Nothing typed. */
        data class Idle(val text: String) : Body

        data object Searching : Body

        /** [footers] — the cap line, when the list was cut rather than exhausted. */
        data class Results(val hits: List<PhotoHit>, val footers: List<String>) : Body

        /** ⚠ Every source that was asked ANSWERED, and none had a hit. Only then. */
        data class Empty(val text: String) : Body

        /**
         * ⚠⚠ Nothing to show, and at least one source did not answer — neither "no results" nor
         * "off". Always drawn with [PhotoSearchCopy.RETRY].
         */
        data class CouldNotLook(val text: String) : Body
    }

    companion object {
        fun of(state: PhotoSearchUiState): PhotoSearchLayout {
            if (state.isIdle) {
                return PhotoSearchLayout(emptyList(), Body.Idle(PhotoSearchCopy.idle(state)), retryInNotes = false)
            }
            val off = listOfNotNull(PhotoSearchCopy.off(state.semanticStatus, state.modelsSwitch))
            val setup = if (off.isEmpty()) null else app.tenshu.photos.ui.setup.ModelSetup.forSearch(state.semanticStatus, state.modelsSwitch)
            if (state.searching || !state.settled) {
                return PhotoSearchLayout(off, Body.Searching, retryInNotes = false, setup = setup)
            }
            val failed = state.couldNotLook
            val online = state.onlineStatus
            val onlineLine = PhotoSearchCopy.onlineLine(online)
            val offer = state.canLookUpOnline && online == null && PhotoHitSource.ONLINE_PLACE !in failed
            val choices = (online as? OnlinePlaceStatus.Matched)?.alternatives.orEmpty()
            if (state.hits.isEmpty()) {
                // ⚠⚠ PM-D3: a query that asked about a place we do not know is answered with THAT,
                // in the body, never with "No photos match".
                val placeAnswer = if (failed.isEmpty()) PhotoSearchCopy.placeAnswer(state.placeStatus, state.countryStatus) else null
                val body = when {
                    // §19: what the online lookup found (or did not) answers the place question.
                    onlineLine != null && failed.isEmpty() -> Body.Empty(onlineLine)
                    placeAnswer != null -> Body.Empty(placeAnswer)
                    failed.isEmpty() -> Body.Empty(PhotoSearchCopy.empty(state.query))
                    else -> Body.CouldNotLook(PhotoSearchCopy.couldNotLook(nothingLooked = !anySourceLooked(state)))
                }
                // ⚠⚠ Only over an empty answer. *Search inside documents* is off by default, so a
                // line under every search would be noise; it is "No photos match" over a photo whose
                // caption says the word that it must not stand behind.
                val textOff = listOfNotNull(state.textStatus?.let { PhotoSearchCopy.textOff(it, state.textSwitch) })
                // ⚠ Said once: a place answer in the body is not repeated as a note.
                val placeNote = if (placeAnswer != null && onlineLine == null) {
                    null
                } else {
                    PhotoSearchCopy.placeNote(state.placeStatus, emptyAnswer = true, state.countryStatus)
                }
                // PS-2: a country the query named, with no photo taken there.
                val countryNote = PhotoSearchCopy.countryNote(state.countryStatus, emptyAnswer = true)
                return PhotoSearchLayout(
                    off + textOff + listOfNotNull(placeNote, countryNote),
                    body,
                    retryInNotes = false,
                    setup = setup,
                    lookUpOnline = offer,
                    onlineChoices = choices,
                )
            }
            // ⚠ A place found online answers "no place called …": the two lines would contradict.
            val placeNote = if (online is OnlinePlaceStatus.Matched) null else PhotoSearchCopy.placeNote(state.placeStatus, emptyAnswer = false, state.countryStatus)
            return PhotoSearchLayout(
                lookUpOnline = offer,
                onlineChoices = choices,
                notes = off + PhotoSearchCopy.missed(failed) + listOfNotNull(placeNote, onlineLine),
                body = Body.Results(
                    hits = state.hits,
                    footers = listOfNotNull(if (state.capped) PhotoSearchCopy.capped(state.hits.size) else null),
                ),
                retryInNotes = failed.isNotEmpty(),
                setup = setup,
            )
        }

        /**
         * Whether at least one source actually LOOKED. ⚠ "Off" is not looking: a refusal the proxy
         * named, or a platform with no index, searched nothing — so name and tag both failing beside
         * it is "nothing was looked through", not "nothing turned up".
         */
        private fun anySourceLooked(state: PhotoSearchUiState): Boolean {
            val failed = state.couldNotLook
            return PhotoHitSource.NAME !in failed ||
                PhotoHitSource.CAPTION !in failed ||
                // ⚠ No places is not looking: there was nothing to look through (PS-1).
                (state.placeStatus != null && state.placeStatus !is PlaceSearchStatus.NoPlaces && PhotoHitSource.PLACE !in failed) ||
                // PS-2: a country named is photos read. ⚠ No such country is not looking: the table
                // answered without a single photo read, as PS-1's no places.
                (state.countryStatus is CountrySearchStatus.Matched && PhotoHitSource.COUNTRY !in failed) ||
                // §19: a place found online had its photos read; "nothing found online" read none.
                ((state.onlineStatus is OnlinePlaceStatus.Matched || state.onlineStatus is OnlinePlaceStatus.NoPhotosThere) &&
                    PhotoHitSource.ONLINE_PLACE !in failed) ||
                PhotoHitSource.LABEL !in failed ||
                (state.textStatus == TextSearchStatus.Available && PhotoHitSource.TEXT !in failed) ||
                (state.semanticStatus == SemanticSearchStatus.Available && PhotoHitSource.SEMANTIC !in failed)
        }
    }
}

/** Every sentence of the Search screen — one copy for both shells. */
object PhotoSearchCopy {
    /** The bar's placeholder. */
    const val PROMPT = "Search photos"

    /**
     * ⚠ It says what actually works rather than promising three sources, two of which no device can
     * run today.
     */
    const val IDLE = "Search by file name."

    /** [IDLE] where search by description has been seen to run on this device. */
    const val IDLE_WITH_DESCRIPTION = "Search by file name or by what's in a photo."

    /**
     * The idle line. ⚠⚠ It promises search by description only when source 3's last ANSWER was that
     * it ran ([PhotoSearchUiState.semanticKnown] is [SemanticSearchStatus.Available]). Every
     * other state keeps [IDLE]: not asked yet (the seed is an assumption, and on a device with no
     * backend it is false), no model, still preparing, not indexed, no consent, a model that cannot
     * embed text, a phone found unsuitable, a platform with no index ([SemanticSearchStatus.NotBuiltHere]),
     * and a last attempt that failed — each a query that would refuse, or might. ⚠ The line names no
     * reason: that is the note's, once a query is typed.
     */
    fun idle(state: PhotoSearchUiState): String =
        if (state.semanticKnown == SemanticSearchStatus.Available) IDLE_WITH_DESCRIPTION else IDLE

    const val RETRY = "Try Again"

    /** ⚠ The query as the user typed it, trimmed — the question that was asked. */
    fun empty(query: String): String = "No photos match \"${query.trim()}\"."

    /**
     * ⚠ Said rather than hidden: a screen that quietly shows 60 of 900 is the dishonest version of a
     * capped list.
     */
    fun capped(shown: Int): String =
        "Showing the first $shown matches. Narrow the search to see fewer, better ones."

    /**
     * Nothing to show AND a source did not answer. ⚠⚠ Never "No photos match": what was not looked
     * through cannot have been found empty (`photos-app.md` §40's rule, for search).
     */
    fun couldNotLook(nothingLooked: Boolean): String = if (nothingLooked) {
        "Couldn't search your photos. Nothing was looked through — that doesn't mean nothing matches."
    } else {
        "Couldn't search everything. Nothing turned up in what was looked through — " +
            "that doesn't mean nothing matches."
    }

    /**
     * What the results on screen may be MISSING — one line per source that did not answer.
     * ⚠ Source 3's line keeps its own words: it was never "a name" or "a tag" the user could check.
     */
    fun missed(couldNotLook: Set<PhotoHitSource>): List<String> = buildList {
        val name = PhotoHitSource.NAME in couldNotLook
        val label = PhotoHitSource.LABEL in couldNotLook
        when {
            name && label -> add("Couldn't search by file name or tag this time, so there may be more.")
            name -> add("Couldn't search by file name this time, so there may be more.")
            label -> add("Couldn't search by tag this time, so there may be more.")
        }
        if (PhotoHitSource.CAPTION in couldNotLook) add(CAPTION_FAILED)
        if (PhotoHitSource.PLACE in couldNotLook) add(PLACE_FAILED)
        if (PhotoHitSource.COUNTRY in couldNotLook) add(COUNTRY_FAILED)
        if (PhotoHitSource.ONLINE_PLACE in couldNotLook) add(ONLINE_FAILED)
        if (PhotoHitSource.TEXT in couldNotLook) add(TEXT_FAILED)
        if (PhotoHitSource.SEMANTIC in couldNotLook) add(SEMANTIC_FAILED)
    }

    const val CAPTION_FAILED = "Couldn't search your captions this time, so there may be more."

    const val PLACE_FAILED = "Couldn't search your places this time, so there may be more."

    const val COUNTRY_FAILED = "Couldn't search by country this time, so there may be more."

    const val ONLINE_FAILED = "Couldn't look this place up online this time, so there may be more."

    // ── find places by name online (`photos-feature-onboarding.md` §19) ─────────────────────────
    // ⚠⚠ The line names what the lookup found, so a wrong guess is visible. ⚠ No em dashes here.

    /** The offer under PM-D3's line, and its button's words. */
    const val LOOK_UP_ONLINE = "Look it up online"

    /** The words named a place with photos taken in it. */
    fun foundOnline(name: String, country: String): String = "In ${placeLabel(name, country)} (looked up online)."

    /** The words named a place, and no photo was taken in it. */
    fun noPhotosThere(name: String, country: String): String = "${placeLabel(name, country)}: no photos taken there."

    /** The geocoder knows no place by these words. */
    fun notFoundOnline(query: String): String = "Nothing called \"$query\" found online."

    /** The online lookup's line, or `null` when it was not asked (or failed: [missed]'s line). */
    fun onlineLine(status: OnlinePlaceStatus?): String? = when (status) {
        null -> null
        is OnlinePlaceStatus.Matched -> foundOnline(status.name, status.country)
        is OnlinePlaceStatus.NoPhotosThere -> noPhotosThere(status.name, status.country)
        is OnlinePlaceStatus.NotFound -> notFoundOnline(status.query)
    }

    // ── search by place (`photos-places-map.md` PS-1, PM-D3) ────────────────────────────────────
    // ⚠⚠ A place we don't know is said, never answered as "nothing matched". ⚠ No em dashes here.

    /**
     * ⚠⚠ Why a Photos-only user's search finds nothing by place: places come from Timeline
     * (`photos-app.md` §13.2), and they have none.
     */
    const val NO_PLACES = "Searching by place uses the places Timeline saves, and you don't have any yet."

    /** A query that asked about a place ("in Lisbon") and named none of the user's. */
    fun unknownPlace(name: String): String = "No place called \"$name\" among your places."

    /**
     * A query that asked about a place and named neither one of the user's nor a country (PS-2: the
     * country table was searched too, and found nothing).
     */
    fun unknownPlaceOrCountry(name: String): String = "No place or country called \"$name\"."

    /** No country has this name, said where the user has no places to search either (PS-2). */
    fun unknownCountry(name: String): String = "No country is called \"$name\"."

    /**
     * What an empty answer's body says instead of "No photos match", when the query asked about a
     * place ([PlaceQuery.anchored]) we could not search for. `null` otherwise.
     *
     * ⚠⚠ [country] decides the words (PS-2): a query naming a country is no unknown place, so it gets
     * nothing here; one the country table was asked about and does not know says so. `null` (not asked,
     * or the table could not be read) keeps PS-1's words, which claim nothing about countries.
     */
    fun placeAnswer(status: PlaceSearchStatus?, country: CountrySearchStatus? = null): String? {
        if (country is CountrySearchStatus.Matched) return null
        val searchedCountries = country is CountrySearchStatus.NoSuchCountry
        return when (status) {
            is PlaceSearchStatus.NoSuchPlace -> if (!status.query.anchored) null
            else if (searchedCountries) {
                unknownPlaceOrCountry(status.query.name) +
                    " Search by place looks at the places Timeline saved and at the names of countries."
            } else {
                unknownPlace(status.query.name) + " Search by place looks only at the places Timeline saved."
            }
            is PlaceSearchStatus.NoPlaces -> if (!status.query.anchored) null
            else if (searchedCountries) "${unknownCountry(status.query.name)} $NO_PLACES"
            else "\"${status.query.name}\" wasn't searched as a place. $NO_PLACES"
            is PlaceSearchStatus.Matched, null -> null
        }
    }

    /**
     * The place source's note beside the body, or `null`.
     * - A place the query asked about and we do not know: said whether or not other sources found
     *   something, because their hits are not photos taken there.
     * - No places at all: said for a query that asked about one, and under any empty answer, as
     *   [textOff] is.
     * - Places matched with no photos taken there: said under an empty answer, which would otherwise
     *   leave "is it one of my places?" open.
     * ⚠ A bare word that names no place says nothing: "dog" is not a question about a place.
     * ⚠⚠ A query that names a country (PS-2, [country]) is answered by it: no "no such place", and no
     * "you have no places", which a Photos-only user searching "Portugal" does not need to hear.
     */
    fun placeNote(status: PlaceSearchStatus?, emptyAnswer: Boolean, country: CountrySearchStatus? = null): String? {
        val namedCountry = country is CountrySearchStatus.Matched
        return when (status) {
            null -> null
            is PlaceSearchStatus.NoSuchPlace -> when {
                !status.query.anchored || namedCountry -> null
                country is CountrySearchStatus.NoSuchCountry -> unknownPlaceOrCountry(status.query.name)
                else -> unknownPlace(status.query.name)
            }
            is PlaceSearchStatus.NoPlaces -> if (!namedCountry && (status.query.anchored || emptyAnswer)) NO_PLACES else null
            is PlaceSearchStatus.Matched -> if (emptyAnswer) noPhotosAt(status.names) else null
        }
    }

    /**
     * The country source's note (PS-2), or `null`: said only under an empty answer, when the query
     * named a country and no photo with a location was taken there. ⚠ "with a location": a photo that
     * carries no coordinate may well have been taken there, and nothing can say so.
     */
    fun countryNote(status: CountrySearchStatus?, emptyAnswer: Boolean): String? = when {
        !emptyAnswer || status !is CountrySearchStatus.Matched -> null
        // ⚠⚠ A read that stopped at its budget never says "none": a country's box takes in its
        // neighbours, so a user living next door can fill the budget before an older trip is reached.
        status.cut -> noPhotosInSoFar(status.names)
        else -> noPhotosIn(status.names)
    }

    /** Countries named, none among the photos read, and the read stopped before the oldest. */
    fun noPhotosInSoFar(names: List<String>): String =
        "None of the newest photos looked through were taken in ${names.joinToString(" or ") { englishCountryPhrase(it) }}. " +
            "Older photos were not looked through."

    /** Countries named, none with a photo taken there. */
    fun noPhotosIn(names: List<String>): String =
        "None of your photos with a location were taken in ${names.joinToString(" or ") { englishCountryPhrase(it) }}."

    /**
     * The languages Photos' own copy is written in (Compose's `values` and `values-de`). ⚠ A country's
     * name is given in one of these, never in the device's language alone: "in Allemagne" inside an
     * English sentence is worse than English throughout.
     */
    val COPY_LANGUAGES: Set<String> = setOf("en", "de")

    /**
     * [code]'s name for a badge in [language] (a BCP 47 tag), in Photos' copy language for it: English
     * with its article where English wants one ("the United Kingdom"), or the German name. ⚠ The table
     * is built by then: a country badge exists only on a hit the loaded table found.
     */
    fun countryName(code: String, language: String): String {
        val lang = language.replace('_', '-').substringBefore('-').lowercase().takeIf { it in COPY_LANGUAGES } ?: "en"
        val name = org.tenshu.country.CountryLookup.default.nameIn(org.tenshu.country.CountryCode(code), lang) ?: code
        return if (lang == "en") englishCountryPhrase(name) else name
    }

    /**
     * An English country name as it reads after "in": "the Netherlands", "the United States of America",
     * "the Bahamas", but "Portugal". ⚠ English grammar, so here in the English copy, not in the table.
     */
    fun englishCountryPhrase(name: String): String = when {
        name.startsWith("The ") -> "the " + name.removePrefix("The ")
        name in ENGLISH_THE ||
            ENGLISH_THE_ENDINGS.any { name.endsWith(it) } ||
            ENGLISH_THE_STARTS.any { name.startsWith(it) } -> "the $name"
        else -> name
    }

    private val ENGLISH_THE = setOf("Netherlands", "Philippines", "Maldives", "Comoros", "Seychelles", "Isle of Man")
    private val ENGLISH_THE_ENDINGS = listOf(" Islands", " Republic", " Emirates", " Kingdom", " Territory", " Territories", " Lands")
    private val ENGLISH_THE_STARTS = listOf("United ", "Republic of ", "Democratic Republic", "Federated States", "People's Republic")

    /** Places matched, none with a photo taken there. */
    fun noPhotosAt(names: List<String>): String = when (names.size) {
        1 -> "\"${names.single()}\" is one of your places, but no photos were taken there."
        else -> "${names.size} of your places match, but no photos were taken at them."
    }

    /**
     * How a place badge names its place: the label, with the city when the label does not already
     * say it ("Café Luitpold, München").
     */
    fun placeName(place: PhotoPlace): String =
        if (place.city.isBlank() || place.label.contains(place.city, ignoreCase = true)) place.label
        else "${place.label}, ${place.city}"

    // ⚠ "saved in files": the user's own captions are their own source (CAP-6), searched even when this is off.
    const val TEXT_FAILED = "Couldn't search captions saved in files and the words in photos this time, so there may be more."

    /**
     * Why source 4 did not search, or `null` when it did (or failed — [missed]'s line). Shown only over
     * an empty answer ([PhotoSearchLayout.of]).
     *
     * ⚠⚠ Only the consent refusal names an action, and it names the switch by the words Control's
     * Settings → Models uses for it. ⚠ A too-short query is not a refusal worth a line: nothing could
     * have matched it.
     */
    fun textOff(status: TextSearchStatus, home: TextSwitchHome = TextSwitchHome.CONTROL): String? = when (status) {
        TextSearchStatus.Available, TextSearchStatus.Failed -> null
        is TextSearchStatus.Unavailable -> when (status.reason) {
            "queryTooShort" -> null
            "noConsent" ->
                "Captions saved in files and the words in photos weren't searched, because \"Search inside documents\" " +
                    "is off for this device. " +
                    when (home) {
                        TextSwitchHome.CONTROL -> "Turn it on in Control, under Settings → Models."
                        // ⚠ iOS: Photos' Models screen has no text switch; Drive's Settings does (§22).
                        TextSwitchHome.DRIVE -> "Turn it on in Drive, under Settings → Search inside documents."
                    }
            "notIndexed" -> "Captions saved in files and the words in photos haven't been read on this device yet."
            else -> "Captions saved in files and the words in photos can't be searched on this device right now."
        }
    }

    /**
     * The words around a text match, short enough for a badge, centred on the first match the index
     * marked (STX ... ETX). ⚠ The markers are removed: the badge shows the words, not the markup.
     */
    fun excerpt(snippet: String, max: Int = EXCERPT_CHARS): String {
        val flat = snippet.replace(Regex("\\s+"), " ").trim()
        val at = flat.indexOf('\u0002').coerceAtLeast(0)
        val clean = flat.replace("\u0002", "").replace("\u0003", "")
        if (clean.length <= max) return clean
        var start = (at - max / 3).coerceIn(0, clean.length - max)
        var end = start + max
        // ⚠ Never half an emoji at either edge.
        if (start > 0 && clean[start].isLowSurrogate()) start++
        if (end < clean.length && clean[end - 1].isHighSurrogate()) end--
        val cut = clean.substring(start, end).trim()
        return (if (start > 0) "…" else "") + cut + (if (end < clean.length) "…" else "")
    }

    const val EXCERPT_CHARS = 40

    /**
     * ⚠ Distinct from a named refusal: something broke, and pretending to know what would be a
     * confident guess about a failure we do not understand.
     */
    const val SEMANTIC_FAILED = "Searching photos by appearance didn't work this time."

    /**
     * Why source 3 is OFF here, or `null` when it ran (or failed — that is [missed]'s line).
     *
     * ⚠ Photos' own wording, deliberately not Mia's. The four reasons and their meanings are shared
     * (`SemanticSearchUnavailable.Reasons`); the sentences are not, because Mia answers in the first
     * person in a chat and this is a note under a search bar.
     *
     * ⚠⚠ Only the consent refusal names an action, because it is the only one with a switch to point
     * at: Settings → Models (`inference-service.md` §32), in Control or, where this app runs its own
     * proxy, in this app ([modelsSwitch]). ⚠ It names that screen's own words for the switch — a
     * sentence pointing at a label that does not exist is worse than none. It cannot reach a platform
     * that has no such switch: there the status is [SemanticSearchStatus.NotBuiltHere] and the proxy is
     * never asked ([DescriptionSearch.NotBuilt]).
     */
    fun off(status: SemanticSearchStatus, modelsSwitch: ModelsSwitchHome): String? = when (status) {
        SemanticSearchStatus.Available, SemanticSearchStatus.Failed -> null
        // ⚠⚠ "Yet", and nothing to do about it: no switch, no download — neither exists here.
        is SemanticSearchStatus.NotBuiltHere -> "Search by description isn't available on this ${status.device} yet."
        is SemanticSearchStatus.Unavailable -> when (status.reason) {
            "noConsent" ->
                "Searching photos by what's in them is switched off for this device. Turn on " +
                    "\"Search photos by description\" in " +
                    when (modelsSwitch) {
                        ModelsSwitchHome.CONTROL -> "Control"
                        ModelsSwitchHome.THIS_APP -> "Photos"
                    } + ", under Settings → Models."
            "noBackend" ->
                "Searching photos by what's in them needs a model on this device, and there isn't one yet."
            "notIndexed" ->
                "Your photos haven't been looked through on this device yet."
            "noTextEmbedding" ->
                "The model on this device can tag photos but can't search them by description."
            // ⚠ A reason this build has not heard of — a newer proxy, or one added without updating
            // this list. The generic line is the honest answer (MQ-D4's rule).
            else -> "Searching photos by what's in them isn't available on this device."
        }
    }

    /**
     * Which source found this row — the badge under its tile, or `null` for none.
     * ⚠ See [PhotoHit.primarySource] for why the order is what it is.
     */
    fun badge(hit: PhotoHit): String? = when (hit.primarySource) {
        // ⚠ No badge for a name match: it is the only source a user can verify by reading the
        // filename, so labelling it adds noise to the common case rather than information.
        PhotoHitSource.NAME -> null
        PhotoHitSource.LABEL -> hit.matchedLabel?.let { "tagged \"$it\"" } ?: "tagged"
        PhotoHitSource.SEMANTIC -> "looks like this"
        // PS-1: the place, which the user can check against the viewer's own place line.
        PhotoHitSource.PLACE -> hit.matchedPlace?.let { "at ${placeName(it)}" } ?: "at one of your places"
        // PS-2: the country, in English here; Compose names it in the app's language.
        PhotoHitSource.COUNTRY -> hit.matchedCountry?.let { "in ${countryName(it, "en")}" } ?: "in a country"
        // §19: the place the lookup named, marked as looked up.
        PhotoHitSource.ONLINE_PLACE -> hit.matchedOnlinePlace?.let { "in $it (online)" } ?: "found online"
        // ⚠ The words themselves, quoted: they are the claim, and the user can check them.
        PhotoHitSource.CAPTION, PhotoHitSource.TEXT ->
            hit.matchedText?.let(::excerpt)?.takeIf { it.isNotBlank() }?.let { "“$it”" } ?: "words in it"
    }
}
