package org.tenshu.country

import kotlin.io.encoding.Base64

/** An ISO 3166-1 alpha-2 code, upper case: `PT`, `DE`. Kosovo is `XK`, as Natural Earth has it. */
@kotlin.jvm.JvmInline
value class CountryCode(val alpha2: String) {
    override fun toString(): String = alpha2
}

/**
 * One part of a country's area: the box around one of its polygons (a mainland, an island), in
 * degrees × 10^7, inclusive. ⚠ A box, wider than the land: it narrows a read, it never decides.
 */
data class CountryBounds(val minLatE7: Int, val maxLatE7: Int, val minLngE7: Int, val maxLngE7: Int)

/**
 * Which country a coordinate is in, and which countries a word names: offline, from bundled
 * borders (`docs/proposals/photos-places-map.md` PM-D1 step 2). Never asks a geocoder (PM-D2).
 *
 * [countryAt] is a point-in-polygon test against the borders, found through a latitude-band
 * index. ⚠ The borders are Natural Earth's 1:10m map, simplified: land borders to about 100 m,
 * coasts to about 2 km. A point within a few hundred metres of a land border can be given the
 * neighbour; one near a coast is kept on land by the shore distance. The doc's as-built section
 * has the measured error.
 *
 * Thread-safe once built; [default] is built on first use (tens of milliseconds, see the doc).
 */
class CountryLookup internal constructor(data: CountryData) {

    /** Per country index its code, or null for land no state is given ([NO_STATE_CODE]). */
    private val codes: Array<CountryCode?> =
        Array(data.codes.size) { i -> data.codes[i].takeIf { it != NO_STATE_CODE }?.let(::CountryCode) }
    private val unitScale: Long = (10_000_000 / data.unitsPerDegree).toLong()
    private val bandCount: Int
    private val bandHeightE7: Long = BAND_HEIGHT_E7

    // Per band, its groups: [bandStart[b], bandStart[b+1]). A group is one polygon's edges that
    // can cross a horizontal line inside that band.
    private val bandStart: IntArray
    private val groupPolygon: IntArray
    private val groupMinX: IntArray
    private val groupMaxX: IntArray
    private val groupEdgeStart: IntArray

    // Edges, contiguous per group, in vertex units: [groupEdgeStart[g], groupEdgeStart[g+1]).
    private val ex0: IntArray
    private val ey0: IntArray
    private val ex1: IntArray
    private val ey1: IntArray
    private val polygonCountry: IntArray = data.polygonCountry

    private val byName: Map<String, Set<CountryCode>>
    private val namesByCode: Map<CountryCode, List<String>>
    private val languages: List<String> = data.languages
    private val nameByLanguage: Map<CountryCode, IntArray>
    private val boundsByCode: Map<CountryCode, List<CountryBounds>>
    private val fold: Map<String, String> = data.fold

    /** Counts that the measurements in the doc quote. */
    val polygonCount: Int get() = polygonCountry.size
    val edgeCount: Int
    val indexedEdgeCount: Int get() = ex0.size

