package app.tenshu.photos.model

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos

/**
 * Search by the user's own places (`photos-places-map.md` PS-1, PM-D1 step 1): the query matched
 * against each `Place`'s label and city, then the photos Collections' Places would file under the
 * places that matched. No index, no model and no network (PM-D2), so every platform.
 */

/**
 * What the place source matches, read off the query.
 *
 * [anchored] is whether the query *asks* about a place: it starts with one of [PLACE_ANCHORS]
 * ("in Lisbon"), and [words] are what follows. Otherwise [words] are the whole query.
 *
 * ⚠⚠ Only an anchored query earns PM-D3's "not one of your places" line when nothing matches. A bare
 * word ("dog") may be a name, a tag or a place, and saying "No place called dog" under every search
 * would be noise; guessing between them is the failure `mia-query-layer.md` §12.4 refuses.
 */
data class PlaceQuery(val words: List<String>, val anchored: Boolean) {
    /** The place the user named, as they typed it. */
    val name: String get() = words.joinToString(" ")
}

/**
 * The anchor words, Mia's (§12.4) less "from". ⚠ Mia can take "from" because it strips time words
 * first ("from yesterday"); Photos search parses no time, so "from 2019" would be told there is no
 * place called 2019.
 */
val PLACE_ANCHORS: Set<String> = setOf("in", "at", "near", "around")

/** `null` when there is nothing to match: a blank query, or an anchor still on its own ("in"). */
fun placeQuery(query: String): PlaceQuery? {
    val words = query.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (words.isEmpty()) return null
    if (words.size > 1 && words.first().lowercase() in PLACE_ANCHORS) {
        return PlaceQuery(words.drop(1), anchored = true)
    }
    return PlaceQuery(words, anchored = false)
}

/**
 * Whether every word of [words] starts a word of [place]'s label or city, ignoring case: "munich"
 * finds "Munich Hauptbahnhof", "café luit" finds "Café Luitpold".
 *
 * ⚠ The **start** of a word, not a substring as the caption source matches. A place hit is a claim
 * about where a photo was taken, and a substring makes wrong ones out of short words: "in" inside
 * "Berlin", "rom" inside "Bromley". Typing a name still narrows letter by letter ("Mun", "Muni").
 */
fun placeMatches(place: PhotoPlace, words: List<String>): Boolean {
    if (words.isEmpty() || place.label.isBlank()) return false
    val tokens = placeTokens(place)
    return words.all { w -> val word = w.lowercase(); tokens.any { it.startsWith(word) } }
}

private fun placeTokens(place: PhotoPlace): List<String> =
    "${place.label} ${place.city}".lowercase()
        .split(Regex("[^\\p{L}\\p{N}]+"))
        .filter { it.isNotEmpty() }

/** The named places [query] matches. */
fun placesMatching(places: List<PhotoPlace>, query: PlaceQuery): List<PhotoPlace> =
    places.filter { placeMatches(it, query.words) }

/**
 * The photos among [photos] that Collections' Places files under one of [matched], each with that
 * place, newest first.
 *
 * ⚠⚠ Assigned against **every** place ([all]), not only the matched ones, with [nearestPlace]: a
 * photo taken at the café next to the station belongs to the café, and search must not file it under
 * the station because only "station" was typed. Search and the Places section agree by construction.
 */
fun photosTakenAt(
    photos: List<Photo>,
    matched: List<PhotoPlace>,
    all: List<PhotoPlace>,
    radiusM: Double = DEFAULT_PLACE_RADIUS_M,
): List<Pair<Photo, PhotoPlace>> {
    if (matched.isEmpty()) return emptyList()
    val wanted = matched.mapTo(HashSet()) { it.placeId }
    // ⚠ A matched place is always a candidate, even if a caller's [all] forgot it.
    val candidates = (all + matched).distinctBy { it.placeId }
    return photos
        .mapNotNull { photo ->
            val place = nearestPlace(photo.latE7, photo.lngE7, candidates, radiusM) ?: return@mapNotNull null
            if (place.placeId in wanted) photo to place else null
        }
        .distinctBy { it.first.path }
        .sortedByDescending { it.first.capturedAtMs }
}

/**
 * A coordinate box, half-open like `inRange`: `minLatE7 <= lat < endLatE7`, the same for longitude.
 * [places] is how many matched places it covers (the order areas are asked in).
 */
data class PlaceArea(
    val minLatE7: Long,
    val endLatE7: Long,
    val minLngE7: Long,
    val endLngE7: Long,
    val places: Int,
) {
    operator fun contains(photo: Photo): Boolean {
        val lat = photo.latE7 ?: return false
        val lng = photo.lngE7 ?: return false
        return lat in minLatE7 until endLatE7 && lng in minLngE7 until endLngE7
    }
}

/**
 * The boxes to read for [matched], at most [maxAreas], the ones covering most places first.
 *
 * Places within [joinM] of each other share one box, so "Munich" over two hundred places in the city
 * is one read, not two hundred, while Munich and a Munich in North Dakota stay two small boxes rather
 * than one across an ocean. Each box is grown by [radiusM] on every side, so a photo at the edge of a
 * place's radius is inside it.
 *
 * ⚠ A box is wider than the circle it holds: it narrows the READ only. Which photo belongs to which
 * place is still decided by [photosTakenAt], by distance.
 */
