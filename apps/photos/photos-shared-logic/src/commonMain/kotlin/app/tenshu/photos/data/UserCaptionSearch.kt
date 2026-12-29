package app.tenshu.photos.data

/**
 * The captions the user wrote that answer [query], by content id, each with its text marked
 * (STX ... ETX) around the first query word's first match, so `PhotoSearchCopy.excerpt` centres the
 * badge on it (`photos-embedded-captions.md` CAP-6).
 *
 * A caption matches when it contains **every** word of the query, ignoring case: "oma linz" finds
 * "Oma's 80th, Linz". ⚠ Substrings, like the name source, not whole words: the user's own words are
 * few, and "garden" should find "gardening".
 */
internal fun userCaptionHits(captions: Map<String, String>, query: String): Map<String, String> {
    val words = query.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (words.isEmpty()) return emptyMap()
    return buildMap {
        for ((contentId, text) in captions) {
            if (contentId.isEmpty() || text.isBlank()) continue
            if (!words.all { text.contains(it, ignoreCase = true) }) continue
            val at = text.indexOf(words.first(), ignoreCase = true)
            val end = at + words.first().length
            put(contentId, text.substring(0, at) + '\u0002' + text.substring(at, end) + '\u0003' + text.substring(end))
        }
    }
}
