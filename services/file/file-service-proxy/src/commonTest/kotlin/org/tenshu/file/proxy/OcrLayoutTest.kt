package org.tenshu.file.proxy

import kotlin.test.Test
import kotlin.test.assertEquals

/** [OcrLayout] (`drive-content-search.md` CS5-D3): pieces with boxes become lines a text layer would give. */
class OcrLayoutTest {

    private fun piece(text: String, left: Double, top: Double, width: Double = 10.0 * text.length, height: Double = 20.0, confidence: Float = 1f) =
        OcrPiece(text, confidence, left, top, width, height)

    @Test
    fun linesTopToBottom_piecesLeftToRight() {
        val text = OcrLayout.text(
            listOf(
                piece("Total", left = 100.0, top = 300.0),
                piece("RECHNUNG", left = 100.0, top = 50.0),
                piece("Kaffee", left = 100.0, top = 200.0),
            ),
        )
        assertEquals("RECHNUNG\nKaffee\nTotal", text)
    }

    @Test
    fun aWideGap_isAPriceColumn_aNarrowOneAWordSpace() {
        val text = OcrLayout.text(
            listOf(
                piece("45,90", left = 800.0, top = 101.0),
                piece("Summe", left = 100.0, top = 100.0, width = 60.0),
                // A word space: a third of the line's height.
                piece("EUR", left = 857.0, top = 100.0),
            ),
        )
        assertEquals("Summe  45,90 EUR", text)
        // ⚠ Exactly at the bound is still a word space; just past it, a column.
        assertEquals("a b", OcrLayout.text(listOf(piece("a", 0.0, 0.0, 10.0), piece("b", 30.0, 0.0, 10.0))))
        assertEquals("a  b", OcrLayout.text(listOf(piece("a", 0.0, 0.0, 10.0), piece("b", 30.5, 0.0, 10.0))))
    }

    @Test
    fun aSlightlyAskewLine_staysOneLine_butTheNextLineDoesNot() {
        val text = OcrLayout.text(
            listOf(
                piece("Summe", left = 100.0, top = 100.0),
                // Nine pixels lower over the page's width: a scan a degree askew.
                piece("45,90", left = 800.0, top = 109.0),
                // A line below: 20 pixels apart, the height of the print.
                piece("MwSt", left = 100.0, top = 120.0),
            ),
        )
        assertEquals("Summe  45,90\nMwSt", text)
    }

    @Test
    fun aLineIsDecidedByItsRunningCentre_notItsFirstPiece() {
        // The third is 13 px below the first, past half a height of it, and 8.5 px below the
        // centre of the line so far, within it.
        val text = OcrLayout.text(
            listOf(piece("a", 0.0, 100.0), piece("b", 50.0, 109.0), piece("c", 100.0, 113.0)),
        )
        assertEquals("a  b  c", text)
    }

    @Test
    fun aTallerNeighbour_widensWhatCountsAsTheSameLine() {
        // A 40-px total beside 20-px print, centres 15 apart: one line by the taller one's height.
        assertEquals("Total  45,90", OcrLayout.text(listOf(piece("Total", 0.0, 100.0, height = 40.0), piece("45,90", 500.0, 125.0))))
    }

    @Test
    fun lowConfidence_blank_andFlatPieces_areDropped() {
        val text = OcrLayout.text(
            listOf(
                piece("Summe", left = 100.0, top = 100.0),
                piece("46,90", left = 800.0, top = 100.0, confidence = 0.29f),
                piece("45,90", left = 900.0, top = 100.0, confidence = OcrLayout.MIN_CONFIDENCE),
                piece("   ", left = 100.0, top = 200.0),
                piece("ghost", left = 100.0, top = 300.0, height = 0.0),
            ),
        )
        assertEquals("Summe  45,90", text)
    }

    @Test
    fun nothing_isNoText() {
        assertEquals("", OcrLayout.text(emptyList()))
    }

    @Test
    fun aPieceIsTrimmed_andNeverSplit() {
        assertEquals("Gesamtbetrag 45,90 EUR", OcrLayout.text(listOf(piece(" Gesamtbetrag 45,90 EUR ", 0.0, 0.0))))
    }

    /** Rows of a receipt photographed 2° askew: each price sits 28 px lower than its words. */
    private fun tilted(slope: Double, vararg rows: Pair<String, String>): List<OcrPiece> =
        rows.flatMapIndexed { row, (words, price) ->
            val top = 100.0 + 60.0 * row
            listOf(piece(words, 100.0, top + slope * 100), piece(price, 900.0, top + slope * 900))
        }

    /** ⚠⚠ CS5-D12: a photo held askew still has its prices on the lines of their words. */
    @Test
    fun aTiltedPage_isLevelled() {
        val text = OcrLayout.text(tilted(0.035, "Cappuccino" to "3,80", "Croissant" to "2,40", "SUMME" to "6,20"))
        assertEquals("Cappuccino  3,80\nCroissant  2,40\nSUMME  6,20", text)
        assertEquals("Wasser  1,90\nSUMME  1,90", OcrLayout.text(tilted(-0.05, "Wasser" to "1,90", "SUMME" to "1,90")))
    }

    /** Past the steepest tilt levelled (about 6°), nothing is joined: 7.4° here. */
    @Test
    fun aPageTiltedPastTheBound_isLeftAsItIs() {
        val text = OcrLayout.text(tilted(0.13, "Cappuccino" to "3,80", "SUMME" to "6,20"))
        assertEquals(4, text.lines().size, text)
    }

    /** ⚠ One join is what a wrong tilt makes: a heading and a date on different lines stay apart. */
    @Test
    fun aSingleJoin_isNotATilt() {
        val text = OcrLayout.text(listOf(piece("RECHNUNG", 100.0, 100.0), piece("04.12.2026", 900.0, 140.0)))
        assertEquals("RECHNUNG\n04.12.2026", text)
    }

    /** A level page keeps its lines whatever tilt would also give them: the flattest wins a tie. */
    @Test
    fun aLevelPage_staysLevel() {
        val pieces = tilted(0.0, "Cappuccino" to "3,80", "SUMME" to "6,20") + piece("Danke", 100.0, 400.0)
        assertEquals("Cappuccino  3,80\nSUMME  6,20\nDanke", OcrLayout.text(pieces))
    }
}
