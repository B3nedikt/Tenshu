package org.tenshu.inference.proxy.onnx

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The engine's pipeline around the two models (`drive-content-search.md` §26): the detector's input
 * and boxes, the crops, and the recogniser's alphabet and decoding.
 */
class TextRecognitionPipelineTest {

    /** ⚠ The long side is capped (§26.5: memory), the short one grown, both to multiples of 32. */
    @Test
    fun theDetectorsInputIsCappedAndGrown() {
        assertEquals(listOf(1120, 1600), TextDetection.inputSize(1654, 2339).toList(), "an A4 page at 200 dpi")
        assertEquals(listOf(736, 1120), TextDetection.inputSize(400, 600).toList(), "a small photo is grown")
        assertEquals(listOf(1600, 128), TextDetection.inputSize(8000, 600).toList(), "a strip: the cap wins over the short side")
        assertEquals(listOf(736, 1024), TextDetection.inputSize(1654, 2339, TextDetection.MAX_SIDE_PHONE).toList(), "a phone's cap")
    }

    @Test
    fun twoLines_twoBoxes_inTheImagesPixels() {
        val map = Map(200, 100)
        map.bar(20, 10, 160, 8)
        map.bar(20, 60, 100, 8)

        val boxes = TextDetection.boxes(map.values, map.width, map.height, 400, 200).sortedBy { it.cy }

        assertEquals(2, boxes.size, "$boxes")
        // The bar is 160 × 8 map pixels: twice that in the image, grown by the unclip ratio.
        assertNear(2 * (20 + 80.0), boxes[0].cx, 4.0)
        assertNear(2 * (10 + 4.0), boxes[0].cy, 4.0)
        assertTrue(boxes[0].width > 320 && boxes[0].height > 16, "${boxes[0]}")
        assertTrue(boxes[1].width < boxes[0].width)
    }

    /** A line on a tilted photo is one box along the tilt, not a tall box across several lines. */
    @Test
    fun aTiltedLineIsOneBoxAlongItsTilt() {
        val map = Map(300, 200)
        val tilt = 5 * PI / 180
        for (t in 0 until 200) for (d in 0 until 8) {
            map.set((40 + t * cos(tilt) - d * sin(tilt)).toInt(), (60 + t * sin(tilt) + d * cos(tilt)).toInt())
        }

        val box = TextDetection.boxes(map.values, map.width, map.height, 300, 200).single()

        assertNear(tilt, atan2(box.uy, box.ux), 0.02)
        assertTrue(box.width > 5 * box.height, "$box")
    }

    @Test
    fun aSpeckAndAFaintRegionAreNoText() {
        val map = Map(100, 100)
        // A 2 × 2 speck whose ring is just under the threshold: dilated, 9 pixels whose mean clears
        // the box threshold, so only the component floor drops it.
        map.bar(10, 10, 3, 3, value = 0.29f)
        map.bar(10, 10, 2, 2)
        map.bar(10, 50, 60, 8, value = 0.4f)

        assertEquals(emptyList(), TextDetection.boxes(map.values, map.width, map.height, 100, 100))
    }

    /**
     * ⚠⚠ CS5-D29: the layout's box is the text's, well inside the detector's region: the region is
     * grown for the recogniser and is taller than the line pitch.
     */
    @Test
    fun theLayoutBoxIsTheTextInsideTheRegion() {
        val region = TextBox(100.0, 50.0, 200.0, 60.0, 1.0, 0.0)

        val text = TextDetection.layoutBox(region)

        assertNear(33.0, text.height, 0.01)
        assertNear(173.0, text.width, 0.01)
        val piece = TextDetection.piece(region, "SUMME", 0.9f)
        assertEquals(listOf(13.5, 33.5, 173.0, 33.0), listOf(piece.left, piece.top, piece.width, piece.height).map { (it * 10).toLong() / 10.0 })
    }

    /**
     * ⚠⚠ CS5-D30: a dictionary one short of the model's classes is refused, never read with every
     * character shifted onto its neighbour.
     */
    @Test
    fun aDictionaryThatDoesNotFitTheModelIsRefused() {
        val dictionary = (0 until 502).joinToString("\n") { "c$it" } + "\n"
        val alphabet = TextLineReading.alphabet(dictionary, classes = 504)!!

        assertEquals(504, alphabet.size)
        assertEquals("c0", alphabet[1])
        assertEquals(" ", alphabet.last())
        assertNull(TextLineReading.alphabet(dictionary, classes = 505))
        assertNull(TextLineReading.alphabet((0 until 501).joinToString("\n") { "c$it" }, classes = 504))
        assertEquals(504, TextLineReading.alphabet(dictionary.replace("\n", "\r\n"), classes = 504)?.size, "CRLF")
    }

    /** Greedy CTC: a repeat is one character unless a blank separates it, and the blank is never text. */
    @Test
    fun ctcCollapsesRepeatsAndDropsBlanks() {
        val alphabet = listOf("<blank>", "4", "2", ",", " ")
        val steps = listOf(1, 1, 0, 1, 2, 2, 3, 0, 0)
        val output = FloatArray(steps.size * alphabet.size)
        steps.forEachIndexed { t, c -> output[t * alphabet.size + c] = 0.9f }

        val (text, confidence) = TextLineReading.decode(output, 0, steps.size, alphabet.size, alphabet)

        assertEquals("442,", text)
        assertNear(0.9, confidence.toDouble(), 1e-6)
    }

    @Test
    fun anUprightCropIsTheRegion() {
        val width = 20
        val image = IntArray(width * 10) { i -> if (i % width in 5 until 15) 0xFF000000.toInt() else 0xFFFFFFFF.toInt() }

        val crop = TextLineReading.crop(image, width, 10, TextBox(10.0, 5.0, 10.0, 4.0, 1.0, 0.0))

        assertEquals(10 to 4, crop.width to crop.height)
        assertTrue(crop.argb.all { it and 0xFFFFFF == 0 }, "every pixel of the dark band")
    }

