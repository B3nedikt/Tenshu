package org.tenshu.inference.proxy.onnx

import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.tenshu.inference.InferenceCapability
import org.tenshu.inference.proxy.DetectedFace
import org.tenshu.inference.proxy.FaceBox
import org.tenshu.inference.proxy.FaceDetectionOutcome
import org.tenshu.inference.proxy.FaceLandmarks
import org.tenshu.inference.proxy.FacePoint
import org.tenshu.inference.proxy.vision.FaceImage
import org.tenshu.inference.proxy.vision.FaceImageDecoder

/**
 * The YuNet pairing of [OnnxFaceBackend] (`photos-ai-windows.md` §3): its stamp, and the guards that
 * keep "the detector could not run" from ever being recorded as "nobody in this photograph". Nothing
 * real is loaded: the YuNet file here is not a model, and the embedder is a fake.
 */
class YuNetOnnxFaceBackendTest {

    private val model = FaceModel.AuraFaceOnnxYuNet
    private val embedderFile: File = File.createTempFile("auraface", ".onnx").apply { writeBytes(byteArrayOf(1, 2, 3)) }
    private val detectorFile: File = File.createTempFile("yunet", ".onnx").apply { writeBytes(byteArrayOf(4, 5, 6)) }
    private var detectorLocated: String? = detectorFile.absolutePath

    @AfterTest
    fun cleanUp() {
        embedderFile.delete()
        detectorFile.delete()
    }

    private val decoder = FaceImageDecoder { bytes, _ ->
        if (bytes.isEmpty() || bytes[0] == 0.toByte()) null else FaceImage(64, 48, IntArray(64 * 48) { 0xFF404040.toInt() })
    }

    private val embedder: (String) -> FaceEmbedderSession = {
        object : FaceEmbedderSession {
            override fun embed(input: FloatArray): FloatArray = FloatArray(model.dimensions) { if (it == 1) 2f else 0f }
            override fun close() {}
        }
    }

    private fun yunet() = YuNetOnnxFaceBackend(
        locateEmbedder = { embedderFile.absolutePath },
        decoder = decoder,
        detector = OnnxYuNetDetector(locate = { detectorLocated }),
        lane = Dispatchers.Default,
        openEmbedder = embedder,
    )

    /** The backend over a stand-in detector, for what it does with each outcome. */
    private fun over(detector: FaceImageDetector) = OnnxFaceBackend(
        id = "yunet-onnx-faces",
        provenance = model.provenance.copy(labelSetVersion = FaceModel.ONNX_YUNET_PIPELINE_VERSION),
        locateEmbedder = { embedderFile.absolutePath },
        decoder = decoder,
        detector = detector,
        model = model,
        lane = Dispatchers.Default,
        openEmbedder = embedder,
    )

    private val face = DetectedFace(
        FaceBox(0.2f, 0.2f, 0.8f, 0.8f, 0.95f),
        FaceLandmarks(FacePoint(0.35f, 0.4f), FacePoint(0.65f, 0.4f), FacePoint(0.5f, 0.55f), FacePoint(0.4f, 0.7f), FacePoint(0.6f, 0.7f)),
    )

    /** ⚠⚠ Its own stamp, with no OS build: `auraface-v1-int8@1/300`, never the Mac's or Android's. */
    @Test
    fun itsStampIsTheYuNetPipeline() {
        val backend = yunet()
        assertEquals("yunet-onnx-faces", backend.id)
        assertEquals("auraface-v1-int8@1/300", backend.provenance.asString())
    }

    @Test
    fun withNoDetectorFileItClaimsNothingAndDetectionFails() = runBlocking<Unit> {
        detectorLocated = null
        val backend = yunet()
        assertFalse(backend.supports(InferenceCapability.FACE_CLUSTERING))
        assertIs<FaceDetectionOutcome.Failed>(backend.detectFaces(byteArrayOf(1)))
    }

    /**
     * ⚠⚠ A detector file ORT cannot parse is Failed, which nothing remembers — never `Detected(empty)` —
     * and it is latched: the backend stops claiming faces until the file changes, rather than failing
     * every photograph on the same corrupt file.
     */
    @Test
    fun aDetectorThatCannotOpenIsAFailureAndRefusedUntilItsFileChanges() = runBlocking<Unit> {
        val backend = yunet()
        assertTrue(backend.supports(InferenceCapability.FACE_CLUSTERING), "the files are there")
        assertIs<FaceDetectionOutcome.Failed>(backend.detectFaces(byteArrayOf(1)))
        assertFalse(backend.supports(InferenceCapability.FACE_CLUSTERING), "latched on that file")
        assertIs<FaceDetectionOutcome.Failed>(backend.detectFaces(byteArrayOf(1)))

        detectorFile.writeBytes(byteArrayOf(4, 5, 6, 7))
        assertTrue(backend.supports(InferenceCapability.FACE_CLUSTERING), "another file is tried again")
    }

    @Test
    fun aThrowingDetectorIsAFailure() = runBlocking<Unit> {
        val throwing = object : FaceImageDetector {
            override fun detect(image: FaceImage): FaceDetectionOutcome = error("ORT failed")
        }
        assertIs<FaceDetectionOutcome.Failed>(over(throwing).detectFaces(byteArrayOf(1)))
    }

    @Test
    fun aPhotographWithNobodyIsAnEmptyDetectionAndUndecodableBytesAreUnreadable() = runBlocking<Unit> {
        val nobody = object : FaceImageDetector {
            override fun detect(image: FaceImage): FaceDetectionOutcome = FaceDetectionOutcome.Detected(emptyList())
        }
        assertEquals(emptyList(), assertIs<FaceDetectionOutcome.Detected>(over(nobody).detectFaces(byteArrayOf(1))).faces)
        assertIs<FaceDetectionOutcome.Unreadable>(over(nobody).detectFaces(byteArrayOf(0)))
    }

