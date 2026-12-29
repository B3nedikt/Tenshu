package app.tenshu.basemap

import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.roundToLong
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/*
 * The photo places map's heat map (`docs/proposals/photos-places-map.md` PM-1, PM-D6): where the
 * library was taken, as a MapLibre `heatmap` layer over an inline GeoJSON source.
 *
 * ⚠⚠ The heat map is **the whole library's extent and nothing else**. The moving circle for the
 * current photo is *not* in the style: it is a Compose overlay in `:ui-map` (`PhotoPlacesBasemap`),
 * so changing the current photo never rebuilds the style, never reloads the map and never touches
 * the camera (PM-D5). Do not move it in here.
 *
 * House Rule #1: the only bytes this adds to the style are the binned coordinates themselves, inline.
 * No source URL, no sprite, no font — `BasemapStyleTest.everyUrlInTheStyleIsDeviceLocal` walks it.
 */

/** One heat-map cell: a binned location and how strongly it glows, in `(0, 1]`. */
data class HeatPoint(
    val latitude: Double,
    val longitude: Double,
    val weight: Double,
)

/**
 * The cell size [binHeatPoints] rounds to, in degrees: about 22 m of latitude.
 *
 * At zoom 15 (the hero ceiling, [BASEMAP_MAX_ZOOM]) a degree of longitude is about 46,600 dp across,
 * so a cell is under 10 dp, well inside the layer's radius there: binning is invisible at every zoom
 * the map is drawn at, while a library shot in a few places shrinks to a few hundred features.
 */
const val HEAT_CELL_DEGREES = 0.0002

/**
 * The photo count at which a cell reaches full weight. Above it a cell glows no brighter, so one
 * place with five thousand photos (home) cannot drown out a trip of forty.
 */
const val HEAT_SATURATION_COUNT = 64

/**
 * Pure: how strongly a cell holding [count] photos glows, in `(0, 1]`.
 *
 * Logarithmic, so the eye reads "more photos here" without the busiest place flattening every other
 * one: 1 photo is `1 / (1 + ln saturation)`, [saturation] photos and above are 1. A non-positive
 * [count] is 0 (nothing there); a [saturation] below 1 is treated as 1 (every cell full).
 */
fun heatWeight(count: Int, saturation: Int = HEAT_SATURATION_COUNT): Double {
    if (count <= 0) return 0.0
    val cap = saturation.coerceAtLeast(1)
    if (count >= cap) return 1.0
    return (1.0 + ln(count.toDouble())) / (1.0 + ln(cap.toDouble()))
}

/**
 * Pure: bins photo coordinates into heat cells of [cellDegrees], one [HeatPoint] per occupied cell,
 * placed at the **mean** of its photos (not the cell corner, so the glow sits where the photos are)
 * and weighted by [heatWeight] of its count.
 *
 * Coordinates that are not finite or outside `[-90, 90]` × `[-180, 180]` are dropped: a corrupt EXIF
 * value must not paint a hot spot at null island or wrap the world. The output is ordered by cell, so
 * the same library yields the same style string (a stable `remember` key on both platforms).
 */
fun binHeatPoints(
    points: List<BasemapCoord>,
    cellDegrees: Double = HEAT_CELL_DEGREES,
    saturation: Int = HEAT_SATURATION_COUNT,
): List<HeatPoint> {
    require(cellDegrees > 0.0) { "cellDegrees must be positive" }
    class Cell(var count: Int = 0, var latSum: Double = 0.0, var lngSum: Double = 0.0)
    val cells = HashMap<Pair<Long, Long>, Cell>()
    for (p in points) {
        val lat = p.latitude
        val lng = p.longitude
        if (!lat.isFinite() || !lng.isFinite() || lat !in -90.0..90.0 || lng !in -180.0..180.0) continue
        val key = floor(lat / cellDegrees).toLong() to floor(lng / cellDegrees).toLong()
        val cell = cells.getOrPut(key) { Cell() }
        cell.count++
        cell.latSum += lat
        cell.lngSum += lng
    }
    return cells.entries
        .sortedWith(compareBy({ it.key.first }, { it.key.second }))
        .map { (_, c) -> HeatPoint(c.latSum / c.count, c.lngSum / c.count, heatWeight(c.count, saturation)) }
}

/**
 * The photo heat-map style as a JSON **string** — see [photoHeatmapStyle].
 *
 * [heatColorHex] is an opaque `#RRGGBB`: the colour the glow starts from at low density (the theme's
 * primary on the Compose side). Dense places run warmer than it, through fixed stops.
 */
fun photoHeatmapStyleJson(
    pal: MapPalette,
    tileUrl: String,
    heat: List<HeatPoint>,
    heatColorHex: String,
    labelLanguage: String? = null,
    glyphsUrl: String = GLYPHS_URL,
): String = photoHeatmapStyle(pal, tileUrl, heat, heatColorHex, labelLanguage, glyphsUrl).toString()

