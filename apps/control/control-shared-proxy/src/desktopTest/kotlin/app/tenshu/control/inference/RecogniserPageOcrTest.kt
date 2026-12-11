package app.tenshu.control.inference

import org.tenshu.file.proxy.OcrLayout
import org.tenshu.file.proxy.OcrPiece
import org.tenshu.inference.AmountMention
import org.tenshu.inference.proxy.AmountRules
import org.tenshu.inference.proxy.RecognisedText
import org.tenshu.inference.proxy.TextRecogniser
import org.tenshu.inference.proxy.onnx.TextBox
import org.tenshu.inference.proxy.onnx.TextDetection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * The downloaded engine as the page reader the OCR extractors take (`drive-content-search.md`
 * CS5-D23), and the box it hands the layout (CS5-D29).
 */
class RecogniserPageOcrTest {

    /**
     * ⚠⚠ CS5-D29, on the page §26.5 measured it on: a generated A4 invoice read with the detector's
     * input capped at 1024 px. These are the detector's regions as it gave them (the page is level
     * to within a degree), each with the text the recogniser read. Given to the layout as they are,
     * the line above's `20,23` lands on the `Gesamtbetrag` line and becomes the total; given as the
     * text's own box, the total is the printed `303,67`.
     */
    @Test
    fun theLayoutIsGivenTheTextsBox_soATotalNeverTakesItsNeighboursAmount() {
        assertEquals(20_23L, totalOf(measuredPage.map { (region, text) -> region.asPiece(text) }), "the hazard this guards is gone: re-measure")
        assertEquals(303_67L, totalOf(measuredPage.map { (region, text) -> TextDetection.piece(region, text.first, text.second).asPiece() }))
    }

    @Test
    fun aReadingIsHandedOnAsThePagesPieces() {
        val engine = Engine(revision = "ppocr-v5-mobile-latin-1", pieces = listOf(RecognisedText("SUMME", 0.9f, 1.0, 2.0, 3.0, 4.0)))
        val ocr = RecogniserPageOcr.current(engine)!!

        assertEquals("ppocr-v5-mobile-latin-1", ocr.id)
        val piece = ocr.read(10, 10, IntArray(100)).single()
        assertEquals(listOf("SUMME", 0.9f, 1.0, 2.0, 3.0, 4.0), listOf(piece.text, piece.confidence, piece.left, piece.top, piece.width, piece.height))
    }

    /** No model yet is no reader: the walk reads scans from the first walk after the download (CS5-D25). */
    @Test
    fun noModel_noReader() {
        assertNull(RecogniserPageOcr.current(Engine(revision = null, pieces = emptyList())))
    }

    /** ⚠⚠ An engine failure reaches the extractor as a failure, which it turns into "not now" (CS5-D9). */
    @Test
    fun anEngineFailureIsNotAnEmptyPage() {
        val ocr = RecogniserPageOcr(Engine(revision = "r", pieces = emptyList(), fails = true), "r")
        assertFailsWith<IllegalStateException> { ocr.read(1, 1, IntArray(1)) }
    }

    private class Engine(val revision: String?, val pieces: List<RecognisedText>, val fails: Boolean = false) : TextRecogniser {
        override fun revision(): String? = revision
        override fun read(width: Int, height: Int, argb: IntArray): List<RecognisedText> =
            if (fails) throw IllegalStateException("no model") else pieces
    }

    private fun totalOf(pieces: List<OcrPiece>): Long? =
        AmountRules.find(OcrLayout.text(pieces)).firstOrNull { it.role == AmountMention.Roles.TOTAL }?.minor

    private fun TextBox.asPiece(text: Pair<String, Float>): OcrPiece {
        val bounds = bounds()
        return OcrPiece(text.first, text.second, bounds[0], bounds[1], bounds[2], bounds[3])
    }

    private fun RecognisedText.asPiece(): OcrPiece = OcrPiece(text, confidence, left, top, width, height)

    private fun region(text: String, confidence: Float, cx: Double, cy: Double, width: Double, height: Double) =
        TextBox(cx, cy, width, height, 1.0, 0.0) to (text to confidence)

    private val measuredPage = listOf(
        region("Muster GmbH · Hauptstraße 30 · 84342 Berlin", 0.959f, 427.0, 184.2, 516.7, 59.5),
        region("Invoice Nr. 995496", 0.984f, 279.9, 262.9, 230.3, 54.1),
        region("Datum: 9.3.2026", 0.997f, 265.2, 304.0, 205.5, 54.0),
        region("Auf and contract für das customer bite have Mahnung", 0.956f, 465.2, 391.1, 603.0, 64.4),
        region("Our von für contract wurde contract month", 0.994f, 402.2, 430.8, 482.4, 63.3),
        region("Statement delivery von Bestellung Frist number service contract wurde das days", 0.971f, 595.5, 475.8, 867.6, 67.4),
        region("Receipt Konto premium this wird from Anschrift been", 0.983f, 460.7, 514.1, 598.8, 64.8),
        region("Order have Frist Frist with Versicherung the our bei will", 0.967f, 469.7, 555.2, 619.8, 60.8),
        region("Please Rechnung period number Frist für Kunde zum invoice Kunde", 0.987f, 532.6, 597.4, 747.0, 67.0),
        region("Payment statement Kunde", 0.977f, 307.9, 674.5, 300.7, 56.1),
        region("14,86 EUR", 0.989f, 616.8, 679.5, 142.1, 48.5),
        region("Beitrag zum statement", 0.972f, 288.6, 717.3, 264.0, 60.8),
        region("1.753,50 EUR", 0.991f, 606.8, 720.6, 176.8, 49.5),
        region("Account Beitrag Monat", 0.982f, 292.1, 756.9, 274.1, 58.9),
        region("3,20 EUR", 0.993f, 595.5, 761.8, 130.4, 48.1),
        region("Haben period order", 0.998f, 270.8, 797.2, 230.8, 55.5),
        region("21,88 EUR", 0.954f, 579.8, 802.9, 144.4, 48.6),
        region("With payment with", 0.993f, 268.5, 839.0, 228.0, 57.6),
        region("20,23 EUR", 0.994f, 582.0, 842.8, 146.7, 53.7),
        region("Gesamtbetrag", 0.927f, 239.3, 879.8, 173.7, 58.9),
        region("303,67 EUR", 0.999f, 567.5, 883.8, 157.7, 53.4),
        region("Bestellung Leistung der die for Rechnung Auftrag das", 0.970f, 451.6, 965.0, 599.1, 64.3),
        region("Contract from Steuer will Beitrag been Kunde ben your Nachweis", 0.969f, 519.0, 1007.0, 733.5, 66.0),
        region("Betrag account wurde number service Versicherung mit Monat", 0.974f, 496.7, 1048.2, 693.7, 66.3),
        region("Statement Versicherung contract your with über that and Aufrag", 0.979f, 505.6, 1089.5, 711.5, 65.8),
        region("Mahnung days die order für this von Bestellung", 0.961f, 413.6, 1128.5, 527.4, 65.3),
    )
}
