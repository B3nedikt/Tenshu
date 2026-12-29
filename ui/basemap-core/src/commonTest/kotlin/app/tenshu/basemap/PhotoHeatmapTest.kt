package app.tenshu.basemap

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The photo places map's heat map (`photos-places-map.md` PM-1): binning, weighting and style. */
class PhotoHeatmapTest {

    private val palette = mapPalette(dark = false)
    private val tileUrl = "pmtiles://file:///data/region.pmtiles"

    // --- heatWeight ---------------------------------------------------------------------------

    @Test
    fun aCellWithNoPhotosHasNoWeight() {
        assertEquals(0.0, heatWeight(0))
        assertEquals(0.0, heatWeight(-3))
    }

    @Test
    fun weightGrowsWithCountAndSaturates() {
        val one = heatWeight(1)
        val ten = heatWeight(10)
        assertTrue(one > 0.0 && one < ten && ten < 1.0, "1=$one 10=$ten")
        assertEquals(1.0, heatWeight(HEAT_SATURATION_COUNT))
        assertEquals(1.0, heatWeight(5_000), "home must not out-glow full weight")
    }

    @Test
    fun weightIsLogarithmicSoATripIsNotDrownedOutByHome() {
        // Forty photos on a trip glow at least 85 % as bright as home's thousands.
        assertTrue(heatWeight(40) >= 0.85, "weight(40) = ${heatWeight(40)}")
    }

    @Test
    fun aSaturationBelowOneMakesEveryOccupiedCellFull() {
        assertEquals(1.0, heatWeight(1, saturation = 0))
    }

    // --- binHeatPoints ------------------------------------------------------------------------

    @Test
    fun photosInOneCellBecomeOnePointAtTheirMean() {
        val heat = binHeatPoints(
            listOf(BasemapCoord(43.77001, 11.25501), BasemapCoord(43.77003, 11.25509)),
        )
        assertEquals(1, heat.size)
        assertEquals(43.77002, heat.single().latitude, 1e-9)
        assertEquals(11.25505, heat.single().longitude, 1e-9)
        assertEquals(heatWeight(2), heat.single().weight)
    }

    @Test
    fun photosInDifferentCellsStaySeparate() {
        val heat = binHeatPoints(listOf(BasemapCoord(43.77, 11.25), BasemapCoord(41.90, 12.49)))
        assertEquals(2, heat.size)
        assertTrue(heat.all { it.weight == heatWeight(1) })
    }

    @Test
    fun negativeCoordinatesBinWithoutFoldingOntoTheEquatorOrPrimeMeridian() {
        // floor, not truncation: -0.00001 and +0.00001 are different cells.
        val heat = binHeatPoints(listOf(BasemapCoord(-0.00001, -0.00001), BasemapCoord(0.00001, 0.00001)))
        assertEquals(2, heat.size)
    }

    @Test
    fun corruptCoordinatesAreDropped() {
        val heat = binHeatPoints(
            listOf(
                BasemapCoord(Double.NaN, 11.0),
                BasemapCoord(43.0, Double.POSITIVE_INFINITY),
                BasemapCoord(91.0, 11.0),
                BasemapCoord(43.0, 181.0),
                BasemapCoord(43.0, 11.0),
            ),
        )
        assertEquals(listOf(43.0), heat.map { it.latitude })
    }

    @Test
    fun theSameLibraryInAnyOrderBinsToTheSameList() {
        val a = listOf(BasemapCoord(43.77, 11.25), BasemapCoord(41.90, 12.49), BasemapCoord(48.13, 11.57))
        assertEquals(binHeatPoints(a), binHeatPoints(a.reversed()))
    }

    @Test
    fun nothingToBinIsAnEmptyHeatMap() {
        assertEquals(emptyList(), binHeatPoints(emptyList()))
    }

    @Test
    fun aNonPositiveCellSizeIsRefused() {
        assertFailsWith<IllegalArgumentException> { binHeatPoints(emptyList(), cellDegrees = 0.0) }
    }

    // --- the style ----------------------------------------------------------------------------

    private fun style(heat: List<HeatPoint> = listOf(HeatPoint(43.77, 11.25, 0.5))): JsonObject =
        photoHeatmapStyle(palette, tileUrl, heat, "#336699")

    private fun JsonObject.layers(): List<JsonObject> = getValue("layers").jsonArray.map { it.jsonObject }

