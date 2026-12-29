package org.tenshu.country

import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The bundled table against the unsimplified Natural Earth 10m one, at the points simplification
 * hurts most ([ReferencePoints]). This is what holds the generator's two tolerances: with the
 * coasts' 0.02 degree for land borders too, about a third of the border points go wrong. And it
 * holds the shore distance for small islands: without it, about one in six of their points is
 * "at sea" (the coasts are simplified to 2 km, the islands are under 20 km across).
 */
class ReferencePointsTest {
    private val lookup = CountryLookup.default

    private fun wrong(points: List<Triple<Int, Int, String>>, shore: Int): List<String> =
        points.mapNotNull { (la, ln, c) ->
            val got = lookup.countryAt(la, ln, shore)?.alpha2
            if (got == c) null else "$la $ln: $c, got $got"
        }

    @Test fun nearLandBordersTheSimplifiedTableAgrees() {
        val wrong = wrong(ReferencePoints.nearLandBorders, 0)
        println("near land borders: ${wrong.size} of ${ReferencePoints.nearLandBorders.size} wrong")
        assertTrue(wrong.size <= ReferencePoints.nearLandBorders.size / 100, wrong.joinToString("\n"))
    }

    @Test fun smallIslandsAndMicrostatesKeepTheirShape() {
        val wrong = wrong(ReferencePoints.insideSmallPolygons, CountryLookup.DEFAULT_SHORE_METRES)
        println("inside small polygons: ${wrong.size} of ${ReferencePoints.insideSmallPolygons.size} wrong")
        assertTrue(wrong.size <= ReferencePoints.insideSmallPolygons.size / 100, wrong.joinToString("\n"))
    }
}
