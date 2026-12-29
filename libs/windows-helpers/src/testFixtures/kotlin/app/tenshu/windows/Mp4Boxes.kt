package app.tenshu.windows

import java.nio.ByteBuffer

/**
 * Just enough of an ISO-BMFF reader to check what a muxer wrote — the boxes a player decides on:
 * the sample entry, the `avcC` profile and level, the sync-sample table, the track handlers.
 * Shared by this module's tests and `:file-service-proxy`'s (test fixtures).
 */
object Mp4Boxes {

    /** What a `MOTION` clip's compatibility rests on (`photos-video-support.md` §17.3). */
    class Summary(
        val handlers: List<String>,
        val sampleEntries: List<String>,
        /** `avcC` AVCProfileIndication (66 Baseline, 77 Main, 100 High), or `null` without one. */
        val avcProfile: Int?,
        /** `avcC` AVCLevelIndication × 10 (30 = level 3.0), or `null`. */
        val avcLevel: Int?,
        val sampleCount: Int?,
        /** 1-based sync samples, or `null` when `stss` is absent (every sample is a sync sample). */
        val syncSamples: List<Int>?,
        /** Whether any sample carries a composition offset (`ctts`) — i.e. B-frames reorder. */
        val hasCompositionOffsets: Boolean,
    )

    fun summarise(bytes: ByteArray): Summary {
        val handlers = mutableListOf<String>()
        val entries = mutableListOf<String>()
        var profile: Int? = null
        var level: Int? = null
        var sampleCount: Int? = null
        var sync: List<Int>? = null
        var ctts = false
        fun walk(start: Int, end: Int) {
            var at = start
            while (at + 8 <= end) {
                val buffer = ByteBuffer.wrap(bytes, at, end - at)
                val size = buffer.int
                val type = String(bytes, at + 4, 4, Charsets.ISO_8859_1)
                if (size < 8 || at + size > end) return
                when (type) {
                    "moov", "trak", "mdia", "minf", "stbl" -> walk(at + 8, at + size)
                    "hdlr" -> handlers += String(bytes, at + 16, 4, Charsets.ISO_8859_1)
                    // stsd: full box (4), entry count (4), then sample entries.
                    "stsd" -> {
                        val entry = at + 16
                        entries += String(bytes, entry + 4, 4, Charsets.ISO_8859_1)
                        // A visual sample entry's children start 8 + 78 bytes into it.
                        val entrySize = ByteBuffer.wrap(bytes, entry, 4).int
                        var child = entry + 8 + 78
                        while (child + 8 <= entry + entrySize) {
                            val childSize = ByteBuffer.wrap(bytes, child, 4).int
                            if (childSize < 8) break
                            if (String(bytes, child + 4, 4, Charsets.ISO_8859_1) == "avcC") {
                                profile = bytes[child + 9].toInt() and 0xFF
                                level = bytes[child + 11].toInt() and 0xFF
                            }
                            child += childSize
                        }
                    }
                    "stsz" -> sampleCount = ByteBuffer.wrap(bytes, at + 16, 4).int
                    "stss" -> {
                        val count = ByteBuffer.wrap(bytes, at + 12, 4).int
                        sync = (0 until count).map { ByteBuffer.wrap(bytes, at + 16 + 4 * it, 4).int }
                    }
                    "ctts" -> ctts = true
                }
                at += size
            }
        }
        walk(0, bytes.size)
        return Summary(handlers, entries, profile, level, sampleCount, sync, ctts)
    }
}
