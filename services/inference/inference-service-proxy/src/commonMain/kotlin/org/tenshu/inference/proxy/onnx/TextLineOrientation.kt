package org.tenshu.inference.proxy.onnx

/**
 * The text-line orientation classifier's side of the engine (`drive-content-search.md` §26.11,
 * CS5-D32): which regions it classifies, its input, and the page's vote over its verdicts.
 *
 * The model is PP-LCNet x0.25 (`textline_ori`): `[n, 3, 80, 160]` in, `[n, 2]` out, a softmax over
 * `0_degree` (index 0) and `180_degree` (index 1).
 */
object TextLineOrientation {

    const val WIDTH: Int = 160
    const val HEIGHT: Int = 80
    const val CLASSES: Int = 2

    const val BATCH: Int = 8

    /** A line votes upside down only at this 180° probability or more, as PaddleOCR's `cls_thresh`. */
    const val UPSIDE_DOWN_CONFIDENCE: Float = 0.9f

    /**
     * A page is upside down when more than this share of its classified length voted so. ⚠ More
     * than half, and an unsure line counts in the whole for neither side, so doubt never turns a page.
     */
    const val UPSIDE_DOWN_SHARE: Double = 0.5

    /**
     * Whether [crop] is classified: only a region read across the page. ⚠ A [TextLineReading.TALL]
     * one is a vertical line or one character, already read turned either way (§26.6), and every
     * region of a page on its side is one.
     */
    fun classified(crop: TextLineReading.Crop): Boolean = crop.height < TextLineReading.TALL * crop.width

    /**
     * [crops] as one `n × 3 × 80 × 160` tensor, as the model's own `inference.yml` prepares it:
     * squeezed to 160 × 80 (no aspect kept), `/255`, ImageNet mean and std, in BGR order as the
     * recogniser's input, the means applied in that order.
     */
    fun input(crops: List<TextLineReading.Crop>): FloatArray {
        val plane = HEIGHT * WIDTH
        val out = FloatArray(crops.size * 3 * plane)
        crops.forEachIndexed { k, crop ->
            val pixels = Pixels.resize(crop.argb, crop.width, crop.height, WIDTH, HEIGHT)
            val base = k * 3 * plane
            for (i in 0 until plane) {
                val c = pixels[i]
                out[base + i] = ((c and 0xFF) / 255f - MEAN[0]) / STD[0]
                out[base + plane + i] = (((c shr 8) and 0xFF) / 255f - MEAN[1]) / STD[1]
                out[base + 2 * plane + i] = (((c shr 16) and 0xFF) / 255f - MEAN[2]) / STD[2]
            }
        }
        return out
    }

    /** Item [k]'s probability of `180_degree` in an `n × 2` output. */
    fun upsideDown(output: FloatArray, k: Int): Float = output[k * CLASSES + 1]

    /**
     * One classified region's vote: its length in heights ([TextLineReading.Crop.aspect], about its
     * character count) and the classifier's 180° probability. ⚠ Weighed by the crop, never by its
     * reading: an upside-down line's reading is mostly dropped below [TextLineReading.MIN_CONFIDENCE].
     */
    class Vote(val weight: Double, val upsideDown: Float)

    /** Whether the page whose regions cast [votes] is upside down (§26.11). */
    fun isUpsideDown(votes: List<Vote>): Boolean {
        var all = 0.0
        var down = 0.0
        for (vote in votes) {
            all += vote.weight
            if (vote.upsideDown >= UPSIDE_DOWN_CONFIDENCE) down += vote.weight
        }
        return all > 0 && down > UPSIDE_DOWN_SHARE * all
    }

    private val MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
    private val STD = floatArrayOf(0.229f, 0.224f, 0.225f)
}
