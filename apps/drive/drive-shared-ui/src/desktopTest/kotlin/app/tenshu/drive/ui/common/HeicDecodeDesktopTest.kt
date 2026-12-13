package app.tenshu.drive.ui.common

import app.tenshu.macos.MacImageDecoder
import app.tenshu.ui.image.decodeToImageBitmap
import app.tenshu.windows.HeicFixtures
import org.jetbrains.skia.Image
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pins the macOS ImageIO fallback in the desktop [decodeToImageBitmap] actual, and
 * the routing gate that stands in for it where it doesn't exist.
 *
 * The problem it guards: Compose Desktop decodes through Skia, and Skiko's Skia
 * build carries no HEIF/HEVC codec — so every photo taken on an iPhone (HEIC is
 * the iOS camera default) failed to open on the Mac with "Could not decode
 * image", despite macOS itself decoding HEIC natively. [skiaAloneCannotDecodeHeic]
 * is that premise written down as an assertion: if a future Skiko gains the codec
 * that test fails, and the bridge can be deleted.
 *
 * ImageIO-dependent tests self-skip off macOS (the helper is swiftc-built and
 * simply absent elsewhere), which is also exactly the production behaviour the
 * routing gate encodes. The Windows twin, WIC, is [WicHeicDecodeDesktopTest].
 */
class HeicDecodeDesktopTest {

    /** A real 16x16 HEIC (`sips -s format heic`), the smallest honest fixture — no JVM library can encode one. */
    private val heicBytes: ByteArray = HeicFixtures.HEIC

    @Test
    fun skiaAloneCannotDecodeHeic() {
        val skiaResult = runCatching { Image.makeFromEncoded(heicBytes) }.getOrNull()
        assertNull(
            skiaResult,
            "Skiko grew a HEIF codec — the ImageIO bridge in ImageDecode.desktop.kt is now redundant."
        )
    }

    @Test
    fun decodesHeicThroughTheImageIoBridge() {
        assumeTrue("needs macOS: the ImageIO decode helper", MacImageDecoder.isAvailable())
        val bitmap = assertNotNull(
            decodeToImageBitmap(heicBytes),
            "HEIC should decode via the ImageIO helper on macOS"
        )
        assertEquals(16, bitmap.width)
        assertEquals(16, bitmap.height)
    }

    @Test
    fun skiaNativeFormatsStayPreviewableEverywhere() {
        assertTrue(isImagePreviewSupported("cat.jpg"))
        assertTrue(isImagePreviewSupported("cat.PNG"))
        assertTrue(isImagePreviewSupported("cat.webp"))
    }

    @Test
    fun garbageBytesDecodeToNullRatherThanThrowing() {
        assertNull(decodeToImageBitmap(ByteArray(0)))
        assertNull(decodeToImageBitmap(ByteArray(256) { it.toByte() }))
    }

    @Test
    fun helperRejectsNonImageBytesWithoutHanging() {
        assumeTrue("needs macOS: the ImageIO decode helper", MacImageDecoder.isAvailable())
        assertNull(MacImageDecoder.decode("not an image".encodeToByteArray()))
    }
}
