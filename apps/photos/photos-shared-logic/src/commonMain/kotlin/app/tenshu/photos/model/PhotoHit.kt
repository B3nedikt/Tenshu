package app.tenshu.photos.model

/**
 * Where a search hit came from (`photos-app.md` S2) — the badge on each row.
 *
 * ⚠ The badge is not decoration. A photo found because its *filename* contains "dog" and one found
 * because a model thinks there is a dog in it are different claims, and only the second can be
 * wrong in a way the user cannot see. Saying which is which is what makes the second acceptable.
 */
enum class PhotoHitSource {
    /** The filename or path contains the query. Certain, cheap, and the only one always available. */
    NAME,

    /**
     * A caption the user wrote here holds every word of the query (`photos-embedded-captions.md`
     * CAP-6). ⚠ Not [TEXT]: these are the user's own words, read from a synced row, and need no index,
     * no consent and no model, so they are searched on every platform.
     */
    CAPTION,

    /**
     * Taken at one of the user's places whose label or city the query names (`photos-places-map.md`
     * PS-1): within `DEFAULT_PLACE_RADIUS_M` of it, and nearer it than any other place. ⚠ Only places
     * Timeline saved; a Photos-only user has none, and is told so ([PlaceSearchStatus.NoPlaces]).
     */
    PLACE,

    /**
     * Taken in a country the query names (`photos-places-map.md` PS-2): its coordinate is inside that
     * country's borders in the bundled table (`:country-lookup`). ⚠ Offline and for every user, places
     * or none; never the online geocoder (PM-D2). Wrong only within about 100 m of a land border.
     */
    COUNTRY,

    /**
     * Taken inside the area the online lookup gave for the query's place words
     * (`photos-feature-onboarding.md` §19): asked only when [PLACE] and [COUNTRY] both found no such
     * name, on a submitted search, with *Find places by name online* on for this device. ⚠ A guess by
     * a geocoder, so the result line names what it found, and it ranks after the offline sources.
     */
    ONLINE_PLACE,

    /** A model tagged the photo with a matching label (`MediaLabel`). Present only with IN-3b. */
    LABEL,

    /** The photo ranked highly for the query text (`photosLike`). Present only with IN-3b. */
    SEMANTIC,

    /**
     * Words the photo carries matched: its own caption (`photos-embedded-captions.md` CAP-D4), or text
     * read out of its pixels where *Read text in scans and images* is on (`filesContaining`).
     *
     * ⚠⚠ One source, not "caption" and "text in the photo" apart: with text in images on, a photo's
     * index row holds both, so the index cannot say which one matched. The snippet shows the words,
     * which is what makes the claim checkable.
     */
    TEXT,
}

/**
 * One row of the result list.
 *
 * ⚠ A photo found by more than one source is **one** hit carrying both, never two rows. Three
 * sources over one library will agree often, and a list that repeats a photo once per source reads
 * as a broken search rather than a thorough one.
 */
