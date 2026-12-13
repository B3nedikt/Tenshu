package org.tenshu.inference.proxy.onnx

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.FloatBuffer
import java.security.MessageDigest
import javax.imageio.ImageIO
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.tenshu.inference.ModelProvenance
import org.tenshu.inference.proxy.DetectedFace
import org.tenshu.inference.proxy.FaceBox
import org.tenshu.inference.proxy.FaceClustering
import org.tenshu.inference.proxy.FaceLandmarks
import org.tenshu.inference.proxy.FacePoint
import org.tenshu.inference.proxy.FaceProbeImages
import org.tenshu.inference.proxy.FaceRow
import org.tenshu.inference.proxy.FaceSimilarityThreshold
import org.tenshu.inference.proxy.StoredFace
import org.tenshu.inference.proxy.alignFace
import org.tenshu.inference.proxy.clusterFaces
import org.tenshu.inference.proxy.resampleFace
import org.tenshu.inference.proxy.vision.FaceImage

/**
 * The spike (`photos-ai-windows.md` §3.3–§3.4): can YuNet on ONNX Runtime replace Apple Vision as the face detector
 * on Windows and Linux? The candidate pipeline end to end on the JVM: [AwtFaceImageDecoder] → YuNet
 * (`face_detection_yunet_2023mar.onnx`, OpenCV zoo) → our decode + NMS → five points → [alignFace] /
 * [resampleFace] → AuraFace int8 on ORT ([OrtFaceEmbedder]) → [clusterFaces].
 *
 * ```
 * ./gradlew :inference-service-proxy:jvmTest --tests '*YuNetFaceSpikeRealTest*' \
 *     -Dtenshu.inference.yunet=$HOME/.tenshu-dev/faces-spike/models/yunet/face_detection_yunet_2023mar.onnx \
 *     -Dtenshu.inference.faceEmbedder=$HOME/.tenshu-dev/faces-spike/models/auraface/auraface_int8.onnx \
 *     -Dtenshu.inference.facePublicSet=$HOME/.tenshu-dev/faces-spike/public/perturbation.png \
 *     -Dtenshu.inference.facePhotos=$HOME/.tenshu-dev/faces-spike/demo \
 *     -Dtenshu.inference.faceSpikeOut=$HOME/.tenshu-dev/faces-spike/out
 * ```
 *
 * ⚠ Skips without the flags, and says so. The public set is Vec2Face's `asset/perturbation.png`
 * (`photos-people-and-pets.md` §12.2; sha256 pinned below), sliced into 8 identities × 11 tiles.
 * `facePhotos` is an unlabelled private library: only counts and cluster sizes are printed, never a
 * file name. `faceSpikeOut` receives the public tiles' letterboxed detector inputs and detections (for
 * the OpenCV `FaceDetectorYN` cross-check) and, under `private/`, a montage of the library's aligned
 * crops for a look by eye; nothing there is ever committed.
 *
 * ⚠⚠ YuNet's five points are in OpenCV's order — the subject's right eye first, which is the eye on
 * the IMAGE's left — and that order is `alignCrop`'s pairing with the ArcFace template, so point *i*
 * maps to template row *i* with no swap (`models.md` §5.6). [theLandmarkOrderIsImageLeftFirst] pins
 * it on detections, and the swapped-order control below shows what the opposite reading costs.
 */
class YuNetFaceSpikeRealTest {

    private val yunetPath: String? = System.getProperty("tenshu.inference.yunet")
    private val embedderPath: String? = System.getProperty("tenshu.inference.faceEmbedder")
    private val publicSet: String? = System.getProperty("tenshu.inference.facePublicSet")
    private val photos: String? = System.getProperty("tenshu.inference.facePhotos")
    private val out: File? = System.getProperty("tenshu.inference.faceSpikeOut")?.let { File(it).apply { mkdirs() } }

    /** The CC0 probe the face preflight uses (`ios-face-grouping.md` §14.2), committed in the repo. */
    private val probePhoto: File = File("../../../scripts/inference/face-probe-photo.jpg")

    private val model: FaceModel = FaceModel.PinnedAuraFace
    private val provenance = ModelProvenance("spike", 0)

    @Test
    fun theArtifactsAreThePinnedBytes() {
        val yunet = yunetPath ?: return println("YUNET-B0 skipped: no -Dtenshu.inference.yunet")
        val embedder = embedderPath ?: return println("YUNET-B0 skipped: no -Dtenshu.inference.faceEmbedder")
        assertEquals(YUNET_SHA256, sha256(File(yunet)))
        assertEquals(AURAFACE_INT8_SHA256, sha256(File(embedder)))
        publicSet?.let { assertEquals(PERTURBATION_SHA256, sha256(File(it))) }
        println("YUNET-B0 sizes: YuNet ${File(yunet).length()} B, AuraFace int8 ${File(embedder).length()} B")
    }

