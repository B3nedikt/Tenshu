package org.tenshu.file.proxy.jvm

import app.tenshu.macos.MacVideoFrame
import app.tenshu.windows.Mp4Fixtures
import kotlinx.coroutines.test.runTest
import org.junit.Assume.assumeTrue
import org.tenshu.core.Data
import org.tenshu.core.TString
import org.tenshu.core.TByteArray
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.proxy.IncomingFiles
import org.tenshu.core.common.proxy.JvmFileDatabase
import org.tenshu.core.common.proxy.NoOpPreviewCache
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.PreviewCache
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.proxy.executor.SyncOperationImplementation
import org.tenshu.core.entity.Entity
import org.tenshu.core.file.GetData
import org.tenshu.core.number.toTInteger
import org.tenshu.core.toTBoolean
import org.tenshu.core.entity.DataId
import org.tenshu.core.file.ContentId
import org.tenshu.core.file.File
import org.tenshu.core.file.GetPreview
import org.tenshu.core.file.GetStoredThumbnail
import org.tenshu.core.file.system.UploadFile
import org.tenshu.core.schema.propertyRef
import org.tenshu.core.toTByteArray
import org.tenshu.core.toTString
import org.tenshu.file.proxy.FileBytesPropertyWriter
import org.tenshu.file.proxy.ThumbnailLadderRenderer
import org.tenshu.file.test.createFileProxy
import java.awt.image.BufferedImage
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Mac poster with the real AVFoundation helper: a video's stills are taken from the stored
 * file by its path, at the shared poster offset (1 s into [Mp4Fixtures]' 2 s clip, its
 * green-topped key frame), and the video is never handed over as an array. The AVFoundation
 * tests skip themselves off macOS; the wiring ones run everywhere.
 */
class JvmMacVideoPosterTest {

    private val directory = Files.createTempDirectory("mac-video-poster")

    private fun stored(name: String, bytes: ByteArray): String =
        Files.write(directory.resolve(name), bytes).toAbsolutePath().toString()

    private fun assumeMac() = assumeTrue("needs macOS: AVFoundation through image-decode-helper", MacVideoFrame.isAvailable())

    private fun red(rgb: Int) = (rgb shr 16) and 0xFF
    private fun green(rgb: Int) = (rgb shr 8) and 0xFF
    private fun blue(rgb: Int) = rgb and 0xFF

    private fun assertGreenOverBlue(image: BufferedImage) {
        val top = image.getRGB(image.width / 2, image.height / 4)
        val bottom = image.getRGB(image.width / 2, image.height * 3 / 4)
        assertTrue(green(top) > red(top) && green(top) > blue(top), "the 1 s key frame's green top: %06X".format(top and 0xFFFFFF))
        assertTrue(blue(bottom) > red(bottom) && blue(bottom) > green(bottom), "a blue bottom: %06X".format(bottom and 0xFFFFFF))
    }

    @Test
    fun aVideoUploadedOnAMac_storesItsPoster_fromTheStoredFile() = runTest {
        assumeMac()
        val proxy = createFileProxy(backgroundScope, thumbnailLadderRenderer = JvmThumbnailLadderRenderer())
        // The desktop's own store answers the path; the proxy's in-memory one holds the rest.
        val onDisk = JvmFileDatabase(directory.toFile()).apply { writeRawByteArray("/clip.mp4", Mp4Fixtures.H264) }
        val database = object : FileDatabase by proxy.fileDatabase {
            override fun localPath(filePath: String): String? = onDisk.localPath(filePath)
            override fun incomingFiles(): IncomingFiles? = proxy.fileDatabase.incomingFiles()
        }
        proxy.additionalImplementations[GetPreview.ID] = JvmGetPreviewImplementation(NoOpPreviewCache, fileDatabase = database)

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
        for (thumbnailClass in listOf(GetStoredThumbnail.CLASS_LIST, GetStoredThumbnail.CLASS_LARGE)) {
            val bytes = assertNotNull(
                proxy.fileDatabase.readBytes(FileBytesPropertyWriter.thumbnailPath(contentId, thumbnailClass))?.get(),
                "$thumbnailClass must be stored",
            )
            val image = assertNotNull(ImageIO.read(bytes.inputStream()))
            assertEquals(Mp4Fixtures.WIDTH to Mp4Fixtures.HEIGHT, image.width to image.height, "a 64 px clip is never upscaled")
            assertGreenOverBlue(image)
        }
    }

