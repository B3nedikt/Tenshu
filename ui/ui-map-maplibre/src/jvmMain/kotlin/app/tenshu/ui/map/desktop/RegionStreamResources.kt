package app.tenshu.ui.map.desktop

import app.tenshu.ui.map.RegionStreamSource
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import org.maplibre.compose.network.MapResourceError
import org.maplibre.compose.network.MapResourceLoad
import org.maplibre.compose.network.MapResourceLoadRequest
import org.maplibre.compose.network.MapResourceProvider
import org.maplibre.compose.network.MapResourceRequest

/**
 * Serves a streamed region to the engine one byte range at a time, through Control's proxy, and an installed
 * region the same way: the desktop reads a downloaded region in place rather than copying it into the app
 * (`maps-region-delivery.md` §7.2).
 *
 * ⚠ No cache here, measured: a read is under a millisecond over the local socket, and the engine keeps its own
 * directories and tiles, so one cut reads by a quarter and saved no frame time (§7.2.3). ⚠ A range that failed
 * (Control gone) is not asked for again while its tile stays in the engine's cache: the map shows that area blank
 * until it reopens (§7.2.2 IP-D5).
 *
 * ⚠⚠ This is why a streamed map can pan: the engine asks for whichever tile the camera reaches, where
 * a sparse file prefetched for the first camera would leave holes everywhere else. The map app itself
 * still makes no network request: only this private scheme is accepted, and `readRange` is IPC.
 */
internal class RegionStreamResources : MapResourceProvider {
    private val sources = ConcurrentHashMap<String, RegionStreamSource>()

    fun urlFor(source: RegionStreamSource): String {
        // Encoded, not sanitised: two region ids must never share a URL, or the cache would mix them.
        val id = Base64.getUrlEncoder().withoutPadding().encodeToString(source.id.encodeToByteArray())
        val key = "$id-${source.totalSize}"
        sources[key] = source
        return "pmtiles://$SCHEME://$key/archive.pmtiles"
    }

    override fun accepts(request: MapResourceRequest): Boolean =
        request.url.startsWith("$SCHEME://", ignoreCase = true)

    override suspend fun load(request: MapResourceLoadRequest): MapResourceLoad {
        val key = request.url.removePrefix("$SCHEME://").substringBefore('/')
        val source = sources[key]
            ?: return MapResourceLoad.Failed(MapResourceError.NotFound, "No streamed region for this map")
        val first = request.range?.first ?: 0L
        val last = (request.range?.last ?: (source.totalSize - 1)).coerceAtMost(source.totalSize - 1)
        if (first > last) return MapResourceLoad.NoContent()
        val bytes = readStreamRange(source, first, last)
            ?: return MapResourceLoad.Failed(MapResourceError.Connection, "The region range could not be read")
        return MapResourceLoad.Bytes(bytes)
    }

    private companion object {
        const val SCHEME = "tenshu-region"
    }
}

/** The proxy serves at most about this much per read (`StreamRegionRange`). */
private const val MAX_READ_BYTES = 256 * 1024

/** The inclusive range [first]..[last], in as many reads as it takes, or null if any read fails. */
internal suspend fun readStreamRange(source: RegionStreamSource, first: Long, last: Long): ByteArray? {
    val bytes = ByteArrayOutputStream((last - first + 1).toInt())
    var offset = first
    while (offset <= last) {
        val length = minOf(last - offset + 1, MAX_READ_BYTES.toLong()).toInt()
        val chunk = source.readRange(offset, length)
        if (chunk == null || chunk.isEmpty()) return null
        bytes.write(chunk, 0, minOf(chunk.size.toLong(), last - offset + 1).toInt())
        offset += chunk.size
    }
    return bytes.toByteArray()
}
