package org.tenshu.core.file

/**
 * What a photograph or a video says about itself (`photos-app.md` PH-7 / PH-G4).
 *
 * Every field is optional and absent means **"the file did not say"**, never a default. A photo
 * with no camera name and a photo whose EXIF was stripped are the same statement here, and both
 * are different from a photo that is 4032 × 3024.
 */
data class MediaMetadata(
    val location: ExifLocation? = null,
    val pixelWidth: Int? = null,
    val pixelHeight: Int? = null,
    /**
     * EXIF orientation, 1–8, describing how the stored pixels must be transformed to be shown
     * upright. ⚠ A viewer that ignores it shows every portrait iPhone photo on its side.
     */
    val orientation: Int? = null,
    val cameraMake: String? = null,
    val cameraModel: String? = null,
    /** Playback length of a video, in milliseconds. */
    val durationMs: Long? = null,
    // ── how the photograph was taken (PH-11) ─────────────────────────────────────────────────
    //
    // ⚠⚠ These are **read but never stored**. The upload writes six scalars to the `File` row and
    // that set is unchanged, so nothing here is a schema reshape; they exist for a reader that has
    // the bytes in hand. `photos-viewer-about-screen.md` D1 records why enriching the stored row
    // instead would have shown a blank screen for every photograph already in a realm — the values
    // are read at upload, and there is no backfill (`photos-app.md` §17.4).
    /** `DateTimeOriginal` verbatim, `YYYY:MM:DD HH:MM:SS`. ⚠ Not an instant: EXIF records no zone. */
    val dateTimeOriginal: String? = null,
    /** Shutter time in seconds — `0.004` for 1/250. */
    val exposureTimeSeconds: Double? = null,
    val fNumber: Double? = null,
    val isoSpeed: Int? = null,
    val focalLengthMm: Double? = null,
    val focalLength35mm: Int? = null,
    val lensModel: String? = null,
    /** Exposure compensation in EV. ⚠ Signed, and `0.0` is both real and the common case. */
    val exposureBiasEv: Double? = null,
    /** Raw EXIF enum values — presentation belongs to the consumer, not to this row. */
    val flash: Int? = null,
    val meteringMode: Int? = null,
    val whiteBalance: Int? = null,
    /** What wrote the file — how an edited photograph admits it was edited. */
    val software: String? = null,
    /**
     * The caption the file carries: XMP `dc:description`, else IPTC Caption-Abstract, else an EXIF
     * `ImageDescription` that is not camera boilerplate (`photos-embedded-captions.md` CAP-D2).
     *
     * ⚠⚠ Read but never stored, like the settings above (CAP-D3). And read only: nothing in this
     * codebase writes a caption into a file (CAP-D1), because doing so changes its content id.
     */
    val description: String? = null,
) {
    /**
     * ⚠⚠ Compared against a default instance rather than listing the fields.
     *
     * The hand-written conjunction this replaces named seven fields; PH-11 added twelve more, and
     * every one of them would have had to be remembered here. A forgotten field makes `isEmpty`
     * answer `true` for a file that *did* say something — silently, and only for the tag nobody
     * added. Data-class equality cannot drift from the constructor.
     */
    val isEmpty: Boolean get() = this == MediaMetadata()

    /**
     * Width and height as a viewer would show them — swapped when [orientation] says the stored
     * pixels are rotated a quarter turn.
     *
     * ⚠ EXIF 5–8 are the quarter turns (5 and 7 are transposed/transverse, which are also quarter
     * turns plus a flip). 1–4 are upright or mirrored, and leave the axes alone.
     */
    val displayWidth: Int? get() = if (isQuarterTurned) pixelHeight else pixelWidth
    val displayHeight: Int? get() = if (isQuarterTurned) pixelWidth else pixelHeight

    private val isQuarterTurned: Boolean get() = orientation != null && orientation in 5..8
}

/**
 * Read what [bytes] says about itself, without a platform API.
 *
 * **Hand-rolled, for the reason [readExifLocation] already gives**: the parse happens in
 * `commonMain` so the same bytes give the same answer on every platform, with no dependency added
 * to a service module.
 *
 * Formats, and where each keeps its metadata:
 *
 * | container | dimensions | EXIF | duration |
 * |---|---|---|---|
 * | JPEG | `SOF` marker | `APP1` segment | — |
 * | HEIC / HEIF / AVIF | `ispe` box | `Exif` item, via `iinf` + `iloc` | — |
 * | MP4 / MOV | `tkhd` box | — (location: `©xyz` or the QuickTime key) | `mvhd` box |
 * | PNG | `IHDR` chunk | — | — |
 *
 * ⚠⚠ **HEIC is the case this exists for.** `ExifGps.kt` used to say JPEG-only cost nothing because
 * "iOS has no gallery backup" — which stopped being true when `IosMediaSourceProvider` shipped with
 * `ios-drive-parity.md` P6b. Every iPhone photo in the realm was landing with no coordinate, which
 * silently emptied the Places section for iOS users: not an error anywhere, just a tab that is
 * always blank.
 *
 * ⚠ Never throws. A truncated, malformed, encrypted or simply unknown file yields an empty
 * [MediaMetadata]: this runs on whatever the user uploaded, and a parse failure must not fail an
 * upload.
 */