    @Test
    fun aPortraitClip_comesBackUpright_andNoLargerThanAsked() {
        assumeMac()
        val turned = stored("portrait.mp4", Mp4Fixtures.withRotation(Mp4Fixtures.H264, 90))
        val upright = assertIs<JvmVideoPosterExtractor.Poster.Frame>(JvmVideoPosterExtractor.Mac.extractStored("portrait.mp4", turned, 2048)).image
        assertEquals(Mp4Fixtures.HEIGHT to Mp4Fixtures.WIDTH, upright.width to upright.height)

        val flat = stored("flat.mp4", Mp4Fixtures.H264)
        val small = assertIs<JvmVideoPosterExtractor.Poster.Frame>(JvmVideoPosterExtractor.Mac.extractStored("flat.mp4", flat, 32)).image
        assertEquals(32 to 20, small.width to small.height)
        assertGreenOverBlue(small)
    }

    @Test
    fun anHevcClip_givesItsPoster() {
        assumeMac()
        val hevc = Mp4Fixtures.HEVC
        assumeTrue("no HEVC fixture", hevc != null)
        val image = assertIs<JvmVideoPosterExtractor.Poster.Frame>(
            JvmVideoPosterExtractor.Mac.extractStored("clip.mp4", stored("hevc.mp4", hevc!!), 2048),
        ).image
        assertGreenOverBlue(image)
    }

    private fun seedVideo(proxy: TestProxy, path: String): File {
        val file = File.create(proxy.tContext, path)
        proxy.sessionContext.saveData(Entity.create<File>(context = proxy.tContext, composite = file) { set(File.ContentId, "content-" + path.trim('/')) })
        return file
    }

    private fun preview(proxy: TestProxy, impl: JvmGetPreviewImplementation, file: File, generateFresh: Boolean): TByteArray? =
        (impl as SyncOperationImplementation).execute(
            sessionContext = proxy.sessionContext,
            operationContext = null,
            implementationFactory = OperationImplementationFactory { null },
            caller = file,
            params = buildMap<String, Data> {
                put(GetPreview.Params.WIDTH, 100L.toTInteger(proxy.tContext))
                put(GetPreview.Params.HEIGHT, 100L.toTInteger(proxy.tContext))
                if (generateFresh) put(GetPreview.Params.GENERATE_FRESH, true.toTBoolean(proxy.tContext))
            },
        )

    /** An extractor that reads by path and answers [answer], counting what it was asked. */
    private class ByPath(var answer: JvmVideoPosterExtractor.Poster) : JvmVideoPosterExtractor {
        var stored = 0
        var arrays = 0
        override val isAvailable: Boolean get() = true
        override val readsStoredFiles: Boolean get() = true
        override fun extract(fileName: String, bytes: ByteArray): JvmVideoPosterExtractor.Poster {
            arrays++
            return JvmVideoPosterExtractor.Poster.Unreadable
        }
        override fun extractStored(fileName: String, localPath: String, maxEdge: Int): JvmVideoPosterExtractor.Poster {
            stored++
            return answer
        }
    }

    private fun frame() = JvmVideoPosterExtractor.Poster.Frame(BufferedImage(320, 200, BufferedImage.TYPE_INT_RGB))

    /** Counts what `GetData` would have read whole. */
    private class Store(private val real: FileDatabase, private val local: JvmFileDatabase) : FileDatabase by real {
        var wholeReads = 0
        override fun readBytes(filePath: String) = real.readBytes(filePath).also { wholeReads++ }
        override fun localPath(filePath: String): String? = local.localPath(filePath)
        override fun fileSize(filePath: String): Long? = local.fileSize(filePath)
        override fun lastModifiedMs(filePath: String): Long? = local.lastModifiedMs(filePath)
        override fun incomingFiles(): IncomingFiles? = real.incomingFiles()
    }

    /** The preview of a video read by path asks for the path and nothing else: no `GetData`, no array. */
    @Test
    fun aPreviewReadByPath_neverReadsTheVideoWhole() {
        JvmGetPreviewImplementation.UnreadableVideos.clear()
        val proxy = createFileProxy()
        proxy.additionalImplementations[GetData.ID] = object : SyncOperationImplementation {
            override fun <T : Data?> execute(
                sessionContext: SessionContext,
                operationContext: OperationContext?,
                implementationFactory: OperationImplementationFactory,
                caller: Any?,
                params: Map<String, Data>?,
            ): T = error("the video was read whole")
        }
        val local = JvmFileDatabase(directory.toFile()).apply { writeRawByteArray("/film.mp4", ByteArray(64)) }
        val store = Store(proxy.fileDatabase, local)
        val poster = ByPath(frame())
        val impl = JvmGetPreviewImplementation(NoOpPreviewCache, videoPoster = poster, fileDatabase = store, maxDecodeBytes = 8)
        val file = seedVideo(proxy, "/film.mp4")

        assertNotNull(preview(proxy, impl, file, generateFresh = true), "a file over the array budget still gives a poster")
        assertNotNull(preview(proxy, impl, file, generateFresh = false))
        assertEquals(2, poster.stored)
        assertEquals(0, poster.arrays)
        assertEquals(0, store.wholeReads)
    }