    private fun JsonObject.layerIds(): List<String> = layers().map { it.getValue("id").jsonPrimitive.content }

    @Test
    fun theHeatLayerSitsBelowEveryLabelAndAboveEveryOtherBaseLayer() {
        val layers = style().layers()
        val heatIndex = layers.indexOfFirst { it["id"]?.jsonPrimitive?.content == PHOTO_HEAT_LAYER }
        assertTrue(heatIndex > 0)
        assertEquals("heatmap", layers[heatIndex].getValue("type").jsonPrimitive.content)
        assertTrue(layers.drop(heatIndex + 1).all { it["type"]?.jsonPrimitive?.content == "symbol" })
        assertTrue(layers.take(heatIndex).none { it["type"]?.jsonPrimitive?.content == "symbol" })
    }

    @Test
    fun theHeatStyleKeepsEveryBaseLayerAndTheGlyphs() {
        val base = offlineBasemapStyle(palette, tileUrl)
        val heat = style()
        assertEquals(base.layerIds(), heat.layerIds().filter { it != PHOTO_HEAT_LAYER })
        assertEquals(base["glyphs"], heat["glyphs"])
        assertEquals(base.getValue("sources").jsonObject["protomaps"], heat.getValue("sources").jsonObject["protomaps"])
    }

    @Test
    fun theSourceCarriesEachCellAsALngLatPointWithItsWeight() {
        val source = style(listOf(HeatPoint(43.123456789, 11.987654321, 0.25))).getValue("sources").jsonObject
            .getValue(PHOTO_HEAT_LAYER).jsonObject
        assertEquals("geojson", source.getValue("type").jsonPrimitive.content)
        val feature = source.getValue("data").jsonObject.getValue("features").jsonArray.single().jsonObject
        val coordinates = feature.getValue("geometry").jsonObject.getValue("coordinates").jsonArray
        assertEquals(11.9876543, coordinates[0].jsonPrimitive.content.toDouble(), 1e-12)
        assertEquals(43.1234568, coordinates[1].jsonPrimitive.content.toDouble(), 1e-12)
        assertEquals(0.25, feature.getValue("properties").jsonObject.getValue("w").jsonPrimitive.content.toDouble())
    }

    @Test
    fun anEmptyLibraryStillYieldsAValidStyle() {
        val parsed = Json.parseToJsonElement(photoHeatmapStyleJson(palette, tileUrl, emptyList(), "#336699"))
        assertTrue(parsed.jsonObject.getValue("layers").jsonArray.isNotEmpty())
    }

    @Test
    fun theHeatStyleIsDeviceLocal() {
        // House Rule #1, the same walk as BasemapStyleTest: nothing URL-shaped but local schemes.
        fun check(element: JsonElement) {
            when (element) {
                is JsonObject -> element.values.forEach(::check)
                is JsonArray -> element.forEach(::check)
                is JsonPrimitive -> if (element.isString) {
                    val v = element.content
                    val remote = listOf("http://", "https://", "//").any { v.contains(it) }
                    val local = listOf("pmtiles://file://", "asset://", "file://").any { v.startsWith(it) }
                    assertTrue(!remote || local, "non-local URL '$v'")
                }
            }
        }
        check(Json.parseToJsonElement(photoHeatmapStyleJson(palette, tileUrl, binHeatPoints(listOf(BasemapCoord(43.0, 11.0))), "#336699")))
    }

    @Test
    fun theRampStartsTransparentSoAnEmptyAreaIsNotTinted() {
        val heat = style().layers().single { it["id"]?.jsonPrimitive?.content == PHOTO_HEAT_LAYER }
        val ramp = heat.getValue("paint").jsonObject.getValue("heatmap-color").jsonArray
        assertEquals("rgba(0,0,0,0)", ramp[4].jsonPrimitive.content)
        assertEquals("rgba(51,102,153,0.45)", ramp[6].jsonPrimitive.content)
    }

    @Test
    fun withAlphaLeavesAnythingButAnOpaqueHexAlone() {
        assertEquals("rgba(255,0,16,0.5)", "#FF0010".withAlpha(0.5))
        assertEquals("red", "red".withAlpha(0.5))
        assertEquals("#GGGGGG", "#GGGGGG".withAlpha(0.5))
    }
}
