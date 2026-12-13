package org.tenshu.inference.proxy.onnx

import ai.onnxruntime.OrtEnvironment
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.tenshu.inference.proxy.DetectedFace
import org.tenshu.inference.proxy.FaceClustering
import org.tenshu.inference.proxy.FaceDetectionOutcome
import org.tenshu.inference.proxy.FaceProbeImages
import org.tenshu.inference.proxy.FaceRow
import org.tenshu.inference.proxy.FaceSimilarityThreshold
import org.tenshu.inference.proxy.StoredFace
import org.tenshu.inference.proxy.alignFace
import org.tenshu.inference.proxy.clusterFaces
import org.tenshu.inference.proxy.resampleFace

/**
 * The calibration (`photos-ai-windows.md` §3.3–§3.5): the spike's bar re-run on the **shipped backend's own pixels** —
 * [YuNetOnnxFaceBackend] over [AwtFaceImageDecoder], [OnnxYuNetDetector] and AuraFace int8 — with the
 * points averaged with the mirror's and without, so the pipeline's [YuNet.MIRROR_AVERAGED] is a measured
 * choice. The same flags as [YuNetFaceSpikeRealTest]:
 *
 * ```
 * ./gradlew :inference-service-proxy:jvmTest --tests '*YuNetOnnxFaceBackendRealTest*' \
 *     -Dtenshu.inference.yunet=…/face_detection_yunet_2023mar.onnx \
 *     -Dtenshu.inference.faceEmbedder=…/auraface_int8.onnx \
 *     -Dtenshu.inference.facePublicSet=…/perturbation.png \
 *     -Dtenshu.inference.facePhotos=…/a-private-photo-directory
 * ```
 *
 * ⚠ Skips without the flags, and says so. The private directory prints counts and cluster sizes only,
 * never a file name.
 */
class YuNetOnnxFaceBackendRealTest {

    private val yunetPath: String? = System.getProperty("tenshu.inference.yunet")
    private val embedderPath: String? = System.getProperty("tenshu.inference.faceEmbedder")
    private val publicSet: String? = System.getProperty("tenshu.inference.facePublicSet")
    private val photos: String? = System.getProperty("tenshu.inference.facePhotos")

    private val probePhoto: File = File("../../../scripts/inference/face-probe-photo.jpg")
    private val model: FaceModel = FaceModel.AuraFaceOnnxYuNet
    private val decoder = AwtFaceImageDecoder(orientationOf = YuNetFaceSpikeRealTest::jpegOrientation)

    private fun backend(mirrorAveraged: Boolean): OnnxFaceBackend? {
        val yunet = yunetPath ?: return null.also { println("YUNET-B2 skipped: no -Dtenshu.inference.yunet") }
        val embedder = embedderPath ?: return null.also { println("YUNET-B2 skipped: no -Dtenshu.inference.faceEmbedder") }
        return YuNetOnnxFaceBackend(
            locateEmbedder = { embedder },
            decoder = decoder,
            detector = OnnxYuNetDetector(locate = { yunet }, mirrorAveraged = mirrorAveraged),
            lane = Dispatchers.Default,
        )
    }

    private suspend fun OnnxFaceBackend.faces(bytes: ByteArray): List<DetectedFace> =
        (detectFaces(bytes) as? FaceDetectionOutcome.Detected)?.faces ?: error("detection did not run")

    private suspend fun OnnxFaceBackend.vector(bytes: ByteArray, face: DetectedFace): FloatArray =
        checkNotNull(embedFace(bytes, face)).vector

    /** The production files are the pinned, calibrated bytes. */
    @Test
    fun theArtifactsAreThePinnedOnes() {
        val yunet = yunetPath ?: return println("YUNET-B2 skipped: no -Dtenshu.inference.yunet")
        assertEquals(YuNetModel.Yunet2023Mar.byteSize, File(yunet).length())
        assertEquals(YuNetModel.Yunet2023Mar.sha256, YuNetFaceSpikeRealTest.sha256(File(yunet)))
    }

