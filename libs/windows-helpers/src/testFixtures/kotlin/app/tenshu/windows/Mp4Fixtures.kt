package app.tenshu.windows

import java.nio.ByteBuffer

/**
 * The videos every poster test decodes, and the edit that pins the rotation rule. Shared by this
 * module's tests and `:file-service-proxy`'s through `testFixtures(project(":windows-helpers"))`.
 *
 * Both were written by Windows' own Media Foundation sink writer (`Mp4FixtureWriter`, in this module's
 * tests): 64 × 40, 2.0 s at 10 fps, a key frame at 0 s and at 1 s and none between. The top half is
 * red for the first second and green for the second; the bottom half is blue throughout.
 */
object Mp4Fixtures {

    const val H264_NAME = "poster-h264.mp4"
    const val HEVC_NAME = "poster-hevc.mp4"

    const val WIDTH = 64
    const val HEIGHT = 40

    /** The H.264 one — every Windows 10/11 decodes it with no extension. */
    val H264: ByteArray get() = resource(H264_NAME) ?: error("$H264_NAME is missing from the test fixtures")

    /** The HEVC one, or `null` when it was never generated (no HEVC encoder where it was made). */
    val HEVC: ByteArray? get() = resource(HEVC_NAME)

    /**
     * [bytes] with every `tkhd` box's display matrix set to a clockwise turn of [degrees] (0, 90, 180,
     * 270) — what an iPhone writes for a portrait clip (90): the pixels stay as stored, and the player
     * is told to turn them.
     */
    fun withRotation(bytes: ByteArray, degrees: Int): ByteArray {
        val copy = bytes.copyOf()
        val unit = 0x0001_0000
        val (a, b, c, d) = when (degrees) {
            0 -> listOf(unit, 0, 0, unit)
            90 -> listOf(0, unit, -unit, 0)
            180 -> listOf(-unit, 0, 0, -unit)
            270 -> listOf(0, -unit, unit, 0)
            else -> error("not a quarter turn: $degrees")
        }
        val (tx, ty) = when (degrees) {
            90 -> HEIGHT to 0
            180 -> WIDTH to HEIGHT
            270 -> 0 to WIDTH
            else -> 0 to 0
        }
        val matrix = intArrayOf(a, b, 0, c, d, 0, tx shl 16, ty shl 16, 0x4000_0000)
        var found = 0
        for (at in indicesOf(copy, "tkhd".toByteArray(Charsets.ISO_8859_1))) {
            val version = copy[at + 4].toInt()
            // After the type: version/flags 4, then creation, modification, track id, reserved and
            // duration (4 bytes each in version 0, the times and duration 8 in version 1), reserved 8,
            // layer, alternate group, volume and reserved 2 each — then the 3×3 matrix.
            val matrixAt = at + 4 + 4 + (if (version == 1) 8 + 8 + 4 + 4 + 8 else 4 + 4 + 4 + 4 + 4) + 8 + 8
            val buffer = ByteBuffer.wrap(copy, matrixAt, 36)
            matrix.forEach(buffer::putInt)
            found++
        }
        check(found > 0) { "no tkhd box" }
        return copy
    }

    private fun indicesOf(bytes: ByteArray, part: ByteArray): List<Int> =
        (0..bytes.size - part.size).filter { i -> part.indices.all { bytes[i + it] == part[it] } }

    private fun resource(name: String): ByteArray? =
        Mp4Fixtures::class.java.getResourceAsStream(name)?.use { it.readBytes() }
}
