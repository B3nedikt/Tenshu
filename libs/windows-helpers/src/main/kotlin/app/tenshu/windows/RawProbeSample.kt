package app.tenshu.windows

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * A camera raw written here, byte by byte: an uncompressed 16-bit Bayer (RGGB) DNG — the open raw format
 * every raw decoder reads, and the one [WicImageDecoder.rawSupport] decodes to learn whether this PC opens
 * camera raw at all. No photograph is involved: the pixels are flat colours chosen by the caller.
 *
 * The colour tags make the sensor's own RGB linear sRGB (`ColorMatrix1` is the XYZ → linear-sRGB matrix,
 * `AsShotNeutral` is 1, 1, 1 under D65), so a decoder renders roughly the colours that were written.
 *
 * ⚠ At least [MIN_EDGE] px a side: Microsoft's raw decoder refuses a smaller raw outright (measured: 16×16
 * fails, 64×32 decodes).
 */
object RawProbeSample {

    /**
     * The probe: 32×32, a red, green, blue and white quadrant. A fresh copy each call, so no caller can
     * change what the probe decodes.
     */
    fun bytes(): ByteArray = dng(PROBE_EDGE, PROBE_EDGE, colour = ::quadrant)

    /** The probe's colour at (x, y) of a [width] × [height] image: red, green / blue, white quadrants. */
    fun quadrant(x: Int, y: Int, width: Int = PROBE_EDGE, height: Int = PROBE_EDGE): Int = when {
        y < height / 2 && x < width / 2 -> 0xFF0000
        y < height / 2 -> 0x00FF00
        x < width / 2 -> 0x0000FF
        else -> 0xFFFFFF
    }

    /**
     * A [width] × [height] DNG whose pixel (x, y) is the RGB [colour] answers (`0xRRGGBB`), sampled through
     * the Bayer pattern, with EXIF [orientation]. With a [preview] — baseline JPEG bytes of
     * [previewWidth] × [previewHeight] — it is laid out as a camera lays a DNG out: IFD 0 is the preview and
     * the raw is its sub-IFD.
     */
    fun dng(
        width: Int,
        height: Int,
        orientation: Int = 1,
        preview: ByteArray? = null,
        previewWidth: Int = 0,
        previewHeight: Int = 0,
        colour: (x: Int, y: Int) -> Int,
    ): ByteArray {
        require(width >= MIN_EDGE && height >= MIN_EDGE && width % 2 == 0 && height % 2 == 0) {
            "a Bayer image is even and at least $MIN_EDGE px a side: ${width}x$height"
        }
        val pixels = ByteBuffer.allocate(Math.multiplyExact(Math.multiplyExact(width, height), 2)).order(ByteOrder.LITTLE_ENDIAN)
        for (y in 0 until height) for (x in 0 until width) {
            val channel = CFA[(y % 2) * 2 + x % 2]
            val value = (colour(x, y) ushr (16 - 8 * channel)) and 0xFF
            pixels.putShort((value * WHITE / 0xFF).toShort())
        }
        val raw = pixels.array()

        val rawIfd = Ifd().apply {
            long(TAG_NEW_SUBFILE_TYPE, 0)
            long(TAG_IMAGE_WIDTH, width)
            long(TAG_IMAGE_LENGTH, height)
            short(TAG_BITS_PER_SAMPLE, 16)
            short(TAG_COMPRESSION, 1)
            short(TAG_PHOTOMETRIC, PHOTOMETRIC_CFA)
            data(TAG_STRIP_OFFSETS, raw)
            short(TAG_SAMPLES_PER_PIXEL, 1)
            long(TAG_ROWS_PER_STRIP, height)
            long(TAG_STRIP_BYTE_COUNTS, raw.size)
            short(TAG_PLANAR_CONFIGURATION, 1)
            short(TAG_CFA_REPEAT_PATTERN_DIM, 2, 2)
            bytes(TAG_CFA_PATTERN, BYTE, 0, 1, 1, 2)
            long(TAG_WHITE_LEVEL, WHITE)
        }
        val camera: Ifd.() -> Unit = {
            ascii(TAG_MAKE, "Tenshu")
            ascii(TAG_MODEL, "Probe")
            short(TAG_ORIENTATION, orientation)
            bytes(TAG_DNG_VERSION, BYTE, 1, 4, 0, 0)
            bytes(TAG_DNG_BACKWARD_VERSION, BYTE, 1, 1, 0, 0)
            ascii(TAG_UNIQUE_CAMERA_MODEL, "Tenshu Probe")
            rationals(TAG_COLOR_MATRIX_1, SRATIONAL, *XYZ_TO_LINEAR_SRGB)
            rationals(TAG_AS_SHOT_NEUTRAL, RATIONAL, 10_000, 10_000, 10_000)
            short(TAG_CALIBRATION_ILLUMINANT_1, ILLUMINANT_D65)
        }
        val ifds = if (preview == null) {
            listOf(rawIfd.apply(camera))
        } else {
            val previewIfd = Ifd().apply {
                long(TAG_NEW_SUBFILE_TYPE, 1)
                long(TAG_IMAGE_WIDTH, previewWidth)
                long(TAG_IMAGE_LENGTH, previewHeight)
                short(TAG_BITS_PER_SAMPLE, 8, 8, 8)
                short(TAG_COMPRESSION, COMPRESSION_JPEG)
                short(TAG_PHOTOMETRIC, PHOTOMETRIC_YCBCR)
                data(TAG_STRIP_OFFSETS, preview)
                short(TAG_SAMPLES_PER_PIXEL, 3)
                long(TAG_ROWS_PER_STRIP, previewHeight)
                long(TAG_STRIP_BYTE_COUNTS, preview.size)
                short(TAG_PLANAR_CONFIGURATION, 1)
                subIfd(TAG_SUB_IFDS, rawIfd)
                camera()
            }
            listOf(previewIfd, rawIfd)
        }
        return write(ifds)
    }

