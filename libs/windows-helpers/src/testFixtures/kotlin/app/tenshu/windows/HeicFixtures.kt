package app.tenshu.windows

/**
 * The HEIC every HEIC test decodes — [HeifProbeSample], the probe image itself — and the two edits
 * that pin the orientation rule ([WicImageDecoder.Image.orientation]). Shared by this module's tests,
 * `:file-service-proxy`'s and `:drive-shared-ui`'s through `testFixtures(project(":windows-helpers"))`.
 */
object HeicFixtures {

    /** A real 16×16 HEIC: HEVC-coded, `irot` 0, EXIF orientation 1. */
    val HEIC: ByteArray get() = HeifProbeSample.bytes()

    /** [HEIC] with its EXIF orientation entry (SHORT, count 1, value 1) rewritten to [orientation]. */
    fun withExifOrientation(orientation: Int): ByteArray {
        val entry = byteArrayOf(0x01, 0x12, 0, 3, 0, 0, 0, 1, 0, 1)
        val bytes = HEIC
        bytes[indexOf(bytes, entry) + 9] = orientation.toByte()
        return bytes
    }

    /** [HEIC] with its `irot` box's angle (anticlockwise quarter turns) set to [angle]. */
    fun withIrot(angle: Int): ByteArray {
        val box = byteArrayOf(0, 0, 0, 9) + "irot".toByteArray(Charsets.ISO_8859_1)
        val bytes = HEIC
        bytes[indexOf(bytes, box) + box.size] = angle.toByte()
        return bytes
    }

    private fun indexOf(bytes: ByteArray, part: ByteArray): Int =
        (0..bytes.size - part.size).single { i -> part.indices.all { bytes[i + it] == part[it] } }
}