    init {
        bandCount = ((1_800_000_000L + bandHeightE7 - 1) / bandHeightE7).toInt()
        // Pass 1: every edge, with the bands its y-range covers. Primitive arrays, not an object
        // per edge: there are about 200 000, and the load is on a cold path.
        val total = data.polygonRings.sumOf { rings -> rings.sumOf { it.size / 2 } }
        val poly = IntArray(total); val x0s = IntArray(total); val y0s = IntArray(total)
        val x1s = IntArray(total); val y1s = IntArray(total); val b0s = IntArray(total); val b1s = IntArray(total)
        var count = 0
        for ((p, rings) in data.polygonRings.withIndex()) {
            for (ring in rings) {
                val n = ring.size / 2
                for (i in 0 until n) {
                    val j = if (i + 1 == n) 0 else i + 1
                    val y0 = ring[2 * i + 1]; val y1 = ring[2 * j + 1]
                    // The edge answers for lat in [minY, maxY): bands of minY .. maxY - 1 unit.
                    // A horizontal edge never crosses a ray but is kept for the shore distance.
                    val lo = band(minOf(y0, y1).toLong() * unitScale)
                    poly[count] = p
                    x0s[count] = ring[2 * i]; y0s[count] = y0; x1s[count] = ring[2 * j]; y1s[count] = y1
                    b0s[count] = lo; b1s[count] = maxOf(lo, band(maxOf(y0, y1).toLong() * unitScale - 1))
                    count++
                }
            }
        }
        edgeCount = count
        // Pass 2: bucket by band (a counting sort), then group by polygon within a band.
        val perBand = IntArray(bandCount + 1)
        for (e in 0 until count) for (b in b0s[e]..b1s[e]) perBand[b + 1]++
        for (b in 0 until bandCount) perBand[b + 1] += perBand[b]
        val entries = perBand[bandCount]
        val slot = perBand.copyOf()
        val order = IntArray(entries)
        for (e in 0 until count) for (b in b0s[e]..b1s[e]) order[slot[b]++] = e

        val gPoly = IntList(); val gMin = IntList(); val gMax = IntList(); val gStart = IntList()
        ex0 = IntArray(entries); ey0 = IntArray(entries); ex1 = IntArray(entries); ey1 = IntArray(entries)
        bandStart = IntArray(bandCount + 1)
        for (b in 0 until bandCount) {
            bandStart[b] = gPoly.size
            // Edges arrive in polygon order already: pass 1 walks polygons in order.
            var k = perBand[b]
            val end = perBand[b + 1]
            while (k < end) {
                val p = poly[order[k]]
                gPoly.add(p); gStart.add(k)
                var mn = Int.MAX_VALUE; var mx = Int.MIN_VALUE
                while (k < end && poly[order[k]] == p) {
                    val e = order[k]
                    ex0[k] = x0s[e]; ey0[k] = y0s[e]; ex1[k] = x1s[e]; ey1[k] = y1s[e]
                    mn = minOf(mn, x0s[e], x1s[e]); mx = maxOf(mx, x0s[e], x1s[e])
                    k++
                }
                gMin.add(mn); gMax.add(mx)
            }
        }
        bandStart[bandCount] = gPoly.size
        gStart.add(entries)
        groupPolygon = gPoly.toIntArray(); groupMinX = gMin.toIntArray(); groupMaxX = gMax.toIntArray()
        groupEdgeStart = gStart.toIntArray()

        val nameMap = HashMap<String, MutableSet<CountryCode>>()
        val namesOut = HashMap<CountryCode, List<String>>()
        for ((i, names) in data.names.withIndex()) {
            val code = codes[i] ?: continue
            namesOut[code] = names
            for (n in names) {
                val key = foldName(n)
                if (key.isNotEmpty()) nameMap.getOrPut(key) { LinkedHashSet() }.add(code)
            }
        }
        byName = nameMap
        namesByCode = namesOut
        nameByLanguage = data.codes.indices.mapNotNull { i -> codes[i]?.let { it to data.nameByLanguage[i] } }.toMap()

        val boxes = HashMap<CountryCode, MutableList<CountryBounds>>()
        for ((p, rings) in data.polygonRings.withIndex()) {
            val code = codes[polygonCountry[p]] ?: continue
            var minX = Int.MAX_VALUE; var maxX = Int.MIN_VALUE; var minY = Int.MAX_VALUE; var maxY = Int.MIN_VALUE
            for (ring in rings) {
                for (i in 0 until ring.size / 2) {
                    minX = minOf(minX, ring[2 * i]); maxX = maxOf(maxX, ring[2 * i])
                    minY = minOf(minY, ring[2 * i + 1]); maxY = maxOf(maxY, ring[2 * i + 1])
                }
            }
            if (minX > maxX) continue
            boxes.getOrPut(code) { ArrayList() } += CountryBounds(
                minLatE7 = (minY * unitScale).toInt(), maxLatE7 = (maxY * unitScale).toInt(),
                minLngE7 = (minX * unitScale).toInt(), maxLngE7 = (maxX * unitScale).toInt(),
            )
        }
        boundsByCode = boxes
    }