fun readMediaMetadata(bytes: ByteArray): MediaMetadata = try {
    when {
        isJpeg(bytes) -> readJpeg(bytes)
        isPng(bytes) -> readPng(bytes)
        isIsoBmff(bytes) -> readIsoBmff(bytes)
        else -> MediaMetadata()
    }
} catch (e: Exception) {
    MediaMetadata()
}

/**
 * [readMediaMetadata] for a movie that is not in memory: the file is [size] bytes and [read]
 * answers a range of it, or `null` when it cannot.
 *
 * Only the `moov` box is read, which holds everything a movie says about itself and is a few
 * megabytes however long the film; the sample data is stepped over by its box header.
 *
 * ⚠ `null` is "not a movie this can read by range", never "a movie that says nothing": a still
 * (HEIC keeps its metadata at offsets counted from the start of the file), a JPEG, a `moov`
 * over [MAX_MOOV_BYTES], a range that could not be read. The caller decides what to do then.
 *
 * ⚠ Never throws, as [readMediaMetadata] does not.
 */
fun readMovieMetadataByRange(size: Long, read: (offset: Long, length: Int) -> ByteArray?): MediaMetadata? = try {
    var at = 0L
    var first: ByteArray? = null
    var moov: ByteArray? = null
    var boxes = 0
    while (at + 8 <= size && boxes++ < MAX_BOXES) {
        val header = read(at, minOf(16L, size - at).toInt()) ?: return null
        if (header.size < 8) return null
        val type = fourCc(header, 4) ?: return null
        val boxSize = when (val declared = header.u32(0, littleEndian = false)) {
            1L -> if (header.size < 16) return null else readSized(header, 8, 8)
            0L -> size - at
            else -> declared
        }
        if (boxSize < 8 || boxSize > size - at) return null
        when {
            at == 0L -> {
                if (type != "ftyp" || boxSize > MAX_FTYP_BYTES) return null
                first = read(0, boxSize.toInt())?.takeIf { it.size.toLong() == boxSize } ?: return null
            }
            // A still, or a movie that also carries a still's metadata, wherever the box sits:
            // what it says is addressed from the start of the file, and the whole-file reader
            // prefers it to the movie's own.
            type == "meta" -> return null
            type == "moov" && moov == null -> {
                if (boxSize > MAX_MOOV_BYTES) return null
                moov = read(at, boxSize.toInt())?.takeIf { it.size.toLong() == boxSize } ?: return null
            }
        }
        at += boxSize
    }
    val head = first
    val movie = moov
    if (head == null || movie == null) null else readMediaMetadata(head + movie)
} catch (e: Exception) {
    null
}

/** The largest `moov` [readMovieMetadataByRange] holds: far above any real one, far below a film. */
const val MAX_MOOV_BYTES: Long = 64L * 1024 * 1024

private const val MAX_FTYP_BYTES = 4096L

// ── format detection ─────────────────────────────────────────────────────────────────────────

private fun isJpeg(bytes: ByteArray): Boolean =
    bytes.size >= 4 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()

private fun isPng(bytes: ByteArray): Boolean =
    bytes.size >= 24 && bytes[0] == 0x89.toByte() &&
        bytes[1] == 'P'.code.toByte() && bytes[2] == 'N'.code.toByte() && bytes[3] == 'G'.code.toByte()

/** ⚠ Detected by the `ftyp` box at offset 4, not by extension — the router decides by content. */
private fun isIsoBmff(bytes: ByteArray): Boolean =
    bytes.size >= 12 && fourCc(bytes, 4) == "ftyp"

// ── JPEG ─────────────────────────────────────────────────────────────────────────────────────