    @Test
    fun theLandmarkOrderIsImageLeftFirst() {
        val (detector, _) = open() ?: return
        detector.use {
            val image = decode(probePhoto.readBytes())!!
            val face = detector.detect(image).maxBy { it.area }
            // Image-left eye first, image-left mouth corner first: the template's own order.
            assertTrue(face.points[0].x < face.points[1].x, "eye order: ${face.points}")
            assertTrue(face.points[3].x < face.points[4].x, "mouth order: ${face.points}")
            assertTrue(face.points[2].y > face.points[0].y && face.points[2].y < face.points[3].y, "nose between eyes and mouth: ${face.points}")
        }
    }

    @Test
    fun theMirrorTest() {
        val (detector, embedder) = open() ?: return
        detector.use {
            embedder.use {
                val images = mutableListOf("probe" to decode(probePhoto.readBytes())!!)
                publicSet?.let { sheet -> publicTiles(File(sheet)).forEach { (name, bytes) -> images += name to decode(bytes)!! } }
                val other: FloatArray = ImagePreprocessing.normalise(embedder.embed(ImagePreprocessing.preprocessPixels(FaceProbeImages.other(), 112, model.profile)))
                val margins = ArrayList<Double>()
                val mirroredImageCosines = ArrayList<Double>()
                val landmarkErrors = ArrayList<Double>()
                for ((name, image) in images) {
                    val face = detector.detect(image).maxByOrNull { it.area } ?: continue
                    val crop = crop(image, face)
                    val mirroredCrop = IntArray(crop.size) { crop[(it / 112) * 112 + (111 - it % 112)] }
                    val vector = vectorOf(embedder, crop)
                    val margin = dot(vector, vectorOf(embedder, mirroredCrop)) - dot(vector, other)
                    margins += margin
                    // The whole photograph mirrored: the detector must find the mirrored points (the
                    // image-left eye of the mirror is the image-right eye of the original), and the
                    // embedding must barely move.
                    val mirrored = FaceImage(image.width, image.height, IntArray(image.argb.size) { i -> image.argb[(i / image.width) * image.width + (image.width - 1 - i % image.width)] })
                    val mirrorFace = detector.detect(mirrored).maxByOrNull { it.area } ?: continue
                    val w = image.width.toFloat()
                    val expected = listOf(1, 0, 2, 4, 3).map { FacePoint(w - 1 - face.points[it].x, face.points[it].y) }
                    val iod = hypot((face.points[1].x - face.points[0].x).toDouble(), (face.points[1].y - face.points[0].y).toDouble())
                    landmarkErrors += expected.indices.maxOf { hypot((expected[it].x - mirrorFace.points[it].x).toDouble(), (expected[it].y - mirrorFace.points[it].y).toDouble()) } / iod
                    mirroredImageCosines += dot(vector, vectorOf(embedder, crop(mirrored, mirrorFace)))
                    if (name == "probe") println("YUNET-B0 mirror probe: crop margin %.4f (cos mirror − cos chequer; floor %.3f), mirrored-photo cosine %.4f, landmark error %.4f IOD".format(margin, FACE_MIN_MARGIN, mirroredImageCosines.last(), landmarkErrors.last()))
                }
                margins.sort(); mirroredImageCosines.sort(); landmarkErrors.sort()
                println(
                    "YUNET-B0 mirror over ${margins.size} faces: crop margin min %.4f median %.4f; mirrored-photo cosine min %.4f median %.4f; mirrored landmarks max err %.4f median %.4f IOD"
                        .format(margins.first(), margins[margins.size / 2], mirroredImageCosines.first(), mirroredImageCosines[mirroredImageCosines.size / 2], landmarkErrors.last(), landmarkErrors[landmarkErrors.size / 2]),
                )
                assertTrue(margins.first() >= FACE_MIN_MARGIN, "mirror margin ${margins.first()}")
                assertTrue(landmarkErrors[landmarkErrors.size / 2] <= 0.10, "mirrored landmarks median ${landmarkErrors[landmarkErrors.size / 2]} IOD")
            }
        }
    }

