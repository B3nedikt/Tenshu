package org.tenshu.file.proxy.jvm

import app.tenshu.windows.MfVideoFrameExtractor
import app.tenshu.windows.Mp4Boxes
import app.tenshu.windows.Mp4Fixtures
import kotlinx.coroutines.test.runTest
import org.junit.Assume.assumeTrue
import org.tenshu.core.Data
import org.tenshu.core.TString
import org.tenshu.core.common.proxy.NoOpPreviewCache
import org.tenshu.core.entity.DataId
import org.tenshu.core.file.ContentId
import org.tenshu.core.file.File
import org.tenshu.core.file.GetPreview
import org.tenshu.core.file.GetStoredThumbnail
import org.tenshu.core.file.system.UploadFile
import org.tenshu.core.schema.propertyRef
import org.tenshu.core.toTByteArray
import org.tenshu.core.toTString
import org.tenshu.file.impl.UploadFileImplementation
import org.tenshu.file.proxy.FileBytesPropertyWriter
import org.tenshu.file.test.createFileProxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Windows `MOTION` mint end to end, with real Media Foundation (`photos-video-support.md` §17):
 * [Mp4Fixtures]' 2 s clip has its poster offset at 1 s, a key frame there, a green-topped second
 * second — so the clip is that second, 10 frames, upright, H.264 Main. Self-skips off Windows.
 *
 * ⚠ FFM: runs in `jvmFfmTest`, on JDK 25 (gradle/ffm-tests.gradle.kts).
 */
class JvmMfMotionThumbnailTest {

    private val cap = UploadFileImplementation.MAX_MOTION_THUMBNAIL_BYTES

    private fun assumeMf() = assumeTrue("needs Windows: Media Foundation", MfVideoFrameExtractor.isAvailable())

    private fun frames(clip: ByteArray) =
        assertIs<MfVideoFrameExtractor.Decode.Done<List<MfVideoFrameExtractor.Frame>>>(MfVideoFrameExtractor.decodeClip(clip)).value

    private fun MfVideoFrameExtractor.Frame.isGreenAt(x: Int, y: Int): Boolean {
        val p = argb[y * width + x]
        return ((p shr 8) and 0xFF) > ((p shr 16) and 0xFF) && ((p shr 8) and 0xFF) > (p and 0xFF)
    }

    private fun MfVideoFrameExtractor.Frame.isBlueAt(x: Int, y: Int): Boolean {
        val p = argb[y * width + x]
        return (p and 0xFF) > ((p shr 16) and 0xFF) && (p and 0xFF) > ((p shr 8) and 0xFF)
    }

    @Test
    fun theClipIsThePhonesArtefact() {
        assumeMf()
        val clip = assertNotNull(JvmMotionThumbnailRenderer().render(Mp4Fixtures.H264, cap))
        assertTrue(clip.size <= cap)
        val summary = Mp4Boxes.summarise(clip)
        assertEquals(listOf("vide"), summary.handlers, "silent")
        assertEquals(listOf("avc1"), summary.sampleEntries)
        assertEquals(77, summary.avcProfile, "H.264 Main")
        assertEquals(listOf(1), summary.syncSamples, "one key frame")
        assertFalse(summary.hasCompositionOffsets)

        val decoded = frames(clip)
        println("MOTION clip: ${clip.size} B, ${summary.sampleCount} samples, level ${summary.avcLevel}, decoded at ${decoded.map { it.timestampUs / 1000 }} ms")
        // The window is the 1 s key frame to the end: one second. ⚠ Media Foundation's encoder emits a
        // constant 12 fps, so the source's 10 frames come back as 12 over the same second (§17.2).
        assertSpansOneSecond(decoded)
        assertEquals(Mp4Fixtures.WIDTH to Mp4Fixtures.HEIGHT, decoded[0].width to decoded[0].height, "never upscaled")
        assertEquals(0L, decoded[0].timestampUs, "starts at zero")
        assertTrue(decoded[0].isGreenAt(32, 8), "starts on the poster's key frame: the green second")
        assertTrue(decoded[0].isBlueAt(32, 32))
    }