private fun readJpeg(bytes: ByteArray): MediaMetadata {
    var tags: ExifTags? = null
    var sofWidth: Int? = null
    var sofHeight: Int? = null
    // ⚠⚠ Only where the caption's bytes are, never the bytes themselves: they are decoded inside
    // `caption`'s catch, so a hostile segment can cost the caption and nothing else.
    var xmpRange: IntRange? = null
    // ⚠ A Photoshop resource block larger than one segment continues in the next APP13, so every
    // one is joined in file order before it is walked.
    val irbRanges = mutableListOf<IntRange>()

    var offset = 2
    while (offset + 4 <= bytes.size) {
        if (bytes[offset] != 0xFF.toByte()) break
        val marker = bytes[offset + 1].toInt() and 0xFF
        // Start of scan — the image data begins and no more metadata segments follow.
        if (marker == MARKER_SOS) break
        val length = bytes.u16(offset + 2, littleEndian = false)
        if (length < 2) break
        val payload = offset + 4

        if (marker == MARKER_APP1 && payload + 6 <= bytes.size && isExifPrefix(bytes, payload)) {
            // "Exif" + two NULs, then the TIFF header every offset in the block is relative to.
            tags = readExifTags(bytes, payload + 6)
        }
        // ⚠ The segment's own end, not the file's: a prefix that runs past a short segment is not
        // that segment's.
        val payloadEnd = minOf(offset + 2 + length, bytes.size)
        // ⚠ The first XMP segment only: a second is Extended XMP, the overflow of a packet over
        // 64 KiB, and the description is always in the main one.
        if (marker == MARKER_APP1 && xmpRange == null && startsWith(bytes, payload, XMP_PREFIX, payloadEnd)) {
            xmpRange = (payload + XMP_PREFIX.size) until payloadEnd
        }
        if (marker == MARKER_APP13 && startsWith(bytes, payload, PHOTOSHOP_PREFIX, payloadEnd)) {
            irbRanges += (payload + PHOTOSHOP_PREFIX.size) until payloadEnd
        }
        // ⚠ Any SOF_n except the four that are not frame headers. The frame header is the only
        // place a JPEG states its true pixel size — the Exif sub-IFD's `PixelXDimension` is
        // advisory and a re-encoder routinely leaves it stale.
        if (marker in SOF_MARKERS && payload + 5 <= bytes.size) {
            sofHeight = bytes.u16(payload + 1, littleEndian = false)
            sofWidth = bytes.u16(payload + 3, littleEndian = false)
        }

        offset += 2 + length
    }

    return MediaMetadata(
        location = tags?.location,
        // ⚠ SOF first: it is the encoded truth, and the Exif values are the fallback for a file
        // whose scan header we never reached.
        pixelWidth = (sofWidth ?: tags?.pixelWidth)?.takeIf { it > 0 },
        pixelHeight = (sofHeight ?: tags?.pixelHeight)?.takeIf { it > 0 },
        orientation = tags?.orientation,
        cameraMake = tags?.cameraMake,
        cameraModel = tags?.cameraModel,
        description = caption(
            xmp = { xmpRange?.let { readXmpDescription(bytes.decodeToString(it.first, it.last + 1)) } },
            irb = { joinRanges(bytes, irbRanges, MAX_IRB_BYTES) },
            tags = tags,
        ),
    ).withPhotographic(tags)
}

/**
 * The caption, in CAP-D2's order.
 *
 * ⚠⚠ Its own catch. A caption is the least important thing a file says, and a malformed XMP packet
 * must not cost the photo its dimensions, orientation and coordinate, which `readMediaMetadata`'s
 * outer catch would.
 */
private fun caption(xmp: () -> String?, irb: () -> ByteArray?, tags: ExifTags?): String? = try {
    pickCaption(
        xmp = xmp(),
        iim = irb()?.let(::readIimCaption),
        exif = exifDescriptionOrNull(tags?.imageDescription, tags?.cameraMake, tags?.cameraModel),
    )
} catch (e: Exception) {
    null
}

/**
 * The ranges' bytes, joined in order, or `null` when there are none. ⚠ Capped at [limit]: a file
 * of hundreds of APP13 segments joins at most that much.
 */
private fun joinRanges(bytes: ByteArray, ranges: List<IntRange>, limit: Int): ByteArray? {
    if (ranges.isEmpty()) return null
    val total = minOf(ranges.sumOf { it.last - it.first + 1L }, limit.toLong()).toInt()
    val out = ByteArray(total)
    var at = 0
    for (r in ranges) {
        val n = minOf(r.last - r.first + 1, total - at)
        if (n <= 0) break
        bytes.copyInto(out, at, r.first, r.first + n)
        at += n
    }
    return out
}

/** ⚠ A Photoshop resource block's IPTC is a few kilobytes; the rest of a big one is thumbnails. */
private const val MAX_IRB_BYTES = 1024 * 1024

private fun startsWith(bytes: ByteArray, at: Int, prefix: ByteArray, end: Int = bytes.size): Boolean {
    if (at < 0 || at.toLong() + prefix.size > minOf(end, bytes.size)) return false
    for (i in prefix.indices) if (bytes[at + i] != prefix[i]) return false
    return true
}

/** A JPEG `APP1` that holds XMP starts with this namespace and a NUL. */
private val XMP_PREFIX = "http://ns.adobe.com/xap/1.0/\u0000".encodeToByteArray()

/** A JPEG `APP13` that holds Photoshop image resources (and in them, IPTC) starts with this. */
private val PHOTOSHOP_PREFIX = "Photoshop 3.0\u0000".encodeToByteArray()

/**
 * Fold the photographic settings on, from the one walk both containers share.
 *
 * ⚠⚠ A single function rather than the same twelve assignments in `readJpeg` and `readIsoBmff`.
 * This file's own KDoc makes the argument for one walk — *"two walks would drift, and the drift
 * would be invisible"* — and two copies of the fold is the same hazard one layer up: a tag added to
 * the JPEG path and forgotten in the HEIC one looks exactly like an iPhone that never recorded it.
 */
private fun MediaMetadata.withPhotographic(tags: ExifTags?): MediaMetadata {
    if (tags == null) return this
    return copy(
        dateTimeOriginal = tags.dateTimeOriginal,
        exposureTimeSeconds = tags.exposureTimeSeconds,
        fNumber = tags.fNumber,
        isoSpeed = tags.isoSpeed,
        focalLengthMm = tags.focalLengthMm,
        focalLength35mm = tags.focalLength35mm,
        lensModel = tags.lensModel,
        exposureBiasEv = tags.exposureBiasEv,
        flash = tags.flash,
        meteringMode = tags.meteringMode,
        whiteBalance = tags.whiteBalance,
        software = tags.software,
    )
}