    private fun band(yE7: Long): Int =
        ((yE7 + 900_000_000L) / bandHeightE7).toInt().coerceIn(0, bandCount - 1)

    /**
     * The country at [latE7], [lngE7] (degrees × 10^7, as `Photo.latE7` / `lngE7`), or null at sea
     * and in areas no state is given (Bir Tawil, the Spratlys; the doc lists them).
     *
     * The edge rule is a horizontal ray to the east, half-open in latitude, so a point is in
     * exactly one of two neighbours that share a border. Holes (an enclave, a lake) and
     * multi-part countries fall out of the parity count.
     */
    fun countryAt(latE7: Int, lngE7: Int): CountryCode? = countryAt(latE7, lngE7, DEFAULT_SHORE_METRES)

    /**
     * As [countryAt], but a point in no country takes the country of the nearest border within
     * [shoreMetres]: a photo on a beach, a pier or a boat in harbour, and the slack the
     * simplified coastline needs (a coastal town can fall just outside it). 0 turns it off.
     *
     * ⚠ The fallback measures across the antimeridian as if it were not there: a point at sea
     * within [shoreMetres] of ±180 sees only the coast on its own side.
     */
    fun countryAt(latE7: Int, lngE7: Int, shoreMetres: Int): CountryCode? {
        // ⚠ Land no state is given answers null here, and must not reach the shore fallback, which
        // would hand it to a neighbour: Bir Tawil answered Egypt (found in review).
        val polygon = insidePolygon(latE7, lngE7)
        if (polygon >= 0) return codes[polygonCountry[polygon]]
        return if (shoreMetres > 0) nearest(latE7, lngE7, shoreMetres) else null
    }

    /** The polygon containing the point, or -1. */
    private fun insidePolygon(latE7: Int, lngE7: Int): Int {
        val py = latE7.toLong()
        // ⚠ +180 and -180 are one meridian, but the east ray from +180 finds nothing: a point there
        // would be outside every country (Taveuni, Wrangel Island). Ask at -180 instead.
        val px = if (lngE7 >= MAX_LNG_E7) -MAX_LNG_E7.toLong() else lngE7.toLong()
        val b = band(py)
        for (g in bandStart[b] until bandStart[b + 1]) {
            // A point west or east of every edge this polygon has in the band: the line through it
            // crosses the polygon an even number of times east of it. Outside.
            if (px < groupMinX[g] * unitScale || px > groupMaxX[g] * unitScale) continue
            var inside = false
            for (e in groupEdgeStart[g] until groupEdgeStart[g + 1]) {
                if (crossesEast(px, py, ex0[e] * unitScale, ey0[e] * unitScale, ex1[e] * unitScale, ey1[e] * unitScale)) {
                    inside = !inside
                }
            }
            if (inside) return groupPolygon[g]
        }
        return -1
    }

