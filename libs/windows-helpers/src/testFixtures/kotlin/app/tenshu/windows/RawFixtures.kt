package app.tenshu.windows

import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO

/**
 * Camera raws for every raw test, written by [RawProbeSample] — flat colours, never a photograph. Shared by
 * this module's tests and `:file-service-proxy`'s through `testFixtures(project(":windows-helpers"))`.
 */
object RawFixtures {

    /** A [width] × [height] DNG of red, green / blue, white quadrants, with EXIF [orientation]. */
    fun quadrants(width: Int = 64, height: Int = 32, orientation: Int = 1): ByteArray =
        RawProbeSample.dng(width, height, orientation) { x, y -> RawProbeSample.quadrant(x, y, width, height) }

    /**
     * A [width] × [height] DNG whose raw is all [rawRgb] and whose IFD 0 is a [previewWidth] ×
     * [previewHeight] baseline JPEG of [previewRgb] — laid out as a camera's DNG is, so which of the two a
     * decode read shows in its colour.
     */
    fun withPreview(
        width: Int,
        height: Int,
        rawRgb: Int,
        previewWidth: Int,
        previewHeight: Int,
        previewRgb: Int,
        orientation: Int = 1,
    ): ByteArray = RawProbeSample.dng(
        width, height, orientation,
        preview = jpeg(previewWidth, previewHeight, previewRgb),
        previewWidth = previewWidth,
        previewHeight = previewHeight,
    ) { _, _ -> rawRgb }

    /** A flat [rgb] baseline JPEG. */
    fun jpeg(width: Int, height: Int, rgb: Int): ByteArray {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        image.setRGB(0, 0, width, height, IntArray(width * height) { rgb }, 0, width)
        return ByteArrayOutputStream().also { check(ImageIO.write(image, "jpg", it)) }.toByteArray()
    }
}
