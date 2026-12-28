package org.tenshu.file.proxy.jvm

import kotlinx.coroutines.test.runTest
import org.tenshu.core.Data
import org.tenshu.core.TByteArray
import org.tenshu.core.TString
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.proxy.NoOpPreviewCache
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.proxy.executor.SyncOperationImplementation
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.file.ContentId
import org.tenshu.core.file.File
import org.tenshu.core.file.GetPreview
import org.tenshu.core.file.GetStoredThumbnail
import org.tenshu.core.file.system.UploadFile
import org.tenshu.core.number.toTInteger
import org.tenshu.core.schema.propertyRef
import org.tenshu.core.toTBoolean
import org.tenshu.core.toTByteArray
import org.tenshu.core.toTString
import org.tenshu.file.proxy.FileBytesPropertyWriter
import org.tenshu.file.proxy.ThumbnailLadderRenderer
import org.tenshu.file.test.createFileProxy
import java.awt.image.BufferedImage
import javax.imageio.ImageIO
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import org.tenshu.core.file.system.BackfillThumbnailClasses
import org.tenshu.file.impl.BackfillThumbnailClassesImplementation
import org.tenshu.file.proxy.writeWantedThumbnailClasses
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * How a video's poster frame reaches the stored ladder on a JVM that can take one (Windows, Media
 * Foundation — `photos-video-support.md` §16): through the existing seams, producing the existing
 * artefact. The extractor is faked here so this runs on every OS and JDK; `JvmMfVideoPosterTest`
 * runs the real one on Windows.
 */
class JvmVideoPosterWiringTest {

    /** By default a 1280 × 720 frame, top half green and bottom half blue — what an extractor would hand back. */
    private class FakePoster(
        private val answer: JvmVideoPosterExtractor.Poster = JvmVideoPosterExtractor.Poster.Frame(frame()),
    ) : JvmVideoPosterExtractor {
        val asked = mutableListOf<String>()
        var probes = 0
        override val isAvailable: Boolean get() = true.also { probes++ }
        override fun extract(fileName: String, bytes: ByteArray): JvmVideoPosterExtractor.Poster {
            asked += fileName
            return answer
        }

        companion object {
            fun frame(): BufferedImage = BufferedImage(1280, 720, BufferedImage.TYPE_INT_RGB).apply {
                for (y in 0 until height) for (x in 0 until width) setRGB(x, y, if (y < height / 2) 0x00C000 else 0x0000C0)
            }
        }
    }

    private val proxy = createFileProxy()

    @BeforeTest
    fun forgetUnreadableVideos() = JvmGetPreviewImplementation.UnreadableVideos.clear()

    private fun seedVideo(path: String, poster: ByteArray? = null): File {
        val file = File.create(proxy.tContext, path)
        val contentId = "content-" + path.trim('/')
        proxy.sessionContext.saveData(Entity.create<File>(context = proxy.tContext, composite = file) { set(File.ContentId, contentId) })
        if (poster != null) {
            proxy.fileDatabase.writeRawByteArray(FileBytesPropertyWriter.thumbnailPath(contentId, GetStoredThumbnail.CLASS_LIST), poster)
        }
        proxy.fileDatabase.writeRawByteArray(path, ByteArray(4_096) { 3 })
        return file
    }

    private fun preview(impl: JvmGetPreviewImplementation, file: File, edge: Int, generateFresh: Boolean): TByteArray? {
        val params: Map<String, Data> = buildMap {
            put(GetPreview.Params.WIDTH, edge.toLong().toTInteger(proxy.tContext))
            put(GetPreview.Params.HEIGHT, edge.toLong().toTInteger(proxy.tContext))
            if (generateFresh) put(GetPreview.Params.GENERATE_FRESH, true.toTBoolean(proxy.tContext))
        }
        return (impl as SyncOperationImplementation).execute(
            sessionContext = proxy.sessionContext,
            operationContext = null,
            implementationFactory = OperationImplementationFactory { null },
            caller = file,
            params = params,
        )
    }

    private fun decode(bytes: ByteArray): BufferedImage = assertNotNull(ImageIO.read(bytes.inputStream()), "a real image")

    @Test
    fun aGenerationCallMintsThePosterLikeAnyStill() {
        val poster = FakePoster()
        val impl = JvmGetPreviewImplementation(NoOpPreviewCache, videoPoster = poster)
        val file = seedVideo("/clip.mp4")

        val image = decode(assertNotNull(preview(impl, file, 256, generateFresh = true)).get())

        assertEquals(256 to 144, image.width to image.height, "fitted like an image, never upscaled")
        assertEquals(listOf("clip.mp4"), poster.asked, "handed the file's name, for its container")
        assertEquals(0x00C000, image.getRGB(128, 30) and 0xFFFFFF, "upright: green on top")
    }

