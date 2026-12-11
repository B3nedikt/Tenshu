package org.tenshu.inference.proxy.onnx

import java.awt.Color
import java.awt.Font
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The text engine on the app's onnxruntime (`drive-content-search.md` §26): a page drawn here, read
 * back through [OnnxTextRecogniser] as the desktop runs it.
 *
 * ```
 * ./gradlew :inference-service-proxy:jvmTest --tests '*OnnxTextRecogniserRealTest*' \
 *     -Dtenshu.inference.textRecognition=<a directory holding the three side-load files>
 * ```
 *
 * ⚠ Skips without the flag, and says so. The files are named as the side-load names them
 * ([TextRecognitionModel.Artifact.sideLoadName]).
 */
class OnnxTextRecogniserRealTest {

    private val model = TextRecognitionModel.PpOcrV5MobileLatin
    private val directory: String? = System.getProperty("tenshu.inference.textRecognition")

    private fun file(artifact: TextRecognitionModel.Artifact) = File(directory, artifact.sideLoadName)

    @Test
    fun theFilesAreTheDescribedBytes() {
        directory ?: return println("OCR-REAL skipped: no -Dtenshu.inference.textRecognition")
        for (artifact in model.artifacts) {
            val bytes = file(artifact).readBytes()
            assertEquals(artifact.byteSize, bytes.size.toLong(), artifact.role)
            assertEquals(artifact.sha256, MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }, artifact.role)
        }
    }

    @Test
    fun aDrawnPageIsReadBack_withItsLinesWhereTheyWereDrawn() {
        directory ?: return println("OCR-REAL skipped: no -Dtenshu.inference.textRecognition")
        val lines = listOf("Rechnung Nr. 4711", "Kaffee Bohnen 12,40 EUR", "Gesamtbetrag 303,67 EUR")
        val image = BufferedImage(1240, 900, BufferedImage.TYPE_INT_RGB)
        with(image.createGraphics()) {
            setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            color = Color.WHITE
            fillRect(0, 0, image.width, image.height)
            color = Color.BLACK
            font = Font(Font.SANS_SERIF, Font.PLAIN, 44)
            lines.forEachIndexed { index, line -> drawString(line, 100, 200 + index * 180) }
            dispose()
        }
        val recogniser = OnnxTextRecogniser(
            locate = { TextRecognitionFiles(file(model.detector).path, file(model.recogniser).path, file(model.dictionary).path) },
            model = model,
        )

        assertEquals("${model.revision}+reading${TextLineReading.VERSION}", recogniser.revision())
        val started = System.nanoTime()
        val read = recogniser.read(image.width, image.height, image.getRGB(0, 0, image.width, image.height, null, 0, image.width))
        println("OCR-REAL ${read.size} pieces in %.0f ms: %s".format((System.nanoTime() - started) / 1e6, read.map { it.text }))

        val text = read.joinToString(" ") { it.text }
        for (word in listOf("Rechnung", "4711", "Kaffee", "12,40", "Gesamtbetrag", "303,67")) {
            assertTrue(word in text, "'$word' not read: $text")
        }
        // CS5-D29: the box handed on is the text's, so each line's pieces sit inside its own band.
        val total = read.first { "303,67" in it.text }
        val baseline = 200 + 2 * 180
        assertTrue(total.top > baseline - 60 && total.top + total.height < baseline + 25, "${total.top} + ${total.height}")
    }

    /**
     * ⚠ §26.6: lines set up a margin, one reading bottom-up and one top-down, are read; each is turned
     * the way it runs, its box stands up the page, and a single upright digit is still read upright.
     */
    @Test
    fun linesSetVerticallyAreReadEitherWayUp() {
        directory ?: return println("OCR-REAL skipped: no -Dtenshu.inference.textRecognition")
        val image = BufferedImage(1240, 1754, BufferedImage.TYPE_INT_RGB)
        val lengths = mutableMapOf<String, Int>()
        with(image.createGraphics()) {
            setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            color = Color.WHITE
            fillRect(0, 0, image.width, image.height)
            color = Color.BLACK
            font = Font(Font.SANS_SERIF, Font.PLAIN, 40)
            lengths["Kundennummer"] = fontMetrics.stringWidth("Kundennummer 58213")
            drawString("Kundennummer 58213", 300, 300)
            font = Font(Font.SANS_SERIF, Font.PLAIN, 60)
            drawString("7", 600, 900)
            font = Font(Font.SANS_SERIF, Font.PLAIN, 36)
            lengths["Vertragsbedingungen"] = fontMetrics.stringWidth("Vertragsbedingungen Fassung 2024")
            lengths["Datenschutzhinweis"] = fontMetrics.stringWidth("Datenschutzhinweis Seite 3")
            val up = transform
            translate(120.0, 1500.0)
            rotate(-Math.PI / 2)
            drawString("Vertragsbedingungen Fassung 2024", 0, 0)
            transform = up
            translate(1120.0, 250.0)
            rotate(Math.PI / 2)
            drawString("Datenschutzhinweis Seite 3", 0, 0)
            transform = up
            dispose()
        }
        val recogniser = OnnxTextRecogniser(
            locate = { TextRecognitionFiles(file(model.detector).path, file(model.recogniser).path, file(model.dictionary).path) },
            model = model,
        )
        val read = recogniser.read(image.width, image.height, image.getRGB(0, 0, image.width, image.height, null, 0, image.width))
        println("OCR-REAL vertical: ${read.map { "${it.text} ${it.width.toInt()}x${it.height.toInt()}" }}")

        val text = read.joinToString(" ") { it.text }
        for (word in listOf("Kundennummer", "58213", "Vertragsbedingungen", "2024", "Datenschutzhinweis", "Seite")) {
            assertTrue(word in text, "'$word' not read: $text")
        }
        for (word in listOf("Vertragsbedingungen", "Datenschutzhinweis")) {
            val piece = read.first { word in it.text }
            // CS5-D29: the text's own box, turned: as long as the line and as wide as its letters,
            // never the sliver an unturned layout box would leave of it.
            assertTrue(piece.height > 0.85 * lengths.getValue(word) && piece.width > 10, "'$word' is not its line's box: ${piece.width} × ${piece.height}, drawn ${lengths[word]} long")
        }
        val lying = read.first { "Kundennummer" in it.text }
        assertTrue(lying.width > 0.85 * lengths.getValue("Kundennummer") && lying.height > 10, "a line read upright lost its box: ${lying.width} × ${lying.height}")
        assertTrue(read.any { it.text == "7" }, "the upright digit was turned away: $text")
    }

    /**
     * ⚠ §26.6: a lone tall character is not turned into another. Measured across three fonts and four
     * sizes; this is the one that went wrong: a large monospaced `l`, which upright reads as nothing,
     * read turned as a confident `7`. And a lone `1` in a column stays a `1`.
     */
    @Test
    fun aLoneTallCharacterIsNeverTurnedIntoAnother() {
        directory ?: return println("OCR-REAL skipped: no -Dtenshu.inference.textRecognition")
        val image = BufferedImage(1240, 900, BufferedImage.TYPE_INT_RGB)
        with(image.createGraphics()) {
            setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            color = Color.WHITE
            fillRect(0, 0, image.width, image.height)
            color = Color.BLACK
            font = Font(Font.MONOSPACED, Font.PLAIN, 90)
            drawString("l", 400, 200)
            font = Font(Font.SANS_SERIF, Font.PLAIN, 60)
            drawString("Menge", 150, 500)
            drawString("1", 150, 620)
            drawString("1", 150, 740)
            dispose()
        }
        val recogniser = OnnxTextRecogniser(
            locate = { TextRecognitionFiles(file(model.detector).path, file(model.recogniser).path, file(model.dictionary).path) },
            model = model,
        )
        val read = recogniser.read(image.width, image.height, image.getRGB(0, 0, image.width, image.height, null, 0, image.width))
        println("OCR-REAL lone: ${read.map { it.text }}")
        assertTrue(read.none { it.text == "7" }, "the lone l came back a 7: ${read.map { it.text }}")
        assertEquals(2, read.count { it.text == "1" }, "each 1 in the column stays a 1: ${read.map { it.text }}")
    }
}
