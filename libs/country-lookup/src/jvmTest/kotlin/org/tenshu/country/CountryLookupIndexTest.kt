package org.tenshu.country

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The band index against a brute-force point-in-polygon over every ring, and the half-open edge
 * rule against the "one country at most" property it exists for.
 */
class CountryLookupIndexTest {
    private val data = decodeCountryData(CountryLookup.bundledBytes())
    private val lookup = CountryLookup(data)
    private val scale = (10_000_000 / data.unitsPerDegree).toLong()

    /** Per polygon: min x, min y, max x, max y in E7, a filter that cannot change the answer. */
    private val bounds = data.polygonRings.map { rings ->
        val xs = rings.flatMap { r -> r.filterIndexed { i, _ -> i % 2 == 0 }.toList() }
        val ys = rings.flatMap { r -> r.filterIndexed { i, _ -> i % 2 == 1 }.toList() }
        longArrayOf(xs.min() * scale, ys.min() * scale, xs.max() * scale, ys.max() * scale)
    }

    /** Every polygon that contains the point, by testing all its rings with no index. */
    private fun bruteForce(latE7: Int, lngE7: Int): List<Int> {
        val py = latE7.toLong(); val px = lngE7.toLong()
        val hits = ArrayList<Int>()
        for ((p, rings) in data.polygonRings.withIndex()) {
            val b = bounds[p]
            if (px < b[0] || py < b[1] || px > b[2] || py > b[3]) continue
            var inside = false
            for (ring in rings) {
                val n = ring.size / 2
                for (i in 0 until n) {
                    val j = (i + 1) % n
                    if (crossesEast(px, py, ring[2 * i] * scale, ring[2 * i + 1] * scale, ring[2 * j] * scale, ring[2 * j + 1] * scale)) {
                        inside = !inside
                    }
                }
            }
            if (inside) hits.add(p)
        }
        return hits
    }

    /** Points near land, where the index has work to do: jittered around random vertices. */
    private fun nearBorderPoints(n: Int, seed: Int): List<Pair<Int, Int>> {
        val rnd = Random(seed)
        val scale = scale.toInt()
        val all = data.polygonRings.flatten()
        return List(n) {
            val ring = all[rnd.nextInt(all.size)]
            val v = rnd.nextInt(ring.size / 2)
            val lat = (ring[2 * v + 1] * scale + rnd.nextInt(-2_000_000, 2_000_000)).coerceIn(-900_000_000, 900_000_000)
            val lng = (ring[2 * v] * scale + rnd.nextInt(-2_000_000, 2_000_000)).coerceIn(-1_800_000_000, 1_800_000_000)
            lat to lng
        }
    }

    @Test fun theIndexAgreesWithBruteForce() {
        val rnd = Random(7)
        val points = nearBorderPoints(3_000, 1) + List(1_000) {
            rnd.nextInt(-900_000_000, 900_000_000) to rnd.nextInt(-1_800_000_000, 1_800_000_000)
        }
        for ((lat, lng) in points) {
            val expected = bruteForce(lat, lng).firstOrNull()?.let { data.codes[data.polygonCountry[it]] }
                ?.takeIf { it != NO_STATE_CODE }
            assertEquals(expected, lookup.countryAt(lat, lng, shoreMetres = 0)?.alpha2, "at $lat, $lng")
        }
    }

    /**
     * Two neighbours share their border exactly (one arc, one set of vertices), so no point should
     * be inside both. Points placed exactly on shared vertices and on the midpoints of shared
     * edges are where a non-half-open rule would count both.
     */
    @Test fun noPointIsInTwoCountries() {
        val scale = scale.toInt()
        val seen = HashMap<Long, Int>()
        val shared = ArrayList<Pair<Int, Int>>()
        for (rings in data.polygonRings) for (ring in rings) for (i in 0 until ring.size / 2) {
            val key = (ring[2 * i].toLong() shl 32) or (ring[2 * i + 1].toLong() and 0xFFFFFFFF)
            if (seen.merge(key, 1, Int::plus) == 2) shared.add(ring[2 * i + 1] * scale to ring[2 * i] * scale)
        }
        assertTrue(shared.size > 1_000, "only ${shared.size} shared vertices")
        val rnd = Random(3)
        var tested = 0
        for ((lat, lng) in shared.shuffled(rnd).take(4_000)) {
            for ((dLat, dLng) in listOf(0 to 0, 0 to 1, 1 to 0, -1 to -1)) {
                val hits = bruteForce(lat + dLat, lng + dLng).map { data.codes[data.polygonCountry[it]] }.toSet()
                assertTrue(hits.size <= 1, "at ${lat + dLat}, ${lng + dLng} in $hits")
                tested++
            }
        }
        assertTrue(tested > 0)
    }
}
