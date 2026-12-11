package org.tenshu.inference.proxy

/**
 * Text in pixels, read by a model this module runs (`drive-content-search.md` §26, CS5-D23).
 *
 * ⚠ This module's own seam: the page reader (`PageOcr`) is `:file-service-proxy`'s and the two
 * modules do not see each other, so Control adapts one to the other.
 */
interface TextRecogniser {

    /**
     * Names the model a reading came from, or `null` while none is there. ⚠ Part of every stamp
     * (CS5-D26), so it changes exactly when the bytes that read do.
     */
    fun revision(): String?

    /**
     * Every piece of text in a `width × height` packed-ARGB image, its box in that image's pixels,
     * origin top-left. ⚠⚠ Throws when the model cannot run: an engine failure says nothing about
     * the page (CS5-D9), and an empty list would say it has no text.
     */
    fun read(width: Int, height: Int, argb: IntArray): List<RecognisedText>
}

/**
 * One piece of text and the box it occupies.
 *
 * ⚠⚠ The box is the **text's**, not the region the recogniser was given (CS5-D29): a box taller than
 * its line makes the layout join rows, and a total then takes its neighbour's amount.
 */
class RecognisedText(
    val text: String,
    val confidence: Float,
    val left: Double,
    val top: Double,
    val width: Double,
    val height: Double,
)
