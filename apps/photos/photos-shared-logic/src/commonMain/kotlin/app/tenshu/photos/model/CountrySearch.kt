package app.tenshu.photos.model

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import org.tenshu.country.CountryBounds
import org.tenshu.country.CountryCode
import org.tenshu.country.CountryLookup

/**
 * Search by country, offline (`photos-places-map.md` PS-2, PM-D1 step 2): the query read as a
 * country's name (`countriesNamed`, every name in Natural Earth's 26 languages and the generator's
 * aliases), then the photos whose coordinate `countryAt` puts in one of those countries. No index,
 * no model and never the online geocoder (PM-D2), so every platform, and a Photos-only user too.
 */

/**
 * The bundled border table, loaded once, off the main thread (§3.2.5: tens of milliseconds and a few
 * MB of index). ⚠⚠ [warm] is called when search OPENS, so the first keystroke never pays the load;
 * a query that arrives while it is still loading waits for it, bounded like any source.
 *
 * [load] and [dispatcher] are open to a test; the app shares [Bundled], the bundled table loaded on
 * [Dispatchers.Default], so a second Search screen finds it built.
 */
class CountryTable(
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val load: () -> CountryLookup = { CountryLookup.default },
) {
    /** The table once built. ⚠ Kept here, not as a `Deferred`: a load belongs to the screen that started it. */
    @kotlin.concurrent.Volatile
    private var table: CountryLookup? = null

    /**
     * The table: at once when it is built, else a load started in [scope] on [dispatcher]. `null` from
     * the result when the table could not be built: the source could not look.
     */
    fun warm(scope: CoroutineScope): Deferred<CountryLookup?> {
        table?.let { return CompletableDeferred(it) }
        return scope.async(dispatcher) {
            try {
                load().also { table = it }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                println("CountryTable -> the country table could not be loaded: $t")
                null
            }
        }
    }

    /** Builds the table here and now, on the caller's thread. ⚠ For a test's setup, never the app. */
    fun loadNow(): CountryLookup = table ?: load().also { table = it }

    companion object {
        /** The bundled table, shared by every Search screen. */
        val Bundled: CountryTable = CountryTable()
    }
}

/**
 * The countries [query] names, as ISO 3166-1 alpha-2 codes in a stable order. Empty when it names none.
 *
 * - A leading article is skipped when the whole query names nothing: "the Netherlands", "in der
 *   Schweiz", as the app's own badge writes them; German's dative plural too ("in den Niederlanden").
 * - ⚠ A bare query shorter than [MIN_BARE_COUNTRY_NAME] letters names a country only when written in
 *   capitals ("UK", "USA"): the table holds 26 languages, and short words in them are everyday words in
 *   another ("man", "y", "bi"). With an anchor ("in man") the user said it is a place, so it stands.
 */
fun countriesNamed(lookup: CountryLookup, query: PlaceQuery): List<String> {
    val short = !query.anchored &&
        lookup.foldName(query.name).length < MIN_BARE_COUNTRY_NAME &&
        query.name != query.name.uppercase()
    if (short) return emptyList()
    return namedWithArticle(lookup, query.words).map { it.alpha2 }.sorted()
}

private fun namedWithArticle(lookup: CountryLookup, words: List<String>): Set<CountryCode> {
    lookup.countriesNamed(words.joinToString(" ")).let { if (it.isNotEmpty()) return it }
    val article = words.firstOrNull()?.lowercase() ?: return emptySet()
    if (words.size < 2 || article !in COUNTRY_ARTICLES) return emptySet()
    val rest = words.drop(1).joinToString(" ")
    lookup.countriesNamed(rest).let { if (it.isNotEmpty()) return it }
    // "in den Niederlanden", "in den Vereinigten Staaten": only the last word carries the dative's n.
    return if (article == "den" && rest.endsWith("n", ignoreCase = true)) lookup.countriesNamed(rest.dropLast(1)) else emptySet()
}

/** The articles a country's name may follow ("the Netherlands", "der Schweiz", "den Niederlanden"). */
private val COUNTRY_ARTICLES = setOf("the", "der", "die", "das", "den", "dem")

/** Letters a bare (unanchored) lower-case query needs to name a country: see [countriesNamed]. */
const val MIN_BARE_COUNTRY_NAME = 4

/**
 * The boxes to read for [codes], at most [maxAreas], the largest first.
 *
 * One box per part of a country (a mainland, an island group), and parts within [joinDeg] of each
 * other share one: Portugal is its mainland, Madeira and the Azores, three small reads over land and
 * sea rather than one across the Atlantic, and Greece's islands are one read with its mainland, not
 * hundreds. The largest box first: it is the mainland, where most photos taken in a country are.
 *
 * ⚠ A box is wider than the land it holds and takes in its neighbours' edges: it narrows the READ only.
 * Which country a photo was taken in is still decided by `countryAt`, by its borders.
 */
