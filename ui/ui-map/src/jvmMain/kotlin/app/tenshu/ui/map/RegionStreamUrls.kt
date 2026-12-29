package app.tenshu.ui.map

import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * The streamed regions a map engine may read, each under a private URL that names no host
 * (`pmtiles://tenshu-region://<key>/archive.pmtiles`), and the reads that serve them.
 *
 * ⚠⚠ This is why a streamed map can pan: the engine asks for whichever byte range the camera reaches,
 * one request at a time, where a sparse file prefetched for the first camera would leave holes
 * everywhere else and would have to be fetched for the opening view. The map app itself still makes
 * no network request: only this private scheme is served, and [RegionStreamSource.readRange] is IPC to
 * Control. Android's photo map serves it through `PhotoMapStreams` (`photos-places-map.md` §6.4); the
 * desktop's `RegionStreamResources` in `:ui-map-maplibre` is the same scheme.
 */
internal class RegionStreamUrls(private val maxRead: Long = MAX_SERVED_BYTES) {
    private val sources = ConcurrentHashMap<String, RegionStreamSource>()

    /** The tile URL the engine reads [source] at. Registers it. */
    @OptIn(ExperimentalEncodingApi::class)
    fun urlFor(source: RegionStreamSource): String {
        // Encoded, not sanitised: two region ids must never share a URL, or the cache would mix them.
        val id = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(source.id.encodeToByteArray())
        val key = "$id-${source.totalSize}"
        sources[key] = source
        return "pmtiles://$SCHEME://$key/archive.pmtiles"
    }

    /** Whether [url] is one of ours. Anything else the engine asks for is not served here. */
    fun accepts(url: String): Boolean = url.startsWith("$SCHEME://", ignoreCase = true)

    /**
     * The bytes [first]..[last] (inclusive, `null` for the end) of the region [url] names, or null
     * when it names none or a read fails. A range past the end is empty.
     *
     * ⚠ A request larger than [maxRead], or with no range at all, is refused: it would pull a whole
     * region (gigabytes) through Control and into memory. MapLibre's PMTiles source always asks for ranges.
     */
    suspend fun read(url: String, first: Long?, last: Long?): ByteArray? {
        val source = sources[url.removePrefix("$SCHEME://").substringBefore('/')] ?: return null
        val from = first ?: 0L
        val to = (last ?: (source.totalSize - 1)).coerceAtMost(source.totalSize - 1)
        if (from > to) return ByteArray(0)
        if (first == null || to - from + 1 > maxRead) return null
        return readStreamRange(source, from, to)
    }

    companion object {
        const val SCHEME = "tenshu-region"

        /** Far above any PMTiles directory or tile, far below a region. */
        const val MAX_SERVED_BYTES = 16L * 1024 * 1024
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
