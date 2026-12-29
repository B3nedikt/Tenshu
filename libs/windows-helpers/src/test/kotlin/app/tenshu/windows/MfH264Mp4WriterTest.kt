package app.tenshu.windows

import app.tenshu.windows.MfVideoFrameExtractor.Decode
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [MfH264Mp4Writer] and the decodes the `MOTION` path is built on: the NV12 decode the mint reads,
 * the encode it writes, and the clip decode the grid player shows.
 */
class MfH264Mp4WriterTest {

    private fun assumeMf() = assumeTrue("needs Windows: Media Foundation", MfVideoFrameExtractor.isAvailable())

    /** [width] × [height] I420, the top half [top] and the bottom half blue, as (Y, U, V). */
    private fun frame(width: Int, height: Int, top: IntArray, presentationUs: Long): MfH264Mp4Writer.I420Frame {
        val data = ByteArray(width * height * 3 / 2)
        val chromaWidth = width / 2
        val chromaHeight = height / 2
        for (y in 0 until height) for (x in 0 until width) {
            data[y * width + x] = (if (y < height / 2) top[0] else BLUE[0]).toByte()
        }
        for (y in 0 until chromaHeight) for (x in 0 until chromaWidth) {
            val colour = if (y < chromaHeight / 2) top else BLUE
            data[width * height + y * chromaWidth + x] = colour[1].toByte()
            data[width * height + chromaWidth * chromaHeight + y * chromaWidth + x] = colour[2].toByte()
        }
        return MfH264Mp4Writer.I420Frame(data, presentationUs)
    }

    /** 3 s at 12 fps, 256 × 144 — the `MOTION` class's shape — red for 1.5 s, then green. */
    private fun clipFrames(): List<MfH264Mp4Writer.I420Frame> =
        (0 until 36).map { i -> frame(256, 144, if (i < 18) RED else GREEN, i * 1_000_000L / 12) }

    private fun encode(bitrate: Int = 218_000) = assertIs<Decode.Done<ByteArray>>(
        MfH264Mp4Writer.encode(clipFrames(), 256, 144, frameRate = 12, bitrateBps = bitrate),
    ).value

    /**
     * ⚠⚠ What a phone's decoder is handed. Android's `MediaCodec` and iOS's VideoToolbox decode
     * H.264 Main up to level 4+ at this size; a High-profile or B-frame stream would also play there,
     * but Main without reordering is the shape no hardware decoder in the field refuses.
     */
    @Test
    fun theClipIsAnH264MainMp4WithOneKeyFrameAndNoAudio() {
        assumeMf()
        val bytes = encode()
        val summary = Mp4Boxes.summarise(bytes)
        println("MOTION clip: ${bytes.size} B, avcC profile ${summary.avcProfile} level ${summary.avcLevel}, sync ${summary.syncSamples}")
        assertEquals(listOf("vide"), summary.handlers, "one video track, no sound")
        assertEquals(listOf("avc1"), summary.sampleEntries)
        assertEquals(MfH264Mp4Writer.H264_PROFILE_MAIN, summary.avcProfile, "Main profile")
        val level = assertNotNull(summary.avcLevel)
        assertTrue(level in 10..30, "level $level is at most 3.0")
        assertEquals(36, summary.sampleCount)
        assertEquals(listOf(1), summary.syncSamples, "one key frame: the loop's first")
        assertFalse(summary.hasCompositionOffsets, "no B-frames, so no reordering")
    }

    @Test
    fun theBitrateIsATargetTheClipLandsNear() {
        assumeMf()
        val bytes = encode(218_000)
        // 3 s at 218 kbps is ~82 KB; a flat synthetic picture comes in far under, never over the cap.
        assertTrue(bytes.size in 1_000..96 * 1024, "${bytes.size} B")
    }

    @Test
    fun theClipDecodesBackFrameForFrameAtItsOwnTimes() {
        assumeMf()
        val frames = assertIs<Decode.Done<List<MfVideoFrameExtractor.Frame>>>(MfVideoFrameExtractor.decodeClip(encode())).value
        assertEquals(36, frames.size)
        assertEquals(256 to 144, frames[0].width to frames[0].height)
        assertEquals(0L, frames[0].timestampUs)
        assertTrue(frames.zipWithNext().all { (a, b) -> b.timestampUs > a.timestampUs }, "presentation order")
        assertEquals(35 * 1_000_000L / 12 / 1000, frames.last().timestampUs / 1000, "the source's own timing, to the ms")
        assertEquals(Colour.RED, frames[0].colourAt(128, 36))
        assertEquals(Colour.GREEN, frames[30].colourAt(128, 36))
        assertEquals(Colour.BLUE, frames[30].colourAt(128, 108))
    }

    @Test
    fun aClipPastTheFrameBoundIsRefused() {
        assumeMf()
        assertEquals(Decode.Failed, MfVideoFrameExtractor.decodeClip(encode(), maxFrames = 10))
    }

