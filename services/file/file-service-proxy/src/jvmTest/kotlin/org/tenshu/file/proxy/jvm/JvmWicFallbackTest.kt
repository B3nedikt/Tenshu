package org.tenshu.file.proxy.jvm

import app.tenshu.windows.HeicFixtures
import app.tenshu.windows.RawFixtures
import app.tenshu.windows.RawProbeSample
import app.tenshu.windows.WicImageDecoder
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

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
        assertNull(JvmImageDecoder.Default.decode("not an image".encodeToByteArray(), "IMG_0001.CR3"))
    }

    private fun assumeRaw() {
        assumeTrue("needs WIC with the Raw Image Extension", WicImageDecoder.rawSupport() == WicImageDecoder.RawSupport.OK)
    }

    /** A raw's EXIF turn is reported by WIC and not applied, so this decoder applies it — once. */
    @Test
    fun `a camera raw decodes through WIC, turned upright by its EXIF orientation`() {
        assumeRaw()
        val image = assertNotNull(JvmImageDecoder.Default.decode(RawFixtures.quadrants(orientation = 6), "IMG_0001.DNG"))
        assertEquals(32 to 64, image.width to image.height)
        val topLeft = image.getRGB(8, 16)
        assertTrue((topLeft and 0xFF) > 180 && (topLeft ushr 16 and 0xFF) < 80, "top-left is the stored bottom-left, blue: %08X".format(topLeft))
    }

    /**
     * ⚠⚠ A raw never reaches `javax.imageio`: its IFD 0 is the camera's small thumbnail (here a 160 × 120
     * JPEG), which ImageIO would read as the photograph and every rung would be minted from.
     */
    @Test
    fun `a camera raw is never read as its IFD 0 thumbnail`() {
        assumeRaw()
        val dng = RawFixtures.withPreview(400, 300, 0xFF0000, 160, 120, 0x0000FF)
        val image = assertNotNull(JvmImageDecoder.Default.decode(dng, "DSC_0001.dng"))
        assertEquals(400 to 300, image.width to image.height)
        val centre = image.getRGB(200, 150)
        assertTrue((centre ushr 16 and 0xFF) > 180 && (centre and 0xFF) < 80, "developed from the raw, red: %08X".format(centre))
    }

    @Test
    fun `a camera raw is decoded no larger than the raw ceiling`() {
        assumeRaw()
        val big = RawProbeSample.dng(4400, 2200) { _, _ -> 0x808080 }
        val image = assertNotNull(JvmImageDecoder.Default.decode(big, "big.nef"))
        assertEquals(JvmImageDecoder.Default.RAW_DECODE_CEILING to 2048, image.width to image.height)
    }
}