    /** ⚠⚠ Rotation is baked into the pixels, as on Android — a portrait phone clip must not lie on its side. */
    @Test
    fun aRotatedTrackIsBakedUpright() {
        assumeMf()
        val clip = assertNotNull(JvmMotionThumbnailRenderer().render(Mp4Fixtures.withRotation(Mp4Fixtures.H264, 90), cap))
        val first = frames(clip)[0]
        assertEquals(Mp4Fixtures.HEIGHT to Mp4Fixtures.WIDTH, first.width to first.height)
        assertTrue(first.isGreenAt(first.width * 3 / 4, first.height / 2), "turned clockwise: the top is on the right")
        assertTrue(first.isBlueAt(first.width / 4, first.height / 2))
    }

    @Test
    fun anHevcClipMintsOrDeclines() {
        assumeMf()
        val hevc = Mp4Fixtures.HEVC
        assumeTrue("no HEVC fixture", hevc != null)
        // ⚠ Minted wherever this PC decodes HEVC — asked independently, so a container the mint failed to
        // name cannot pass as "no HEVC extension". A decline (null), never a throw, where it cannot.
        val decodable = MfVideoFrameExtractor.extractFrame(hevc!!) is MfVideoFrameExtractor.Outcome.Decoded
        val clip = JvmMotionThumbnailRenderer().render(hevc, cap)
        if (decodable) {
            assertEquals(77, Mp4Boxes.summarise(assertNotNull(clip, "HEVC decodes here, so it must mint")).avcProfile, "re-encoded to H.264")
        } else {
            assertNull(clip)
        }
    }

    @Test
    fun whatIsNotAVideoIsADecline() {
        assumeMf()
        assertNull(JvmMotionThumbnailRenderer().render("not a video".repeat(64).encodeToByteArray(), cap))
    }

    /**
     * ⚠⚠ Past its own budget a clip is a **decline**, as on Android — a file too slow for this PC must not
     * spend the budget again on every backfill tick. (Out of memory and Media Foundation not started
     * are the not-now cases, which throw `MotionNotNowException`.)
     */
    @Test
    fun aClipPastItsBudgetIsADecline() {
        assumeMf()
        assertNull(JvmMotionThumbnailRenderer(decodeTimeoutMs = 0).render(Mp4Fixtures.H264, cap))
    }

    /** Through `UploadFile`: a video uploaded from Windows stores and publishes a motion class. */
    @Test
    fun anUploadFromWindowsStoresTheMotionClass() = runTest {
        assumeMf()
        val proxy = createFileProxy(
            backgroundScope,
            motionThumbnailRenderer = JvmMotionThumbnailRenderer(),
            thumbnailLadderRenderer = JvmThumbnailLadderRenderer(),
        )
        proxy.additionalImplementations[GetPreview.ID] = JvmGetPreviewImplementation(NoOpPreviewCache)
        proxy.sessionContext.executeAsync<Data>(
            operationId = UploadFile.ID,
            caller = null,
            params = mapOf<String, Data>(
                UploadFile.Params.PARENT_PATH to "/".toTString(),
                UploadFile.Params.FILE_NAME to "clip.mp4".toTString(),
                UploadFile.Params.DATA to Mp4Fixtures.H264.toTByteArray(proxy.tContext),
            ),
        )
        val id = DataId.StringDataId.create(proxy.tContext, File.ID, "/clip.mp4")
        val row = assertNotNull(proxy.sessionContext.database.getData(id))
        val contentId = assertNotNull((proxy.sessionContext.resolveProperty(row, propertyRef(File.ContentId.id)) as? TString)?.get())
        val stored = assertNotNull(
            proxy.fileDatabase.readBytes(FileBytesPropertyWriter.thumbnailPath(contentId, GetStoredThumbnail.CLASS_MOTION))?.get(),
            "the motion class is stored beside the poster ladder",
        )
        assertSpansOneSecond(frames(stored))
    }

    /** The clip's frames cover the window's one second: last timestamp plus one frame pitch. */
    private fun assertSpansOneSecond(frames: List<MfVideoFrameExtractor.Frame>) {
        assertTrue(frames.size in 10..12, "${frames.size} frames")
        val pitch = frames.last().timestampUs - frames[frames.size - 2].timestampUs
        val spanMs = (frames.last().timestampUs + pitch) / 1000
        assertTrue(spanMs in 950..1050, "the clip spans ${spanMs} ms, not the window's 1000")
    }
}