private fun isExifPrefix(bytes: ByteArray, at: Int): Boolean =
    bytes[at] == 'E'.code.toByte() && bytes[at + 1] == 'x'.code.toByte() &&
        bytes[at + 2] == 'i'.code.toByte() && bytes[at + 3] == 'f'.code.toByte()

// ── PNG ──────────────────────────────────────────────────────────────────────────────────────

/**
 * ⚠ Worth having for one reason: a screenshot is a PNG, and a phone's screenshot bucket is one of
 * the folders people back up most.
 */
private fun readPng(bytes: ByteArray): MediaMetadata {
    // The IHDR chunk is mandatory and must come first: length(4) "IHDR" width(4) height(4).
    if (fourCc(bytes, 12) != "IHDR") return MediaMetadata()
    val width = bytes.u32(16, littleEndian = false).toInt()
    val height = bytes.u32(20, littleEndian = false).toInt()
    return MediaMetadata(
        pixelWidth = width.takeIf { it > 0 },
        pixelHeight = height.takeIf { it > 0 },
        description = caption(xmp = { pngXmp(bytes)?.let(::readXmpDescription) }, irb = { null }, tags = null),
    )
}

/**
 * The XMP packet of a PNG: the `iTXt` chunk keyed `XML:com.adobe.xmp`, inflated if it is
 * compressed.
 *
 * ⚠ Every chunk is walked, not only those before `IDAT`: the format lets `iTXt` sit after the image
 * data, and some writers put it there.
 */
private fun pngXmp(bytes: ByteArray): String? {
    var at = 8
    var guard = 0
    while (at + 12 <= bytes.size && guard++ < MAX_BOXES) {
        val length = bytes.u32(at, littleEndian = false)
        val type = fourCc(bytes, at + 4) ?: return null
        val data = at + 8
        if (length > bytes.size - data - 4L) return null
        val end = data + length.toInt()
        if (type == "IEND") return null
        if (type == "iTXt" && startsWith(bytes, data, PNG_XMP_KEYWORD, end)) {
            // keyword NUL, compression flag, compression method, language NUL, translated keyword
            // NUL, then the text.
            var p = data + PNG_XMP_KEYWORD.size
            if (p + 2 > end) return null
            val compressed = bytes[p] != 0.toByte()
            p += 2
            repeat(2) {
                while (p < end && bytes[p] != 0.toByte()) p++
                p++
            }
            if (p > end) return null
            val text = bytes.copyOfRange(p, end)
            if (!compressed) return text.decodeToString(0, minOf(text.size, MAX_XMP_BYTES))
            // zlib: a two-byte header, then raw DEFLATE. ⚠ Bounded: the limit, not the file,
            // decides how much is inflated.
            if (text.size < 2) return null
            val inflated = org.tenshu.zip.inflateRaw(text.copyOfRange(2, text.size), MAX_XMP_BYTES)
            return inflated.bytes.decodeToString()
        }
        at = end + 4 // the CRC
    }
    return null
}

/** `XML:com.adobe.xmp` and its NUL. */
private val PNG_XMP_KEYWORD = "XML:com.adobe.xmp\u0000".encodeToByteArray()

// ── ISO base media (HEIC / HEIF / AVIF / MP4 / MOV) ───────────────────────────────────────────

private fun readIsoBmff(bytes: ByteArray): MediaMetadata {
    val meta = findBox(bytes, 0, bytes.size, "meta")
    val moov = findBox(bytes, 0, bytes.size, "moov")

    // A still image file (HEIC) carries `meta`; a movie carries `moov`. A few carry both — an
    // iPhone Live Photo's video half, for one — so both are read and each contributes what it
    // knows rather than one winning outright.
    val exif = meta?.let { readHeifExif(bytes, it) }
    val ispe = meta?.let { largestIspe(bytes, it) }
    val duration = moov?.let { readMovieDuration(bytes, it) }
    val tkhd = moov?.let { largestTrackSize(bytes, it) }

    return MediaMetadata(
        // ⚠ A still's EXIF first: a file carrying both (a Live Photo's video half) says the same
        // place twice, and EXIF is the precise one.
        // ⚠ Its own catch, as the caption has: the outer one would answer an empty MediaMetadata
        // and a bad location tag would cost the video its duration and size too.
        location = exif?.location ?: moov?.let { runCatching { readMovieLocation(bytes, it) }.getOrNull() },
        pixelWidth = (ispe?.first ?: tkhd?.first ?: exif?.pixelWidth)?.takeIf { it > 0 },
        pixelHeight = (ispe?.second ?: tkhd?.second ?: exif?.pixelHeight)?.takeIf { it > 0 },
        orientation = exif?.orientation,
        cameraMake = exif?.cameraMake,
        cameraModel = exif?.cameraModel,
        durationMs = duration,
        // ⚠ Each XMP item in turn: an iPhone HEIC can carry XMP for its auxiliary images (the
        // gain map, the depth matte) beside the primary's, and only one of them says anything.
        description = caption(
            xmp = { meta?.let { heifXmpPackets(bytes, it) }?.firstNotNullOfOrNull(::readXmpDescription) },
            irb = { null },
            tags = exif,
        ),
    ).withPhotographic(exif)
}

