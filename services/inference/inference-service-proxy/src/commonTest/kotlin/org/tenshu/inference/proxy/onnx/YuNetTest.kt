package org.tenshu.inference.proxy.onnx

import kotlin.math.ln
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.tenshu.inference.proxy.FacePoint
import org.tenshu.inference.proxy.vision.FaceImage
import org.tenshu.inference.proxy.vision.MAX_FACES_PER_PHOTO

/** [YuNet]'s input, geometry and the pass orchestration, without the model (`photos-ai-windows.md` §3.5). */
class YuNetTest {

    private fun face(score: Float, x1: Float, y1: Float, x2: Float, y2: Float, points: FloatArray = FloatArray(10) { if (it % 2 == 0) x1 else y1 }) =
        YuNetFace(score, x1, y1, x2, y2, points)

    /** ⚠ BGR, 0–255, CHW, top-left, black elsewhere: what `blobFromImage` makes of an OpenCV image. */
    @Test
    fun theLetterboxIsBgrAtTheTopLeftOnBlack() {
        val image = FaceImage(4, 2, IntArray(8) { 0xFF102030.toInt() })
        val box = YuNet.letterbox(image, 640)
        val plane = 640 * 640
        assertEquals(3 * plane, box.input.size)
        assertEquals(160f, box.scaleX)
        assertEquals(160f, box.scaleY)
        // Inside the 640 × 320 picture: B, G, R planes in that order.
        for (at in listOf(0, 639, 319 * 640 + 639)) {
            assertEquals(0x30.toFloat(), box.input[at], "B at $at")
            assertEquals(0x20.toFloat(), box.input[plane + at], "G at $at")
            assertEquals(0x10.toFloat(), box.input[2 * plane + at], "R at $at")
        }
        // Below it, the padding is black in every plane.
        for (at in listOf(320 * 640, 639 * 640 + 639)) for (c in 0 until 3) assertEquals(0f, box.input[c * plane + at])
    }

    @Test
    fun the320PassLeavesThreeQuartersOfTheCanvasBlack() {
        val image = FaceImage(300, 600, IntArray(300 * 600) { 0xFFFFFFFF.toInt() })
        val box = YuNet.letterbox(image, 320)
        assertEquals(160f / 300, box.scaleX, 1e-6f)
        assertEquals(320f / 600, box.scaleY, 1e-6f)
        assertEquals(255f, box.input[319 * 640 + 159])
        assertEquals(0f, box.input[319 * 640 + 160])
        assertEquals(0f, box.input[320 * 640])
    }

    @Test
    fun decodingDividesByEachAxisScale() {
        val stride = 32
        val columns = 640 / stride
        val idx = 3 * columns + 5 // row 3, column 5
        val heads = YuNet.STRIDES.map { s ->
            val n = (640 / s) * (640 / s)
            YuNetHeads(s, FloatArray(n), FloatArray(n), FloatArray(4 * n), FloatArray(10 * n))
        }
        val head = heads.single { it.stride == stride }
        head.cls[idx] = 1f
        head.obj[idx] = 0.9025f
        head.bbox[4 * idx] = 0.5f
        head.bbox[4 * idx + 1] = 0.25f
        head.bbox[4 * idx + 2] = ln(2f)
        head.bbox[4 * idx + 3] = 0f
        for (n in 0 until 5) {
            head.kps[10 * idx + 2 * n] = n.toFloat()
            head.kps[10 * idx + 2 * n + 1] = -n.toFloat()
        }
        val face = YuNet.decode(heads, scaleX = 2f, scaleY = 4f).single()
        assertEquals(0.95f, face.score, 1e-6f)
        // Centre (5.5, 3.25) · 32 = (176, 104), size (64, 32); then ÷ (2, 4).
        assertEquals((176f - 32f) / 2f, face.x1, 1e-4f)
        assertEquals((176f + 32f) / 2f, face.x2, 1e-4f)
        assertEquals((104f - 16f) / 4f, face.y1, 1e-4f)
        assertEquals((104f + 16f) / 4f, face.y2, 1e-4f)
        for (n in 0 until 5) {
            assertEquals((5 + n) * 32f / 2f, face.points[2 * n], 1e-4f)
            assertEquals((3 - n) * 32f / 4f, face.points[2 * n + 1], 1e-4f)
        }
    }

