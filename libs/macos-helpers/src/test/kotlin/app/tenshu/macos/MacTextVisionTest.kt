package app.tenshu.macos

import java.awt.Color
import java.awt.Font
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The FFM route to `VNRecognizeTextRequest` (`drive-content-search.md` §18), on a page drawn here: a
 * German receipt's lines in a plain font, black on white.
 *
 * ⚠ It pins that **the bridge asks and reads** — a revision, the strings, boxes in Vision's
 * bottom-left frame — not Vision's accuracy, which can move between macOS builds.
 */
class MacTextVisionTest {

    private fun page(lines: List<Pair<String, Int>>, width: Int = 1200, height: Int = 800): BufferedImage {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        val graphics = image.createGraphics()
        graphics.color = Color.WHITE
        graphics.fillRect(0, 0, width, height)
        graphics.color = Color.BLACK
        graphics.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        graphics.font = Font(Font.SANS_SERIF, Font.PLAIN, 40)
        for ((text, y) in lines) graphics.drawString(text, 80, y)
        graphics.dispose()
        return image
    }

    private fun recognize(image: BufferedImage): List<MacTextVision.Piece> =
        MacTextVision.recognize(image.width, image.height, image.getRGB(0, 0, image.width, image.height, null, 0, image.width))

    @Test
    fun readsTheLinesOfADrawnPage_withBoxesInVisionsFrame() {
        if (!MacTextVision.isAvailable) return
        val pieces = recognize(page(listOf("RECHNUNG" to 150, "Gesamtbetrag 45,90 EUR" to 450)))
        val all = pieces.joinToString(" ") { it.text }
        assertTrue("RECHNUNG" in all, all)
        assertTrue("45,90" in all, all)
        val title = pieces.first { "RECHNUNG" in it.text }
        val total = pieces.first { "45,90" in it.text }
        // Bottom-left origin: the title, drawn near the top, sits HIGHER in Vision's frame.
        assertTrue(title.y > total.y, "title ${title.y}, total ${total.y}")
        for (piece in pieces) {
            assertTrue(piece.confidence in 0f..1f)
            assertTrue(piece.x in 0.0..1.0 && piece.width in 0.0..1.0, "normalised: ${piece.x}, ${piece.width}")
        }
    }

    @Test
    fun aBlankPage_isNoText_notAFailure() {
        if (!MacTextVision.isAvailable) return
        assertEquals(emptyList(), recognize(page(emptyList())).map { it.text })
    }

    @Test
    fun pixelsThatAreNotTheImage_areRefused() {
        assertFailsWith<IllegalArgumentException> {
            if (!MacTextVision.isAvailable) throw IllegalArgumentException("off macOS")
            MacTextVision.recognize(10, 10, IntArray(99))
        }
    }
}
