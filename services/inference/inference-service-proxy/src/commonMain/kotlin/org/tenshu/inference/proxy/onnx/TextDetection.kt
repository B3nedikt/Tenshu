package org.tenshu.inference.proxy.onnx

import org.tenshu.inference.proxy.RecognisedText
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * A rotated rectangle: centre, [width] along the unit vector ([ux], [uy]) and [height] across it.
 * ⚠ The width's direction is the one nearest horizontal, so a line is read left to right.
 */
data class TextBox(val cx: Double, val cy: Double, val width: Double, val height: Double, val ux: Double, val uy: Double) {
    val vx: Double get() = -uy
    val vy: Double get() = ux

    /** The axis-aligned bounds, as `left, top, width, height`. */
    fun bounds(): DoubleArray {
        val ex = abs(ux) * width / 2 + abs(vx) * height / 2
        val ey = abs(uy) * width / 2 + abs(vy) * height / 2
        return doubleArrayOf(cx - ex, cy - ey, 2 * ex, 2 * ey)
    }
}

/**
 * The text detector's side of the engine (`drive-content-search.md` §26): pixels in, the input
 * tensor out, and its probability map back into boxes. PP-OCR's DB post-processing with RapidOCR's
 * settings, which §26.5 measured.
 */
object TextDetection {

    /** The short side is grown to at least this, as RapidOCR does. */
    const val MIN_SIDE: Int = 736

    /**
     * ⚠⚠ The long side is capped at this: the detector holds about 350 bytes per input pixel, and
     * at 1600 px an A4 page at 200 dpi read the same as uncapped (§26.5).
     */
    const val MAX_SIDE: Int = 1600

    /**
     * ⚠⚠ The cap on a phone (§26.7): about 0.45–0.55 GB of native memory instead of about 1 GB at
     * [MAX_SIDE], for 8 of the 1122 words on §26.5's synthetic A4 scans. ⚠ Chosen from the desktop's
     * figures: a mid-range phone's memory and seconds are still owed (§26.3).
     */
    const val MAX_SIDE_PHONE: Int = 1024

    const val THRESHOLD: Float = 0.3f
    const val BOX_THRESHOLD: Double = 0.5
    const val UNCLIP_RATIO: Double = 1.6
    const val MAX_CANDIDATES: Int = 1000
    private const val MIN_BOX_SIDE: Double = 3.0
    private const val MIN_COMPONENT_PIXELS: Int = 10

    /**
     * CS5-D29: the share of the detector's box height that is the text. ⚠⚠ At 1.0 the boxes are
     * 1.2–1.8× the line pitch and the layout joins rows; 0.55 read no wrong total at any cap (§26.5).
     */
    const val LAYOUT_HEIGHT: Double = 0.55

    /** The detector's input size for a `width × height` image: multiples of 32, its long side at most [maxSide]. */
    fun inputSize(width: Int, height: Int, maxSide: Int = MAX_SIDE): IntArray {
        var ratio = if (min(width, height) < MIN_SIDE) MIN_SIDE.toDouble() / min(width, height) else 1.0
        ratio = min(ratio, maxSide.toDouble() / max(width, height))
        return intArrayOf(
            max(32, (width * ratio / 32).roundToInt() * 32),
            max(32, (height * ratio / 32).roundToInt() * 32),
        )
    }

    /** The detector's input: the image resized, BGR, `(v / 255 - 0.5) / 0.5`, CHW. */
    fun input(argb: IntArray, width: Int, height: Int, inputWidth: Int, inputHeight: Int): FloatArray {
        val pixels = Pixels.resize(argb, width, height, inputWidth, inputHeight)
        val plane = inputWidth * inputHeight
        val out = FloatArray(3 * plane)
        for (i in 0 until plane) {
            val c = pixels[i]
            out[i] = (c and 0xFF) / 127.5f - 1f
            out[plane + i] = ((c shr 8) and 0xFF) / 127.5f - 1f
            out[2 * plane + i] = ((c shr 16) and 0xFF) / 127.5f - 1f
        }
        return out
    }