/**
 * The XMP packets of a HEIF, in item order: every item of type `mime` whose content type is
 * `application/rdf+xml`, located through the same `iinf` + `iloc` walk as the Exif item.
 */
private fun heifXmpPackets(bytes: ByteArray, meta: Box): List<String> {
    val ids = itemIdsOf(bytes, meta) { infe, p ->
        if (fourCc(bytes, p) != "mime") return@itemIdsOf false
        // item_name NUL, then content_type NUL.
        var q = p + 4
        while (q < infe.end && bytes[q] != 0.toByte()) q++
        q++
        startsWith(bytes, q, XMP_CONTENT_TYPE, infe.end)
    }
    return ids.take(MAX_XMP_ITEMS).mapNotNull { id ->
        val (start, length) = itemExtent(bytes, meta, id) ?: return@mapNotNull null
        // ⚠ In Long: an `iloc` offset near Int.MAX plus a length wraps negative as an Int.
        if (start < 0 || length <= 0 || start.toLong() + length > bytes.size) return@mapNotNull null
        bytes.decodeToString(start, start + minOf(length, MAX_XMP_BYTES))
    }
}

/** ⚠ A loop bound: a real file has one XMP item per image it holds, a handful at most. */
private const val MAX_XMP_ITEMS = 16

private val XMP_CONTENT_TYPE = "application/rdf+xml\u0000".encodeToByteArray()

/**
 * The Exif item's TIFF block inside a HEIF `meta` box.
 *
 * ⚠⚠ Two indirections, and both are needed: `iinf` says *which* item id is the Exif one, and
 * `iloc` says where that item's bytes are. Guessing either — taking the first item, or assuming
 * the payload follows `iinf` — works on one phone's output and on nothing else.
 */
private fun readHeifExif(bytes: ByteArray, meta: Box): ExifTags? {
    val itemId = exifItemId(bytes, meta) ?: return null
    val extent = itemExtent(bytes, meta, itemId) ?: return null
    val (start, length) = extent
    if (start < 0 || length <= 4 || start + length > bytes.size) return null
    // ISO/IEC 23008-12 ExifDataBlock: a u32 offset to the TIFF header, then the header. In
    // practice that offset is 6 and the six bytes are "Exif" + two NULs, but it is a field and is
    // read as one.
    val headerOffset = bytes.u32(start, littleEndian = false).toInt()
    if (headerOffset < 0 || headerOffset > length - 4) return null
    return readExifTags(bytes, start + 4 + headerOffset)
}

/** The item id whose `infe` declares `item_type == "Exif"`. */
private fun exifItemId(bytes: ByteArray, meta: Box): Long? =
    itemIdsOf(bytes, meta, firstOnly = true) { _, p -> fourCc(bytes, p) == "Exif" }.firstOrNull()

/**
 * The ids of the items whose `infe` [matches], in order: given the `infe` box and the offset of its
 * `item_type`, so a matcher can read on into the name and content type.
 */
private inline fun itemIdsOf(
    bytes: ByteArray,
    meta: Box,
    firstOnly: Boolean = false,
    matches: (infe: Box, itemType: Int) -> Boolean,
): List<Long> {
    val found = mutableListOf<Long>()
    val iinf = findBox(bytes, meta.childrenStart, meta.end, "iinf") ?: return found
    val version = bytes[iinf.start].toInt() and 0xFF
    // FullBox: version(1) + flags(3), then a count whose width depends on the version.
    var at = iinf.start + 4
    val count = if (version == 0) {
        bytes.u16(at, littleEndian = false).toLong().also { at += 2 }
    } else {
        bytes.u32(at, littleEndian = false).also { at += 4 }
    }
    var seen = 0L
    while (seen < count && at < iinf.end) {
        val infe = boxAt(bytes, at, iinf.end) ?: return found
        if (infe.type == "infe") {
            val infeVersion = bytes[infe.start].toInt() and 0xFF
            var p = infe.start + 4
            val id = if (infeVersion >= 3) {
                bytes.u32(p, littleEndian = false).also { p += 4 }
            } else {
                bytes.u16(p, littleEndian = false).toLong().also { p += 2 }
            }
            p += 2 // item_protection_index
            if (infeVersion >= 2 && matches(infe, p)) {
                found += id
                if (firstOnly) return found
            }
        }
        at = infe.end
        seen++
    }
    return found
}

/**
 * Where item [itemId]'s bytes are, as (start, length).
 *
 * ⚠ `iloc`'s field widths are declared in the box itself — offsets and lengths can each be 0, 4
 * or 8 bytes wide — so nothing here can assume a size. A hardcoded 4 reads one iPhone generation
 * correctly and misreads the next.
 *
 * ⚠ Only `construction_method == 0` (a file offset) is handled. Method 1 (`idat`) and 2 (another
 * item) are legal and rare; an unhandled method yields no EXIF rather than a wrong offset.
 */
