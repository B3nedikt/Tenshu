package app.tenshu.drive.ui.common

import app.tenshu.macos.MacImageDecoder
import app.tenshu.ui.image.ImageCodecAdvice
import app.tenshu.ui.image.decodeToImageBitmap
import app.tenshu.ui.image.imageCodecAdvice
import app.tenshu.windows.HeicFixtures
import app.tenshu.windows.WicImageDecoder
import app.tenshu.windows.WicImageDecoder.HeifSupport
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * The Windows twin of [HeicDecodeDesktopTest]: WIC with the Store's HEIF and HEVC extensions
 * (`drive-content-preview.md` §3.1), the preview gate that follows WIC's probe, and the Store advice.
 *
 * ⚠ FFM: runs in `desktopFfmTest`, on JDK 25 (gradle/ffm-tests.gradle.kts). Off Windows every
 * assertion here holds with the probe answering `null`.
 */
class WicHeicDecodeDesktopTest {

    @Test
    fun decodesHeicThroughWicOnWindows() {
        assumeTrue("needs WIC with the HEIF and HEVC extensions", WicImageDecoder.heifSupport() == HeifSupport.OK)
        val bitmap = assertNotNull(decodeToImageBitmap(HeicFixtures.HEIC), "HEIC should decode via WIC on Windows")
        assertEquals(16, bitmap.width)
        assertEquals(16, bitmap.height)
        assertEquals(8, assertNotNull(decodeToImageBitmap(HeicFixtures.HEIC, maxEdge = 8)).width, "bounded by maxEdge")
    }

    @Test
    fun heicIsPreviewableOnlyWhereABridgeDecodesIt() {
        val bridged = MacImageDecoder.isAvailable() || WicImageDecoder.heifSupport() == HeifSupport.OK
        assertEquals(bridged, isImagePreviewSupported("IMG_0421.HEIC"))
        assertEquals(bridged, isImagePreviewSupported("scan.heif"))
    }

    /** The Store hint names the extension WIC's probe found missing, and only for a HEIC. */
    @Test
    fun theAdviceNamesTheMissingExtension() = runBlocking {
        val expected = when (WicImageDecoder.heifSupport()) {
            HeifSupport.MISSING_HEIF -> ImageCodecAdvice.INSTALL_HEIF_EXTENSIONS
            HeifSupport.MISSING_HEVC -> ImageCodecAdvice.INSTALL_HEVC_EXTENSIONS
            HeifSupport.OK, null -> ImageCodecAdvice.NONE
        }
        assertEquals(expected, imageCodecAdvice("IMG_0421.HEIC"))
        assertEquals(ImageCodecAdvice.NONE, imageCodecAdvice("cat.jpg"))
    }
}
