package org.tenshu.systemtest

import kotlinx.coroutines.runBlocking
import org.tenshu.core.TResult
import org.tenshu.core.collection.list.toList
import org.tenshu.core.file.File
import org.tenshu.core.file.system.createFolder
import org.tenshu.core.file.system.uploadFile
import org.tenshu.file.client.fileService
import org.tenshu.core.get
import org.tenshu.mia.MiaAnswer
import org.tenshu.mia.MiaHit
import org.tenshu.mia.MiaService
import org.tenshu.mia.MiaSource
import org.tenshu.mia.askMia
import org.tenshu.mia.previewMiaHit
import org.tenshu.preference.client.preferenceService
import org.tenshu.preference.client.set
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * **A cited photo draws its thumbnail, and nothing else does** (`mia-query-layer.md` §27), over a
 * real client, the real op wire and a real decodable PNG.
 *
 * ⚠⚠ Every refusal is asserted against a file that **just drew**, so none of them can pass
 * because the preview was never going to exist: each one is the op saying no, not the image
 * pipeline failing.
 */
class MiaHitPreviewSystemTest {

    /** Wednesday 15 July 2026, 12:00 UTC. */
    private val now = 1_784_116_800_000L

    /** Two folders deep. */
    private val BEACH = "/Camera/2025/beach.png"

    /** 1 August 2025: inside "last summer" as seen from [now]. */
    private val lastSummer = 1_754_000_000_000L

    private class Fixture(val system: TestSystem, val phone: TestClient) {
        val mia: MiaService get() = phone.tenshuClient.getService(MiaService.ID)
    }

    private suspend fun fixture(): Fixture {
        val system = TestSystem.builder().build()
        val phone = system.client(deviceId = "phone", role = TestClientRole.RealmHost)
        val files = phone.tenshuClient.fileService.defaultFileSystem
        // ⚠ Two folders deep, so the read's segment-wise `search` walk runs, not only its root case.
        files.createFolder("/Camera").valueOrFail("create /Camera")
        files.createFolder("/Camera/2025").valueOrFail("create /Camera/2025")
        files.uploadFile("/Camera/2025", "beach.png", png(), sourceModifiedAt = lastSummer)
            .valueOrFail("upload $BEACH")
        // Not "last summer", so no answer below cites it.
        files.uploadFile("/", "other.png", png(), sourceModifiedAt = now - 1_000)
            .valueOrFail("upload /other.png")
        return Fixture(system, phone)
    }

    private suspend fun Fixture.citesTheBeach() {
        val answer = (mia.askMia("photos from last summer", now, "UTC") as TResult.Success<*>).value as MiaAnswer
        val hits = answer.hits.toList().filterIsInstance<MiaHit>()
            .map { (it.target as org.tenshu.core.entity.DataId.StringDataId).keyValue.get() }
        assertEquals(listOf(BEACH), hits, "the premise: the answer cites the beach photo")
    }

    private suspend fun Fixture.preview(path: String, typeId: String = File.ID, edge: Int = 100): ByteArray =
        (mia.previewMiaHit(typeId, path, edge, edge) as? TResult.Success<*>)
            ?.let { (it.value as org.tenshu.core.TByteArray).get() }
            ?: error("previewMiaHit failed for $path")

    @Test
    fun aCitedPhotoDraws_andEveryOtherAskIsEmpty() = runBlocking<Unit> {
        val f = fixture()
        try {
            f.citesTheBeach()

            val drawn = f.preview(BEACH)
            assertTrue(drawn.isNotEmpty(), "a cited photo has a thumbnail")
            val image = assertNotNull(ImageIO.read(ByteArrayInputStream(drawn)), "the bytes decode as an image")
            assertTrue(image.width in 1..100 && image.height in 1..100, "list-sized: ${image.width}x${image.height}")

            // ⚠⚠ The scope: a real photo with a real thumbnail, never cited, draws nothing.
            assertTrue(f.preview("/other.png").isEmpty(), "an uncited file draws nothing")
            assertTrue(f.preview(BEACH, typeId = "tenshu/place/place").isEmpty(), "only a File has a thumbnail")

            // ⚠⚠ The size is the op's, not the caller's: above the LIST rung `GetPreview` decodes
            // the original on this device, so an uncapped ask would return the photo itself.
            val asked = ImageIO.read(ByteArrayInputStream(f.preview(BEACH, edge = 4_000)))
            assertNotNull(asked, "an oversized ask still draws")
            assertTrue(asked.width <= 100 && asked.height <= 100, "clamped to the LIST rung: ${asked.width}x${asked.height}")
        } finally {
            f.system.shutdown()
        }
    }

    /** Switching Files off stops the thumbnails already on screen too, not only new answers. */
    @Test
    fun switchingFilesOffStopsACitedPhotoFromDrawing() = runBlocking<Unit> {
        val f = fixture()
        try {
            f.citesTheBeach()
            assertTrue(f.preview(BEACH).isNotEmpty(), "the premise: it drew while granted")

            f.phone.tenshuClient.preferenceService.set(MiaSource.FILES.preference, false)

            assertTrue(f.preview(BEACH).isEmpty(), "the grant is read at call time")
        } finally {
            f.system.shutdown()
        }
    }

    private fun png(width: Int = 640, height: Int = 480): ByteArray {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        for (x in 0 until width) for (y in 0 until height) {
            image.setRGB(x, y, (x * 255 / width shl 16) or (y * 255 / height shl 8) or 0x40)
        }
        return ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
    }
}