    /**
     * An unavailable detector claims nothing ([OnnxFaceBackend.supports]), and detection asks it once,
     * before the decode: a missing or refused detector costs no decode and is never run.
     */
    @Test
    fun anUnavailableDetectorClaimsNothingAndDetectionFailsBeforeDecoding() = runBlocking<Unit> {
        var asked = 0
        var ran = 0
        val absent = object : FaceImageDetector {
            override fun available(): Boolean = false.also { asked++ }
            override fun detect(image: FaceImage): FaceDetectionOutcome = FaceDetectionOutcome.Failed.also { ran++ }
        }
        val backend = over(absent)
        assertFalse(backend.supports(InferenceCapability.FACE_CLUSTERING))
        assertEquals(1, asked)
        assertIs<FaceDetectionOutcome.Failed>(backend.detectFaces(byteArrayOf(1)))
        assertEquals(2, asked, "detectFaces asks available() once")
        assertEquals(0, backend.decodes, "no decode for a detector that cannot run")
        assertEquals(0, ran)
    }

    /** An available detector is asked once per photograph, and a `Failed` from it is still Failed. */
    @Test
    fun anAvailableDetectorIsAskedOncePerPhotograph() = runBlocking<Unit> {
        var asked = 0
        val failing = object : FaceImageDetector {
            override fun available(): Boolean = true.also { asked++ }
            override fun detect(image: FaceImage): FaceDetectionOutcome = FaceDetectionOutcome.Failed
        }
        val backend = over(failing)
        assertIs<FaceDetectionOutcome.Failed>(backend.detectFaces(byteArrayOf(1)))
        assertEquals(1, asked)
        assertEquals(1, backend.decodes)
    }

    /**
     * ⚠⚠ An open that failed for a reason outside the file (a locked file, ORT out of memory) is NOT
     * latched: the detector backs off, then tries the same file again.
     */
    @Test
    fun aTransientOpenFailureBacksOffAndIsRetried() = runBlocking<Unit> {
        var now = 1_000L
        var opens = 0
        val sessions = OnnxSessionFactory(create = { _, _, _ ->
            opens++
            throw ai.onnxruntime.OrtException(ai.onnxruntime.OrtException.OrtErrorCode.ORT_FAIL, "file locked")
        })
        val detector = OnnxYuNetDetector(locate = { detectorLocated }, sessions = sessions, clock = { now }, retryAfterMillis = 60_000L)
        val backend = YuNetOnnxFaceBackend(
            locateEmbedder = { embedderFile.absolutePath },
            decoder = decoder,
            detector = detector,
            lane = Dispatchers.Default,
            openEmbedder = embedder,
        )
        assertIs<FaceDetectionOutcome.Failed>(backend.detectFaces(byteArrayOf(1)))
        assertEquals(1, opens)
        assertFalse(backend.supports(InferenceCapability.FACE_CLUSTERING), "waiting out the failure")
        assertIs<FaceDetectionOutcome.Failed>(backend.detectFaces(byteArrayOf(1)))
        assertEquals(1, opens, "not retried per photograph")
        assertEquals(1, backend.decodes, "and not decoded while it waits")

        now += 60_000L
        assertTrue(backend.supports(InferenceCapability.FACE_CLUSTERING), "the same file is tried again")
        assertIs<FaceDetectionOutcome.Failed>(backend.detectFaces(byteArrayOf(1)))
        assertEquals(2, opens)
    }

    /** Only a failure that says the file is bad latches it. */
    @Test
    fun onlyParseAndGraphFailuresAreTheFilesFault() {
        fun ort(code: ai.onnxruntime.OrtException.OrtErrorCode) = ai.onnxruntime.OrtException(code, "x")
        assertTrue(OnnxYuNetDetector.isBadArtifact(ort(ai.onnxruntime.OrtException.OrtErrorCode.ORT_INVALID_PROTOBUF)))
        assertTrue(OnnxYuNetDetector.isBadArtifact(ort(ai.onnxruntime.OrtException.OrtErrorCode.ORT_INVALID_GRAPH)))
        assertFalse(OnnxYuNetDetector.isBadArtifact(ort(ai.onnxruntime.OrtException.OrtErrorCode.ORT_FAIL)))
        assertFalse(OnnxYuNetDetector.isBadArtifact(ort(ai.onnxruntime.OrtException.OrtErrorCode.ORT_NO_SUCHFILE)))
        assertFalse(OnnxYuNetDetector.isBadArtifact(ort(ai.onnxruntime.OrtException.OrtErrorCode.ORT_RUNTIME_EXCEPTION)))
        assertFalse(OnnxYuNetDetector.isBadArtifact(OutOfMemoryError()))
        assertFalse(OnnxYuNetDetector.isBadArtifact(java.io.IOException("locked")))
    }

    @Test
    fun embedsStampedWithTheYuNetPipeline() = runBlocking<Unit> {
        val found = object : FaceImageDetector {
            override fun detect(image: FaceImage): FaceDetectionOutcome = FaceDetectionOutcome.Detected(listOf(face))
        }
        val backend = over(found)
        val bytes = byteArrayOf(1)
        val detected = assertIs<FaceDetectionOutcome.Detected>(backend.detectFaces(bytes)).faces.single()
        val embedding = assertNotNull(backend.embedFace(bytes, detected))
        assertEquals("auraface-v1-int8@1/300", embedding.producedBy.asString())
        assertEquals(1f, embedding.vector[1], 1e-6f)
    }
}
