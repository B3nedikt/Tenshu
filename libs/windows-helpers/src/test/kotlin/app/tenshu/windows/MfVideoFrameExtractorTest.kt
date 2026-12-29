package app.tenshu.windows

import app.tenshu.windows.MfVideoFrameExtractor.Outcome
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.MemorySegment
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [MfVideoFrameExtractor] against [Mp4Fixtures]' videos: 64 × 40, key frames at 0 s and 1 s, a top half
 * that is red for the first second and green for the second, a bottom half that is blue.
 */
class MfVideoFrameExtractorTest {

    private val isWindows = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)

    private fun assumeMf() = assumeTrue("needs Windows: Media Foundation", MfVideoFrameExtractor.isAvailable())

    private fun decoded(outcome: Outcome): MfVideoFrameExtractor.Frame = assertIs<Outcome.Decoded>(outcome, "$outcome").frame

    private fun extract(bytes: ByteArray = Mp4Fixtures.H264, contentType: String? = "video/mp4", atUs: Long) =
        MfVideoFrameExtractor.extractFrame(bytes, contentType) { atUs }

    private enum class Colour { RED, GREEN, BLUE }

    /** The dominant channel at ([x], [y]) — a compressed 64 × 40 clip does not keep exact values. */
    private fun MfVideoFrameExtractor.Frame.colourAt(x: Int, y: Int): Colour {
        val pixel = argb[y * width + x]
        assertEquals(0xFF, pixel ushr 24, "opaque")
        val r = (pixel shr 16) and 0xFF
        val g = (pixel shr 8) and 0xFF
        val b = pixel and 0xFF
        return when (maxOf(r, g, b)) {
            r -> Colour.RED
            g -> Colour.GREEN
            else -> Colour.BLUE
        }
    }

    private fun MfVideoFrameExtractor.Frame.topAndBottom() =
        colourAt(width / 2, height / 4) to colourAt(width / 2, height * 3 / 4)

    @Test
    fun mediaFoundationIsCallableOnEveryWindowsHost() {
        assumeTrue("needs Windows", isWindows)
        assertTrue(MfVideoFrameExtractor.isAvailable())
        assertEquals(MfVideoFrameExtractor.Availability.AVAILABLE, MfVideoFrameExtractor.availability())
    }

    @Test
    fun offWindowsNothingIsCalledAndTheAnswerIsFailed() {
        assumeTrue("off Windows only", !isWindows)
        assertFalse(MfVideoFrameExtractor.isAvailable())
        assertEquals(MfVideoFrameExtractor.Availability.UNAVAILABLE, MfVideoFrameExtractor.availability(), "for good, not for now")
        assertEquals(Outcome.Failed, extract(atUs = 0))
    }

    @Test
    fun thePosterOffsetLandsOnItsKeyFrame() {
        assumeMf()
        val frame = decoded(extract(atUs = 1_000_000))
        assertEquals(Mp4Fixtures.WIDTH to Mp4Fixtures.HEIGHT, frame.width to frame.height, "cropped to the 40-row picture, not the padded 48")
        assertEquals(Colour.GREEN to Colour.BLUE, frame.topAndBottom(), "the second second's frame, upright")
        assertEquals(1_000_000L, frame.timestampUs)
    }

    /** ⚠ D4's rule as Media Foundation can keep it: the sync frame at or before the offset, never a decode forward. */
    @Test
    fun aPositionBetweenKeyFramesTakesTheOneBeforeIt() {
        assumeMf()
        val frame = decoded(extract(atUs = 1_450_000))
        assertEquals(Colour.GREEN, frame.topAndBottom().first)
        assertEquals(1_000_000L, frame.timestampUs, "the key frame, not frame 14")

        val early = decoded(extract(atUs = 600_000))
        assertEquals(Colour.RED, early.topAndBottom().first)
        assertEquals(0L, early.timestampUs)
    }

    @Test
    fun noPositionIsTheFirstFrame() {
        assumeMf()
        val frame = decoded(extract(atUs = 0))
        assertEquals(Colour.RED to Colour.BLUE, frame.topAndBottom())
    }

    @Test
    fun theCallbackIsHandedTheDuration() {
        assumeMf()
        var duration = -1L
        decoded(MfVideoFrameExtractor.extractFrame(Mp4Fixtures.H264, "video/mp4") { duration = it; 0L })
        assertEquals(2_000_000L, duration)
    }

    /** Android's `getFrameAtTime()` without a time is the last resort; so is the start here. */
    @Test
    fun aPositionPastTheEndStillYieldsAPicture() {
        assumeMf()
        decoded(extract(atUs = 60_000_000))
    }

    @Test
    fun theContentTypeIsAHintNotARequirement() {
        assumeMf()
        decoded(extract(contentType = null, atUs = 1_000_000))
        // A .mov is read by the same MPEG-4 source.
        decoded(extract(contentType = "video/quicktime", atUs = 1_000_000))
    }

    /**
     * ⚠⚠ The portrait rule. An iPhone stores a portrait clip on its side and says "turn 90° clockwise"
     * in the track header; a poster that ignored it would lie on its side on every device. Media
     * Foundation reports the turn as `MF_MT_VIDEO_ROTATION`, and this pins which way round it means.
     */
    @Test
    fun aRotatedTrackIsTurnedUpright() {
        assumeMf()
        val quarter = decoded(extract(bytes = Mp4Fixtures.withRotation(Mp4Fixtures.H264, 90), atUs = 1_000_000))
        assertEquals(Mp4Fixtures.HEIGHT to Mp4Fixtures.WIDTH, quarter.width to quarter.height)
        // Turned clockwise, the stored top (green) is on the right and the bottom (blue) on the left.
        assertEquals(Colour.GREEN, quarter.colourAt(quarter.width * 3 / 4, quarter.height / 2))
        assertEquals(Colour.BLUE, quarter.colourAt(quarter.width / 4, quarter.height / 2))

        val half = decoded(extract(bytes = Mp4Fixtures.withRotation(Mp4Fixtures.H264, 180), atUs = 1_000_000))
        assertEquals(Mp4Fixtures.WIDTH to Mp4Fixtures.HEIGHT, half.width to half.height)
        assertEquals(Colour.BLUE to Colour.GREEN, half.topAndBottom())

        val threeQuarters = decoded(extract(bytes = Mp4Fixtures.withRotation(Mp4Fixtures.H264, 270), atUs = 1_000_000))
        assertEquals(Mp4Fixtures.HEIGHT to Mp4Fixtures.WIDTH, threeQuarters.width to threeQuarters.height)
        assertEquals(Colour.GREEN, threeQuarters.colourAt(threeQuarters.width / 4, threeQuarters.height / 2))
        assertEquals(Colour.BLUE, threeQuarters.colourAt(threeQuarters.width * 3 / 4, threeQuarters.height / 2))
    }

    /** An iPhone's codec. Decoded where the *HEVC Video Extensions* are installed, NoCodec where not — never Failed. */
    @Test
    fun anHevcClipIsDecodedOrNamesItsMissingCodec() {
        assumeMf()
        val hevc = Mp4Fixtures.HEVC
        assumeTrue("no HEVC fixture", hevc != null)
        when (val outcome = MfVideoFrameExtractor.extractFrame(hevc!!, "video/quicktime") { 1_000_000L }) {
            is Outcome.Decoded -> assertEquals(Colour.GREEN to Colour.BLUE, outcome.frame.topAndBottom())
            is Outcome.NoCodec -> assertEquals("HEVC", outcome.videoFormat)
            Outcome.Failed, Outcome.TryLater -> error("an HEVC clip is decoded or names its codec, never $outcome")
        }
    }

    @Test
    fun bytesThatAreNotAVideoAreNotDecoded() {
        assumeMf()
        val outcome = extract(bytes = "not a video at all".repeat(64).encodeToByteArray(), atUs = 0)
        assertFalse(outcome is Outcome.Decoded, "$outcome")
        assertIs<Outcome.NoCodec>(MfVideoFrameExtractor.extractFrame(ByteArray(0)))
    }

    @Test
    fun aTruncatedVideoFailsRatherThanCrashing() {
        assumeMf()
        val bytes = Mp4Fixtures.H264
        for (keep in listOf(16, bytes.size / 3, bytes.size / 2, bytes.size - 40)) {
            val outcome = extract(bytes = bytes.copyOf(keep), atUs = 1_000_000)
            assertFalse(outcome is Outcome.Decoded && outcome.frame.width != Mp4Fixtures.WIDTH, "$keep bytes: $outcome")
        }
        decoded(extract(atUs = 1_000_000)) // and the next whole one still decodes
    }

    @Test
    fun aCallerThatNeverInitialisedComStillDecodes() {
        assumeMf()
        var outcome: Outcome? = null
        val thread = Thread { outcome = extract(atUs = 1_000_000) }
        thread.start()
        thread.join()
        decoded(outcome!!)
    }

    /** A Swing thread can be a single-threaded apartment; the worker is what joins the MTA, not the caller. */
    @Test
    fun aCallerInASingleThreadedApartmentStillDecodes() {
        assumeMf()
        val coInitializeEx = MfFfm.function("ole32.dll", "CoInitializeEx", FunctionDescriptor.of(MfFfm.INT, MfFfm.PTR, MfFfm.INT))
        val coUninitialize = MfFfm.function("ole32.dll", "CoUninitialize", FunctionDescriptor.ofVoid())
        var outcome: Outcome? = null
        val thread = Thread {
            val joined = (coInitializeEx.invokeWithArguments(MemorySegment.NULL, COINIT_APARTMENTTHREADED) as Int) >= 0
            try {
                outcome = extract(atUs = 1_000_000)
            } finally {
                if (joined) coUninitialize.invokeWithArguments()
            }
        }
        thread.start()
        thread.join()
        decoded(outcome!!)
    }

    /** The worker is held until the caller has its answer, so a caller that waited for it cannot pass. */
    @Test
    fun aCallPastItsTimeoutIsTryLaterAndTheNextOneStillDecodes() {
        assumeMf()
        val release = CountDownLatch(1)
        val workerDone = AtomicBoolean(false)
        val outcome = MfVideoFrameExtractor.extractFrame(Mp4Fixtures.H264, "video/mp4", timeoutMs = 200) {
            // Bounded only so a broken wait cannot hang the suite; the assertion below fails it first.
            release.await(30, TimeUnit.SECONDS)
            workerDone.set(true)
            0L
        }
        try {
            assertEquals(Outcome.TryLater, outcome, "transient, not Failed: a mint retries it")
            assertFalse(workerDone.get(), "the caller waited for its timeout, not for the worker")
        } finally {
            release.countDown()
        }
        decoded(extract(atUs = 1_000_000))
    }

    /** ⚠ A cancellation is the caller's: rethrown, and the thread's interrupt status kept. */
    @Test
    fun anInterruptedCallerIsNotToldItFailed() {
        assumeMf()
        Thread.currentThread().interrupt()
        try {
            assertFailsWith<InterruptedException> { extract(atUs = 1_000_000) }
            assertTrue(Thread.currentThread().isInterrupted, "the interrupt is kept for the caller")
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun containersAreNamedByTheirExtension() {
        assertEquals("video/mp4", MfVideoFrameExtractor.contentTypeFor("IMG_0001.MP4"))
        assertEquals("video/quicktime", MfVideoFrameExtractor.contentTypeFor("IMG_0001.MOV"))
        assertEquals("video/x-matroska", MfVideoFrameExtractor.contentTypeFor("a.b.mkv"))
        assertNull(MfVideoFrameExtractor.contentTypeFor("clip"))
        assertEquals("video/webm", MfVideoFrameExtractor.contentTypeFor("clip.WEBM"))
        assertNull(MfVideoFrameExtractor.contentTypeFor("clip.unknown"))
    }

    @Test
    fun mediaFoundationsClockwiseTurnIsTheExifOrientationThatShowsTheFrame() {
        assertEquals(1, MfVideoFrameExtractor.orientationFor(0))
        assertEquals(6, MfVideoFrameExtractor.orientationFor(90))
        assertEquals(3, MfVideoFrameExtractor.orientationFor(180))
        assertEquals(8, MfVideoFrameExtractor.orientationFor(270))
        assertEquals(8, MfVideoFrameExtractor.orientationFor(-90))
        assertEquals(1, MfVideoFrameExtractor.orientationFor(45))
    }

    private companion object {
        const val COINIT_APARTMENTTHREADED = 2
    }
}
