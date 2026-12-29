package app.tenshu.takeout

/**
 * What a Google Photos export knows about one photo, from the JSON written **beside** it (B5,
 * `takeout-import-and-recall.md` TB-D4).
 *
 * ⚠⚠ **The sidecar is the authority, not the image's EXIF.** A Takeout export frequently strips or
 * reduces the image's own metadata, so `readExifLocation` finds nothing on files that plainly have
 * a location in Google Photos. Anything read here is passed to the upload explicitly.
 *
 * `null` fields are ordinary: a photo with no location has none, and a photo with no time is
 * unknown rather than 1970.
 */
data class PhotoSidecar(
    val takenAtMs: Long? = null,
    val latE7: Long? = null,
    val lngE7: Long? = null,
    /**
     * The caption the user wrote in Google Photos (`photos-embedded-captions.md` CAP-D7), or `null`.
     * ⚠ Google keeps it here, not in the file: an export's images carry none of it.
     */
    val description: String? = null,
) {
    val hasCoordinate: Boolean get() = latE7 != null && lngE7 != null
}

/**
 * Reads a photo sidecar. Never throws — this runs over whatever the user exported (§6).
 *
 * ⚠ **Hand-parsed, deliberately.** The file is a small object with two or three fields we want out
 * of a dozen we do not, the shapes differ between export vintages (`photoTakenTime` vs
 * `creationTime`, `geoData` vs `geoDataExif`), and this module is dependency-free by design. A
 * serialization dependency here would buy nothing but a schema to keep in step with Google's.
 *
 * ⚠⚠ `(0, 0)` is **no coordinate**, not the Atlantic — the same rule `ExifGps` already applies, and
 * Takeout writes exactly that for every photo it has no location for. Reading it literally would
 * put a decade of a user's photos off the coast of Africa.
 */
fun readPhotoSidecar(bytes: ByteArray): PhotoSidecar? = runCatching {
    val text = bytes.decodeToString()

    // Prefer the photo's own time; fall back to when Google says it was created.
    val takenAt = longIn(text, "photoTakenTime") ?: longIn(text, "creationTime")

    // `geoData` is the authored location; `geoDataExif` is what the image carried. Prefer the
    // former — a user who corrected a photo's place in Google Photos meant the correction.
    val lat = doubleAfter(text, "geoData", "latitude") ?: doubleAfter(text, "geoDataExif", "latitude")
    val lng = doubleAfter(text, "geoData", "longitude") ?: doubleAfter(text, "geoDataExif", "longitude")

    val hasCoordinate = lat != null && lng != null && !(lat == 0.0 && lng == 0.0)
    PhotoSidecar(
        takenAtMs = takenAt,
        latE7 = if (hasCoordinate) (lat!! * 1e7).toLong() else null,
        lngE7 = if (hasCoordinate) (lng!! * 1e7).toLong() else null,
        // ⚠ Takeout writes `"description": ""` for every photo with none: blank is none.
        description = topLevelString(text, "description")?.trim()?.takeIf { it.isNotEmpty() },
    ).takeIf { it.takenAtMs != null || it.hasCoordinate || it.description != null }
}.getOrNull()

/**
 * The `"timestamp": "1612345678"` inside the object named [key].
 *
 * ⚠ Seconds, as a **string** — Takeout writes both `"timestamp"` (string seconds) and `"formatted"`
 * (a localised, unparseable date). Reading the formatted one is the obvious mistake.
 */
private fun longIn(text: String, key: String): Long? {
    val at = text.indexOf("\"$key\"").takeIf { it >= 0 } ?: return null
    val timestampAt = text.indexOf("\"timestamp\"", at).takeIf { it >= 0 } ?: return null
    val seconds = quotedValueAfter(text, timestampAt)?.toLongOrNull() ?: return null
    return seconds * 1_000
}

/** A numeric field inside the object named [container] — `"geoData": { "latitude": 48.13 }`. */
private fun doubleAfter(text: String, container: String, field: String): Double? {
    val at = text.indexOf("\"$container\"").takeIf { it >= 0 } ?: return null
    val end = text.indexOf('}', at).takeIf { it >= 0 } ?: text.length
    val fieldAt = text.indexOf("\"$field\"", at).takeIf { it in 0 until end } ?: return null
    val colon = text.indexOf(':', fieldAt).takeIf { it >= 0 } ?: return null
    val number = text.substring(colon + 1, end)
        .takeWhile { it.isDigit() || it == '-' || it == '.' || it == 'e' || it == 'E' || it == '+' || it.isWhitespace() }
        .trim()
    return number.toDoubleOrNull()
}

/**
 * The string value of [key] at the object's **top level**, JSON escapes decoded; `null` when absent,
 * not a string, or malformed.
 *
 * ⚠⚠ Top level only: a nested object may carry a key of the same name, and the first textual match
 * would then be some other object's. ⚠ Escapes matter here, unlike for a timestamp: a caption holds
 * quotes, line breaks and, in an export, `\uXXXX` for anything outside ASCII.
 */
internal fun topLevelString(text: String, key: String): String? {
    var depth = 0
    var i = 0
    while (i < text.length) {
        when (text[i]) {
            '{', '[' -> depth++
            '}', ']' -> depth--
            '"' -> {
                val (value, end) = readJsonString(text, i) ?: return null
                if (depth == 1 && value == key) {
                    var j = end
                    while (j < text.length && text[j].isWhitespace()) j++
                    if (j < text.length && text[j] == ':') {
                        j++
                        while (j < text.length && text[j].isWhitespace()) j++
                        return if (j < text.length && text[j] == '"') readJsonString(text, j)?.first else null
                    }
                }
                i = end
                continue
            }
        }
        i++
    }
    return null
}

/** The JSON string opening at [start] (a `"`), decoded, and the index just past its closing quote. */
private fun readJsonString(text: String, start: Int): Pair<String, Int>? {
    val out = StringBuilder()
    var i = start + 1
    while (i < text.length) {
        val c = text[i]
        when {
            c == '"' -> return out.toString() to i + 1
            c == '\\' -> {
                if (i + 1 >= text.length) return null
                when (val e = text[i + 1]) {
                    'n' -> out.append('\n')
                    't' -> out.append('\t')
                    'r' -> out.append('\r')
                    'b' -> out.append('\b')
                    'f' -> out.append('\u000C')
                    'u' -> {
                        if (i + 6 > text.length) return null
                        out.append(text.substring(i + 2, i + 6).toIntOrNull(16)?.toChar() ?: return null)
                        i += 4
                    }
                    else -> out.append(e)
                }
                i += 2
            }
            else -> { out.append(c); i++ }
        }
    }
    return null
}

/** The string value after the key at [keyAt] — `"timestamp": "1612345678"`. */
private fun quotedValueAfter(text: String, keyAt: Int): String? {
    val colon = text.indexOf(':', keyAt).takeIf { it >= 0 } ?: return null
    val open = text.indexOf('"', colon).takeIf { it >= 0 } ?: return null
    val close = text.indexOf('"', open + 1).takeIf { it >= 0 } ?: return null
    return text.substring(open + 1, close)
}
