package org.tenshu.file.proxy

/**
 * What every platform's OCR readers hand the engine (`drive-content-search.md` CS-5a/5b, §18, §19):
 * the image formats read, the size a page or a photo is read at, and the caps that keep a hostile
 * file from asking for gigabytes. One copy, so a phone and a computer read the same file the same
 * way, as far as their engines allow.
 */
object OcrImages {

    /** The camera and screenshot formats. ⚠ No GIF: an animation's frames are not a page. */
    val EXTENSIONS: Set<String> = setOf("jpg", "jpeg", "png", "heic", "heif")

    /** About what a scanner writes, and enough for an engine to read 8-point print. */
    const val OCR_DPI: Float = 200f

    /**
     * ⚠⚠ A page or image is read with its long edge at most this. A4 at [OCR_DPI] is 2339 pixels;
     * the cap is what stops a page that declares itself a metre wide asking for a gigabyte.
     */
    const val MAX_EDGE: Int = 3000

    /** A 50-megapixel camera's photo fits; an image declaring more is refused before it is decoded. */
    const val MAX_PIXELS: Long = 60_000_000

    /** At most this many pages of one document are read from pixels: about a second each (§18.2). */
    const val MAX_OCR_PAGES: Int = 30

    /** A document's time budget once a page has been read from pixels. */
    const val OCR_BUDGET_MILLIS: Long = 60_000

    /**
     * [argb] made grey in place, as a scan is: what every reader hands the engine. ⚠ Opaque: a
     * transparent pixel must already have been drawn on white, or dark text on a transparent PNG
     * reads as black on black.
     */
    fun grey(argb: IntArray): IntArray {
        for (i in argb.indices) {
            val c = argb[i]
            val luma = (((c shr 16) and 0xFF) * 299 + ((c shr 8) and 0xFF) * 587 + (c and 0xFF) * 114 + 500) / 1000
            argb[i] = (0xFF shl 24) or (luma shl 16) or (luma shl 8) or luma
        }
        return argb
    }

    /** The scale that brings a `width × height` raster's long edge to at most [MAX_EDGE], never enlarging. */
    fun scaleFor(width: Int, height: Int): Double = minOf(1.0, MAX_EDGE.toDouble() / maxOf(width, height))
}