    @Test
    fun aNanScoreIsNotAFace() {
        val heads = YuNet.STRIDES.map { s ->
            val n = (640 / s) * (640 / s)
            YuNetHeads(s, FloatArray(n) { Float.NaN }, FloatArray(n) { 1f }, FloatArray(4 * n), FloatArray(10 * n))
        }
        assertEquals(emptyList(), YuNet.decode(heads))
    }

    @Test
    fun theNmsKeepsTheBestOfAnOverlapAndSeparateFaces() {
        val best = face(0.95f, 0f, 0f, 100f, 100f)
        val overlapping = face(0.92f, 10f, 10f, 110f, 110f) // IoU 8100 / 11900 = 0.68
        val elsewhere = face(0.91f, 200f, 0f, 300f, 100f)
        val touching = face(0.93f, 70f, 0f, 170f, 100f) // IoU 3000 / 17000 = 0.18: kept at 0.3
        val kept = YuNet.nms(listOf(overlapping, elsewhere, best, touching))
        assertEquals(listOf(best, touching, elsewhere), kept)
        assertEquals(8100f / 11900f, YuNet.iou(best, overlapping), 1e-6f)
    }

    /** ⚠⚠ The mirror's image-left eye is the original's image-right eye: the pairs swap back. */
    @Test
    fun unmirroringFlipsXAndSwapsTheLeftRightPairs() {
        val mirrored = face(0.9f, 10f, 20f, 50f, 70f, floatArrayOf(20f, 30f, 40f, 31f, 30f, 45f, 22f, 60f, 38f, 61f))
        val back = YuNet.unmirrored(mirrored, width = 100)
        assertEquals(50f, back.x1)
        assertEquals(90f, back.x2)
        assertEquals(20f, back.y1)
        assertEquals(70f, back.y2)
        // Point 0 of the original is the mirror's point 1, flipped: x 100 − 40 = 60, y 31.
        assertContentEquals(floatArrayOf(60f, 31f, 80f, 30f, 70f, 45f, 62f, 61f, 78f, 60f), back.points)
        assertTrue(back.points[0] < back.points[2] && back.points[6] < back.points[8], "image-left first")
        // ⚠ Continuous coordinates: the image's edges swap exactly, and twice is the identity.
        val edges = YuNet.unmirrored(face(0.9f, 0f, 0f, 100f, 10f), width = 100)
        assertEquals(0f, edges.x1)
        assertEquals(100f, edges.x2)
        val twice = YuNet.unmirrored(YuNet.unmirrored(mirrored, 100), 100)
        assertContentEquals(mirrored.points, twice.points)
        assertEquals(mirrored.x1, twice.x1)
    }

    /**
     * ⚠ The mirror pass mirrors the letterbox, not the photograph: the same input the mirrored photograph's
     * letterbox would be, within one level of rounding (the resize filter is symmetric), and the padding
     * stays black. Both passes, on a photograph whose width does not divide evenly.
     */
    @Test
    fun mirroringTheLetterboxIsTheMirroredPhotographsLetterbox() {
        val width = 517
        val height = 389
        val image = FaceImage(width, height, IntArray(width * height) { i ->
            val x = i % width
            val y = i / width
            (0xFF shl 24) or (((x * 7 + y * 3) and 0xFF) shl 16) or (((x * x / 5 + y) and 0xFF) shl 8) or ((x xor y) and 0xFF)
        })
        val flipped = FaceImage(width, height, IntArray(width * height) { i -> image.argb[(i / width) * width + (width - 1 - i % width)] })
        for (edge in YuNet.LONG_EDGES) {
            val box = YuNet.letterbox(image, edge)
            val reference = YuNet.letterbox(flipped, edge)
            YuNet.mirrorPicture(box)
            assertEquals(reference.width, box.width)
            assertEquals(reference.scaleX, box.scaleX)
            var worst = 0f
            for (i in box.input.indices) worst = maxOf(worst, kotlin.math.abs(box.input[i] - reference.input[i]))
            assertTrue(worst <= 1f, "pass $edge: off by $worst levels")
            assertTrue(box.height < 640)
            assertEquals(0f, box.input[639 * 640 + 639], "pass $edge: the padding is untouched")
        }
    }

