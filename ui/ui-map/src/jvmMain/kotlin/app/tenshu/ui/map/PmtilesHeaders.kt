package app.tenshu.ui.map

import app.tenshu.basemap.BasemapBounds
import app.tenshu.basemap.basemapBoundsFromPmtilesHeader
import java.io.File

/*
 * What a `.pmtiles` archive declares it covers, read from its 127-byte header. Shared by the desktop
 * and Android renderers: the photo map asks it where the archive it opened on has data, and whether a
 * stream it was offered has data where the user moved (`photos-places-map.md` §6.3, §6.4).
 */

/**
 * Whether [source] can draw [target].
 *
 * ⚠⚠ The catalog falls back to its *first* region when none covers the point, so without this check
 * a route outside every region would draw empty tiles under an OpenStreetMap credit.
 */
internal suspend fun streamCovers(source: RegionStreamSource, target: BasemapBounds?): Boolean {
    val header = readStreamHeader(source) ?: return false
    return header.covers(target)
}

/** What a stream's header declares: [bounds] null when it declares none (then it covers everything). */
internal class StreamHeader(val bounds: BasemapBounds?) {
    fun covers(target: BasemapBounds?): Boolean = bounds == null || target == null || bounds.intersects(target)
}

/** [source]'s header, or null when it cannot be read. One range read. */
internal suspend fun readStreamHeader(source: RegionStreamSource): StreamHeader? {
    val header = source.readRange(0L, PMTILES_HEADER_BYTES) ?: return null
    return StreamHeader(basemapBoundsFromPmtilesHeader(header))
}

/**
 * The bounding box a `.pmtiles` header declares, or null when it cannot be read.
 *
 * ⚠ Not `readNBytes`: Android shares this, and that is API 33 against a `minSdk` of 24. A single `read`
 * may also return short, so the loop is the correct shape rather than a defensive one.
 */
fun pmtilesBounds(file: File): BasemapBounds? = runCatching {
    file.inputStream().use { stream ->
        val header = ByteArray(PMTILES_HEADER_BYTES)
        var read = 0
        while (read < header.size) {
            val n = stream.read(header, read, header.size - read)
            if (n <= 0) break
            read += n
        }
        if (read < header.size) null else basemapBoundsFromPmtilesHeader(header)
    }
}.getOrNull()

internal const val PMTILES_HEADER_BYTES = 127
