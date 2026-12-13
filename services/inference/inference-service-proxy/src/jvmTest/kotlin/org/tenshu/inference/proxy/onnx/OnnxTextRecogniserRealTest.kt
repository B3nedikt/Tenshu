package org.tenshu.inference.proxy.onnx

import java.awt.Color
import java.awt.Font
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The text engine on the app's onnxruntime (`drive-content-search.md` §26): a page drawn here, read
 * back through [OnnxTextRecogniser] as the desktop runs it.
 *
 * ```
 * ./gradlew :inference-service-proxy:jvmTest --tests '*OnnxTextRecogniserRealTest*' \
 *     -Dtenshu.inference.textRecognition=<a directory holding the four side-load files>
 * ```
 *
 * ⚠ Skips without the flag, and says so, and a skip is a pass in the test XML: a real run prints
 * `OCR-REAL` readings. The files are named as the side-load names them
 * ([TextRecognitionModel.Artifact.sideLoadName]); the fourth is the line orientation classifier
 * (§26.11), and every page here is read with it, as version 2 reads.
 */
class OnnxTextRecogniserRealTest {

    private val model = TextRecognitionModel.PpOcrV5MobileLatinOriented
    private val directory: String? = System.getProperty("tenshu.inference.textRecognition")

    private fun file(artifact: TextRecognitionModel.Artifact) = File(directory, artifact.sideLoadName)

    /** Version 2's four files, the classifier among them. */
    private val located: TextRecognitionFiles
        get() = TextRecognitionFiles(
            file(model.detector).path,
            file(model.recogniser).path,
            file(model.dictionary).path,
            file(model.orientation!!).path,
            model,
        )