    /**
     * On the probe: how far the shipped crop is from the spike harness's crop, and the mirror rule against
     * the chequer. ⚠ The decode itself matches OpenCV exactly (`YuNetDecodeGoldenTest`); what moves the
     * vector is the letterbox filter — the harness's AWT bilinear halving, the shipped antialiased
     * triangle — so the bound is 0.95, not 0.99 (`photos-ai-windows.md` §3.5 records the cosine, the same
     * order as the Mac's decoder change, `ios-face-grouping.md` §10.8). The calibration runs on the
     * shipped pixels for that reason.
     */
    @Test
    fun theProbeAgreesWithTheHarnessAndPassesTheMirrorRule() = runBlocking {
        val plain = backend(false) ?: return@runBlocking
        val averaged = backend(true)!!
        val bytes = probePhoto.readBytes()
        val spike = YuNetSpikeDetector(yunetPath!!)
        val embedder = OrtFaceEmbedder.open(embedderPath!!, model, OnnxSessionFactory(), { OrtEnvironment.getEnvironment() })
        try {
            val image = decoder.decodeUpright(bytes, null)!!
            val spikeFace = spike.detect(image).maxBy { it.area }
            val harness = embed(embedder, resampleFace(image.argb, image.width, image.height, 112, alignFace(spikeFace.landmarks(image), model.template, image.width, image.height)))
            for ((label, backend) in listOf("plain" to plain, "mirror-averaged" to averaged)) {
                val face = backend.faces(bytes).first()
                val shipped = backend.vector(bytes, face)
                val crop = resampleFace(image.argb, image.width, image.height, 112, alignFace(face.landmarks, model.template, image.width, image.height))
                val mirroredCrop = IntArray(crop.size) { crop[(it / 112) * 112 + (111 - it % 112)] }
                val margin = dot(shipped, embed(embedder, mirroredCrop)) - dot(shipped, embed(embedder, FaceProbeImages.other()))
                println("YUNET-B2 probe $label: cosine to the B0 harness %.4f; mirror margin %.4f (floor %.3f)".format(dot(shipped, harness), margin, YuNetFaceSpikeRealTest.FACE_MIN_MARGIN))
                assertTrue(margin >= YuNetFaceSpikeRealTest.FACE_MIN_MARGIN, "$label mirror margin $margin")
                if (label == "plain") assertTrue(dot(shipped, harness) >= 0.95, "$label against the harness: ${dot(shipped, harness)}")
            }
        } finally {
            spike.close()
            embedder.close()
            plain.close()
            averaged.close()
        }
    }

    /** The public-set bar (§3.3) on the shipped backend, both ways; asserts on the shipped setting. */
    @Test
    fun thePublicSet() = runBlocking {
        val sheet = publicSet ?: return@runBlocking println("YUNET-B2 skipped: no -Dtenshu.inference.facePublicSet")
        val tiles = publicTiles(File(sheet))
        for (mirrorAveraged in listOf(false, true)) {
            val backend = backend(mirrorAveraged) ?: return@runBlocking
            try {
                val rows = ArrayList<FaceRow>()
                var found = 0
                var extra = 0
                for ((name, bytes) in tiles) {
                    val faces = backend.faces(bytes)
                    if (faces.isNotEmpty()) found++
                    extra += maxOf(0, faces.size - 1)
                    rows += FaceRow(name, faces.map { StoredFace(it.box, backend.vector(bytes, it)) }, backend.provenance)
                }
                val label = if (mirrorAveraged) "mirror-averaged" else "plain"
                val nearest = nearestDifferent(rows)
                val (purity, stable) = sweep(label, rows)
                println("YUNET-B2 public set $label: faces in $found of ${tiles.size} tiles, $extra extra; nearest different person %.4f; purity at 0.44 %.3f; the 0.44 partition holds at %s"
                    .format(nearest, purity, stable.joinToString(", ") { "%.2f".format(it) }))
                if (mirrorAveraged == YuNet.MIRROR_AVERAGED) {
                    assertEquals(tiles.size, found, "recall on the public set")
                    assertEquals(1.0, purity, "purity at 0.44")
                    assertTrue(0.44f in stable)
                }
            } finally {
                backend.close()
            }
        }
    }

