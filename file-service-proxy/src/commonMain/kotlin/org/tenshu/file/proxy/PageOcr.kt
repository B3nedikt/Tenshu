package org.tenshu.file.proxy

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Reads the text out of one rendered page (`drive-content-search.md` CS-5a, §18): the engine half of
 * OCR, which a platform supplies. macOS uses Vision (`VisionPageOcr`).
 *
 * ⚠⚠ **A failure throws.** An engine error says nothing about the page, so the caller turns it into
 * "not now", never into a page with no text: an empty list is remembered against the document.
 */
interface PageOcr {

    /**
     * The engine and the revision it runs at. ⚠ Part of the extractor's stamp, so a new engine
     * revision makes every OCR'd document be read again.
     */
    val id: String

    /** Every piece of text the engine finds in the `width × height` row-major packed-ARGB page. */
    fun read(width: Int, height: Int, argb: IntArray): List<OcrPiece>
}

/**
 * One piece of text an engine found, its box in pixels of the page it read, origin **top-left**.
 *
 * @property confidence `0…1`, the engine's own.
 */
class OcrPiece(
    val text: String,
    val confidence: Float,
    val left: Double,
    val top: Double,
    val width: Double,
    val height: Double,
) {
    val right: Double get() = left + width
    val centerY: Double get() = top + height / 2
}

/**
 * Pieces of text with boxes → lines of text (CS5-D3).
 *
 * ⚠⚠ **The lines are what the amount rules read**, so they must look like a text layer's: one
 * printed line is one text line, read left to right, and a wide gap — a price column — becomes
 * [COLUMN_GAP], which the rules take for the column it is. A piece Vision gives as a whole line
 * stays whole.
 */
object OcrLayout {

    /** Two spaces: what the amount rules read as a price column, as in a text layer. */
    const val COLUMN_GAP: String = "  "

    /**
     * Pieces below this confidence are dropped (CS5-D8): a misread digit is a wrong amount said with
     * confidence, and a missing word only a missed search.
     */
    const val MIN_CONFIDENCE: Float = 0.3f

    /**
     * A gap wider than this many line heights is a column, not a word space. ⚠ About two
     * characters: a word space in print is a third of a line's height.
     */
    const val COLUMN_GAP_HEIGHTS: Double = 1.0

    /**
     * Two pieces share a line when their vertical centres are closer than this share of the taller
     * one's height. ⚠ Half: tight enough that a line of small print below a large total stays its
     * own line, loose enough for a scan a degree or two askew.
     */
    const val SAME_LINE_HEIGHTS: Double = 0.5

    fun text(pieces: List<OcrPiece>): String {
        val kept = pieces.filter { it.confidence >= MIN_CONFIDENCE && it.text.isNotBlank() && it.height > 0 }
        val lines = ArrayList<MutableList<OcrPiece>>()
        for (piece in kept.sortedBy { it.centerY }) {
            val line = lines.lastOrNull()
            if (line != null && sameLine(line, piece)) line += piece else lines += mutableListOf(piece)
        }
        return lines.joinToString("\n") { line -> join(line.sortedBy { it.left }) }
    }

    private fun sameLine(line: List<OcrPiece>, piece: OcrPiece): Boolean {
        val centre = line.sumOf { it.centerY } / line.size
        val tallest = max(line.maxOf { it.height }, piece.height)
        return abs(piece.centerY - centre) < SAME_LINE_HEIGHTS * tallest
    }

    private fun join(line: List<OcrPiece>): String = buildString {
        var previous: OcrPiece? = null
        for (piece in line) {
            if (previous != null) {
                val gap = piece.left - previous.right
                val height = min(previous.height, piece.height)
                append(if (gap > COLUMN_GAP_HEIGHTS * height) COLUMN_GAP else " ")
            }
            append(piece.text.trim())
            previous = piece
        }
    }
}