    /** Version 1's three: the engine as it read before the classifier. */
    private val withoutClassifier: TextRecognitionFiles
        get() = TextRecognitionFiles(file(model.detector).path, file(model.recogniser).path, file(model.dictionary).path)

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
            locate = { located },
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
            locate = { located },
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
            locate = { located },
        )
        val read = recogniser.read(image.width, image.height, image.getRGB(0, 0, image.width, image.height, null, 0, image.width))
        println("OCR-REAL lone: ${read.map { it.text }}")
        assertTrue(read.none { it.text == "7" }, "the lone l came back a 7: ${read.map { it.text }}")
        assertEquals(2, read.count { it.text == "1" }, "each 1 in the column stays a 1: ${read.map { it.text }}")
    }

    /**
     * A whole page photographed or scanned on its side (§26.9): its pieces come back in the upright
     * page's frame, so each price is on its item's row and the rows run down the page, as an upright
     * page's do. ⚠ The layout reads these boxes, and the amount rules read the layout's lines.
     */
    @Test
    fun aPageTurnedOnItsSide_isReadAsTheUprightPage() {
        directory ?: return println("OCR-REAL skipped: no -Dtenshu.inference.textRecognition")
        val upright = receipt()
        val recogniser = OnnxTextRecogniser(
            locate = { located },
        )
        for (clockwise in listOf(true, false)) {
            val w = upright.width
            val h = upright.height
            // The stored page: the upright one turned a quarter, so its lines run up or down it.
            val stored = IntArray(w * h)
            for (y in 0 until h) for (x in 0 until w) {
                val rgb = upright.getRGB(x, y)
                // Turned clockwise: (x, y) -> (h - 1 - y, x) in an h-wide page; anticlockwise: (y, w - 1 - x).
                if (clockwise) stored[x * h + (h - 1 - y)] = rgb else stored[(w - 1 - x) * h + y] = rgb
            }
            val pieces = recogniser.read(h, w, stored)
            val way = if (clockwise) "turned clockwise" else "turned anticlockwise"
            println("OCR-REAL $way: " + described(pieces))
            assertReadAsTheReceipt(pieces, way)
        }
    }

    /**
     * §26.11: a page upside down, which nothing in §26.9 votes on, is found by the line classifier,
     * turned a half and read as the upright page, each price on its item's row. Version 1, with no
     * classifier, reads it as before: it cannot.
     */
    @Test
    fun aPageUpsideDown_isReadAsTheUprightPage() {
        directory ?: return println("OCR-REAL skipped: no -Dtenshu.inference.textRecognition")
        val upright = receipt()
        val w = upright.width
        val h = upright.height
        val pixels = upright.getRGB(0, 0, w, h, null, 0, w)
        // Turned a half: the last pixel first.
        val stored = pixels.reversedArray()

        val recogniser = OnnxTextRecogniser(locate = { located })
        val started = System.nanoTime()
        val pieces = recogniser.read(w, h, stored)
        println("OCR-REAL upside down in %.0f ms: %s".format((System.nanoTime() - started) / 1e6, described(pieces)))
        assertReadAsTheReceipt(pieces, "upside down")

        val before = OnnxTextRecogniser(locate = { withoutClassifier }).read(w, h, stored)
        println("OCR-REAL upside down, no classifier: " + described(before))
        assertFailsWith<AssertionError>("version 1 has no way to read the upside-down page") { assertReadAsTheReceipt(before, "no classifier") }
    }

    /**
     * §26.11: on an upright page the classifier changes nothing. The same pieces as without it, so the
     * re-read a version-2 revision causes costs a pass and nothing else. The two timings are printed:
     * the classifier's cost on an upright page.
     */
    @Test
    fun anUprightPage_readsTheSameWithTheClassifier() {
        directory ?: return println("OCR-REAL skipped: no -Dtenshu.inference.textRecognition")
        val upright = receipt()
        val pixels = upright.getRGB(0, 0, upright.width, upright.height, null, 0, upright.width)
        val with = OnnxTextRecogniser(locate = { located })
        val without = OnnxTextRecogniser(locate = { withoutClassifier })
        with.read(upright.width, upright.height, pixels)
        without.read(upright.width, upright.height, pixels)

        fun timed(engine: OnnxTextRecogniser): Pair<List<org.tenshu.inference.proxy.RecognisedText>, Double> {
            val times = ArrayList<Double>()
            var last: List<org.tenshu.inference.proxy.RecognisedText> = emptyList()
            repeat(5) {
                val started = System.nanoTime()
                last = engine.read(upright.width, upright.height, pixels)
                times += (System.nanoTime() - started) / 1e6
            }
            return last to times.sorted()[times.size / 2]
        }
        val (classified, withMs) = timed(with)
        val (plain, withoutMs) = timed(without)
        println("OCR-REAL upright: with the classifier %.0f ms, without %.0f ms (warm medians of 5)".format(withMs, withoutMs))
        assertEquals(described(plain), described(classified))
        assertReadAsTheReceipt(classified, "upright")
    }

    /** ⚠ A fourth file that is not the classifier's interface refuses the engine, never reads without it. */
    @Test
    fun aClassifierOfAnotherInterface_refusesTheEngine() {
        directory ?: return println("OCR-REAL skipped: no -Dtenshu.inference.textRecognition")
        val wrong = located.copy(orientation = file(model.recogniser).path)
        val recogniser = OnnxTextRecogniser(locate = { wrong })
        assertEquals("${model.revision}+reading${TextLineReading.VERSION}", recogniser.revision())
        assertFailsWith<IllegalStateException> { recogniser.read(4, 4, IntArray(16) { -1 }) }
        assertNull(recogniser.revision())
        println("OCR-REAL refused a classifier of another interface")
    }

    private val rows = listOf("Bread" to "2.49", "Coffee beans" to "11.90", "Butter" to "3.15", "TOTAL" to "17.54")

    /** A two-column receipt, upright: a title, then each item left and its price right. */
    private fun receipt(): BufferedImage {
        val upright = BufferedImage(1240, 1000, BufferedImage.TYPE_INT_RGB)
        with(upright.createGraphics()) {
            setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            color = Color.WHITE
            fillRect(0, 0, upright.width, upright.height)
            color = Color.BLACK
            font = Font(Font.SANS_SERIF, Font.PLAIN, 44)
            drawString("Grocery Market", 100, 150)
            rows.forEachIndexed { index, (item, price) ->
                drawString(item, 100, 300 + index * 120)
                drawString(price, 900, 300 + index * 120)
            }
            dispose()
        }
        return upright
    }

    private fun described(pieces: List<org.tenshu.inference.proxy.RecognisedText>) =
        pieces.joinToString(" | ") { "${it.text}@(${it.left.toInt()},${it.top.toInt()} ${it.width.toInt()}x${it.height.toInt()})" }

    /** [pieces] are [receipt]'s, in the upright page's frame: each price on its item's row, the rows down the page. */
    private fun assertReadAsTheReceipt(pieces: List<org.tenshu.inference.proxy.RecognisedText>, way: String) {
        fun find(text: String) = pieces.singleOrNull { it.text.replace(" ", "") == text.replace(" ", "") }
            ?: throw AssertionError("$way: \"$text\" not read alone in ${pieces.map { it.text }}")
        val title = find("Grocery Market")
        var above = title
        for ((item, price) in rows) {
            val left = find(item)
            val right = find(price)
            assertTrue(left.width > left.height && right.width > right.height, "$way: $item / $price lie across the upright page")
            assertTrue(kotlin.math.abs((left.top + left.height / 2) - (right.top + right.height / 2)) < left.height, "$way: $price is not on $item's row")
            assertTrue(left.left + left.width < right.left, "$way: $price is not right of $item")
            assertTrue(left.top > above.top, "$way: $item is not below the row before it")
            above = left
        }
    }
}