    @Test
    fun thePublicSet() {
        val sheet = publicSet ?: return println("YUNET-B0 skipped: no -Dtenshu.inference.facePublicSet")
        val (detector, embedder) = open() ?: return
        detector.use {
            embedder.use {
                val tiles = publicTiles(File(sheet))
                val rows = ArrayList<FaceRow>()
                val swappedRows = ArrayList<FaceRow>()
                val identityOf = HashMap<String, Int>()
                var found = 0
                var extra = 0
                var orderViolations = 0
                val tsv = StringBuilder("tile\tscale\tscore\tx1\ty1\tx2\ty2\tkps\n")
                for ((name, bytes) in tiles) {
                    val image = decode(bytes)!!
                    val faces = detector.detect(image)
                    if (faces.isNotEmpty()) found++
                    extra += max(0, faces.size - 1)
                    out?.let { dir ->
                        for (longEdge in listOf(YuNetSpikeDetector.SIDE, YuNetSpikeDetector.SIDE / 2)) {
                            File(dir, "public-letterbox-$longEdge").mkdirs()
                            ImageIO.write(detector.letterbox(image, longEdge).first, "png", File(dir, "public-letterbox-$longEdge/$name"))
                        }
                        faces.forEach { f -> tsv.append("$name\t${f.scale}\t${f.score}\t${f.x1}\t${f.y1}\t${f.x2}\t${f.y2}\t${f.points.joinToString(",") { "${it.x},${it.y}" }}\n") }
                    }
                    faces.forEach { f -> if (f.points[0].x >= f.points[1].x || f.points[3].x >= f.points[4].x) orderViolations++ }
                    identityOf[name] = name.substring(2, 4).toInt()
                    rows += FaceRow(name, faces.map { StoredFace(it.box(image), vectorOf(embedder, crop(image, it))) }, provenance)
                    swappedRows += FaceRow(name, faces.map { f -> StoredFace(f.box(image), vectorOf(embedder, crop(image, f.swapped()))) }, provenance)
                }
                out?.let { File(it, "public-detections.tsv").writeText(tsv.toString()) }
                println("YUNET-B0 public set: faces found in $found of ${tiles.size} tiles (annotated: ${tiles.size}), $extra extra detections, $orderViolations faces with image-right-first points")

                // Pairwise: the nearest different person and the same person's spread, on YuNet's
                // crops and, as the detector-free reference, on each tile simply resized to 112 (the
                // Vec2Face grid is already ArcFace-framed; `quantise-face-embedder.py` scores it so).
                val nearestDifferent = pairStats("YuNet-aligned", rows, identityOf)
                val referenceNearest: Double
                val resized = tiles.map { (name, bytes) ->
                    val image = decode(bytes)!!
                    FaceRow(name, listOf(StoredFace(FaceBox(0f, 0f, 1f, 1f), vectorOf(embedder, resized(image, 112)))), provenance)
                }
                referenceNearest = pairStats("tile-resized reference", resized, identityOf)
                val agreement = rows.zip(resized).filter { it.first.faces.size == 1 }.map { (a, b) -> dot(a.faces[0].vector, b.faces[0].vector) }.sorted()
                println("YUNET-B0 public set: YuNet crop vs tile-resized, cosine min %.4f median %.4f".format(agreement.first(), agreement[agreement.size / 2]))

                val at044 = sweep("aligned", rows, identityOf)
                sweep("tile-resized reference", resized, identityOf)
                sweep("SWAPPED points (control)", swappedRows, identityOf)

                assertEquals(tiles.size, found, "detector recall on the public set")
                assertEquals(1.0, at044, "purity at 0.44")
                // ⚠ Not the 0.22 bar: even the detector-free reference crop has a nearest different person
                // of 0.285 on this grid (eight synthetic identities from one generator), so the 2× rule is a
                // property of a real library, not of this set. What is asserted is that YuNet's crops cost
                // at most 0.06 over the reference (`photos-ai-windows.md` §3.4 records 0.326, +0.041).
                assertTrue(nearestDifferent <= referenceNearest + 0.06, "nearest different person $nearestDifferent against the reference's $referenceNearest")
                assertEquals(0, orderViolations)
            }
        }
    }

