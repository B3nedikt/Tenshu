package org.tenshu.file.proxy.jvm

import app.tenshu.windows.HeicFixtures
import app.tenshu.windows.WicImageDecoder
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The Windows half of [JvmImageDecoder.Default]'s fallback: a HEIC, which `ImageIO` cannot read, is
 * decoded through WIC (`drive-content-preview.md` §3.1) — so a HEIC uploaded from Windows gets its
 * thumbnails and its viewer render. Self-skips where WIC cannot decode one (off Windows, or a PC without
 * the Store's HEIF and HEVC extensions).
 *
 * ⚠ FFM: runs in `jvmFfmTest`, on JDK 25 (gradle/ffm-tests.gradle.kts).
 */
class JvmWicFallbackTest {

    private fun assumeHeif() {
        assumeTrue(
            "needs WIC with the HEIF and HEVC extensions",
            WicImageDecoder.heifSupport() == WicImageDecoder.HeifSupport.OK,
        )
    }

    @Test
    fun `a HEIC decodes through WIC on Windows`() {
        assumeHeif()
        val image = assertNotNull(JvmImageDecoder.Default.decode(HeicFixtures.HEIC))
        assertEquals(16 to 16, image.width to image.height)
    }

    /**
     * ⚠⚠ The double rotation. An iPhone HEIC carries its turn twice — the container's `irot`, which
     * WIC applies, and an EXIF tag that `readMediaMetadata` would read. Turning by the tag as well
     * would lay every portrait photograph on its side.
     */
    @Test
    fun `a HEIC's EXIF tag is not applied on top of WIC's own turn`() {
        assumeHeif()
        val plain = assertNotNull(JvmImageDecoder.Default.decode(HeicFixtures.HEIC))
        val tagged = assertNotNull(JvmImageDecoder.Default.decode(HeicFixtures.withExifOrientation(6)))
        assertEquals(plain.width to plain.height, tagged.width to tagged.height)
        assertEquals(
            plain.getRGB(0, 0, 16, 16, null, 0, 16).toList(),
            tagged.getRGB(0, 0, 16, 16, null, 0, 16).toList(),
        )
    }

    @Test
    fun `bytes no decoder reads are still null`() {
        assertNull(JvmImageDecoder.Default.decode("not an image".encodeToByteArray()))
    }
}