    /** The country of the nearest edge within [metres], in a local equirectangular projection. */
    private fun nearest(latE7: Int, lngE7: Int, metres: Int): CountryCode? {
        val lat = latE7 / 1e7
        val lng = lngE7 / 1e7
        val rLat = metres / METRES_PER_DEGREE
        val cos = kotlin.math.cos(lat * kotlin.math.PI / 180).coerceAtLeast(0.01)
        val rLng = (rLat / cos).coerceAtMost(360.0)
        val unit = unitScale / 1e7 // degrees per vertex unit
        var best = rLat * rLat // in squared north-south degrees
        var bestPoly = -1
        val b0 = band(((lat - rLat) * 1e7).toLong())
        val b1 = band(((lat + rLat) * 1e7).toLong())
        for (b in b0..b1) {
            for (g in bandStart[b] until bandStart[b + 1]) {
                if (lng < groupMinX[g] * unit - rLng || lng > groupMaxX[g] * unit + rLng) continue
                for (e in groupEdgeStart[g] until groupEdgeStart[g + 1]) {
                    val ax = (ex0[e] * unit - lng) * cos
                    val ay = ey0[e] * unit - lat
                    val bx = (ex1[e] * unit - lng) * cos
                    val by = ey1[e] * unit - lat
                    val d = segmentDistanceSq(ax, ay, bx, by)
                    if (d < best) { best = d; bestPoly = groupPolygon[g] }
                }
            }
        }
        return if (bestPoly < 0) null else codes[polygonCountry[bestPoly]]
    }

    /**
     * The countries a search text names, matched against every name the dataset gives a country
     * in any of its languages: whole names, any case, accents ignored ("portugal", "Österreich",
     * "osterreich", "Deutschland", "Allemagne"). Empty when none matches (PM-D3: the caller says
     * so; it is not "no photos").
     */
    fun countriesNamed(text: String): Set<CountryCode> = byName[foldName(text)].orEmpty()

    /**
     * Every name [code] is found by, English first: the dataset's, then the generator's aliases
     * ("UK", "Holland"). Empty for an unknown code. ⚠ Unlabelled; to show a name, [nameIn].
     */
    fun namesOf(code: CountryCode): List<String> = namesByCode[code].orEmpty()

    /** The language tags [nameIn] knows: `en`, `de`, `zh`, `zh-Hant`, … (Natural Earth's 26). */
    val nameLanguages: List<String> get() = languages

    /**
     * [code]'s name in [language], a BCP 47 tag or its language part (`de`, `de-AT`, `pt_BR`,
     * `zh-Hant-TW`), else in English, else its first name. `null` only for an unknown code.
     *
     * Chinese: a tag naming the traditional script (`Hant`) or Taiwan, Hong Kong or Macau gets
     * `zh-Hant`; any other `zh` gets the simplified name. ⚠ Never an alias: those are search words,
     * not names ("in UK" is not how anyone writes it).
     */
    fun nameIn(code: CountryCode, language: String): String? {
        val names = namesByCode[code] ?: return null
        val column = nameByLanguage[code] ?: return names.firstOrNull()
        fun at(tag: String): String? {
            val l = languages.indexOf(tag)
            return if (l < 0 || column[l] < 0) null else names[column[l]]
        }
        val parts = language.replace('_', '-').lowercase().split('-').filter { it.isNotEmpty() }
        val primary = parts.firstOrNull().orEmpty()
        val wanted = if (primary == "zh" && parts.drop(1).any { it == "hant" || it == "tw" || it == "hk" || it == "mo" }) "zh-hant" else primary
        val tag = languages.firstOrNull { it.lowercase() == wanted }
        return tag?.let(::at) ?: at(ENGLISH) ?: names.firstOrNull()
    }

    /**
     * The boxes around [code]'s land, one per polygon: a mainland, each island, each exclave.
     * Empty for an unknown code. ⚠ Natural Earth cuts land at the antimeridian, so no box wraps.
     */
    fun boundsOf(code: CountryCode): List<CountryBounds> = boundsByCode[code].orEmpty()

    /** Every country with borders in the table. */
    val countries: List<CountryCode> get() = codes.filterNotNull()