    @Test
    fun theLibrary() {
        val root = photos ?: return println("YUNET-B0 skipped: no -Dtenshu.inference.facePhotos")
        val (detector, embedder) = open() ?: return
        detector.use {
            embedder.use {
                val files = File(root).listFiles { f -> f.isFile && f.extension.lowercase() in setOf("jpg", "jpeg", "png") }!!.sortedBy { it.name }
                val rows = ArrayList<FaceRow>()
                val crops = HashMap<Pair<String, Int>, IntArray>()
                val decodeMs = ArrayList<Double>()
                val detectMs = ArrayList<Double>()
                val embedMs = ArrayList<Double>()
                val scores = ArrayList<Float>()
                val sizes = ArrayList<Int>()
                var undecodable = 0
                val byScale = IntArray(3)
                val tiledMs = ArrayList<Double>()
                val norms = ArrayList<Double>()
                val thumbnails = ArrayList<IntArray>()
                // One warm-up each, so the first session's start-up is not in the medians.
                decode(probePhoto.readBytes())!!.let { warm -> detector.detect(warm).firstOrNull()?.let { vectorOf(embedder, crop(warm, it)) } }
                for ((index, file) in files.withIndex()) {
                    val bytes = file.readBytes()
                    var t = System.nanoTime()
                    val image = decode(bytes)
                    decodeMs += (System.nanoTime() - t) / 1e6
                    if (image == null) { undecodable++; continue }
                    thumbnails += resizedFit(image, 160)
                    t = System.nanoTime()
                    detector.detect(image)
                    detectMs += (System.nanoTime() - t) / 1e6
                    t = System.nanoTime()
                    val faces = detector.detect(image, tiled = true)
                    tiledMs += (System.nanoTime() - t) / 1e6
                    val key = "photo-%04d".format(index)
                    rows += FaceRow(key, faces.mapIndexed { i, f ->
                        scores += f.score
                        sizes += (f.x2 - f.x1).roundToInt()
                        byScale[when (f.scale) { YuNetSpikeDetector.SIDE -> 0; 0 -> 2; else -> 1 }]++
                        val c = crop(image, f)
                        crops[key to i] = c
                        t = System.nanoTime()
                        val v = vectorOf(embedder, c)
                        embedMs += (System.nanoTime() - t) / 1e6
                        norms += embedder.embed(ImagePreprocessing.preprocessPixels(c, 112, model.profile)).let { raw -> sqrt(raw.sumOf { it.toDouble() * it }) }
                        StoredFace(f.box(image), v)
                    }, provenance)
                }
                val faceCount = rows.sumOf { it.faces.size }
                println("YUNET-B0 library: ${files.size} files, $undecodable undecodable, ${rows.count { it.faces.isNotEmpty() }} photographs with faces, $faceCount faces (kept, after NMS, from: the 640 pass ${byScale[0]}, the 320 pass ${byScale[1]}, the 2×2 tiles ${byScale[2]})")
                if (scores.isNotEmpty()) {
                    scores.sort(); sizes.sort()
                    println("YUNET-B0 library: score min %.3f median %.3f; face width px min ${sizes.first()} median ${sizes[sizes.size / 2]} max ${sizes.last()}".format(scores.first(), scores[scores.size / 2]))
                    println("YUNET-B0 library: faces per photograph ${rows.filter { it.faces.isNotEmpty() }.groupingBy { it.faces.size }.eachCount().toSortedMap()}")
                    // The embedder's raw norm tracks how face-like a crop is (`photos-people-and-pets.md` §12.15).
                    println("YUNET-B0 library: raw embedder norms %s".format(norms.sorted().joinToString(" ") { "%.1f".format(it) }))
                    val all = rows.flatMap { it.faces.map { f -> f.vector } }
                    if (all.size in 2..12) println("YUNET-B0 library: pairwise cosines %s".format(all.indices.flatMap { i -> (i + 1 until all.size).map { j -> dot(all[i], all[j]) } }.sortedDescending().joinToString(" ") { "%.3f".format(it) }))
                }
                println("YUNET-B0 timing (median ms): decode %.1f, detect %.1f (640 + 320 passes) or %.1f (with the 2×2 tiles) per photograph, embed %.1f per face".format(median(decodeMs), median(detectMs), median(tiledMs), median(embedMs)))
                for (threshold in THRESHOLDS) {
                    val clusters = clusterFaces(rows, FaceClustering.Calibrated(FaceSimilarityThreshold(threshold), minFaces = 2))
                    println("YUNET-B0 library @%.2f: clusters (faces/photographs) %s; %d faces in no cluster".format(threshold, clusters.joinToString(" ") { "${it.size}/${it.filePaths.size}" }, faceCount - clusters.sumOf { it.size }))
                }
                out?.let { dir ->
                    val clusters = clusterFaces(rows, FaceClustering.Calibrated(FaceSimilarityThreshold(0.44f), minFaces = 1))
                    montage(clusters.map { c -> c.faces.map { crops.getValue(it.filePath to it.faceIndex) } }, File(dir, "private/library-crops-by-cluster.png"))
                    // Every photograph small, in index order, for checking recall by eye.
                    montage(listOf(thumbnails), File(dir, "private/library-contact-sheet.png"), tile = 160)
                }
            }
        }
    }

    // ---- the sweep ----------------------------------------------------------------------------