    /** The private library: counts, cluster sizes and timing only. */
    @Test
    fun theLibrary() = runBlocking {
        val root = photos ?: return@runBlocking println("YUNET-B2 skipped: no -Dtenshu.inference.facePhotos")
        val files = File(root).listFiles { f -> f.isFile && f.extension.lowercase() in setOf("jpg", "jpeg", "png") }!!.sortedBy { it.name }
        for (mirrorAveraged in listOf(false, true)) {
            val backend = backend(mirrorAveraged) ?: return@runBlocking
            try {
                backend.faces(probePhoto.readBytes()) // warm-up
                val rows = ArrayList<FaceRow>()
                val millis = ArrayList<Double>()
                for ((index, file) in files.withIndex()) {
                    val bytes = file.readBytes()
                    val started = System.nanoTime()
                    val outcome = backend.detectFaces(bytes)
                    millis += (System.nanoTime() - started) / 1e6
                    val faces = (outcome as? FaceDetectionOutcome.Detected)?.faces ?: continue
                    rows += FaceRow("photo-%04d".format(index), faces.map { StoredFace(it.box, backend.vector(bytes, it)) }, backend.provenance)
                }
                val label = if (mirrorAveraged) "mirror-averaged" else "plain"
                val count = rows.sumOf { it.faces.size }
                println("YUNET-B2 library $label: ${files.size} files, ${rows.size} detected, ${rows.count { it.faces.isNotEmpty() }} photographs with faces, $count faces; decode + detect median %.0f ms".format(millis.sorted()[millis.size / 2]))
                for (threshold in THRESHOLDS) {
                    val clusters = clusterFaces(rows, FaceClustering.Calibrated(FaceSimilarityThreshold(threshold), minFaces = 2))
                    println("YUNET-B2 library $label @%.2f: clusters %s; %d faces in none".format(threshold, clusters.map { it.size }, count - clusters.sumOf { it.size }))
                }
            } finally {
                backend.close()
            }
        }
    }

    // ---- helpers ---------------------------------------------------------------------------------

    private fun embed(embedder: OrtFaceEmbedder, crop: IntArray): FloatArray =
        ImagePreprocessing.normalise(embedder.embed(ImagePreprocessing.preprocessPixels(crop, 112, model.profile)))

    private fun identity(name: String): Int = name.substring(2, 4).toInt()

    /** The largest cosine between faces of two different identities. */
    private fun nearestDifferent(rows: List<FaceRow>): Double {
        val faces = rows.flatMap { row -> row.faces.map { identity(row.filePath) to it.vector } }
        var nearest = -1.0
        for (i in faces.indices) for (j in i + 1 until faces.size) {
            if (faces[i].first != faces[j].first) nearest = maxOf(nearest, dot(faces[i].second, faces[j].second))
        }
        return nearest
    }

    /** Purity at 0.44, and the thresholds at which the 0.44 partition holds. */
    private fun sweep(label: String, rows: List<FaceRow>): Pair<Double, List<Float>> {
        val partitions = LinkedHashMap<Float, Set<Set<String>>>()
        var at044 = -1.0
        for (threshold in THRESHOLDS) {
            val clusters = clusterFaces(rows, FaceClustering.Calibrated(FaceSimilarityThreshold(threshold), minFaces = 1))
            val majority = clusters.sumOf { c -> c.faces.groupingBy { identity(it.filePath) }.eachCount().values.max() }
            val purity = majority.toDouble() / clusters.sumOf { it.size }
            println("YUNET-B2 public set $label @%.2f: purity %.3f, %d clusters".format(threshold, purity, clusters.size))
            if (threshold == 0.44f) at044 = purity
            partitions[threshold] = clusters.map { c -> c.faces.map { "${it.filePath}#${it.faceIndex}" }.toSet() }.toSet()
        }
        val reference = partitions.getValue(0.44f)
        return at044 to partitions.filterValues { it == reference }.keys.toList()
    }

    /** The 88 tiles of Vec2Face's grid as PNG bytes, named `idRR_cCC.png`. */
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

    private companion object {
        val THRESHOLDS = listOf(0.20f, 0.24f, 0.28f, 0.32f, 0.36f, 0.40f, 0.44f, 0.48f, 0.52f, 0.56f, 0.60f)

        fun dot(a: FloatArray, b: FloatArray): Double = a.indices.sumOf { a[it].toDouble() * b[it] }
    }
}
