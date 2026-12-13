package org.tenshu.inference.proxy.onnx

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The recogniser's side of the engine (`drive-content-search.md` §26): a region cropped upright,
 * a batch of crops as its input, and its CTC output as text.
 */
object TextLineReading {

    const val HEIGHT: Int = 48

    /** A batch is never narrower than this, as the reference pads it. */
    const val MIN_WIDTH: Int = 320

    /** ⚠ A crop wider than this many heights is squeezed: it bounds one batch's tensor. */
    const val MAX_ASPECT: Double = 50.0

    const val BATCH: Int = 6

    /** Below this mean confidence a piece is dropped, as RapidOCR's `text_score` (CS5-D8). */
    const val MIN_CONFIDENCE: Float = 0.5f

    /**
     * ⚠ Bump when the same model reads the same pixels differently: it is in the engine's revision,
     * so a document an older reading stamped is read again. 2: tall crops are also read turned.
     * 3: a page on its side is turned and read again ([pageTurn]). ⚠ Not bumped for a page upside
     * down (§26.11): only the classifier turns one, only model version 2 has it, and that version is
     * already in the revision; a bump would make every version 1 device read its whole library again
     * for the same text.
     */
    const val VERSION: Int = 3

    /**
     * A crop at least this many times taller than wide is a line set vertically, as PP-OCR's
     * reference decides. ⚠ It is also a single tall character, a `1` or an `l`: [readings] keeps the
     * upright crop beside the two turned ones, and the most confident reading wins.
     */
    const val TALL: Double = 1.5

    /**
     * A turned reading shorter than this many characters is not kept. ⚠ A line set vertically is a
     * line of text; one tall mark alone (an `l`, a rule between columns) read turned is a confident
     * junk digit (`7`), where read upright it is nothing or itself (§26.6).
     */
    const val MIN_TURNED_CHARACTERS: Int = 2

    /** The region [box] of a `width × height` image, upright, as packed ARGB. */
    fun crop(argb: IntArray, width: Int, height: Int, box: TextBox): Crop {
        val w = max(1, box.width.roundToInt())
        val h = max(1, box.height.roundToInt())
        val out = IntArray(w * h)
        for (j in 0 until h) for (i in 0 until w) {
            val du = i + 0.5 - w / 2.0
            val dv = j + 0.5 - h / 2.0
            val x = box.cx + du * box.ux + dv * box.vx - 0.5
            val y = box.cy + du * box.uy + dv * box.vy - 0.5
            out[j * w + i] = Pixels.bilinear(argb, width, height, x, y)
        }
        return Crop(out, w, h)
    }

    class Crop(val argb: IntArray, val width: Int, val height: Int) {
        val aspect: Double get() = width.toDouble() / height
    }

    /**
     * The crops a region is read as: [crop] itself, and for a [TALL] one also [crop] turned a
     * quarter clockwise and a quarter anticlockwise, since a vertical line can run either way up the
     * page. The caller keeps the reading with the highest confidence.
     */
    fun readings(crop: Crop): List<Crop> =
        if (crop.height >= TALL * crop.width) listOf(crop, turned(crop, clockwise = true), turned(crop, clockwise = false)) else listOf(crop)

    /**
     * One crop's reading: the region it was cut from, whether it was turned, and when it was, whether
     * [clockwise] ([readings]' second crop) or anticlockwise (its third).
     */
    class Reading(val region: Int, val turned: Boolean, val text: String, val confidence: Float, val clockwise: Boolean = false)

    /**
     * Each of [regions] regions' kept reading, or `null`: its most confident non-empty one, and only
     * at [MIN_CONFIDENCE] or above. ⚠ A tie goes to the upright reading: turning is for a line that
     * reads better turned, never for one that reads as well upright. A turned reading counts only at
     * [MIN_TURNED_CHARACTERS] or more.
     */
    fun kept(readings: List<Reading>, regions: Int): List<Reading?> {
        val best = arrayOfNulls<Reading>(regions)
        for (reading in readings) {
            if (reading.text.isEmpty()) continue
            if (reading.turned && reading.text.count { !it.isWhitespace() } < MIN_TURNED_CHARACTERS) continue
            val held = best[reading.region]
            val better = held == null || reading.confidence > held.confidence ||
                (reading.confidence == held.confidence && held.turned && !reading.turned)
            if (better) best[reading.region] = reading
        }
        return best.map { it?.takeIf { reading -> reading.confidence >= MIN_CONFIDENCE } }
    }

    /** The turn that brings a page's text upright: a quarter either way, or a half (§26.11). */
    enum class PageTurn { UPRIGHT, CLOCKWISE, ANTICLOCKWISE, UPSIDE_DOWN }

    /**
     * A page is on its side when more than this share of its kept characters read best turned the
     * same way. ⚠ More than half, so the vertical lines in an upright page's margin (§26.6) never
     * turn the page they sit on.
     */
    const val PAGE_TURN_SHARE: Double = 0.5