    /**
     * The boxes in a `mapWidth × mapHeight` probability map, unclipped and scaled to a
     * `width × height` image. These are the regions the recogniser crops; the layout is given
     * [layoutBox] of each.
     */
    fun boxes(probability: FloatArray, mapWidth: Int, mapHeight: Int, width: Int, height: Int): List<TextBox> {
        val plane = mapWidth * mapHeight
        val bitmap = BooleanArray(plane) { probability[it] > THRESHOLD }
        // A 2 × 2 dilation, as the reference's `use_dilation`.
        val mask = BooleanArray(plane)
        for (y in 0 until mapHeight) for (x in 0 until mapWidth) {
            val i = y * mapWidth + x
            mask[i] = bitmap[i] || (x > 0 && bitmap[i - 1]) || (y > 0 && bitmap[i - mapWidth]) || (x > 0 && y > 0 && bitmap[i - mapWidth - 1])
        }
        val seen = BooleanArray(plane)
        val queue = IntArray(plane)
        val out = ArrayList<TextBox>()
        val sx = width.toDouble() / mapWidth
        val sy = height.toDouble() / mapHeight
        for (start in 0 until plane) {
            if (!mask[start] || seen[start]) continue
            var head = 0
            var tail = 0
            queue[tail++] = start
            seen[start] = true
            var minY = mapHeight
            var maxY = -1
            while (head < tail) {
                val i = queue[head++]
                val x = i % mapWidth
                val y = i / mapWidth
                minY = min(minY, y)
                maxY = max(maxY, y)
                for (dy in -1..1) for (dx in -1..1) {
                    val nx = x + dx
                    val ny = y + dy
                    if (nx < 0 || ny < 0 || nx >= mapWidth || ny >= mapHeight) continue
                    val j = ny * mapWidth + nx
                    if (mask[j] && !seen[j]) {
                        seen[j] = true
                        queue[tail++] = j
                    }
                }
            }
            if (tail < MIN_COMPONENT_PIXELS) continue
            // ⚠ The hull of a component is the hull of each row's two outer pixel corners, so the
            // rows' extremes are all it needs.
            val rows = maxY - minY + 1
            val rowMin = IntArray(rows) { Int.MAX_VALUE }
            val rowMax = IntArray(rows) { -1 }
            for (k in 0 until tail) {
                val x = queue[k] % mapWidth
                val r = queue[k] / mapWidth - minY
                if (x < rowMin[r]) rowMin[r] = x
                if (x > rowMax[r]) rowMax[r] = x
            }
            val points = ArrayList<DoubleArray>(rows * 4)
            for (r in 0 until rows) {
                if (rowMax[r] < 0) continue
                val y = (r + minY).toDouble()
                points += doubleArrayOf(rowMin[r].toDouble(), y)
                points += doubleArrayOf(rowMin[r].toDouble(), y + 1)
                points += doubleArrayOf(rowMax[r] + 1.0, y)
                points += doubleArrayOf(rowMax[r] + 1.0, y + 1)
            }
            val box = minAreaRect(hull(points)) ?: continue
            if (min(box.width, box.height) < MIN_BOX_SIDE) continue
            if (meanInside(probability, mapWidth, mapHeight, box) < BOX_THRESHOLD) continue
            val grow = box.width * box.height * UNCLIP_RATIO / (2 * (box.width + box.height))
            val unclipped = box.copy(width = box.width + 2 * grow, height = box.height + 2 * grow)
            if (min(unclipped.width, unclipped.height) < MIN_BOX_SIDE + 2) continue
            out += scale(unclipped, sx, sy)
            if (out.size >= MAX_CANDIDATES) break
        }
        return out
    }

    /**
     * CS5-D29: the text's own box inside the detector's region, what the layout reads. ⚠ As much off
     * the width as off the height, so a short word does not grow sideways into its neighbour.
     */
    fun layoutBox(region: TextBox): TextBox {
        val trim = (1 - LAYOUT_HEIGHT) * region.height
        return region.copy(width = max(1.0, region.width - trim), height = region.height * LAYOUT_HEIGHT)
    }

    /** A reading of [region] as the layout is given it: the text with [layoutBox]'s bounds (CS5-D29). */
    fun piece(region: TextBox, text: String, confidence: Float): RecognisedText {
        val bounds = layoutBox(region).bounds()
        return RecognisedText(text, confidence, bounds[0], bounds[1], bounds[2], bounds[3])
    }

    private fun scale(box: TextBox, sx: Double, sy: Double): TextBox {
        // The map and the image differ by a near-uniform scale; the box is rescaled along each axis.
        val ax = box.ux * box.width * sx
        val ay = box.uy * box.width * sy
        val bx = box.vx * box.height * sx
        val by = box.vy * box.height * sy
        val w = hypot(ax, ay)
        val h = hypot(bx, by)
        return orient(box.cx * sx, box.cy * sy, w, h, ax / w, ay / w)
    }