    /**
     * The nearest different person (the largest cosine between two faces of different identities,
     * `FaceCalibrationTest`'s quantity, taken over every identity rather than one verified one) and the
     * same person's spread. Printed with and without column 0, the real photographs. Returns the first.
     */
    private fun pairStats(label: String, rows: List<FaceRow>, identityOf: Map<String, Int>): Double {
        val faces = rows.flatMap { row -> row.faces.map { Triple(row.filePath, identityOf.getValue(row.filePath), it.vector) } }
        fun stats(subset: List<Triple<String, Int, FloatArray>>): Triple<Double, String, List<Double>> {
            var nearest = -1.0
            var pair = ""
            val same = ArrayList<Double>()
            for (i in subset.indices) for (j in i + 1 until subset.size) {
                val c = dot(subset[i].third, subset[j].third)
                if (subset[i].second == subset[j].second) same += c else if (c > nearest) { nearest = c; pair = "${subset[i].first}~${subset[j].first}" }
            }
            return Triple(nearest, pair, same.sorted())
        }
        val (all, allPair, same) = stats(faces)
        val (synthetic, syntheticPair, syntheticSame) = stats(faces.filterNot { it.first.endsWith("_c00.png") })
        val perIdentity = (0 until 8).map { id -> faces.filter { it.second == id }.maxOf { a -> faces.filter { it.second != id }.maxOf { b -> dot(a.third, b.third) } } }
        println(
            ("YUNET-B0 $label: nearest different person %.4f ($allPair), same person min %.4f p10 %.4f median %.4f; " +
                "synthetic columns only: nearest different %.4f ($syntheticPair), same min %.4f median %.4f; per identity nearest %s")
                .format(all, same.first(), same[same.size / 10], same[same.size / 2], synthetic, syntheticSame.first(), syntheticSame[syntheticSame.size / 2], perIdentity.joinToString(" ") { "%.3f".format(it) }),
        )
        return all
    }

    /** Purity and pair recall per threshold; returns purity at 0.44. */
    private fun sweep(label: String, rows: List<FaceRow>, identityOf: Map<String, Int>): Double {
        var at044 = -1.0
        val partitions = LinkedHashMap<Float, Set<Set<String>>>()
        for (threshold in THRESHOLDS) {
            val clusters = clusterFaces(rows, FaceClustering.Calibrated(FaceSimilarityThreshold(threshold), minFaces = 1))
            val total = clusters.sumOf { it.size }
            val majority = clusters.sumOf { c -> c.faces.groupingBy { identityOf.getValue(it.filePath) }.eachCount().values.max() }
            val purity = majority.toDouble() / total
            var samePairs = 0
            var together = 0
            val clusterOf = HashMap<Pair<String, Int>, Int>()
            clusters.forEachIndexed { k, c -> c.faces.forEach { clusterOf[it.filePath to it.faceIndex] = k } }
            val refs = clusterOf.keys.toList()
            for (i in refs.indices) for (j in i + 1 until refs.size) {
                if (identityOf.getValue(refs[i].first) != identityOf.getValue(refs[j].first)) continue
                samePairs++
                if (clusterOf[refs[i]] == clusterOf[refs[j]]) together++
            }
            val split = clusters.groupBy { c -> c.faces.groupingBy { identityOf.getValue(it.filePath) }.eachCount().maxBy { it.value }.key }.count { it.value.size > 1 }
            partitions[threshold] = clusters.map { c -> c.faces.map { "${it.filePath}#${it.faceIndex}" }.toSet() }.toSet()
            println("YUNET-B0 $label @%.2f: purity %.3f, pair recall %.3f, %d clusters (%d of size 1), %d identities split".format(threshold, purity, together.toDouble() / samePairs, clusters.size, clusters.count { it.size == 1 }, split))
            if (threshold == 0.44f) {
                at044 = purity
                clusters.filter { c -> clusters.count { o -> o.faces.groupingBy { identityOf.getValue(it.filePath) }.eachCount().maxBy { it.value }.key == c.faces.groupingBy { identityOf.getValue(it.filePath) }.eachCount().maxBy { it.value }.key } > 1 }
                    .forEach { c -> println("YUNET-B0 $label @0.44 split cluster: ${c.faces.map { it.filePath.removeSuffix(".png") }}") }
            }
        }
        val reference = partitions.getValue(0.44f)
        val stable = partitions.filterValues { it == reference }.keys
        println("YUNET-B0 $label: the 0.44 partition holds at %s".format(stable.joinToString(", ") { "%.2f".format(it) }))
        return at044
    }

    // ---- the pipeline --------------------------------------------------------------------------

    private fun open(): Pair<YuNetSpikeDetector, OrtFaceEmbedder>? {
        val yunet = yunetPath ?: return null.also { println("YUNET-B0 skipped: no -Dtenshu.inference.yunet") }
        val embedder = embedderPath ?: return null.also { println("YUNET-B0 skipped: no -Dtenshu.inference.faceEmbedder") }
        return YuNetSpikeDetector(yunet) to OrtFaceEmbedder.open(embedder, model, OnnxSessionFactory(), { OrtEnvironment.getEnvironment() })
    }