    /**
     * The fold both sides of a name match go through: lower case, combining diacritics dropped, Latin,
     * Greek and Cyrillic letters with marks mapped to their base (the table is generated from Unicode's decompositions), and
     * everything that is not a letter or digit one space.
     */
    fun foldName(text: String): String {
        val sb = StringBuilder(text.length)
        var space = false
        for (ch in text) {
            // ⚠ Combining diacritics only, never every mark: Indic vowel signs are marks too, and
            // dropping them made Togo and Tonga one word in Hindi (found in review).
            if (isCombiningDiacritic(ch)) continue
            // Any other mark (a vowel sign, an anusvara) is part of its word, not a word break.
            if (!ch.isLetterOrDigit() && !ch.isMark()) {
                space = sb.isNotEmpty()
                continue
            }
            val s = ch.toString()
            val folded = fold[s] ?: fold[s.lowercase()] ?: s.lowercase()
            if (space) { sb.append(' '); space = false }
            sb.append(folded)
        }
        return sb.toString()
    }

    private fun Char.isMark(): Boolean =
        category == CharCategory.NON_SPACING_MARK || category == CharCategory.COMBINING_SPACING_MARK ||
            category == CharCategory.ENCLOSING_MARK

    private fun isCombiningDiacritic(ch: Char): Boolean {
        val c = ch.code
        return c in 0x0300..0x036F || c in 0x1AB0..0x1AFF || c in 0x1DC0..0x1DFF ||
            c in 0x20D0..0x20FF || c in 0xFE20..0xFE2F
    }

    companion object {
        /** 0.1 degree. */
        internal const val BAND_HEIGHT_E7 = 1_000_000L

        /** 180 degrees, the antimeridian. */
        private const val MAX_LNG_E7 = 1_800_000_000

        /**
         * How far off the drawn coast a point still takes the coast's country. The generator
         * simplifies coasts to 0.02 degree (at most 2.2 km north-south), so a coastal town needs
         * this to stay on land; a beach, a pier or a boat in harbour gets it too.
         */
        const val DEFAULT_SHORE_METRES: Int = 3_000

        private const val METRES_PER_DEGREE = 111_195.0

        private const val ENGLISH = "en"

        /** The bundled table, built on first use. */
        val default: CountryLookup by lazy { fromBytes(bundledBytes()) }

        internal fun fromBytes(bytes: ByteArray): CountryLookup = CountryLookup(decodeCountryData(bytes))

        internal fun bundledBytes(): ByteArray {
            val text = CountryDataBlob.base64Chunks().joinToString("")
            val bytes = Base64.decode(text)
            check(bytes.size == CountryDataBlob.SIZE) { "country table is ${bytes.size} bytes, expected ${CountryDataBlob.SIZE}" }
            return bytes
        }
    }
}

/**
 * Whether the edge (x0, y0)–(x1, y1) crosses the horizontal ray going east from (px, py).
 * Half-open in y (an edge owns its lower end, not its upper), so a ray through a vertex counts
 * once; exact in Long arithmetic, so a point on a shared border lands on one side, the same one
 * from both polygons.
 */
internal fun crossesEast(px: Long, py: Long, x0: Long, y0: Long, x1: Long, y1: Long): Boolean {
    if ((y0 > py) == (y1 > py)) return false
    if (px < x0 && px < x1) return true
    if (px >= x0 && px >= x1) return false
    // The crossing's x is x0 + (py - y0) * (x1 - x0) / (y1 - y0); is px left of it?
    // Here px lies between x0 and x1, so every factor is at most the edge's own extent.
    val lhs = (px - x0) * (y1 - y0)
    val rhs = (py - y0) * (x1 - x0)
    return if (y1 > y0) lhs < rhs else lhs > rhs
}

/** Squared distance from the origin to the segment (ax, ay)–(bx, by). */
private fun segmentDistanceSq(ax: Double, ay: Double, bx: Double, by: Double): Double {
    val dx = bx - ax
    val dy = by - ay
    val len = dx * dx + dy * dy
    val t = if (len == 0.0) 0.0 else (-(ax * dx + ay * dy) / len).coerceIn(0.0, 1.0)
    val x = ax + t * dx
    val y = ay + t * dy
    return x * x + y * y
}
