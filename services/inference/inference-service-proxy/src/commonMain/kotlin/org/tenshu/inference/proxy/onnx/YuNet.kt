package org.tenshu.inference.proxy.onnx

import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import org.tenshu.inference.proxy.DetectedFace
import org.tenshu.inference.proxy.FaceBox
import org.tenshu.inference.proxy.FaceLandmarks
import org.tenshu.inference.proxy.FacePoint
import org.tenshu.inference.proxy.vision.FaceImage
import org.tenshu.inference.proxy.vision.MAX_FACES_PER_PHOTO

/**
 * The YuNet artifact the `onnx+yunet` face pair detects with (`photos-ai-windows.md` §3): OpenCV zoo's
 * `face_detection_yunet_2023mar.onnx`, a fixed 1×3×640×640 graph.
 *
 * ⚠⚠ [sha256] and [byteSize] are the calibrated file (`photos-ai-windows.md` §3.4–§3.5). A file of
 * another size is another detector and is never run under the pipeline's stamp
 * ([FaceModel.ONNX_YUNET_PIPELINE_VERSION]).
 * ⚠⚠ **Its own catalog entry** ([modelId] @ [modelVersion], role `faceDetector`), beside AuraFace's
 * embedder-only one, as the animal detector is beside the pet embedder (`photos-ai-windows.md` §3.5). One
 * id holding both would share `auraface-v1-int8@1` with the Mac's embedder-only entry: a Mac that loses
 * Vision would read its embedder as that entry installed and never be offered the detector.
 * ⚖️ Licence: MIT from Shiqi Yu, over WIDER FACE and InsightFace's 5-point annotations; the lineage is
 * accepted for shipping (`photos-ai-windows.md` AW-D5, `models.md` §5.1).
 */
class YuNetModel(val modelId: String, val modelVersion: Int, val fileName: String, val sha256: String, val byteSize: Long) {
    companion object {
        val Yunet2023Mar = YuNetModel(
            modelId = "yunet-2023mar",
            modelVersion = 1,
            fileName = "face_detection_yunet_2023mar.onnx",
            sha256 = "8f2383e4dd3cfbb4553ea8718107fc0423210dc964f9f4280604804ed2552fa4",
            byteSize = 232_589L,
        )
    }
}

/**
 * One face YuNet found, in the pixels of the image it ran on: the box corners, the score, and the five
 * points as `x0, y0, … x4, y4`.
 *
 * ⚠⚠ The points are in OpenCV's order: the eye on the IMAGE's left first, then the image-right eye, the
 * nose, the image-left and image-right mouth corners. That is the ArcFace template's row order, so point
 * *i* maps to template row *i* with no swap (`models.md` §5.6, `photos-ai-windows.md` §3.4).
 */
class YuNetFace(val score: Float, val x1: Float, val y1: Float, val x2: Float, val y2: Float, val points: FloatArray) {
    init {
        require(points.size == 10) { "five points, ${points.size / 2} given" }
    }

    val area: Float get() = (x2 - x1) * (y2 - y1)
}

/** One stride's raw heads, flattened row-major: `cls` and `obj` one value per prior, `bbox` four, `kps` ten. */
class YuNetHeads(val stride: Int, val cls: FloatArray, val obj: FloatArray, val bbox: FloatArray, val kps: FloatArray)

/**
 * YuNet's input and output, the half OpenCV's `FaceDetectorYN` does in C++ and ONNX Runtime does not
 * (`models.md` §5.7): the letterboxed BGR input, the decode of each stride's heads, the NMS, and the
 * multi-scale pass. Pure, so it is tested against OpenCV's own output (`YuNetDecodeGoldenTest`) without
 * the model.
 *
 * ⚠⚠ **Two passes, 640 and 320, and both are required** (`photos-ai-windows.md` §3.4). YuNet sees faces
 * of roughly 10–300 px; a photograph letterboxed to a 640 long edge loses frame-filling close-ups, which
 * the 320 pass catches. The two are merged by one NMS.
 */
object YuNet {

    /** The graph's fixed input side. */
    const val SIDE: Int = 640

    val STRIDES: IntArray = intArrayOf(8, 16, 32)

    /** The long edges the photograph is letterboxed to, one pass each. */
    val LONG_EDGES: IntArray = intArrayOf(SIDE, SIDE / 2)

    /** OpenCV zoo's demo default, the one the pipeline is calibrated at (`photos-ai-windows.md` §3.5). */
    const val SCORE_THRESHOLD: Float = 0.9f

    /** OpenCV zoo's demo default, the one the pipeline is calibrated at (`photos-ai-windows.md` §3.5). */
    const val NMS_IOU: Float = 0.3f

    /** How much a mirrored detection must overlap a face to be the same face, for [mirrorAveraged]. */
    const val MIRROR_MATCH_IOU: Float = 0.5f