    /**
     * ⚠⚠ A symmetric picture's mirror pass finds the very points the plain pass found, so averaging moves
     * nothing. A fake graph "detects" the bright stripe in each canvas, with points on its edges; with
     * `width − 1 − x` the averaged points would sit half a source pixel (one, on the 320 pass) left.
     */
    @Test
    fun aMirroredPairAveragesBackToItsOwnPoints() {
        val width = 640
        val height = 320
        val image = FaceImage(width, height, IntArray(width * height) { i ->
            if (i % width in 100 until 140) 0xFFFFFFFF.toInt() else 0xFF202020.toInt()
        })
        val stripe: (FloatArray) -> List<YuNetHeads> = { input ->
            val bright = (0 until YuNet.SIDE).filter { input[it] > 127.5f }
            val rows = (0 until YuNet.SIDE).count { input[it * YuNet.SIDE + bright.first()] > 127.5f }
            stripeHeads(bright.first().toFloat(), bright.last() + 1f, rows.toFloat())
        }
        val plain = YuNet.detect(image, mirrorAveraged = false, run = stripe).single()
        val averaged = YuNet.detect(image, mirrorAveraged = true, run = stripe).single()
        assertEquals(100f / width, plain.landmarks.leftEye.x, 1e-5f)
        assertEquals(140f / width, plain.landmarks.rightEye.x, 1e-5f)
        for ((a, b) in listOf(
            plain.landmarks.leftEye to averaged.landmarks.leftEye,
            plain.landmarks.rightEye to averaged.landmarks.rightEye,
            plain.landmarks.noseTip to averaged.landmarks.noseTip,
            plain.landmarks.mouthLeft to averaged.landmarks.mouthLeft,
            plain.landmarks.mouthRight to averaged.landmarks.mouthRight,
        )) {
            assertEquals(a.x, b.x, 1e-5f)
            assertEquals(a.y, b.y, 1e-5f)
        }
    }

    /**
     * One stride-32 face spanning canvas columns [left, right) and the middle half of a picture [height]
     * rows tall, so both passes find it at the same place in the photograph; eyes and mouth corners on its
     * edges.
     */
    private fun stripeHeads(left: Float, right: Float, height: Float): List<YuNetHeads> = emptyHeads().also { heads ->
        val head = heads.single { it.stride == 32 }
        val cx = (left + right) / 2
        val cy = height / 2
        val col = (cx / 32).toInt()
        val row = (cy / 32).toInt()
        val idx = row * (640 / 32) + col
        head.cls[idx] = 1f
        head.obj[idx] = 1f
        head.bbox[4 * idx] = cx / 32 - col
        head.bbox[4 * idx + 1] = cy / 32 - row
        head.bbox[4 * idx + 2] = ln((right - left) / 32)
        head.bbox[4 * idx + 3] = ln(height / 2 / 32)
        val xs = floatArrayOf(left, right, cx, left, right)
        val ys = floatArrayOf(0.3f, 0.3f, 0.5f, 0.7f, 0.7f)
        for (n in 0 until 5) {
            head.kps[10 * idx + 2 * n] = xs[n] / 32 - col
            head.kps[10 * idx + 2 * n + 1] = ys[n] * height / 32 - row
        }
    }

