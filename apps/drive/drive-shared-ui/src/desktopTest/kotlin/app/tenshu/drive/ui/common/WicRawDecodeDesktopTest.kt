package app.tenshu.drive.ui.common

import app.tenshu.macos.MacImageDecoder
import app.tenshu.ui.image.ImageCodecAdvice
import app.tenshu.ui.image.RAW_EXTENSION_STORE_URI
import app.tenshu.ui.image.decodeToImageBitmap
import app.tenshu.ui.image.imageCodecAdvice
import app.tenshu.windows.RawFixtures
import app.tenshu.windows.WicImageDecoder
import app.tenshu.windows.WicImageDecoder.RawSupport
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * Camera raw on a Windows desktop (`desktop-windows-port.md` §3.13): `:ui-core`'s client decode through WIC
 * and the *Raw Image Extension*, Drive's preview gate that follows WIC's raw probe, and the Store advice.
 *
 * ⚠ FFM: runs in `desktopFfmTest`, on JDK 25 (gradle/ffm-tests.gradle.kts). Off Windows every assertion
 * here holds with the probe answering `null`.
 */
class WicRawDecodeDesktopTest {

    @Test
    fun decodesARawThroughWicOnWindows() {
        assumeTrue("needs WIC with the Raw Image Extension", WicImageDecoder.rawSupport() == RawSupport.OK)
        val bitmap = assertNotNull(decodeToImageBitmap(RawFixtures.quadrants()), "a DNG should decode via WIC on Windows")
        assertEquals(64 to 32, bitmap.width to bitmap.height)
        assertEquals(16, assertNotNull(decodeToImageBitmap(RawFixtures.quadrants(), maxEdge = 16)).width, "bounded by maxEdge")
        val turned = assertNotNull(decodeToImageBitmap(RawFixtures.quadrants(orientation = 6)))
        assertEquals(32 to 64, turned.width to turned.height, "turned upright by the raw's EXIF orientation")
    }

    @Test
    fun aRawIsPreviewableOnlyWhereACodecDecodesIt() {
        val bridged = MacImageDecoder.isAvailable() || WicImageDecoder.rawSupport() == RawSupport.OK
        for (name in listOf("IMG_0001.CR3", "DSC_0001.NEF", "a.dng", "b.ARW")) {
            assertEquals(bridged, isImagePreviewSupported(name), name)
        }
        assertEquals(true, isImagePreviewSupported("cat.jpg"))
    }

    /** The Store hint names the *Raw Image Extension* for a raw WIC cannot open, and nothing for anything else. */
    @Test
    fun theAdviceNamesTheRawExtension() = runBlocking {
        val expected = when (WicImageDecoder.rawSupport()) {
            RawSupport.MISSING_RAW_EXTENSION -> ImageCodecAdvice.INSTALL_RAW_EXTENSION
            RawSupport.OK, null -> ImageCodecAdvice.NONE
        }
        assertEquals(expected, imageCodecAdvice("IMG_0001.CR3"))
        assertEquals(expected, imageCodecAdvice("a.dng"))
        assertEquals(ImageCodecAdvice.NONE, imageCodecAdvice("dump.raw"))
        assertEquals(RAW_EXTENSION_STORE_URI, ImageCodecAdvice.INSTALL_RAW_EXTENSION.storeUri)
        assertEquals("ms-windows-store://pdp/?ProductId=9NCTDW2W1BH8", RAW_EXTENSION_STORE_URI)
    }
}