private fun itemExtent(bytes: ByteArray, meta: Box, itemId: Long): Pair<Int, Int>? {
    val iloc = findBox(bytes, meta.childrenStart, meta.end, "iloc") ?: return null
    val version = bytes[iloc.start].toInt() and 0xFF
    var at = iloc.start + 4

    val sizes = bytes[at].toInt() and 0xFF
    val offsetSize = (sizes shr 4) and 0x0F
    val lengthSize = sizes and 0x0F
    val sizes2 = bytes[at + 1].toInt() and 0xFF
    val baseOffsetSize = (sizes2 shr 4) and 0x0F
    val indexSize = if (version >= 1) sizes2 and 0x0F else 0
    at += 2

    val itemCount = if (version < 2) {
        bytes.u16(at, littleEndian = false).toLong().also { at += 2 }
    } else {
        bytes.u32(at, littleEndian = false).also { at += 4 }
    }

    var i = 0L
    while (i < itemCount && at < iloc.end) {
        val id = if (version < 2) {
            bytes.u16(at, littleEndian = false).toLong().also { at += 2 }
        } else {
            bytes.u32(at, littleEndian = false).also { at += 4 }
        }
        var constructionMethod = 0
        if (version >= 1) {
            constructionMethod = bytes.u16(at, littleEndian = false) and 0x0F
            at += 2
        }
        at += 2 // data_reference_index
        val baseOffset = readSized(bytes, at, baseOffsetSize).also { at += baseOffsetSize }
        val extentCount = bytes.u16(at, littleEndian = false).also { at += 2 }

        for (e in 0 until extentCount) {
            if (indexSize > 0) at += indexSize
            val extentOffset = readSized(bytes, at, offsetSize).also { at += offsetSize }
            val extentLength = readSized(bytes, at, lengthSize).also { at += lengthSize }
            // The first extent is the one that carries the TIFF header; a fragmented Exif item is
            // legal and not something this reads back together.
            if (id == itemId && e == 0) {
                if (constructionMethod != 0) return null
                return (baseOffset + extentOffset).toInt() to extentLength.toInt()
            }
        }
        i++
    }
    return null
}

/**
 * The largest `ispe` under `meta` — the primary image's size.
 *
 * ⚠ A HEIC holds several: the photo, an embedded thumbnail, and on an iPhone the Live Photo's
 * cover. Resolving *properly* means following `pitm` to the primary item and `ipma` to its
 * property indices. Taking the largest is a heuristic, and it is right for every real file
 * because a thumbnail is by definition smaller — recorded here so the next reader knows it is a
 * choice rather than an oversight.
 */
private fun largestIspe(bytes: ByteArray, meta: Box): Pair<Int, Int>? {
    val iprp = findBox(bytes, meta.childrenStart, meta.end, "iprp") ?: return null
    val ipco = findBox(bytes, iprp.start, iprp.end, "ipco") ?: return null
    var best: Pair<Int, Int>? = null
    forEachBox(bytes, ipco.start, ipco.end) { box ->
        if (box.type == "ispe" && box.start + 12 <= box.end) {
            val w = bytes.u32(box.start + 4, littleEndian = false).toInt()
            val h = bytes.u32(box.start + 8, littleEndian = false).toInt()
            if (w > 0 && h > 0 && (best == null || w.toLong() * h > best!!.first.toLong() * best!!.second)) {
                best = w to h
            }
        }
    }
    return best
}

// ── a video's location (`photos-places-map.md` PM-D8) ────────────────────────────────────────

/**
 * Where a video was recorded, from the movie's own metadata. Two places hold it, and real phones
 * write one each:
 *
 * - **`moov/udta/©xyz`**: what Android's `MediaRecorder.setLocation` writes, and most cameras. A
 *   u16 text length, a u16 language code, then the ISO 6709 text.
 * - **QuickTime metadata**: what an iPhone writes, in `moov/meta`. The `keys` box names
 *   `com.apple.quicktime.location.ISO6709`, and the `ilst` item numbered by that key's 1-based
 *   index holds the text in a `data` box. ffmpeg and some editors put the same `meta` under
 *   `moov/udta` instead, so both are looked in.
 *
 * ⚠ Neither is EXIF, so [readHeifExif] never sees it: until this existed every video landed with
 * no coordinate and could not be on the places map at all.
 */
private fun readMovieLocation(bytes: ByteArray, moov: Box): ExifLocation? {
    findBox(bytes, moov.start, moov.end, "udta")?.let { udta ->
        findBox(bytes, udta.start, udta.end, XYZ_BOX)?.let { xyz ->
            val length = bytes.u16(xyz.start, littleEndian = false)
            val from = xyz.start + 4
            val to = minOf(xyz.end, from + length, from + MAX_ISO6709_BYTES)
            if (from < to) parseIso6709(bytes.decodeToString(from, to))?.let { return it }
        }
        findBox(bytes, udta.start, udta.end, "meta")
            ?.let { quickTimeValue(bytes, it, ISO6709_KEY) }
            ?.let(::parseIso6709)
            ?.let { return it }
    }
    val meta = findBox(bytes, moov.start, moov.end, "meta") ?: return null
    return quickTimeValue(bytes, meta, ISO6709_KEY)?.let(::parseIso6709)
}

/** `©xyz`, as [fourCc] spells it: the copyright sign is byte `0xA9`, read as one Latin-1 char. */
private const val XYZ_BOX = "©xyz"

private const val ISO6709_KEY = "com.apple.quicktime.location.ISO6709"

/** ⚠ A size bound: a coordinate is under 40 characters, and nothing is decoded past this. */
private const val MAX_ISO6709_BYTES = 64