    private fun decode(bytes: ByteArray): FaceImage? = AwtFaceImageDecoder(orientationOf = ::jpegOrientation).decodeUpright(bytes, null)

    private fun crop(image: FaceImage, face: YuNetSpikeDetector.Face): IntArray =
        resampleFace(image.argb, image.width, image.height, 112, alignFace(face.landmarks(image), model.template, image.width, image.height))

    /** [image] letterboxed into a [side] square on black, aspect kept. */
    private fun resizedFit(image: FaceImage, side: Int): IntArray {
        val scale = side.toFloat() / max(image.width, image.height)
        val w = max(1, (image.width * scale).roundToInt())
        val h = max(1, (image.height * scale).roundToInt())
        val small = resized(image, w, h)
        return IntArray(side * side) { i -> val x = i % side; val y = i / side; if (x < w && y < h) small[y * w + x] else 0 }
    }

    private fun resized(image: FaceImage, side: Int): IntArray = resized(image, side, side)

    /** [image] drawn to [w] × [h], halving first so a large downscale still averages its source. */
    private fun resized(image: FaceImage, w: Int, h: Int): IntArray {
        var source = BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_RGB).apply { setRGB(0, 0, image.width, image.height, image.argb, 0, image.width) }
        while (source.width / 2 >= w && source.height / 2 >= h) source = drawn(source, source.width / 2, source.height / 2)
        return drawn(source, w, h).getRGB(0, 0, w, h, null, 0, w)
    }

    private fun drawn(source: BufferedImage, w: Int, h: Int): BufferedImage {
        val out = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        out.createGraphics().apply {
            setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            drawImage(source, 0, 0, w, h, null)
            dispose()
        }
        return out
    }

    private fun vectorOf(embedder: OrtFaceEmbedder, crop: IntArray): FloatArray {
        val raw = embedder.embed(ImagePreprocessing.preprocessPixels(crop, 112, model.profile))
        check(TowerGuards.unusableReason(raw, model.dimensions) == null)
        return ImagePreprocessing.normalise(raw)
    }

    /** The 88 tiles of Vec2Face's grid as PNG bytes, named `idRR_cCC.png`: rows are identities, column 0 the real photograph. */
    private fun publicTiles(sheet: File): List<Pair<String, ByteArray>> {
        val image = ImageIO.read(sheet)
        return (0 until 8).flatMap { r ->
            (0 until 11).map { c ->
                val x = if (c == 0) 36 else 420 + (c - 1) * 336
                val tile = BufferedImage(336, 336, BufferedImage.TYPE_INT_RGB).apply { setRGB(0, 0, 336, 336, image.getRGB(x, 216 + r * 336, 336, 336, null, 0, 336), 0, 336) }
                "id%02d_c%02d.png".format(r, c) to ByteArrayOutputStream().also { ImageIO.write(tile, "png", it) }.toByteArray()
            }
        }
    }

    /** Square [tile]-px images in rows of 12, one red rule after each group. */
    private fun montage(groups: List<List<IntArray>>, file: File, tile: Int = 112) {
        file.parentFile.mkdirs()
        val columns = 12
        val cell = tile + 4
        val lines = groups.sumOf { (it.size + columns - 1) / columns }.coerceAtLeast(1)
        val sheet = BufferedImage(columns * cell, lines * cell + groups.size * 4, BufferedImage.TYPE_INT_RGB)
        var y = 0
        for (group in groups) {
            group.chunked(columns).forEach { line ->
                line.forEachIndexed { i, crop -> sheet.setRGB(i * cell + 2, y + 2, tile, tile, crop, 0, tile) }
                y += cell
            }
            for (x in 0 until sheet.width) for (k in 0 until 4) sheet.setRGB(x, y + k, 0xFF0000)
            y += 4
        }
        ImageIO.write(sheet, "png", file)
    }

    internal companion object {
        const val YUNET_SHA256 = "8f2383e4dd3cfbb4553ea8718107fc0423210dc964f9f4280604804ed2552fa4"
        const val AURAFACE_INT8_SHA256 = "1b7b3c18b113b1c2cbc99c537dd9b83d65e2bc35f37e948b84131ae092389a9a"
        const val PERTURBATION_SHA256 = "99b83a9b00c7547f1063d8055b8c4e13c63e5f77831d71ef7aec62fdfb0d1215"

        /** The shipped preflight's floor for the mirror rule (`FacePreflightProbes`, §14.2). */
        const val FACE_MIN_MARGIN = 0.427

        val THRESHOLDS = listOf(0.20f, 0.24f, 0.28f, 0.32f, 0.36f, 0.40f, 0.44f, 0.48f, 0.52f, 0.56f, 0.60f)

        fun sha256(file: File): String = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }

        fun dot(a: FloatArray, b: FloatArray): Double = a.indices.sumOf { a[it].toDouble() * b[it] }

        fun median(values: List<Double>): Double = if (values.isEmpty()) Double.NaN else values.sorted()[values.size / 2]

        /** The EXIF orientation of a JPEG (APP1 `Exif`, tag 0x0112), or `null`. */
        fun jpegOrientation(bytes: ByteArray): Int? {
            fun u16(at: Int, little: Boolean) = if (little) (bytes[at].toInt() and 0xFF) or ((bytes[at + 1].toInt() and 0xFF) shl 8) else ((bytes[at].toInt() and 0xFF) shl 8) or (bytes[at + 1].toInt() and 0xFF)
            fun u32(at: Int, little: Boolean) = if (little) u16(at, true) or (u16(at + 2, true) shl 16) else (u16(at, false) shl 16) or u16(at + 2, false)
            if (bytes.size < 4 || u16(0, false) != 0xFFD8) return null
            var at = 2
            while (at + 4 < bytes.size) {
                val marker = u16(at, false)
                val length = u16(at + 2, false)
                if (marker == 0xFFE1 && String(bytes, at + 4, 4, Charsets.US_ASCII) == "Exif") {
                    val tiff = at + 10
                    val little = bytes[tiff].toInt() == 0x49
                    val ifd = tiff + u32(tiff + 4, little)
                    val entries = u16(ifd, little)
                    for (e in 0 until entries) {
                        val entry = ifd + 2 + e * 12
                        if (u16(entry, little) == 0x0112) return u16(entry + 8, little)
                    }
                    return null
                }
                if (marker == 0xFFDA || (marker and 0xFF00) != 0xFF00) return null
                at += 2 + length
            }
            return null
        }
    }
}