    /**
     * How the page [kept] was read from lies (§26.9): turned when most of its text, counted in
     * characters, read best turned one way. The engine then turns the page that way and reads it
     * again, as [turned] turns a crop.
     */
    fun pageTurn(kept: List<Reading?>): PageTurn {
        var all = 0
        var clockwise = 0
        var anticlockwise = 0
        for (reading in kept) {
            reading ?: continue
            val characters = reading.text.count { !it.isWhitespace() }
            all += characters
            if (reading.turned) {
                if (reading.clockwise) clockwise += characters else anticlockwise += characters
            }
        }
        return when {
            all == 0 -> PageTurn.UPRIGHT
            clockwise > PAGE_TURN_SHARE * all -> PageTurn.CLOCKWISE
            anticlockwise > PAGE_TURN_SHARE * all -> PageTurn.ANTICLOCKWISE
            else -> PageTurn.UPRIGHT
        }
    }

    /**
     * The turned page's reading replaces the first only while it keeps at least this share of the
     * first's characters. ⚠ A vote can be wrong: a sparse upright page with one long line up its
     * margin, or a sideways table under an upright page number, turned, loses its short upright words.
     */
    const val TURNED_KEEPS_SHARE: Double = 0.9

    /**
     * A `width × height` page read by [read], and read again turned upright when its first reading
     * says it lies on its side ([pageTurn], §26.9), or else, by [upsideDown], that it is upside down
     * (§26.11). ⚠⚠ Once: the second reading never votes again, so no page is read more than twice.
     * ⚠ The second is kept only when it lost no more than [TURNED_KEEPS_SHARE] allows; otherwise the
     * first reading stands, as before pages were turned.
     *
     * @param upsideDown the line classifier's vote on the first reading ([TextLineOrientation.isUpsideDown]);
     *   always `false` without the classifier, which reads as before it.
     */
    fun <P> readUpright(
        argb: IntArray,
        width: Int,
        height: Int,
        read: (IntArray, Int, Int) -> P,
        kept: (P) -> List<Reading?>,
        upsideDown: (P) -> Boolean = { false },
    ): P {
        val first = read(argb, width, height)
        val turn = pageTurn(kept(first)).let { if (it == PageTurn.UPRIGHT && upsideDown(first)) PageTurn.UPSIDE_DOWN else it }
        if (turn == PageTurn.UPRIGHT) return first
        val page = when (turn) {
            PageTurn.UPSIDE_DOWN -> halfTurned(Crop(argb, width, height))
            else -> turned(Crop(argb, width, height), clockwise = turn == PageTurn.CLOCKWISE)
        }
        val second = read(page.argb, page.width, page.height)
        return if (characters(kept(second)) >= TURNED_KEEPS_SHARE * characters(kept(first))) second else first
    }

    private fun characters(kept: List<Reading?>): Int = kept.sumOf { reading -> reading?.text?.count { !it.isWhitespace() } ?: 0 }

    /** The box [reading] of [region] is handed on with: turned with the line when it was read turned (CS5-D29). */
    fun box(region: TextBox, reading: Reading): TextBox = if (reading.turned) TextDetection.turned(region) else region

    /** [crop] turned a half: row-major pixels in reverse order. */
    fun halfTurned(crop: Crop): Crop = Crop(crop.argb.reversedArray(), crop.width, crop.height)

    /** [crop] turned a quarter: its width becomes its height. */
    fun turned(crop: Crop, clockwise: Boolean): Crop {
        val w = crop.width
        val h = crop.height
        val out = IntArray(w * h)
        // The new image is h wide and w high; (i, j) is a column and a row of it.
        for (j in 0 until w) for (i in 0 until h) {
            out[j * h + i] = if (clockwise) crop.argb[(h - 1 - i) * w + j] else crop.argb[i * w + (w - 1 - j)]
        }
        return Crop(out, h, w)
    }

    /** The batch's width for crops whose widest aspect is [maxAspect]. */
    fun batchWidth(maxAspect: Double): Int = ceil(HEIGHT * max(MIN_WIDTH.toDouble() / HEIGHT, min(maxAspect, MAX_ASPECT))).toInt()

    /**
     * [crops] as one `n × 3 × 48 × batchWidth` tensor: each resized to the height, its aspect kept,
     * BGR, `(v / 255 - 0.5) / 0.5`, and padded right with zero.
     */
    fun input(crops: List<Crop>, batchWidth: Int): FloatArray {
        val plane = HEIGHT * batchWidth
        val out = FloatArray(crops.size * 3 * plane)
        crops.forEachIndexed { k, crop ->
            val w = max(1, min(batchWidth, ceil(HEIGHT * crop.aspect).toInt()))
            val pixels = Pixels.resize(crop.argb, crop.width, crop.height, w, HEIGHT)
            val base = k * 3 * plane
            for (y in 0 until HEIGHT) for (x in 0 until w) {
                val c = pixels[y * w + x]
                val i = y * batchWidth + x
                out[base + i] = (c and 0xFF) / 127.5f - 1f
                out[base + plane + i] = ((c shr 8) and 0xFF) / 127.5f - 1f
                out[base + 2 * plane + i] = ((c shr 16) and 0xFF) / 127.5f - 1f
            }
        }
        return out
    }