    private fun meanInside(probability: FloatArray, mapWidth: Int, mapHeight: Int, box: TextBox): Double {
        val bounds = box.bounds()
        val x0 = max(0, bounds[0].toInt())
        val x1 = min(mapWidth - 1, (bounds[0] + bounds[2]).toInt())
        val y0 = max(0, bounds[1].toInt())
        val y1 = min(mapHeight - 1, (bounds[1] + bounds[3]).toInt())
        var sum = 0.0
        var n = 0
        for (y in y0..y1) for (x in x0..x1) {
            val dx = x + 0.5 - box.cx
            val dy = y + 0.5 - box.cy
            if (abs(dx * box.ux + dy * box.uy) <= box.width / 2 && abs(dx * box.vx + dy * box.vy) <= box.height / 2) {
                sum += probability[y * mapWidth + x]
                n++
            }
        }
        return if (n == 0) 0.0 else sum / n
    }

    private fun cross(o: DoubleArray, a: DoubleArray, b: DoubleArray): Double =
        (a[0] - o[0]) * (b[1] - o[1]) - (a[1] - o[1]) * (b[0] - o[0])

    /** Andrew's monotone chain. */
    internal fun hull(points: List<DoubleArray>): List<DoubleArray> {
        val p = points.sortedWith(compareBy<DoubleArray> { it[0] }.thenBy { it[1] })
        if (p.size < 3) return p
        val h = ArrayList<DoubleArray>(p.size * 2)
        for (q in p) {
            while (h.size >= 2 && cross(h[h.size - 2], h[h.size - 1], q) <= 0) h.removeAt(h.size - 1)
            h += q
        }
        val lower = h.size + 1
        for (i in p.size - 2 downTo 0) {
            while (h.size >= lower && cross(h[h.size - 2], h[h.size - 1], p[i]) <= 0) h.removeAt(h.size - 1)
            h += p[i]
        }
        h.removeAt(h.size - 1)
        return h
    }

    /** The smallest rectangle around a convex hull: one of its sides lies on a hull edge. */
    internal fun minAreaRect(hull: List<DoubleArray>): TextBox? {
        var best = Double.MAX_VALUE
        var result: TextBox? = null
        for (i in hull.indices) {
            val a = hull[i]
            val b = hull[(i + 1) % hull.size]
            val len = hypot(b[0] - a[0], b[1] - a[1])
            if (len == 0.0) continue
            val ux = (b[0] - a[0]) / len
            val uy = (b[1] - a[1]) / len
            var minU = Double.MAX_VALUE
            var maxU = -Double.MAX_VALUE
            var minV = Double.MAX_VALUE
            var maxV = -Double.MAX_VALUE
            for (q in hull) {
                val pu = q[0] * ux + q[1] * uy
                val pv = -q[0] * uy + q[1] * ux
                minU = min(minU, pu); maxU = max(maxU, pu); minV = min(minV, pv); maxV = max(maxV, pv)
            }
            val area = (maxU - minU) * (maxV - minV)
            if (area < best) {
                best = area
                val cu = (minU + maxU) / 2
                val cv = (minV + maxV) / 2
                result = orient(cu * ux - cv * uy, cu * uy + cv * ux, maxU - minU, maxV - minV, ux, uy)
            }
        }
        return result
    }

    /** The same rectangle with its width along the direction nearest horizontal, pointing right. */
    private fun orient(cx: Double, cy: Double, w: Double, h: Double, ux: Double, uy: Double): TextBox {
        var width = w
        var height = h
        var dx = ux
        var dy = uy
        if (abs(dy) > abs(dx)) {
            width = h
            height = w
            val t = dx
            dx = -dy
            dy = t
        }
        if (dx < 0) {
            dx = -dx
            dy = -dy
        }
        return TextBox(cx, cy, width, height, dx, dy)
    }

    /** [region] with its width along its height: the box of a line read turned (`TextLineReading.readings`). */
    fun turned(region: TextBox): TextBox = TextBox(region.cx, region.cy, region.height, region.width, region.vx, region.vy)

    /** A box at [angle] radians, for tests. */
    internal fun boxAt(cx: Double, cy: Double, width: Double, height: Double, angle: Double): TextBox =
        TextBox(cx, cy, width, height, cos(angle), sin(angle))
}