    @Test
    fun mirrorAveragingMovesPointsOnlyAndOnlyForAMatch() {
        val a = face(0.95f, 0f, 0f, 100f, 100f, FloatArray(10) { 10f })
        val b = face(0.91f, 300f, 0f, 400f, 100f, FloatArray(10) { 310f })
        val aMirror = face(0.9f, 2f, 0f, 102f, 100f, FloatArray(10) { 14f })
        val onlyInMirror = face(0.99f, 600f, 0f, 700f, 100f)
        val averaged = YuNet.mirrorAveraged(listOf(a, b), listOf(onlyInMirror, aMirror))
        assertEquals(2, averaged.size, "the mirror never adds a face")
        assertContentEquals(FloatArray(10) { 12f }, averaged[0].points)
        assertEquals(a.score, averaged[0].score)
        assertEquals(a.x1, averaged[0].x1)
        assertSame(b, averaged[1], "no match: the face's own points")
    }

    @Test
    fun facesAreFractionsLargestFirstClampedAndCapped() {
        val small = face(0.99f, 10f, 10f, 20f, 20f)
        val large = face(0.91f, -20f, 50f, 100f, 250f, floatArrayOf(20f, 100f, 60f, 100f, 40f, 140f, 25f, 180f, 55f, 180f))
        val faces = YuNet.detectedFaces(listOf(small, large), width = 200, height = 400)
        assertEquals(large.score, faces[0].box.confidence)
        assertEquals(0f, faces[0].box.left, "clamped to the image")
        assertEquals(0.125f, faces[0].box.top)
        assertEquals(0.5f, faces[0].box.right)
        assertEquals(0.625f, faces[0].box.bottom)
        // ⚠ Within 1e-6, not exactly: on Kotlin/JS a Float is a double, and a literal need not equal a quotient.
        fun assertAt(x: Float, y: Float, point: FacePoint) {
            assertEquals(x, point.x, 1e-6f)
            assertEquals(y, point.y, 1e-6f)
        }
        assertAt(0.1f, 0.25f, faces[0].landmarks.leftEye)
        assertAt(0.3f, 0.25f, faces[0].landmarks.rightEye)
        assertAt(0.2f, 0.35f, faces[0].landmarks.noseTip)
        assertAt(0.125f, 0.45f, faces[0].landmarks.mouthLeft)
        assertAt(0.275f, 0.45f, faces[0].landmarks.mouthRight)

        val many = (0 until MAX_FACES_PER_PHOTO + 3).map { i -> face(0.95f, i * 50f, 0f, i * 50f + 10f + i, 10f + i) }
        val capped = YuNet.detectedFaces(many, width = 2000, height = 100)
        assertEquals(MAX_FACES_PER_PHOTO, capped.size)
        assertTrue(capped.zipWithNext().all { (a, b) -> (a.box.right - a.box.left) >= (b.box.right - b.box.left) })
    }

    /** ⚠⚠ Both passes always; the mirrored two only when averaging is on and there is a face to average. */
    @Test
    fun thePassesRun() {
        val image = FaceImage(64, 48, IntArray(64 * 48) { 0xFF808080.toInt() })
        var runs = 0
        val none: (FloatArray) -> List<YuNetHeads> = { runs++; emptyHeads() }
        assertEquals(emptyList(), YuNet.detect(image, mirrorAveraged = true, run = none))
        assertEquals(2, runs, "640 and 320, and no mirror pass for no face")

        runs = 0
        val one: (FloatArray) -> List<YuNetHeads> = { runs++; oneFaceHeads() }
        assertTrue(YuNet.detect(image, mirrorAveraged = false, run = one).isNotEmpty())
        assertEquals(2, runs)
        runs = 0
        assertTrue(YuNet.detect(image, mirrorAveraged = true, run = one).isNotEmpty())
        assertEquals(4, runs, "and the mirrored photograph's two")
    }

    private fun emptyHeads(): List<YuNetHeads> = YuNet.STRIDES.map { s ->
        val n = (640 / s) * (640 / s)
        YuNetHeads(s, FloatArray(n), FloatArray(n), FloatArray(4 * n), FloatArray(10 * n))
    }

    private fun oneFaceHeads(): List<YuNetHeads> = emptyHeads().also { heads ->
        val head = heads.single { it.stride == 8 }
        head.cls[0] = 1f
        head.obj[0] = 1f
    }
}