fun placeAreas(
    matched: List<PhotoPlace>,
    radiusM: Double = DEFAULT_PLACE_RADIUS_M,
    joinM: Double = PLACE_AREA_JOIN_M,
    maxAreas: Int = MAX_PLACE_AREAS,
): List<PlaceArea> {
    if (matched.isEmpty()) return emptyList()
    // Single linkage: a place joins every group it is within [joinM] of, and those groups merge.
    val group = IntArray(matched.size) { it }
    fun root(i: Int): Int { var r = i; while (group[r] != r) r = group[r]; return r }
    for (i in matched.indices) for (j in 0 until i) {
        val a = matched[i]
        val b = matched[j]
        if (distanceMetresE7(a.latE7, a.lngE7, b.latE7, b.lngE7) <= joinM) group[root(i)] = root(j)
    }
    return matched.indices.groupBy(::root).values
        .map { members -> boxAround(members.map { matched[it] }, radiusM) }
        .sortedByDescending { it.places }
        .take(maxAreas)
}

private fun boxAround(places: List<PhotoPlace>, radiusM: Double): PlaceArea {
    val dLatE7 = (radiusM / METRES_PER_DEGREE_LAT * 1e7).toLong() + 1
    val minLat = places.minOf { it.latE7 } - dLatE7
    val maxLat = places.maxOf { it.latE7 } + dLatE7
    // ⚠ A degree of longitude shrinks towards the poles: widen by the box's highest latitude, the
    // narrowest degree, or it would cut off the poleward edge.
    val highest = maxOf(abs(minLat), abs(maxLat)).coerceAtMost(LAT_MAX_E7) / 1e7
    val cosLat = cos(highest * PI / 180.0)
    val minLng0 = places.minOf { it.lngE7 }
    val maxLng0 = places.maxOf { it.lngE7 }
    val dLngE7 = if (cosLat < 0.01) LNG_SPAN_E7 else (radiusM / (METRES_PER_DEGREE_LAT * cosLat) * 1e7).toLong() + 1
    var minLng = minLng0 - dLngE7
    var maxLng = maxLng0 + dLngE7
    // ⚠ Across the antimeridian a box cannot wrap: it takes every longitude instead (wider, never short).
    if (minLng < -LNG_MAX_E7 || maxLng > LNG_MAX_E7) {
        minLng = -LNG_MAX_E7
        maxLng = LNG_MAX_E7
    }
    return PlaceArea(
        minLatE7 = minLat.coerceAtLeast(-LAT_MAX_E7),
        endLatE7 = maxLat.coerceAtMost(LAT_MAX_E7) + 1,
        minLngE7 = minLng,
        endLngE7 = maxLng + 1,
        places = places.size,
    )
}

/**
 * ⚠⚠ From [EARTH_RADIUS_M], the radius [distanceMetresE7] measures with, never a rounder figure: at
 * 111,320 m the box was 28 cm short of the circle, and a photo at the edge was filed under the place
 * by Collections but never read by search.
 */
private const val METRES_PER_DEGREE_LAT = EARTH_RADIUS_M * PI / 180.0
private const val LAT_MAX_E7 = 900_000_000L
private const val LNG_MAX_E7 = 1_800_000_000L
private const val LNG_SPAN_E7 = 2 * LNG_MAX_E7

/**
 * Matched places closer than this share one read (`photos-places-map.md` §3.1). ⚠ A guess: a city is a few
 * tens of km across, and a wider box only costs a larger walk, never a wrong answer.
 */
const val PLACE_AREA_JOIN_M = 30_000.0

/**
 * The most separate areas one place search reads. ⚠ Past it, the areas with fewest matched places
 * are not read, and the search says its list may be cut ([PlacePhotos.complete]).
 */
const val MAX_PLACE_AREAS = 6

/**
 * ⚠⚠ The most library pages one place search reads, across all its areas. An area is a box over
 * everything taken in it, not only at the matched places: a city's two stations far apart make a box
 * over the city, and a few hits there would otherwise page through most of the library, per
 * keystroke. Past the budget the search stops and says its list may be cut.
 */
const val PLACE_PAGE_BUDGET = 4

/**
 * The place source's photos: [hits], newest first, and whether they are ALL the photos taken at the
 * matched places. ⚠ [complete] is `false` when there were more than the limit, or when an area or a
 * page was left unread: the list then says it may be cut.
 */
data class PlacePhotos(val hits: List<Pair<Photo, PhotoPlace>>, val complete: Boolean)

/** What the place source had to say about itself, beside its hits. */
sealed interface PlaceSearchStatus {
    /**
     * Some of the user's places matched. [names] are their labels; [cut] when the photos taken there
     * were not all read ([PlacePhotos.complete]).
     */
    data class Matched(val names: List<String>, val cut: Boolean = false) : PlaceSearchStatus

    /** ⚠⚠ The user has places and none is called [query]'s name (PM-D3). Never "nothing matched". */
    data class NoSuchPlace(val query: PlaceQuery) : PlaceSearchStatus

    /**
     * ⚠⚠ The user has no named places at all: they come from Timeline (`photos-app.md` §13.2), so a
     * Photos-only user is here. Said, with why.
     */
    data class NoPlaces(val query: PlaceQuery) : PlaceSearchStatus
}