    /**
     * The characters a CTC output indexes: blank first, the dictionary, a space last.
     *
     * ⚠⚠ CS5-D30: from the dictionary **file**, one character per line, and refused unless the model
     * has exactly that many classes, so a shifted dictionary can never read every letter as its
     * neighbour.
     */
    fun alphabet(dictionary: String, classes: Int): List<String>? {
        val lines = dictionary.split('\n').let { if (it.lastOrNull()?.isEmpty() == true) it.dropLast(1) else it }
            .map { it.removeSuffix("\r") }
        val alphabet = listOf(BLANK) + lines + " "
        return alphabet.takeIf { it.size == classes }
    }

    /** The greedy CTC reading of item [k] of an `n × steps × classes` output, and its mean confidence. */
    fun decode(output: FloatArray, k: Int, steps: Int, classes: Int, alphabet: List<String>): Pair<String, Float> {
        val text = StringBuilder()
        var sum = 0.0
        var kept = 0
        var previous = -1
        for (t in 0 until steps) {
            val offset = (k * steps + t) * classes
            var best = 0
            var max = output[offset]
            for (c in 1 until classes) if (output[offset + c] > max) {
                max = output[offset + c]
                best = c
            }
            if (best != 0 && best != previous) {
                text.append(alphabet[best])
                sum += max
                kept++
            }
            previous = best
        }
        return text.toString().trim() to if (kept == 0) 0f else (sum / kept).toFloat()
    }

    private const val BLANK = "\u0000"
}

/** Packed-ARGB resampling, the same on every platform that runs the engine. */
object Pixels {

    /** Area-averaged when shrinking (no aliasing of small print), bilinear when growing. */
    fun resize(argb: IntArray, width: Int, height: Int, toWidth: Int, toHeight: Int): IntArray {
        if (toWidth == width && toHeight == height) return argb
        if (toWidth >= width && toHeight >= height) {
            val sx = width.toDouble() / toWidth
            val sy = height.toDouble() / toHeight
            return IntArray(toWidth * toHeight) { i ->
                bilinear(argb, width, height, (i % toWidth + 0.5) * sx - 0.5, (i / toWidth + 0.5) * sy - 0.5)
            }
        }
        val sx = width.toDouble() / toWidth
        val sy = height.toDouble() / toHeight
        val out = IntArray(toWidth * toHeight)
        for (y in 0 until toHeight) {
            val y0 = y * sy
            val y1 = min(height.toDouble(), y0 + max(sy, 1.0))
            for (x in 0 until toWidth) {
                val x0 = x * sx
                val x1 = min(width.toDouble(), x0 + max(sx, 1.0))
                var r = 0.0
                var g = 0.0
                var b = 0.0
                var area = 0.0
                var py = floor(y0).toInt()
                while (py < y1) {
                    val wy = min(py + 1.0, y1) - max(py.toDouble(), y0)
                    var px = floor(x0).toInt()
                    while (px < x1) {
                        val wx = min(px + 1.0, x1) - max(px.toDouble(), x0)
                        val c = argb[min(height - 1, py) * width + min(width - 1, px)]
                        val a = wx * wy
                        r += ((c shr 16) and 0xFF) * a
                        g += ((c shr 8) and 0xFF) * a
                        b += (c and 0xFF) * a
                        area += a
                        px++
                    }
                    py++
                }
                out[y * toWidth + x] = rgb(r / area, g / area, b / area)
            }
        }
        return out
    }

    fun bilinear(argb: IntArray, width: Int, height: Int, x: Double, y: Double): Int {
        val cx = x.coerceIn(0.0, width - 1.0)
        val cy = y.coerceIn(0.0, height - 1.0)
        val x0 = min(width - 2, cx.toInt()).coerceAtLeast(0)
        val y0 = min(height - 2, cy.toInt()).coerceAtLeast(0)
        val x1 = min(width - 1, x0 + 1)
        val y1 = min(height - 1, y0 + 1)
        val fx = cx - x0
        val fy = cy - y0
        val c00 = argb[y0 * width + x0]
        val c10 = argb[y0 * width + x1]
        val c01 = argb[y1 * width + x0]
        val c11 = argb[y1 * width + x1]
        fun channel(shift: Int): Double =
            ((c00 shr shift) and 0xFF) * (1 - fx) * (1 - fy) + ((c10 shr shift) and 0xFF) * fx * (1 - fy) +
                ((c01 shr shift) and 0xFF) * (1 - fx) * fy + ((c11 shr shift) and 0xFF) * fx * fy
        return rgb(channel(16), channel(8), channel(0))
    }

    private fun rgb(r: Double, g: Double, b: Double): Int =
        (0xFF shl 24) or (r.roundToInt().coerceIn(0, 255) shl 16) or (g.roundToInt().coerceIn(0, 255) shl 8) or b.roundToInt().coerceIn(0, 255)
}