    /** A line set vertically is read upright and turned both ways; a word lying down is read once. */
    @Test
    fun aTallCropIsAlsoReadTurnedEitherWay() {
        fun crop(width: Int, height: Int) = TextLineReading.Crop(IntArray(width * height), width, height)
        assertEquals(listOf(10 to 20, 20 to 10, 20 to 10), TextLineReading.readings(crop(10, 20)).map { it.width to it.height })
        assertEquals(3, TextLineReading.readings(crop(10, 15)).size, "exactly as tall as the reference turns")
        assertEquals(1, TextLineReading.readings(crop(10, 14)).size, "a squat crop is a word, never turned")
        assertEquals(1, TextLineReading.readings(crop(40, 10)).size)
    }

    /** Of a region's readings the most confident is kept, an empty one never, a faint one not at all. */
    @Test
    fun eachRegionKeepsItsMostConfidentReading() {
        fun r(region: Int, turned: Boolean, text: String, confidence: Float) = TextLineReading.Reading(region, turned, text, confidence)
        val kept = TextLineReading.kept(
            listOf(
                r(0, false, "rn", 0.6f), r(0, true, "Vertrag", 0.95f), r(0, true, "berteV", 0.7f),
                r(1, true, "L", 0.9f), r(1, false, "7", 0.9f), r(1, true, "J", 0.9f),
                r(2, false, "", 0.99f), r(2, true, "xy", 0.4f),
                r(3, false, "l", 0.45f), r(3, true, "7", 0.99f), r(3, true, " 7 ", 0.98f),
                r(4, false, "", 0.9f), r(4, true, "Ab", 0.7f),
            ),
            regions = 5,
        )
        assertEquals("Vertrag", kept[0]?.text)
        assertEquals(true, kept[0]?.turned)
        assertEquals("7", kept[1]?.text, "a tie goes to the upright reading, whichever came first")
        assertNull(kept[2], "an empty reading never wins, and a faint one is dropped")
        assertNull(kept[3], "one tall mark read turned is no line: its confident '7' is junk")
        assertEquals("Ab", kept[4]?.text, "two characters turned are a line")
    }

    /** `a b c / d e f`, turned: clockwise its left column becomes its top row, read bottom-up. */
    @Test
    fun turningMovesEachPixelAQuarter() {
        val crop = TextLineReading.Crop(intArrayOf(1, 2, 3, 4, 5, 6), 3, 2)
        val clockwise = TextLineReading.turned(crop, clockwise = true)
        assertEquals(2 to 3, clockwise.width to clockwise.height)
        assertEquals(listOf(4, 1, 5, 2, 6, 3), clockwise.argb.toList())
        assertEquals(listOf(3, 6, 2, 5, 1, 4), TextLineReading.turned(crop, clockwise = false).argb.toList())
        assertEquals(crop.argb.toList(), TextLineReading.turned(clockwise, clockwise = false).argb.toList(), "a quarter back is where it was")
    }

    /** ⚠ CS5-D29: a line read turned has a tall box, with the trim taken off its long side. */
    @Test
    fun aTurnedLinesBoxRunsUpThePage() {
        val region = TextBox(100.0, 300.0, 40.0, 400.0, 1.0, 0.0)
        val turned = TextDetection.turned(region)
        assertEquals(region.bounds().toList(), turned.bounds().toList(), "the same region")
        val box = TextDetection.piece(turned, "vertical", 0.9f)
        assertTrue(box.height > 5 * box.width, "the piece stands up: ${box.width} × ${box.height}")
        assertEquals(turned, TextLineReading.box(region, TextLineReading.Reading(0, turned = true, text = "vertical", confidence = 0.9f)))
        assertEquals(region, TextLineReading.box(region, TextLineReading.Reading(0, turned = false, text = "word", confidence = 0.9f)), "an upright reading keeps its region")
        val lying = TextDetection.piece(region, "vertical", 0.9f)
        assertTrue(lying.width < box.width / 5, "unturned, the same region's piece would be cut to a sliver: ${lying.width} × ${lying.height}")
    }

    /** ⚠ Shrinking averages, so a page's fine print is not aliased away on its way to the detector. */
    @Test
    fun shrinkingAverages() {
        val stripes = IntArray(4 * 4) { i -> if (i % 2 == 0) 0xFF000000.toInt() else 0xFFFFFFFF.toInt() }

        val half = Pixels.resize(stripes, 4, 4, 2, 2)

        assertTrue(half.all { abs((it and 0xFF) - 128) <= 1 }, half.joinToString { (it and 0xFF).toString() })
    }

    @Test
    fun aBatchIsAtLeastTheMinimumWidth_andAtMostTheCap() {
        assertEquals(320, TextLineReading.batchWidth(2.0))
        assertEquals(480, TextLineReading.batchWidth(10.0))
        assertEquals(2400, TextLineReading.batchWidth(500.0))
    }

    private class Map(val width: Int, val height: Int) {
        val values = FloatArray(width * height)
        fun set(x: Int, y: Int, value: Float = 0.9f) {
            if (x in 0 until width && y in 0 until height) values[y * width + x] = value
        }
        fun bar(x: Int, y: Int, w: Int, h: Int, value: Float = 0.9f) {
            for (j in y until y + h) for (i in x until x + w) set(i, j, value)
        }
    }

    private fun assertNear(expected: Double, actual: Double, tolerance: Double) =
        assertTrue(abs(expected - actual) <= tolerance, "expected $expected ± $tolerance, was $actual")
}