/**
 * YuNet (`face_detection_yunet_2023mar.onnx`, fixed 1×3×640×640, BGR 0–255) on ORT, with the decode
 * OpenCV's `FaceDetectorYN` does in C++: per stride 8/16/32, `score = sqrt(cls · obj)`, box centre
 * `(col + dx, row + dy) · stride`, size `exp(dw, dh) · stride`, points `(col + kx, row + ky) · stride`,
 * then NMS at IoU 0.3 over faces scoring ≥ 0.9 (the OpenCV zoo demo's defaults).
 *
 * ⚠ The model takes a FIXED 640 square, so a photograph is letterboxed (scaled to a 640 long edge,
 * padded right and bottom with black). YuNet sees faces of ~10–300 px (`models.md` §5.7), so a second
 * pass at a 320 long edge catches the close-ups, and the two are merged by the same NMS.
 */
internal class YuNetSpikeDetector(path: String, private val scoreThreshold: Float = 0.9f, private val nmsIou: Float = 0.3f) : AutoCloseable {

    class Face(val score: Float, val x1: Float, val y1: Float, val x2: Float, val y2: Float, val points: List<FacePoint>, val scale: Int) {
        val area: Float get() = (x2 - x1) * (y2 - y1)

        fun box(image: FaceImage) = FaceBox(x1 / image.width, y1 / image.height, x2 / image.width, y2 / image.height, score)

        /** Point i → template row i: the image-left eye, the image-right eye, the nose, the image-left and image-right mouth corners. */
        fun landmarks(image: FaceImage): FaceLandmarks {
            val p = points.map { FacePoint(it.x / image.width, it.y / image.height) }
            return FaceLandmarks(leftEye = p[0], rightEye = p[1], noseTip = p[2], mouthLeft = p[3], mouthRight = p[4])
        }

        /** The order with left and right swapped (0↔1, 3↔4): the naming trap of `models.md` §5.6, as a control. */
        fun swapped() = Face(score, x1, y1, x2, y2, listOf(points[1], points[0], points[2], points[4], points[3]), scale)

        fun toDetected(image: FaceImage) = DetectedFace(box(image), landmarks(image))
    }

    private val environment: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val session: OrtSession = OnnxSessionFactory().open(path)

    fun detect(image: FaceImage, longEdges: List<Int> = listOf(SIDE, SIDE / 2), tiled: Boolean = false): List<Face> =
        nms(longEdges.flatMap { runAt(image, it) } + if (tiled) tiles(image) else emptyList())