    /** Parity with Android: a row with no stored poster and its bytes here is rendered, not left blank. */
    @Test
    fun aListReadWithNoStoredPosterRendersFromTheBytes() {
        val impl = JvmGetPreviewImplementation(NoOpPreviewCache, videoPoster = FakePoster())
        val file = seedVideo("/row.mov")

        val image = decode(assertNotNull(preview(impl, file, 100, generateFresh = false)).get())
        assertEquals(100, maxOf(image.width, image.height))
    }

    @Test
    fun aStoredPosterStillWinsAListRead() {
        val poster = FakePoster()
        val stored = byteArrayOf(5, 5, 5, 5)
        val file = seedVideo("/synced.mp4", poster = stored)

        val preview = preview(JvmGetPreviewImplementation(NoOpPreviewCache, videoPoster = poster), file, 100, generateFresh = false)

        assertContentEquals(stored, assertNotNull(preview).get())
        assertEquals(emptyList(), poster.asked, "no whole-file read for a row a stored class answers")
        assertEquals(0, poster.probes, "nor a Media Foundation start-up: the probe waits until a stored class has missed")
    }

    /** A clip this PC has no codec for: a read shows what a phone minted, a generation call stores nothing. */
    @Test
    fun aFrameThatCannotBeTakenFallsBackOnAReadAndIsNullOnAGeneration() {
        val impl = JvmGetPreviewImplementation(NoOpPreviewCache, videoPoster = FakePoster(JvmVideoPosterExtractor.Poster.Unreadable))
        val stored = byteArrayOf(9, 9, 9, 9)
        val file = seedVideo("/hevc.mov", poster = stored)

        assertContentEquals(stored, assertNotNull(preview(impl, file, 480, generateFresh = false)).get())
        assertNull(preview(impl, file, 480, generateFresh = true), "never the stored class under a fresh mint")
    }

    /** ⚠ A list binds the same row again and again; a clip that gave no frame is not read whole each time. */
    @Test
    fun aReadDoesNotRetryAnUnreadableVideoOnEveryBind() {
        val poster = FakePoster(JvmVideoPosterExtractor.Poster.Unreadable)
        val impl = JvmGetPreviewImplementation(NoOpPreviewCache, videoPoster = poster)
        val file = seedVideo("/no-codec.mov")

        assertNull(preview(impl, file, 100, generateFresh = false))
        assertNull(preview(impl, file, 100, generateFresh = false))
        assertEquals(1, poster.asked.size, "the second bind is answered from the memo")

        preview(impl, file, 100, generateFresh = true)
        assertEquals(2, poster.asked.size, "a generation call always tries")
    }

    /** ⚠⚠ A timeout is not a decline: a generation call throws, so the mint retries it later. */
    @Test
    fun aTimedOutFrameThrowsOnAGenerationAndFallsBackOnARead() {
        val impl = JvmGetPreviewImplementation(NoOpPreviewCache, videoPoster = FakePoster(JvmVideoPosterExtractor.Poster.NotNow))
        val stored = byteArrayOf(4, 4, 4, 4)
        val file = seedVideo("/slow.mp4", poster = stored)

        assertFailsWith<VideoPosterNotNowException> { preview(impl, file, 1024, generateFresh = true) }
        assertContentEquals(stored, assertNotNull(preview(impl, file, 100, generateFresh = false)).get())
    }

    /** The backfill end to end: an unreadable clip is declined for good, a timed-out one is not. */
    @Test
    fun theBackfillDeclinesAnUnreadableClipButNotATimedOutOne() = runTest {
        for ((answer, declined) in listOf(
            JvmVideoPosterExtractor.Poster.Unreadable to true,
            JvmVideoPosterExtractor.Poster.NotNow to false,
        )) {
            val desktop = createFileProxy(backgroundScope, deviceId = "desktop-1")
            desktop.additionalImplementations[GetPreview.ID] = JvmGetPreviewImplementation(NoOpPreviewCache, videoPoster = FakePoster(answer))
            val entity = Entity.create<File>(context = desktop.tContext, composite = File.create(desktop.tContext, "/clip.mp4")) {
                set(File.ContentId, "content-clip")
            }
            desktop.sessionContext.saveData(entity)
            desktop.fileDatabase.writeByteArray("/clip.mp4", ByteArray(4_096) { 1 }.toTByteArray(desktop.tContext))
            desktop.sessionContext.writeWantedThumbnailClasses("phone", setOf(GetStoredThumbnail.CLASS_XLARGE))

            desktop.sessionContext.executeAsync<Data>(operationId = BackfillThumbnailClasses.ID, caller = null, params = emptyMap())

            val decline = desktop.fileDatabase.readBytes(
                BackfillThumbnailClassesImplementation.thumbnailDeclinePath("content-clip", GetStoredThumbnail.CLASS_XLARGE),
            )
            assertEquals(declined, decline != null, "$answer: declined for good = $declined")
            assertNull(desktop.fileDatabase.readBytes(FileBytesPropertyWriter.thumbnailPath("content-clip", GetStoredThumbnail.CLASS_XLARGE)))
        }
    }