fun countryAreas(
    bounds: List<CountryBounds>,
    joinDeg: Double = COUNTRY_AREA_JOIN_DEG,
    maxAreas: Int = Int.MAX_VALUE,
    shoreMetres: Int = CountryLookup.DEFAULT_SHORE_METRES,
): List<PlaceArea> {
    if (bounds.isEmpty()) return emptyList()
    val join = (joinDeg * 1e7).toLong()
    var boxes = bounds.map { padded(it, shoreMetres) }
    // ⚠ Merged until no two boxes are near: a merged box can reach one neither part did.
    while (true) {
        val group = IntArray(boxes.size) { it }
        fun root(i: Int): Int { var r = i; while (group[r] != r) r = group[r]; return r }
        var merged = false
        for (i in boxes.indices) for (j in 0 until i) {
            if (root(i) != root(j) && boxes[i].near(boxes[j], join)) { group[root(i)] = root(j); merged = true }
        }
        if (!merged) break
        boxes = boxes.indices.groupBy(::root).values.map { members -> members.map { boxes[it] }.reduce(Box::plus) }
    }
    return boxes
        .sortedByDescending { it.size }
        .take(maxAreas)
        .map {
            // Half-open, as `inRange` reads it.
            PlaceArea(minLatE7 = it.minLat, endLatE7 = it.maxLat + 1, minLngE7 = it.minLng, endLngE7 = it.maxLng + 1, places = it.parts)
        }
}

/**
 * [b] grown by [shoreMetres] on every side. ⚠⚠ `countryAt` puts a point up to that far off the drawn
 * coast in the country, so a box of the land alone would never read Cabo da Roca or Nordkapp, which it
 * then calls Portugal and Norway. Longitude grows by the box's highest latitude, where a degree is
 * shortest; clamped to the globe, never wrapped.
 */
private fun padded(b: CountryBounds, shoreMetres: Int): Box {
    val dLatDeg = shoreMetres / METRES_PER_DEGREE_LAT
    val highestLat = maxOf(kotlin.math.abs(b.minLatE7), kotlin.math.abs(b.maxLatE7)) / 1e7
    val cos = kotlin.math.cos(minOf(highestLat + dLatDeg, MAX_PAD_LAT) * kotlin.math.PI / 180)
    val dLat = (dLatDeg * 1e7).toLong()
    val dLng = (dLatDeg / cos * 1e7).toLong()
    return Box(
        minLat = maxOf(b.minLatE7 - dLat, -900_000_000L),
        maxLat = minOf(b.maxLatE7 + dLat, 900_000_000L),
        minLng = maxOf(b.minLngE7 - dLng, -1_800_000_000L),
        maxLng = minOf(b.maxLngE7 + dLng, 1_800_000_000L),
        parts = 1,
    )
}

private const val METRES_PER_DEGREE_LAT = 111_320.0

/** Past this the longitude pad is not computed by latitude: near a pole it would grow without bound. */
private const val MAX_PAD_LAT = 85.0

private data class Box(val minLat: Long, val maxLat: Long, val minLng: Long, val maxLng: Long, val parts: Int) {
    /** In square degrees × 10^14: only compared. */
    val size: Double get() = (maxLat - minLat + 1).toDouble() * (maxLng - minLng + 1).toDouble()

    fun near(o: Box, join: Long): Boolean =
        minLat - join <= o.maxLat && o.minLat - join <= maxLat && minLng - join <= o.maxLng && o.minLng - join <= maxLng

    operator fun plus(o: Box) =
        Box(minOf(minLat, o.minLat), maxOf(maxLat, o.maxLat), minOf(minLng, o.minLng), maxOf(maxLng, o.maxLng), parts + o.parts)
}

/**
 * The photos among [photos] taken in one of [codes], each with its country, newest first.
 * ⚠ A photo with no coordinate is in no country.
 */
fun photosTakenIn(photos: List<Photo>, codes: Set<String>, lookup: CountryLookup): List<Pair<Photo, String>> {
    if (codes.isEmpty()) return emptyList()
    return photos
        .mapNotNull { photo ->
            val lat = photo.latE7 ?: return@mapNotNull null
            val lng = photo.lngE7 ?: return@mapNotNull null
            val code = lookup.countryAt(lat.toInt(), lng.toInt())?.alpha2 ?: return@mapNotNull null
            if (code in codes) photo to code else null
        }
        .distinctBy { it.first.path }
        .sortedByDescending { it.first.capturedAtMs }
}

/**
 * Parts of one country closer than this (in degrees, about 110 km) share one read. ⚠ A guess, like
 * PS-1's join: a wider box costs a larger walk, never a wrong answer.
 */
const val COUNTRY_AREA_JOIN_DEG = 1.0

/**
 * Areas one country search reads at most. ⚠ The United States is 13 parts at the 1° join, New Zealand
 * 8; small parts cost only the photos in them (the read's budget counts photos), so this bounds
 * requests, not volume.
 */
const val MAX_COUNTRY_AREAS = 16

/**
 * The country source's photos: [hits] (each with its ISO code), newest first, and whether they are ALL
 * the photos taken in the countries asked. ⚠ [complete] is `false` past the limit, or with an area or a
 * page left unread: the list then says it may be cut.
 */
data class CountryPhotos(val hits: List<Pair<Photo, String>>, val complete: Boolean)

/** What the country source had to say about itself, beside its hits. */
sealed interface CountrySearchStatus {
    /**
     * The query names [codes] (ISO 3166-1 alpha-2), and [names] are their names in English, for the
     * notes. [cut] when the photos taken there were not all read ([CountryPhotos.complete]).
     */
    data class Matched(val codes: List<String>, val names: List<String>, val cut: Boolean = false) : CountrySearchStatus

    /**
     * ⚠ The query names no country. Never said on its own: PM-D3's line is the place source's, and
     * this only changes its words ("No place or country called …").
     */
    data class NoSuchCountry(val query: PlaceQuery) : CountrySearchStatus
}