/** The id of the heat layer, and of its source. */
internal const val PHOTO_HEAT_LAYER = "photo-heat"

/**
 * The offline basemap ([offlineBasemapStyle]) with a `heatmap` layer over [heat], inserted **below
 * the first label layer** so place names stay readable over a hot spot.
 *
 * ⚠ Rebuilds the root rather than copying it, so every root key the base sets — `glyphs` included —
 * is carried across explicitly, as [routeBasemapStyle] does. `BasemapStyleTest` asserts both.
 */
internal fun photoHeatmapStyle(
    pal: MapPalette,
    tileUrl: String,
    heat: List<HeatPoint>,
    heatColorHex: String,
    labelLanguage: String? = null,
    glyphsUrl: String = GLYPHS_URL,
): JsonObject {
    val base = offlineBasemapStyle(pal, tileUrl, labelLanguage, glyphsUrl)
    val baseSources = base["sources"]?.jsonObject ?: JsonObject(emptyMap())
    val baseLayers = base["layers"]?.jsonArray ?: JsonArray(emptyList())
    val firstLabel = baseLayers.indexOfFirst { it.jsonObject["type"]?.jsonPrimitive?.content == "symbol" }
        .let { if (it < 0) baseLayers.size else it }
    return buildJsonObject {
        put("version", 8)
        put("name", "Tenshu Photo Places")
        put("glyphs", glyphsUrl)
        putJsonObject("sources") {
            baseSources.forEach { (k, v) -> put(k, v) }
            putJsonObject(PHOTO_HEAT_LAYER) {
                put("type", "geojson")
                put("data", heatFeatureCollection(heat))
            }
        }
        putJsonArray("layers") {
            baseLayers.forEachIndexed { i, layer ->
                if (i == firstLabel) add(heatLayer(heatColorHex))
                add(layer)
            }
            if (firstLabel == baseLayers.size) add(heatLayer(heatColorHex))
        }
    }
}

private fun heatFeatureCollection(heat: List<HeatPoint>): JsonObject = buildJsonObject {
    put("type", "FeatureCollection")
    putJsonArray("features") {
        heat.forEach { h ->
            add(
                buildJsonObject {
                    put("type", "Feature")
                    putJsonObject("geometry") {
                        put("type", "Point")
                        putJsonArray("coordinates") { add(h.longitude.round7()); add(h.latitude.round7()) }
                    }
                    putJsonObject("properties") { put("w", h.weight) }
                },
            )
        }
    }
}

/** E7 precision, the precision a photo's coordinate is stored at: no false digits in the style. */
private fun Double.round7(): Double = (this * 1e7).roundToLong() / 1e7

/**
 * The `heatmap` layer. Radius and intensity grow with zoom, so a city reads as one warm area at
 * country zoom and resolves into its streets close up. The colour ramp starts transparent (no
 * photos, no tint over the map), passes through [colorHex], and runs warm where photos are dense.
 */
private fun heatLayer(colorHex: String): JsonObject = buildJsonObject {
    put("id", PHOTO_HEAT_LAYER)
    put("type", "heatmap")
    put("source", PHOTO_HEAT_LAYER)
    putJsonObject("paint") {
        putJsonArray("heatmap-weight") { add("get"); add("w") }
        putJsonArray("heatmap-intensity") {
            add("interpolate"); addJsonArray { add("linear") }; addJsonArray { add("zoom") }
            add(0.0); add(0.6)
            add(15.0); add(2.0)
        }
        putJsonArray("heatmap-radius") {
            add("interpolate"); addJsonArray { add("linear") }; addJsonArray { add("zoom") }
            add(0.0); add(6.0)
            add(9.0); add(16.0)
            add(15.0); add(30.0)
        }
        putJsonArray("heatmap-color") {
            add("interpolate"); addJsonArray { add("linear") }; addJsonArray { add("heatmap-density") }
            add(0.0); add("rgba(0,0,0,0)")
            add(0.15); add(colorHex.withAlpha(0.45))
            add(0.45); add(colorHex)
            add(0.75); add("#F28C28")
            add(1.0); add("#E8412C")
        }
        put("heatmap-opacity", 0.8)
    }
}

/** `#RRGGBB` as an `rgba(…)` string at [alpha]; anything else is returned unchanged. */
internal fun String.withAlpha(alpha: Double): String {
    if (length != 7 || this[0] != '#') return this
    val rgb = substring(1).toIntOrNull(16) ?: return this
    return "rgba(${(rgb shr 16) and 0xFF},${(rgb shr 8) and 0xFF},${rgb and 0xFF},$alpha)"
}