/** ⚠ A loop bound: a real file names a dozen keys at most. */
private const val MAX_QUICKTIME_KEYS = 256L

/**
 * The UTF-8 value of QuickTime metadata key [key] in a `moov/meta` box, or `null`.
 *
 * ⚠ QuickTime's `meta` is a plain box and the ISO one a FullBox (four bytes of version and flags
 * before the children). Both occur in the wild, and the first child is not always `hdlr`, so the
 * plain reading is tried first and the FullBox one only when it finds no `keys`.
 */
private fun quickTimeValue(bytes: ByteArray, meta: Box, key: String): String? {
    val children = if (findBox(bytes, meta.start, meta.end, "keys") != null) meta.start else meta.childrenStart
    val keys = findBox(bytes, children, meta.end, "keys") ?: return null
    val ilst = findBox(bytes, children, meta.end, "ilst") ?: return null

    // keys: version + flags, an entry count, then (u32 size, u32 namespace, key bytes) per entry.
    val wanted = key.encodeToByteArray()
    val count = minOf(bytes.u32(keys.start + 4, littleEndian = false), MAX_QUICKTIME_KEYS)
    var at = keys.start + 8
    var index = 0L
    var i = 1L
    while (i <= count && at + 8 <= keys.end) {
        val size = bytes.u32(at, littleEndian = false)
        if (size < 8 || at + size > keys.end) return null
        if (size.toInt() - 8 == wanted.size && startsWith(bytes, at + 8, wanted, at + size.toInt())) {
            index = i
            break
        }
        at += size.toInt()
        i++
    }
    if (index == 0L) return null

    // ilst: one box per value, its type the key's 1-based index as a big-endian u32.
    val itemType = buildString(4) {
        for (shift in intArrayOf(24, 16, 8, 0)) append(((index shr shift) and 0xFF).toInt().toChar())
    }
    val item = findBox(bytes, ilst.start, ilst.end, itemType) ?: return null
    val data = findBox(bytes, item.start, item.end, "data") ?: return null
    // data: a u32 type indicator (1 = UTF-8), a u32 locale, then the value.
    if (bytes.u32(data.start, littleEndian = false) != 1L) return null
    val from = data.start + 8
    val to = minOf(data.end, from + MAX_ISO6709_BYTES)
    return if (from < to) bytes.decodeToString(from, to) else null
}

/**
 * An ISO 6709 point (`+52.5200+013.4050/`, an altitude optionally after the longitude) as a
 * coordinate, or `null`.
 *
 * ⚠ The count of whole digits says the unit: latitude `DD`, `DDMM` or `DDMMSS`, longitude `DDD`,
 * `DDDMM` or `DDDMMSS`, any with a decimal fraction on its last part. Fewer digits than that are
 * unpadded degrees (`+52.52+13.405/`), which cameras never write but other apps do. Phones write decimal degrees;
 * the other two are in the standard, and reading `+5231.2` as 5231° would be a wrong place rather
 * than none.
 *
 * Same rejections as EXIF: out of range, and (0, 0), which is a fix of nothing.
 */
internal fun parseIso6709(text: String): ExifLocation? {
    val m = ISO6709.find(text.trim())?.groupValues ?: return null
    val lat = iso6709Degrees(m[1], m[2], m[3], degreeDigits = 2) ?: return null
    val lng = iso6709Degrees(m[4], m[5], m[6], degreeDigits = 3) ?: return null
    if (lat !in -90.0..90.0 || lng !in -180.0..180.0) return null
    if (lat == 0.0 && lng == 0.0) return null
    return ExifLocation(latE7 = (lat * 1e7).toLong(), lngE7 = (lng * 1e7).toLong())
}

private val ISO6709 = Regex("^([+-])(\\d+)(\\.\\d+)?([+-])(\\d+)(\\.\\d+)?")

private fun iso6709Degrees(sign: String, whole: String, fraction: String, degreeDigits: Int): Double? {
    val frac = if (fraction.isEmpty()) 0.0 else "0$fraction".toDouble()
    val magnitude = when (whole.length) {
        in 1..degreeDigits -> whole.toInt() + frac
        degreeDigits + 2 -> {
            val minutes = whole.takeLast(2).toInt() + frac
            if (minutes >= 60) return null
            whole.dropLast(2).toInt() + minutes / 60.0
        }
        degreeDigits + 4 -> {
            val minutes = whole.substring(degreeDigits, degreeDigits + 2).toInt()
            val seconds = whole.takeLast(2).toInt() + frac
            if (minutes >= 60 || seconds >= 60) return null
            whole.take(degreeDigits).toInt() + minutes / 60.0 + seconds / 3600.0
        }
        else -> return null
    }
    return if (sign == "-") -magnitude else magnitude
}

