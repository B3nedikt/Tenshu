package app.tenshu.photos.model

import kotlin.math.roundToLong

/**
 * One place a name may mean, as the online lookup answered it (`photos-feature-onboarding.md` §19):
 * its name, the geocoder's coarse [kind], its country and the area it covers, in degrees.
 *
 * ⚠ The area narrows the photo read only. Nothing about the photos went into the question: the words
 * went out, this came back, and the match against the library happens here.
 */
data class OnlinePlace(
    val name: String,
    /** `city`, `town`, `village`, `district`, `county`, `state`, `country`, `street`, `house` or `other`. */
    val kind: String,
    /** ISO 3166-1 alpha-2, upper case, blank when unknown. */
    val countryCode: String,
    /** The country's name, blank when unknown. */
    val country: String,
    val minLat: Double,
    val minLng: Double,
    val maxLat: Double,
    val maxLng: Double,
) {
    /** "Lisbon, Portugal"; the name alone where the country is unknown or is the name. */
    val label: String get() = placeLabel(name, country)
}

/**
 * The forward lookup behind *Find places by name online* (§19, PM-D2): words in, places out, best
 * first. ⚠⚠ There is no coordinate in the question, so it cannot say where a photo was taken.
 *
 * Bound only where Photos reaches Control's map-region service (Android, desktop). Unbound, search
 * never asks and never offers to.
 */
interface OnlinePlaceLookup {
    /**
     * The places [words] may mean, in [language] (a language code) where the geocoder has names in it.
     * An empty list is nothing found, or a refusal (the switch off where the proxy reads it). `null` is
     * could not look: a failed call, never "nothing there".
     */
    suspend fun lookUp(words: String, language: String): List<OnlinePlace>?
}

/**
 * What the online lookup had to say (§19). ⚠ `null` on the state = not asked, or asked and failed
 * (`couldNotLook` holds [PhotoHitSource.ONLINE_PLACE] then).
 */
sealed interface OnlinePlaceStatus {
    /**
     * The words named a place with photos taken in it: [name], [country]. [alternatives] are the other
     * candidates with photos (Paris, Texas beside Paris, France), offered for the user to pick. [cut]
     * when the photos there were not all read.
     */
    data class Matched(
        val name: String,
        val country: String,
        val alternatives: List<OnlinePlace> = emptyList(),
        val cut: Boolean = false,
    ) : OnlinePlaceStatus

    /** The words named a place, and no photo was taken in it: said, never an empty list (§19.4). */
    data class NoPhotosThere(val name: String, val country: String) : OnlinePlaceStatus

    /** The geocoder knows no place called [query] (or refused to look). */
    data class NotFound(val query: String) : OnlinePlaceStatus
}

/** "Lisbon, Portugal" from a status's two halves. */
fun placeLabel(name: String, country: String): String =
    listOf(name, country).filter { it.isNotBlank() }.distinct().joinToString(", ")

/** Kinds a person means by "photos in X": a settlement before a region, a region before a street. */
private val SETTLEMENT_KINDS = setOf("city", "town", "village", "district")
private val STREET_KINDS = setOf("street", "house")

private fun kindRank(kind: String): Int = when (kind.lowercase()) {
    in SETTLEMENT_KINDS -> 0
    in STREET_KINDS -> 2
    else -> 1
}

/**
 * [candidates] in the order §19.4 asks them in, before any photo is read: a city, town, village or
 * district before a region, a region before a street or a house; then this device's country
 * ([deviceCountry], ISO alpha-2) before others; then the geocoder's own order. ⚠ Whether a candidate
 * holds photos comes first of all, and is decided by reading them in this order.
 */
fun rankOnlinePlaces(candidates: List<OnlinePlace>, deviceCountry: String?): List<OnlinePlace> {
    val home = deviceCountry?.uppercase()?.takeIf { it.isNotBlank() }
    return candidates.withIndex()
        .sortedWith(
            compareBy<IndexedValue<OnlinePlace>> { kindRank(it.value.kind) }
                .thenBy { if (home != null && it.value.countryCode.uppercase() == home) 0 else 1 }
                .thenBy { it.index },
        )
        .map { it.value }
}

/**
 * The boxes to read for [place], half-open like [PlaceArea]. ⚠ A box across the antimeridian
 * (min longitude east of max) is two boxes, one each side; a degenerate one is none.
 */
fun onlinePlaceAreas(place: OnlinePlace): List<PlaceArea> {
    fun e7(deg: Double): Long = (deg * 1e7).roundToLong()
    val minLat = e7(minOf(place.minLat, place.maxLat).coerceIn(-90.0, 90.0))
    val endLat = e7(maxOf(place.minLat, place.maxLat).coerceIn(-90.0, 90.0)) + 1
    val minLng = e7(place.minLng.coerceIn(-180.0, 180.0))
    val maxLng = e7(place.maxLng.coerceIn(-180.0, 180.0))
    if (minLng <= maxLng) return listOf(PlaceArea(minLat, endLat, minLng, maxLng + 1, places = 1))
    return listOf(
        PlaceArea(minLat, endLat, minLng, e7(180.0) + 1, places = 1),
        PlaceArea(minLat, endLat, e7(-180.0), maxLng + 1, places = 1),
    )
}

/** The photos inside some boxes, newest first, and whether that is all of them. */
data class AreaPhotos(val hits: List<Photo>, val complete: Boolean)

/** The longest place name, in words, that may go online: "Rio de Janeiro", "Isle of Wight". */
const val ONLINE_PLACE_MAX_WORDS: Int = 3

/** Words that end a place name inside a query: "in Lisbon **with** Anna" sends "Lisbon" only. */
private val ONLINE_PLACE_STOPS: Set<String> =
    setOf("with", "and", "on", "during", "for", "from", "to", "by", "while", "when", "mit", "und", "bei")

/**
 * ⚠⚠ The only words that may leave the device (§19.2): the place name of [query], never the rest.
 *
 * - After an anchor ("in", "at", "near", "around") **anywhere** in the query, the last one: "dog in
 *   Lisbon" and "in Lisbon" both give "Lisbon". The name ends at a stop word ("with Anna") and is at
 *   most [ONLINE_PLACE_MAX_WORDS] words; longer is not a place name and sends nothing.
 * - No anchor: the whole query, only when it is at most [ONLINE_PLACE_MAX_WORDS] words ("Lisbon",
 *   "New York"); anything longer is a description, not a name, and sends nothing.
 *
 * `null` = nothing to send.
 */
fun onlinePlaceWords(query: PlaceQuery): String? {
    val all = query.words
    val afterAnchor = if (query.anchored) all else {
        val at = all.indexOfLast { it.lowercase() in PLACE_ANCHORS }
        if (at >= 0) all.drop(at + 1) else null
    }
    val name = if (afterAnchor != null) {
        afterAnchor.takeWhile { it.lowercase() !in ONLINE_PLACE_STOPS }
    } else {
        all.takeIf { words -> words.none { it.lowercase() in ONLINE_PLACE_STOPS } }.orEmpty()
    }
    if (name.isEmpty() || name.size > ONLINE_PLACE_MAX_WORDS) return null
    return name.joinToString(" ")
}

