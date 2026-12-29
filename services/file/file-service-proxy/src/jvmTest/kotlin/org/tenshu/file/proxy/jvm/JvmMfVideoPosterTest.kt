package org.tenshu.file.proxy.jvm

import app.tenshu.windows.MfVideoFrameExtractor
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
import org.tenshu.file.proxy.FileBytesPropertyWriter
import org.tenshu.file.test.createFileProxy
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The Windows poster end to end, with the real Media Foundation extractor: an H.264 MP4 uploaded
 * through `UploadFile` stores a `LIST` and a `LARGE` poster taken at the shared poster offset (1 s
 * into [Mp4Fixtures]' 2 s clip — its green-topped key frame). Self-skips off Windows.
 *
 * ⚠ FFM: runs in `jvmFfmTest`, on JDK 25 (gradle/ffm-tests.gradle.kts).
 */
class JvmMfVideoPosterTest {

    @Test
    fun anH264UploadFromWindowsStoresItsPoster() = runTest {
        assumeTrue("needs Windows: Media Foundation", MfVideoFrameExtractor.isAvailable())
        val proxy = createFileProxy(backgroundScope, thumbnailLadderRenderer = JvmThumbnailLadderRenderer())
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
        for (thumbnailClass in listOf(GetStoredThumbnail.CLASS_LIST, GetStoredThumbnail.CLASS_LARGE)) {
            val stored = assertNotNull(
                proxy.fileDatabase.readBytes(FileBytesPropertyWriter.thumbnailPath(contentId, thumbnailClass))?.get(),
                "$thumbnailClass must be stored",
            )
            val image = assertNotNull(ImageIO.read(stored.inputStream()))
            assertEquals(Mp4Fixtures.WIDTH to Mp4Fixtures.HEIGHT, image.width to image.height, "a 64 px clip is never upscaled")
            val top = image.getRGB(image.width / 2, image.height / 4)
            val bottom = image.getRGB(image.width / 2, image.height * 3 / 4)
            assertTrue(green(top) > red(top) && green(top) > blue(top), "the 1 s key frame's green top: %06X".format(top and 0xFFFFFF))
            assertTrue(blue(bottom) > red(bottom) && blue(bottom) > green(bottom), "a blue bottom: %06X".format(bottom and 0xFFFFFF))
        }
    }

    private fun red(rgb: Int) = (rgb shr 16) and 0xFF
    private fun green(rgb: Int) = (rgb shr 8) and 0xFF
    private fun blue(rgb: Int) = rgb and 0xFF
}