    /** ⚠ A cancelled extraction is the caller's cancellation, never a decline at every rung kept for good. */
    @Test
    fun anInterruptedExtractionIsRethrownByBothPaths() {
        val interrupted = object : JvmVideoPosterExtractor {
            override val isAvailable: Boolean get() = true
            override fun extract(fileName: String, bytes: ByteArray): JvmVideoPosterExtractor.Poster =
                throw InterruptedException("cancelled")
        }
        val rungs = listOf(ThumbnailLadderRenderer.Rung(px = 100, format = GetPreview.Params.FORMAT_JPEG, qualities = listOf(null), maxBytes = 1 shl 20))
        assertFailsWith<InterruptedException> {
            JvmThumbnailLadderRenderer(videoPoster = interrupted).render("clip.mp4", ByteArray(16), rungs)
        }
        val file = seedVideo("/cancelled.mp4")
        assertFailsWith<InterruptedException> {
            preview(JvmGetPreviewImplementation(NoOpPreviewCache, videoPoster = interrupted), file, 1024, generateFresh = true)
        }
    }

    @Test
    fun aTimedOutFrameFailsTheWholeLadderRatherThanDecliningIt() {
        val rungs = listOf(ThumbnailLadderRenderer.Rung(px = 100, format = GetPreview.Params.FORMAT_JPEG, qualities = listOf(null), maxBytes = 1 shl 20))
        assertFailsWith<VideoPosterNotNowException> {
            JvmThumbnailLadderRenderer(videoPoster = FakePoster(JvmVideoPosterExtractor.Poster.NotNow)).render("clip.mp4", ByteArray(16), rungs)
        }
    }

    @Test
    fun theLadderTakesOneFrameForEveryRung() {
        val poster = FakePoster()
        val rungs = listOf(100, 256, 1024).map {
            ThumbnailLadderRenderer.Rung(px = it, format = GetPreview.Params.FORMAT_JPEG, qualities = listOf(null), maxBytes = 1 shl 20)
        }

        val outcomes = assertNotNull(JvmThumbnailLadderRenderer(videoPoster = poster).render("clip.mp4", ByteArray(16), rungs))

        assertEquals(listOf("clip.mp4"), poster.asked, "one extraction, not one per rung")
        val edges = outcomes.map { decode((it as ThumbnailLadderRenderer.Outcome.Encoded).bytes).width }
        assertEquals(listOf(100, 256, 1024), edges)
    }

    @Test
    fun withoutAFrameDecoderTheLadderLeavesAVideoToThePerRungPath() {
        val rungs = listOf(ThumbnailLadderRenderer.Rung(px = 100, format = GetPreview.Params.FORMAT_JPEG, qualities = listOf(null), maxBytes = 1 shl 20))
        assertNull(JvmThumbnailLadderRenderer(videoPoster = JvmVideoPosterExtractor.Unavailable).render("clip.mp4", ByteArray(16), rungs))
    }

    /** End to end through `UploadFile`: a video uploaded from a Windows desktop gets the phone's ladder. */
    @Test
    fun aVideoUploadStoresEveryStillRung() = runTest {
        val poster = FakePoster()
        val uploader = createFileProxy(backgroundScope, thumbnailLadderRenderer = JvmThumbnailLadderRenderer(videoPoster = poster))
        uploader.additionalImplementations[GetPreview.ID] = JvmGetPreviewImplementation(NoOpPreviewCache, videoPoster = poster)

        uploader.sessionContext.executeAsync<Data>(
            operationId = UploadFile.ID,
            caller = null,
            params = mapOf<String, Data>(
                UploadFile.Params.PARENT_PATH to "/".toTString(),
                UploadFile.Params.FILE_NAME to "IMG_0001.MOV".toTString(),
                UploadFile.Params.DATA to ByteArray(8_192) { 1 }.toTByteArray(uploader.tContext),
            ),
        )

        val contentId = contentIdOf(uploader, "/IMG_0001.MOV")
        for (thumbnailClass in listOf(GetStoredThumbnail.CLASS_LIST, GetStoredThumbnail.CLASS_LARGE, GetStoredThumbnail.CLASS_XLARGE)) {
            val stored = uploader.fileDatabase.readBytes(FileBytesPropertyWriter.thumbnailPath(contentId, thumbnailClass))
            decode(assertNotNull(stored, "$thumbnailClass must be stored").get())
        }
        assertEquals(1, poster.asked.size, "the upload takes the frame once: ${poster.asked}")
    }

    private suspend fun contentIdOf(proxy: TestProxy, path: String): String {
        val id = DataId.StringDataId.create(proxy.tContext, File.ID, path)
        val row = assertNotNull(proxy.sessionContext.database.getData(id), "the row for $path")
        val contentId = proxy.sessionContext.resolveProperty(row, propertyRef(File.ContentId.id)) as? TString
        return assertNotNull(contentId?.get()?.takeIf { it.isNotEmpty() }, "the content id of $path")
    }
}