    /** Lays the [ifds] out after the header — each IFD, then its long values — then every data block. */
    private fun write(ifds: List<Ifd>): ByteArray {
        ifds.forEach { ifd -> ifd.entries.sortBy { it.tag } }
        val ifdAt = IntArray(ifds.size)
        var at = HEADER
        ifds.forEachIndexed { i, ifd ->
            ifdAt[i] = at
            at += ifd.size()
        }
        val dataAt = mutableMapOf<ByteArray, Int>()
        ifds.flatMap { it.entries }.mapNotNull { it.data }.forEach { block ->
            dataAt[block] = at
            at += block.size + block.size % 2
        }

        val out = ByteBuffer.allocate(at).order(ByteOrder.LITTLE_ENDIAN)
        out.put('I'.code.toByte()).put('I'.code.toByte()).putShort(42).putInt(ifdAt[0])
        ifds.forEachIndexed { i, ifd ->
            out.position(ifdAt[i])
            out.putShort(ifd.entries.size.toShort())
            val extra = ByteArrayOutputStream()
            var extraAt = ifdAt[i] + 2 + ifd.entries.size * 12 + 4
            for (entry in ifd.entries) {
                out.putShort(entry.tag.toShort()).putShort(entry.type.toShort()).putInt(entry.count)
                when {
                    entry.data != null -> out.putInt(dataAt.getValue(entry.data))
                    entry.sub != null -> out.putInt(ifdAt[ifds.indexOf(entry.sub)])
                    entry.value.size <= 4 -> out.put(entry.value.copyOf(4))
                    else -> {
                        out.putInt(extraAt)
                        extra.write(entry.value)
                        if (entry.value.size % 2 == 1) extra.write(0)
                        extraAt += entry.value.size + entry.value.size % 2
                    }
                }
            }
            out.putInt(0) // the chain ends here: a preview's raw is reached through SubIFDs
            out.put(extra.toByteArray())
        }
        dataAt.forEach { (block, offset) -> out.position(offset); out.put(block) }
        return out.array()
    }

    private class Entry(val tag: Int, val type: Int, val count: Int, val value: ByteArray, val data: ByteArray? = null, val sub: Ifd? = null)

    private class Ifd {
        val entries = mutableListOf<Entry>()

