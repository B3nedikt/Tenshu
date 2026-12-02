package app.tenshu.ui.map

import app.tenshu.vectortile.PmtilesDirectory
import java.io.File
import java.util.zip.GZIPInputStream

/**
 * Streamed default (`maps-region-delivery.md` D10): renders a region MapLibre never fully downloads.
 *
 * MapLibre insists on a real `file://` it can `pread` at will (the `ProxyFileDescriptor` route is dead —
 * see `ui-map-agent.md`), but a **static** camera reads only a small, computable set of ranges: the header,
 * the directories, the metadata, and the covering tiles. So we keep a **sparse** full-size `.pmtiles` in
 * which only those ranges are populated — the holes are never read (MapLibre culls them) — and hand
 * MapLibre its path.
 *
 * The sparse file is a per-region **[RegionRangeCache]** that *accumulates* across cameras and launches
 * (§7.1 track 1a): a re-open fetches nothing, a nearby camera fetches only the tiles it is missing, and the
 * ~21 KB header/dir/metadata prelude is fetched once, ever. Only the covering-tile *selection* differs
 * between the single-point ([buildStreamedPartial]) and route ([buildStreamedPartialForRoute]) consumers.
 *
 * Returns the archive path, or null on any fetch failure (the caller falls back to the whole-region path,
 * then the bundled demo — the surface never blanks).
 */
internal suspend fun buildStreamedPartial(
    cacheRoot: File,
    source: RegionStreamSource,
    selectRanges: (
        header: PmtilesDirectory.Header,
        rootDir: List<PmtilesDirectory.Entry>,
        readLeaf: (PmtilesDirectory.ByteRange) -> List<PmtilesDirectory.Entry>,
    ) -> List<PmtilesDirectory.ByteRange>,
): String? {
    fun gunzip(b: ByteArray, compression: Int): ByteArray =
        if (compression == 2) GZIPInputStream(b.inputStream()).use { it.readBytes() } else b

    // A cache location, never app data: these bytes are re-fetchable (see RegionRangeCache.open).
    val cache = RegionRangeCache.open(cacheRoot, source.id, source.totalSize)

    // Header → root directory → leaf-directory section, all *through* the cache: after the first launch
    // these are on disk, so a re-open decodes the directories with no network at all.
    val headerBytes =
        cache.read(PmtilesDirectory.ByteRange(0, PmtilesDirectory.HEADER_BYTES.toLong()), source.readRange)
            ?: return null
    val header = PmtilesDirectory.parseHeader(headerBytes)

    val rootComp =
        cache.read(PmtilesDirectory.ByteRange(header.rootDirOffset, header.rootDirLength), source.readRange)
            ?: return null
    val rootDir = PmtilesDirectory.decodeDirectory(gunzip(rootComp, header.internalCompression))

    val leafBuf = if (header.leafDirsLength > 0) {
        cache.read(PmtilesDirectory.ByteRange(header.leafDirsOffset, header.leafDirsLength), source.readRange)
            ?: return null
    } else null

    val readLeaf: (PmtilesDirectory.ByteRange) -> List<PmtilesDirectory.Entry> = { leaf ->
        if (leafBuf == null) emptyList()
        else {
            val rel = (leaf.start - header.leafDirsOffset).toInt()
            PmtilesDirectory.decodeDirectory(
                gunzip(leafBuf.copyOfRange(rel, rel + leaf.length.toInt()), header.internalCompression),
            )
        }
    }

    val ranges = selectRanges(header, rootDir, readLeaf)
    cache.ensure(ranges, source.readRange) ?: return null
    return cache.dataFile.absolutePath
}

/** Streamed partial for a single-point snippet (`OfflineBasemap`) centred on ([lon], [lat]). */
internal suspend fun buildStreamedPartial(
    cacheRoot: File,
    source: RegionStreamSource,
    lon: Double,
    lat: Double,
): String? = buildStreamedPartial(
    cacheRoot = cacheRoot,
    source = source,
) { header, rootDir, readLeaf ->
    PmtilesDirectory.coveringRanges(header, rootDir, lon, lat, marginTiles = 1, readLeaf = readLeaf)
}

/**
 * Streamed partial for a **route** snippet (`RouteBasemap`): covers the corridor along [points]
 * (`(lon, lat)` pairs) rather than a single centre, so the whole polyline sits on real tiles. A zoom whose
 * corridor would exceed the tile cap is dropped (§7.1 track 1b) — and **logged**, never dropped silently.
 */
internal suspend fun buildStreamedPartialForRoute(
    cacheRoot: File,
    source: RegionStreamSource,
    points: List<Pair<Double, Double>>,
): String? {
    val dropped = sortedSetOf<Int>()
    val path = buildStreamedPartial(
        cacheRoot = cacheRoot,
        source = source,
    ) { header, rootDir, readLeaf ->
        PmtilesDirectory.coveringRangesForRoute(
            header = header,
            rootDir = rootDir,
            points = points,
            marginTiles = 1,
            readLeaf = readLeaf,
            onZoomDropped = { zoom, _ -> dropped += zoom },
        )
    }
    reportDroppedZooms(source.id, dropped)
    return path
}