    /** The mint's decode: NV12, cropped to the 40 visible rows of a 48-row coded frame, chroma from the coded height. */
    @Test
    fun theNv12DecodeIsTheVisiblePictureWithItsChromaInPlace() {
        assumeMf()
        var track: MfVideoFrameExtractor.VideoTrack? = null
        val frames = mutableListOf<MfVideoFrameExtractor.Nv12Frame>()
        val outcome = MfVideoFrameExtractor.decodeNv12(Mp4Fixtures.H264, seekUsFor = { 1_000_000L }) { t, _, frame ->
            track = t
            frames += frame()
            frames.size < 3
        }
        assertIs<Decode.Done<Unit>>(outcome)
        assertEquals(2_000_000L, track?.durationUs)
        val first = frames.first()
        assertEquals(1_000_000L, first.timestampUs, "from the key frame at the seek target")
        assertEquals(Mp4Fixtures.WIDTH to Mp4Fixtures.HEIGHT, first.width to first.height)
        fun yuvAt(x: Int, y: Int): IntArray {
            val uv = first.uvOffset + (y / 2) * first.uvRowBytes + (x / 2) * 2
            return intArrayOf(first.data[y * first.width + x].toInt() and 0xFF, first.data[uv].toInt() and 0xFF, first.data[uv + 1].toInt() and 0xFF)
        }
        assertNear(GREEN, yuvAt(32, 8), "the top is green")
        assertNear(BLUE, yuvAt(32, 32), "the bottom is blue — so the chroma plane starts at the coded height")
    }

    @Test
    fun theNv12DecodeStopsWhenTold() {
        assumeMf()
        var offered = 0
        MfVideoFrameExtractor.decodeNv12(Mp4Fixtures.H264) { _, _, _ -> offered++; false }
        assertEquals(1, offered)
    }

    @Test
    fun anHevcClipDecodesToNv12OrNamesItsCodec() {
        assumeMf()
        val hevc = Mp4Fixtures.HEVC
        assumeTrue("no HEVC fixture", hevc != null)
        when (val outcome = MfVideoFrameExtractor.decodeNv12(hevc!!) { _, _, frame -> frame(); false }) {
            is Decode.Done -> Unit
            is Decode.NoCodec -> assertEquals("HEVC", outcome.videoFormat)
            else -> error("an HEVC clip is decoded or names its codec, never $outcome")
        }
    }

    @Test
    fun notAVideoIsNeverDone() {
        assumeMf()
        val outcome = MfVideoFrameExtractor.decodeClip("not a video".repeat(64).encodeToByteArray())
        assertFalse(outcome is Decode.Done, "$outcome")
        assertIs<Decode.NoCodec>(MfVideoFrameExtractor.decodeClip(ByteArray(0)))
    }

    /** The mint has bytes and no name: the container is named from the bytes, as an extension would. */
    @Test
    fun theContainerIsNamedFromItsBytes() {
        assertEquals("video/mp4", MfVideoFrameExtractor.contentTypeOf(Mp4Fixtures.H264))
        val qt = byteArrayOf(0, 0, 0, 20) + "ftypqt  ".toByteArray(Charsets.ISO_8859_1) + ByteArray(8)
        assertEquals("video/quicktime", MfVideoFrameExtractor.contentTypeOf(qt))
        val ebml = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()) + "....B\u0082\u0084webm".toByteArray(Charsets.ISO_8859_1)
        assertEquals("video/webm", MfVideoFrameExtractor.contentTypeOf(ebml))
        assertEquals("video/x-matroska", MfVideoFrameExtractor.contentTypeOf(byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte(), 1, 2)))
        assertEquals("video/avi", MfVideoFrameExtractor.contentTypeOf("RIFF\u0000\u0000\u0000\u0000AVI LIST".toByteArray(Charsets.ISO_8859_1)))
        assertEquals(null, MfVideoFrameExtractor.contentTypeOf("plain text".toByteArray()))
    }

    @Test
    fun aBadArgumentIsFailedNotAThrow() {
        assertEquals(Decode.Failed, MfH264Mp4Writer.encode(listOf(frame(4, 4, RED, 0)), 3, 4, 12, 1000))
        assertEquals(Decode.Failed, MfH264Mp4Writer.encode(emptyList(), 4, 4, 12, 1000))
    }

    @Test
    fun aClipPastTheLongEdgeCapIsRefusedBeforeItsCopy() {
        assumeMf()
        assertEquals(Decode.Failed, MfVideoFrameExtractor.decodeClip(Mp4Fixtures.H264, maxLongEdge = 32))
    }

    @Test
    fun aWriteOffWindowsIsFailed() {
        assumeTrue("off Windows only", !MfVideoFrameExtractor.isAvailable() &&
            MfVideoFrameExtractor.availability() == MfVideoFrameExtractor.Availability.UNAVAILABLE)
        assertEquals(Decode.Failed, MfH264Mp4Writer.encode(listOf(frame(2, 2, RED, 0)), 2, 2, 12, 1000))
    }

    private fun assertNear(expected: IntArray, actual: IntArray, message: String) {
        assertTrue(expected.indices.all { Math.abs(expected[it] - actual[it]) <= 24 }, "$message: ${actual.toList()} vs ${expected.toList()}")
    }

    private enum class Colour { RED, GREEN, BLUE }

    private fun MfVideoFrameExtractor.Frame.colourAt(x: Int, y: Int): Colour {
        val pixel = argb[y * width + x]
        val r = (pixel shr 16) and 0xFF
        val g = (pixel shr 8) and 0xFF
        val b = pixel and 0xFF
        return when (maxOf(r, g, b)) {
            r -> Colour.RED
            g -> Colour.GREEN
            else -> Colour.BLUE
        }
    }

    private companion object {
        val RED = intArrayOf(81, 90, 240)
        val GREEN = intArrayOf(145, 54, 34)
        val BLUE = intArrayOf(41, 240, 110)
    }
}