    /**
     * Whether the shipped pipeline averages each face's points with the points found on the mirrored
     * photograph ([mirrorAveraged]). Part of [FaceModel.ONNX_YUNET_PIPELINE_VERSION]: changing it is a
     * new pipeline number.
     */
    const val MIRROR_AVERAGED: Boolean = true

    /**
     * The detector's input for one pass and how the photograph was scaled into it, per axis. The picture
     * is the [width] × [height] region at the canvas's top left; the rest is black.
     */
    class Letterbox(val input: FloatArray, val width: Int, val height: Int, val scaleX: Float, val scaleY: Float)

    /**
     * [image] scaled to [longEdge] on its long side (aspect kept, the antialiased filter
     * [AnimalDetectorInput.resize] uses), at the top left of a black [SIDE] square, as BGR 0–255 CHW:
     * what `cv2.dnn.blobFromImage` makes of an OpenCV image, which is what YuNet was trained on.
     */
    fun letterbox(image: FaceImage, longEdge: Int): Letterbox {
        require(longEdge in 1..SIDE) { "a long edge of $longEdge does not fit the $SIDE input" }
        val scale: Float = longEdge.toFloat() / max(image.width, image.height)
        val w: Int = (image.width * scale).roundToInt().coerceIn(1, SIDE)
        val h: Int = (image.height * scale).roundToInt().coerceIn(1, SIDE)
        val rgb: IntArray = AnimalDetectorInput.resize(image.argb, image.width, image.height, w, h)
        val plane: Int = SIDE * SIDE
        val input = FloatArray(3 * plane)
        for (y in 0 until h) for (x in 0 until w) {
            val pixel: Int = rgb[y * w + x]
            val at: Int = y * SIDE + x
            input[at] = (pixel and 0xFF).toFloat()
            input[plane + at] = ((pixel shr 8) and 0xFF).toFloat()
            input[2 * plane + at] = ((pixel shr 16) and 0xFF).toFloat()
        }
        return Letterbox(input, w, h, w.toFloat() / image.width, h.toFloat() / image.height)
    }

    /**
     * Flips [box]'s picture left to right **in place**, leaving the padding black: the letterbox of the
     * mirrored photograph, without a copy of the decoded photograph or a second resize. The resize filter
     * is symmetric, so the two differ by at most one level of rounding per channel (`YuNetTest`).
     */
    fun mirrorPicture(box: Letterbox) {
        val plane: Int = SIDE * SIDE
        val w: Int = box.width
        for (c in 0 until 3) for (y in 0 until box.height) {
            val row: Int = c * plane + y * SIDE
            var left: Int = row
            var right: Int = row + w - 1
            while (left < right) {
                val held: Float = box.input[left]
                box.input[left] = box.input[right]
                box.input[right] = held
                left++
                right--
            }
        }
    }

    /**
     * Every prior scoring at least [scoreThreshold], in the photograph's pixels (canvas pixels divided by
     * [scaleX] / [scaleY]). Per stride *s* and prior `(row, col)`: `score = sqrt(cls · obj)` (each clamped
     * to 0–1), centre `(col + dx, row + dy) · s`, size `exp(dw, dh) · s`, point *n* `(col + kx, row + ky) · s`.
     */
    fun decode(heads: List<YuNetHeads>, scaleX: Float = 1f, scaleY: Float = 1f, scoreThreshold: Float = SCORE_THRESHOLD): List<YuNetFace> {
        val faces = ArrayList<YuNetFace>()
        for (head in heads) {
            val stride: Int = head.stride
            val columns: Int = SIDE / stride
            val priors: Int = columns * columns
            require(head.cls.size == priors && head.obj.size == priors && head.bbox.size == 4 * priors && head.kps.size == 10 * priors) {
                "stride $stride heads are not $priors priors wide"
            }
            for (idx in 0 until priors) {
                val score: Float = sqrt(head.cls[idx].coerceIn(0f, 1f) * head.obj[idx].coerceIn(0f, 1f))
                // ⚠ `!(score >= t)`, so a NaN score is dropped too.
                if (!(score >= scoreThreshold)) continue
                val row: Int = idx / columns
                val col: Int = idx % columns
                val cx: Float = (col + head.bbox[4 * idx]) * stride
                val cy: Float = (row + head.bbox[4 * idx + 1]) * stride
                val w: Float = exp(head.bbox[4 * idx + 2]) * stride
                val h: Float = exp(head.bbox[4 * idx + 3]) * stride
                val points = FloatArray(10) { k ->
                    if (k % 2 == 0) (col + head.kps[10 * idx + k]) * stride / scaleX else (row + head.kps[10 * idx + k]) * stride / scaleY
                }
                faces += YuNetFace(score, (cx - w / 2) / scaleX, (cy - h / 2) / scaleY, (cx + w / 2) / scaleX, (cy + h / 2) / scaleY, points)
            }
        }
        return faces
    }

    /** Greedy NMS, highest score first: a face is dropped when it overlaps a kept one by more than [iou]. */
    fun nms(faces: List<YuNetFace>, iou: Float = NMS_IOU): List<YuNetFace> {
        val kept = ArrayList<YuNetFace>()
        for (face in faces.sortedByDescending { it.score }) {
            if (kept.none { iou(it, face) > iou }) kept += face
        }
        return kept
    }