        fun size(): Int = 2 + entries.size * 12 + 4 +
            entries.filter { it.data == null && it.sub == null && it.value.size > 4 }.sumOf { it.value.size + it.value.size % 2 }

        fun long(tag: Int, value: Int) = entries.add(Entry(tag, LONG, 1, le(4) { putInt(value) }))
        fun short(tag: Int, vararg values: Int) =
            entries.add(Entry(tag, SHORT, values.size, le(values.size * 2) { values.forEach { putShort(it.toShort()) } }))
        fun bytes(tag: Int, type: Int, vararg values: Int) =
            entries.add(Entry(tag, type, values.size, ByteArray(values.size) { values[it].toByte() }))
        fun ascii(tag: Int, text: String) = (text + '\u0000').toByteArray(Charsets.US_ASCII).let {
            entries.add(Entry(tag, ASCII, it.size, it))
        }
        fun rationals(tag: Int, type: Int, vararg tenThousandths: Int) = entries.add(
            Entry(tag, type, tenThousandths.size, le(tenThousandths.size * 8) {
                tenThousandths.forEach { putInt(it); putInt(10_000) }
            }),
        )
        /** A LONG offset to [block], placed after every IFD. */
        fun data(tag: Int, block: ByteArray) = entries.add(Entry(tag, LONG, 1, ByteArray(4), data = block))
        fun subIfd(tag: Int, ifd: Ifd) = entries.add(Entry(tag, LONG, 1, ByteArray(4), sub = ifd))
    }

    private inline fun le(size: Int, write: ByteBuffer.() -> Unit): ByteArray =
        ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).apply(write).array()

    /** The smallest side written: Microsoft's raw decoder refuses a raw much smaller than this. */
    const val MIN_EDGE = 32
    private const val PROBE_EDGE = 32
    private const val HEADER = 8
    private const val WHITE = 0xFFFF

    /** RGGB: the Bayer colour (0 red, 1 green, 2 blue) of each position in a 2 × 2 tile. */
    private val CFA = intArrayOf(0, 1, 1, 2)

    /** XYZ (D65) → linear sRGB, in ten-thousandths: the camera "sees" linear sRGB. */
    private val XYZ_TO_LINEAR_SRGB = intArrayOf(
        32_406, -15_372, -4_986,
        -9_689, 18_758, 415,
        557, -2_040, 10_570,
    )

    private const val BYTE = 1
    private const val ASCII = 2
    private const val SHORT = 3
    private const val LONG = 4
    private const val RATIONAL = 5
    private const val SRATIONAL = 10

    private const val COMPRESSION_JPEG = 7
    private const val PHOTOMETRIC_YCBCR = 6
    private const val PHOTOMETRIC_CFA = 32803
    private const val ILLUMINANT_D65 = 21

    private const val TAG_NEW_SUBFILE_TYPE = 254
    private const val TAG_IMAGE_WIDTH = 256
    private const val TAG_IMAGE_LENGTH = 257
    private const val TAG_BITS_PER_SAMPLE = 258
    private const val TAG_COMPRESSION = 259
    private const val TAG_PHOTOMETRIC = 262
    private const val TAG_MAKE = 271
    private const val TAG_MODEL = 272
    private const val TAG_STRIP_OFFSETS = 273
    private const val TAG_ORIENTATION = 274
    private const val TAG_SAMPLES_PER_PIXEL = 277
    private const val TAG_ROWS_PER_STRIP = 278
    private const val TAG_STRIP_BYTE_COUNTS = 279
    private const val TAG_PLANAR_CONFIGURATION = 284
    private const val TAG_SUB_IFDS = 330
    private const val TAG_CFA_REPEAT_PATTERN_DIM = 33421
    private const val TAG_CFA_PATTERN = 33422
    private const val TAG_DNG_VERSION = 50706
    private const val TAG_DNG_BACKWARD_VERSION = 50707
    private const val TAG_UNIQUE_CAMERA_MODEL = 50708
    private const val TAG_WHITE_LEVEL = 50717
    private const val TAG_COLOR_MATRIX_1 = 50721
    private const val TAG_AS_SHOT_NEUTRAL = 50728
    private const val TAG_CALIBRATION_ILLUMINANT_1 = 50778
}