    /** ⚠⚠ A decline is kept for good under a content id a move keeps: a file that is not here must fail a mint instead. */
    @Test
    fun aMintOfAFileThatIsNotHere_fails_andAReadFallsBack() {
        JvmGetPreviewImplementation.UnreadableVideos.clear()
        val proxy = createFileProxy()
        val store = Store(proxy.fileDatabase, JvmFileDatabase(directory.toFile()))
        val impl = JvmGetPreviewImplementation(NoOpPreviewCache, videoPoster = ByPath(frame()), fileDatabase = store)
        val file = seedVideo(proxy, "/moved.mp4")

        assertFailsWith<VideoPosterNotNowException> { preview(proxy, impl, file, generateFresh = true) }
        assertNull(preview(proxy, impl, file, generateFresh = false))
    }

    /** The cached frame belongs to the file as it is on disk: once the file changes, it is taken again. */
    @Test
    fun aCachedPoster_isNotServedForAChangedFile_andAFailedReadIsNotRepeatedOnEveryBind() {
        JvmGetPreviewImplementation.UnreadableVideos.clear()
        val proxy = createFileProxy()
        val local = JvmFileDatabase(directory.toFile()).apply { writeRawByteArray("/film.mp4", ByteArray(64)) }
        val poster = ByPath(frame())
        val cache = object : PreviewCache {
            val entries = mutableMapOf<String, ByteArray>()
            override fun get(contentHash: String, width: Int, height: Int): ByteArray? = entries["$contentHash:$width:$height"]
            override fun put(contentHash: String, width: Int, height: Int, bytes: ByteArray): Boolean {
                entries["$contentHash:$width:$height"] = bytes
                return true
            }
        }
        val impl = JvmGetPreviewImplementation(cache, videoPoster = poster, fileDatabase = Store(proxy.fileDatabase, local))
        val file = seedVideo(proxy, "/film.mp4")

        assertNotNull(preview(proxy, impl, file, generateFresh = false))
        assertNotNull(preview(proxy, impl, file, generateFresh = false))
        assertEquals(1, poster.stored, "the second read is the cache's")

        local.writeRawByteArray("/film.mp4", ByteArray(65))
        assertNotNull(preview(proxy, impl, file, generateFresh = false))
        assertEquals(2, poster.stored, "another file under the same content id is not the cached one")

        local.writeRawByteArray("/film.mp4", ByteArray(66))
        poster.answer = JvmVideoPosterExtractor.Poster.NotNow
        assertNull(preview(proxy, impl, file, generateFresh = false))
        assertNull(preview(proxy, impl, file, generateFresh = false))
        assertEquals(3, poster.stored, "one try, then the row is left alone for a while")
    }

    /** ⚠ A decline is kept for good, so only what the file itself says may be one. */
    @Test
    fun whatIsNoVideo_isUnreadable_andAMissingFile_isOnlyNotNow() {
        assumeMac()
        val text = stored("notes.mp4", "not a movie".encodeToByteArray())
        assertEquals(JvmVideoPosterExtractor.Poster.Unreadable, JvmVideoPosterExtractor.Mac.extractStored("notes.mp4", text, 256))
        assertEquals(
            JvmVideoPosterExtractor.Poster.NotNow,
            JvmVideoPosterExtractor.Mac.extractStored("gone.mp4", directory.resolve("gone.mp4").toString(), 256),
        )
    }

    /** Wherever the frame is read by path, the ladder is not handed a video: it could only decline every rung for good. */
    @Test
    fun theLadder_leavesAVideoToThePerRungPath_whereTheFrameIsReadByPath() {
        var asked = 0
        val byPath = object : JvmVideoPosterExtractor {
            override val isAvailable: Boolean get() = true
            override val readsStoredFiles: Boolean get() = true
            override fun extract(fileName: String, bytes: ByteArray): JvmVideoPosterExtractor.Poster {
                asked++
                return JvmVideoPosterExtractor.Poster.Unreadable
            }
        }
        val rungs = listOf(ThumbnailLadderRenderer.Rung(px = 100, format = GetPreview.Params.FORMAT_JPEG, qualities = listOf(null), maxBytes = 64 * 1024))
        assertNull(JvmThumbnailLadderRenderer(videoPoster = byPath).render("clip.mp4", ByteArray(16), rungs))
        assertEquals(0, asked)
    }
}
