package org.tenshu.file.proxy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The sizes Android's OCR readers hand the engine (`drive-content-search.md` §26.7). */
class OcrImagesTest {

    @Test
    fun aPageIsRenderedAt200Dpi_itsLongEdgeCapped() {
        assertEquals(listOf(1652, 2338), AndroidPdfOcrTextExtractor.renderSize(595, 842)!!.toList(), "A4")
        assertEquals(OcrImages.MAX_EDGE, AndroidPdfOcrTextExtractor.renderSize(100_000, 500)!![0], "a page a metre wide")
        assertNull(AndroidPdfOcrTextExtractor.renderSize(0, 842), "a page with no area")
    }

    @Test
    fun theDecoderShrinksByPowersOfTwo_neverBelowTheCap() {
        assertEquals(1, AndroidImageOcrTextExtractor.sampleSize(4000, 3000), "halving would go below the cap")
        assertEquals(2, AndroidImageOcrTextExtractor.sampleSize(6000, 4000))
        assertEquals(2, AndroidImageOcrTextExtractor.sampleSize(8160, 6120), "a 50-megapixel photo")
        assertEquals(4, AndroidImageOcrTextExtractor.sampleSize(12_000, 100))
    }
}