    /**
     * The small-face pass: a 2×2 grid of overlapping quarters, each at the 640 long edge (Android's
     * `TwoStage(tileGrid = 2)` idea), so a face is seen at twice the full-frame pass's size. Marked scale 0.
     */
    private fun tiles(image: FaceImage): List<Face> {
        if (max(image.width, image.height) <= SIDE) return emptyList()
        val tw = (image.width * 0.6f).roundToInt()
        val th = (image.height * 0.6f).roundToInt()
        return listOf(0 to 0, image.width - tw to 0, 0 to image.height - th, image.width - tw to image.height - th).flatMap { (ox, oy) ->
            val sub = FaceImage(tw, th, IntArray(tw * th) { i -> image.argb[(oy + i / tw) * image.width + ox + i % tw] })
            runAt(sub, SIDE).map { f -> Face(f.score, f.x1 + ox, f.y1 + oy, f.x2 + ox, f.y2 + oy, f.points.map { FacePoint(it.x + ox, it.y + oy) }, 0) }
        }
    }

    /** The detector's input for [longEdge]: the photograph scaled to it, top-left in a black 640 square; and the scale. */
    fun letterbox(image: FaceImage, longEdge: Int): Pair<BufferedImage, Float> {
        val scale = longEdge.toFloat() / max(image.width, image.height)
        val w = max(1, (image.width * scale).roundToInt())
        val h = max(1, (image.height * scale).roundToInt())
        var current = BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_RGB).apply { setRGB(0, 0, image.width, image.height, image.argb, 0, image.width) }
        // Halve while the half still covers the target, so each bilinear step averages its source.
        while (current.width / 2 >= w && current.height / 2 >= h) current = draw(current, current.width / 2, current.height / 2, current.width / 2, current.height / 2)
        return draw(current, w, h, SIDE, SIDE) to scale
    }

    private fun draw(source: BufferedImage, w: Int, h: Int, canvasW: Int, canvasH: Int): BufferedImage {
        val out = BufferedImage(canvasW, canvasH, BufferedImage.TYPE_INT_RGB)
        val g = out.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        g.drawImage(source, 0, 0, w, h, null)
        g.dispose()
        return out
    }

    private fun runAt(image: FaceImage, longEdge: Int): List<Face> {
        val (canvas, scale) = letterbox(image, longEdge)
        val pixels = canvas.getRGB(0, 0, SIDE, SIDE, null, 0, SIDE)
        val plane = SIDE * SIDE
        val input = FloatArray(3 * plane)
        for (i in 0 until plane) {
            val p = pixels[i]
            input[i] = (p and 0xFF).toFloat() // B
            input[plane + i] = ((p shr 8) and 0xFF).toFloat() // G
            input[2 * plane + i] = ((p shr 16) and 0xFF).toFloat() // R
        }
        val faces = ArrayList<Face>()
        OnnxTensor.createTensor(environment, FloatBuffer.wrap(input), longArrayOf(1, 3, SIDE.toLong(), SIDE.toLong())).use { tensor ->
            session.run(mapOf(session.inputNames.first() to tensor)).use { result ->
                fun rows(name: String): Array<FloatArray> = @Suppress("UNCHECKED_CAST") ((result.get(name).get().value as Array<*>)[0] as Array<FloatArray>)
                for (stride in intArrayOf(8, 16, 32)) {
                    val cls = rows("cls_$stride")
                    val obj = rows("obj_$stride")
                    val bbox = rows("bbox_$stride")
                    val kps = rows("kps_$stride")
                    val columns = SIDE / stride
                    for (idx in cls.indices) {
                        val score = sqrt(cls[idx][0].coerceIn(0f, 1f) * obj[idx][0].coerceIn(0f, 1f))
                        if (score < scoreThreshold) continue
                        val row = idx / columns
                        val col = idx % columns
                        val cx = (col + bbox[idx][0]) * stride
                        val cy = (row + bbox[idx][1]) * stride
                        val w = exp(bbox[idx][2]) * stride
                        val h = exp(bbox[idx][3]) * stride
                        val points = (0 until 5).map { n -> FacePoint((col + kps[idx][2 * n]) * stride / scale, (row + kps[idx][2 * n + 1]) * stride / scale) }
                        faces += Face(score, (cx - w / 2) / scale, (cy - h / 2) / scale, (cx + w / 2) / scale, (cy + h / 2) / scale, points, longEdge)
                    }
                }
            }
        }
        return faces
    }

    private fun nms(faces: List<Face>): List<Face> {
        val kept = ArrayList<Face>()
        for (face in faces.sortedByDescending { it.score }) {
            if (kept.none { iou(it, face) > nmsIou }) kept += face
        }
        return kept
    }

    private fun iou(a: Face, b: Face): Float {
        val w = min(a.x2, b.x2) - max(a.x1, b.x1)
        val h = min(a.y2, b.y2) - max(a.y1, b.y1)
        if (w <= 0f || h <= 0f) return 0f
        val inter = w * h
        return inter / (a.area + b.area - inter)
    }

    override fun close() = session.close()

    companion object {
        const val SIDE = 640
    }
}