data class PhotoHit(
    val photo: Photo,
    val sources: Set<PhotoHitSource>,
    /** The label that matched, when [PhotoHitSource.LABEL] is among [sources]. */
    val matchedLabel: String? = null,
    /**
     * The words around the match, when [PhotoHitSource.CAPTION] or [PhotoHitSource.TEXT] is among
     * [sources]: the user's caption or the index's snippet, its match markers (STX / ETX) kept so the
     * copy can centre on them. ⚠ The caption's wins when both found the photo: it is asked first.
     */
    val matchedText: String? = null,
    /** The place it was taken at, when [PhotoHitSource.PLACE] is among [sources]: what its badge names. */
    val matchedPlace: PhotoPlace? = null,
    /** The country it was taken in (ISO 3166-1 alpha-2), when [PhotoHitSource.COUNTRY] is among [sources]. */
    val matchedCountry: String? = null,
    /** The place the online lookup found ("Lisbon, Portugal"), when [PhotoHitSource.ONLINE_PLACE] is among [sources]. */
    val matchedOnlinePlace: String? = null,
) {
    /**
     * Which badge to show when there is room for one.
     *
     * ⚠ Ordered by how *checkable* the claim is: a name match is something the user can verify at a
     * glance, a label names the word a model chose, and "looks like" is the least inspectable of
     * the three. Leading with the strongest evidence is the honest default.
     */
    val primarySource: PhotoHitSource
        get() = when {
            PhotoHitSource.NAME in sources -> PhotoHitSource.NAME
            // The user's own words, quoted: as checkable as a name, and more telling.
            PhotoHitSource.CAPTION in sources -> PhotoHitSource.CAPTION
            // PS-1: no model, and checkable (the viewer names the same place by the same rule), but a
            // claim about a coordinate and a radius, so after the user's words and before a model's tag.
            PhotoHitSource.PLACE in sources -> PhotoHitSource.PLACE
            // PS-2: no model either, and one right answer, but a whole country says less about a photo
            // than the place it was taken at: after the place, before a model's tag.
            PhotoHitSource.COUNTRY in sources -> PhotoHitSource.COUNTRY
            // §19: a geocoder's guess at the name, after everything worked out offline, before a model's tag.
            PhotoHitSource.ONLINE_PLACE in sources -> PhotoHitSource.ONLINE_PLACE
            PhotoHitSource.LABEL in sources -> PhotoHitSource.LABEL
            // ⚠ Before "looks like": its words are on the row to check.
            PhotoHitSource.TEXT in sources -> PhotoHitSource.TEXT
            else -> PhotoHitSource.SEMANTIC
        }
}

/**
 * What the two inference-backed sources have to say about themselves.
 *
 * ⚠⚠ The distinction S2 is written around: **"nothing matched" and "this cannot run here" are
 * different answers, and only one is actionable.** `photosLike` throws rather than returning an
 * empty list precisely so a caller cannot collapse them by accident, and rendering a refusal as an
 * empty result is the mistake `mia-query-layer.md` §14.1 names.
 */
sealed interface SemanticSearchStatus {
    /** Ran, and its hits (if any) are in the list. */
    data object Available : SemanticSearchStatus

    /**
     * Did not run. [reason] is a `SemanticSearchUnavailable.Reasons` constant, kept raw so the
     * UI layer owns the sentence — the proxy's vocabulary and the screen's voice are different
     * things, and Mia has its own copy for its own voice.
     */
    data class Unavailable(val reason: String) : SemanticSearchStatus

    /** Something else went wrong. ⚠ Not merged into [Unavailable]: that one names a cause. */
    data object Failed : SemanticSearchStatus

    /**
     * This platform has no index to search and no way to build one yet — iOS until PIO-7
     * (`photos-ios.md` §3.2, §8.19). [device] is the shell's own noun for itself ("iPhone", "iPad").
     *
     * ⚠⚠ Not an [Unavailable] reason, on purpose: every one of those is the PROXY's answer, and one of
     * them — `noConsent` — sends the user to a switch. Here nothing was asked, there is no switch and
     * no model to download, and the sentence must never suggest one (`inference-service.md`:
     * "Settings→Models is the only route to a model").
     */
    data class NotBuiltHere(val device: String) : SemanticSearchStatus
}

/**
 * What search by the words a photo carries had to say about itself ([PhotoHitSource.TEXT]).
 *
 * ⚠⚠ The same rule as [SemanticSearchStatus]: `filesContaining` refuses rather than answering empty
 * when *Search inside documents* is off or there is no index, and "nothing matched" must not stand in
 * for "this was not searched".
 */
sealed interface TextSearchStatus {
    /** Ran, and its hits (if any) are in the list. */
    data object Available : TextSearchStatus

    /** Did not run. [reason] is a `ContentSearchUnavailable.Reasons` constant, kept raw for the copy. */
    data class Unavailable(val reason: String) : TextSearchStatus

    /** Something else went wrong: a "could not look", with a retry. */
    data object Failed : TextSearchStatus
}