    /** Intersection over union of two boxes; 0 when they do not overlap. */
    fun iou(a: YuNetFace, b: YuNetFace): Float {
        val w: Float = min(a.x2, b.x2) - max(a.x1, b.x1)
        val h: Float = min(a.y2, b.y2) - max(a.y1, b.y1)
        if (w <= 0f || h <= 0f) return 0f
        val inter: Float = w * h
        return inter / (a.area + b.area - inter)
    }

    /** Every pass's letterbox ([LONG_EDGES]) through the graph, merged by one [nms]. [run] executes the graph on one input. */
    private fun passes(boxes: List<Letterbox>, run: (FloatArray) -> List<YuNetHeads>): List<YuNetFace> =
        nms(boxes.flatMap { box -> decode(run(box.input), box.scaleX, box.scaleY) })

    /**
     * A face found on the mirrored photograph, in the original's pixels: x becomes `width − x`, and the
     * left/right pairs swap (the image-left eye of the mirror is the original's image-right eye), so the
     * points stay in [YuNetFace]'s order.
     *
     * ⚠ `width − x`, not `width − 1 − x`: [decode]'s coordinates are continuous (pixel edges, the canvas
     * divided by the scale), so the mirror of the left edge 0 is the right edge `width`. The pixel-index
     * form would shift every mirrored point one source pixel left.
     */
    fun unmirrored(face: YuNetFace, width: Int): YuNetFace {
        val flip: (Float) -> Float = { x -> width - x }
        val p = face.points
        val order = intArrayOf(1, 0, 2, 4, 3)
        val points = FloatArray(10) { k -> val n = order[k / 2]; if (k % 2 == 0) flip(p[2 * n]) else p[2 * n + 1] }
        return YuNetFace(face.score, flip(face.x2), face.y1, flip(face.x1), face.y2, points)
    }

    /**
     * [faces] with each one's points averaged with its match among [mirrorFaces] (already [unmirrored]):
     * the mirrored detection with the largest overlap, at least [MIRROR_MATCH_IOU]. A face with no match
     * keeps its own points. The box, the score and the set of faces are [faces]' own, so averaging changes
     * where a face is aligned and never whether it is found.
     */
    fun mirrorAveraged(faces: List<YuNetFace>, mirrorFaces: List<YuNetFace>): List<YuNetFace> = faces.map { face ->
        val match: YuNetFace = mirrorFaces.maxByOrNull { iou(face, it) }?.takeIf { iou(face, it) >= MIRROR_MATCH_IOU } ?: return@map face
        YuNetFace(face.score, face.x1, face.y1, face.x2, face.y2, FloatArray(10) { k -> (face.points[k] + match.points[k]) / 2f })
    }

    /**
     * The whole detector over one upright photograph: both passes, then, when [mirrorAveraged] is on and a
     * face was found, both passes again over the same letterboxes with their pictures mirrored
     * ([mirrorPicture]) and [mirrorAveraged]; then [detectedFaces].
     */
    fun detect(image: FaceImage, mirrorAveraged: Boolean, run: (FloatArray) -> List<YuNetHeads>): List<DetectedFace> {
        val boxes: List<Letterbox> = LONG_EDGES.map { edge -> letterbox(image, edge) }
        val faces: List<YuNetFace> = passes(boxes, run)
        val aligned: List<YuNetFace> = if (!mirrorAveraged || faces.isEmpty()) {
            faces
        } else {
            boxes.forEach(::mirrorPicture)
            mirrorAveraged(faces, passes(boxes, run).map { unmirrored(it, image.width) })
        }
        return detectedFaces(aligned, image.width, image.height)
    }

    /**
     * [faces] as the pipeline's faces: the largest [MAX_FACES_PER_PHOTO], the box clamped to the image and
     * as fractions of it with the score as its confidence, and the five points as fractions of the image.
     */
    fun detectedFaces(faces: List<YuNetFace>, width: Int, height: Int): List<DetectedFace> {
        val w: Float = width.toFloat()
        val h: Float = height.toFloat()
        return faces.sortedByDescending { it.area }.take(MAX_FACES_PER_PHOTO).map { f ->
            val p = f.points
            fun point(n: Int) = FacePoint(p[2 * n] / w, p[2 * n + 1] / h)
            DetectedFace(
                box = FaceBox(
                    left = (f.x1 / w).coerceIn(0f, 1f),
                    top = (f.y1 / h).coerceIn(0f, 1f),
                    right = (f.x2 / w).coerceIn(0f, 1f),
                    bottom = (f.y2 / h).coerceIn(0f, 1f),
                    confidence = f.score,
                ),
                landmarks = FaceLandmarks(leftEye = point(0), rightEye = point(1), noseTip = point(2), mouthLeft = point(3), mouthRight = point(4)),
            )
        }
    }
}