/** `mvhd`'s duration over its timescale, in milliseconds. */
private fun readMovieDuration(bytes: ByteArray, moov: Box): Long? {
    val mvhd = findBox(bytes, moov.start, moov.end, "mvhd") ?: return null
    val version = bytes[mvhd.start].toInt() and 0xFF
    val at = mvhd.start + 4
    val timescale: Long
    val duration: Long
    if (version == 1) {
        // creation(8) modification(8) timescale(4) duration(8)
        timescale = bytes.u32(at + 16, littleEndian = false)
        duration = (bytes.u32(at + 20, littleEndian = false) shl 32) or
            bytes.u32(at + 24, littleEndian = false)
    } else {
        // creation(4) modification(4) timescale(4) duration(4)
        timescale = bytes.u32(at + 8, littleEndian = false)
        duration = bytes.u32(at + 12, littleEndian = false)
    }
    if (timescale <= 0 || duration <= 0) return null
    // ⚠ `0xFFFFFFFF` is the "unknown duration" sentinel a v0 header writes for a live capture.
    if (version != 1 && duration == 0xFFFFFFFFL) return null
    return duration * 1000L / timescale
}

/**
 * The largest track's presentation size from `tkhd`.
 *
 * ⚠ Largest, not first: an audio track's `tkhd` carries 0 × 0, and a file may also hold a timed
 * metadata track. The video track is the one with pixels.
 */
private fun largestTrackSize(bytes: ByteArray, moov: Box): Pair<Int, Int>? {
    var best: Pair<Int, Int>? = null
    forEachBox(bytes, moov.start, moov.end) { trak ->
        if (trak.type != "trak") return@forEachBox
        val tkhd = findBox(bytes, trak.start, trak.end, "tkhd") ?: return@forEachBox
        val version = bytes[tkhd.start].toInt() and 0xFF
        // FullBox, then either 4/4/4/4/4 (v0) or 8/8/4/4/8 (v1), then reserved(8) layer(2)
        // alternate_group(2) volume(2) reserved(2) matrix(36), then width and height as 16.16.
        val afterTimes = tkhd.start + 4 + if (version == 1) 32 else 20
        val dims = afterTimes + 8 + 2 + 2 + 2 + 2 + 36
        if (dims + 8 > tkhd.end) return@forEachBox
        val w = (bytes.u32(dims, littleEndian = false) shr 16).toInt()
        val h = (bytes.u32(dims + 4, littleEndian = false) shr 16).toInt()
        if (w > 0 && h > 0 && (best == null || w.toLong() * h > best!!.first.toLong() * best!!.second)) {
            best = w to h
        }
    }
    return best
}

// ── the box walker ───────────────────────────────────────────────────────────────────────────

/**
 * One ISO-BMFF box. [start] is the first payload byte — for a FullBox that is its version byte,
 * which every reader above accounts for itself.
 */
private class Box(val type: String, val start: Int, val end: Int) {
    /** `meta` is a FullBox: its children begin after the version and flags. */
    val childrenStart: Int get() = start + 4
}

private fun boxAt(bytes: ByteArray, at: Int, limit: Int): Box? {
    if (at < 0 || at + 8 > limit || at + 8 > bytes.size) return null
    var size = bytes.u32(at, littleEndian = false)
    val type = fourCc(bytes, at + 4) ?: return null
    var header = 8
    if (size == 1L) {
        // 64-bit largesize. ⚠ Only the low half is used — a box above 2 GiB cannot be indexed by
        // an Int anyway, and this parser works on an in-memory array.
        if (at + 16 > limit) return null
        val high = bytes.u32(at + 8, littleEndian = false)
        if (high != 0L) return null
        size = bytes.u32(at + 12, littleEndian = false)
        header = 16
    } else if (size == 0L) {
        // Extends to the end of the enclosing box.
        size = (limit - at).toLong()
    }
    if (size < header) return null
    val end = at + size.toInt()
    if (end > limit || end < at) return null
    return Box(type, at + header, end)
}

private inline fun forEachBox(bytes: ByteArray, from: Int, to: Int, action: (Box) -> Unit) {
    var at = from
    var guard = 0
    while (at + 8 <= to && guard++ < MAX_BOXES) {
        val box = boxAt(bytes, at, to) ?: return
        action(box)
        if (box.end <= at) return
        at = box.end
    }
}

/** The first box of [type] directly within `[from, to)`. */
private fun findBox(bytes: ByteArray, from: Int, to: Int, type: String): Box? {
    var found: Box? = null
    forEachBox(bytes, from, to) { if (found == null && it.type == type) found = it }
    return found
}

private fun readSized(bytes: ByteArray, at: Int, size: Int): Long = when (size) {
    0 -> 0L
    4 -> bytes.u32(at, littleEndian = false)
    8 -> (bytes.u32(at, littleEndian = false) shl 32) or bytes.u32(at + 4, littleEndian = false)
    else -> 0L
}

private fun fourCc(bytes: ByteArray, at: Int): String? {
    if (at < 0 || at + 4 > bytes.size) return null
    return buildString(4) {
        for (i in 0 until 4) append((bytes[at + i].toInt() and 0xFF).toChar())
    }
}

/** ⚠ A loop bound, not a format limit: a malformed file must not spin, however it is malformed. */
private const val MAX_BOXES = 4096

private const val MARKER_APP1 = 0xE1
private const val MARKER_APP13 = 0xED
private const val MARKER_SOS = 0xDA

/**
 * `SOF0`–`SOF15`, minus `0xC4` (define Huffman table), `0xC8` (reserved) and `0xCC` (define
 * arithmetic coding) — which share the range but are not frame headers.
 */
private val SOF_MARKERS = setOf(
    0xC0, 0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7, 0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF,
)
