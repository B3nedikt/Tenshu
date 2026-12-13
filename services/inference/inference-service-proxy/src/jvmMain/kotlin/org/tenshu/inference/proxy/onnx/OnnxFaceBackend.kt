package org.tenshu.inference.proxy.onnx

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import java.io.File
import java.nio.FloatBuffer
import kotlin.jvm.Volatile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.tenshu.core.common.proxy.MediaWorkBudget
import org.tenshu.inference.InferenceCapability
import org.tenshu.inference.ModelProvenance
import org.tenshu.inference.proxy.DetectedFace
import org.tenshu.inference.proxy.FaceCrop
import org.tenshu.inference.proxy.FaceDetectionOutcome
import org.tenshu.inference.proxy.ImageEmbedding
import org.tenshu.inference.proxy.ImageTag
import org.tenshu.inference.proxy.InferenceBackend
import org.tenshu.inference.proxy.ModelBackedBackend
import org.tenshu.inference.proxy.TextRegion
import org.tenshu.inference.proxy.alignFace
import org.tenshu.inference.proxy.resampleFace
import org.tenshu.inference.proxy.vision.FaceImage
import org.tenshu.inference.proxy.vision.FaceImageDecoder

/**
 * People on desktop: an upright decode, a detector behind [FaceImageDetector], the shared
 * [alignFace] → [resampleFace], and the AuraFace ONNX model Android ships, embedding on ORT. Two
 * detectors plug in, each with its own calibration and stamp:
 *  - **Apple Vision on macOS** ([VisionOnnxFaceBackend], `ios-face-grouping.md` §10.8), the twin of
 *    iOS's `VisionCoreMlFaceBackend` with the embedder swapped;
 *  - **YuNet on ORT everywhere else** ([YuNetOnnxFaceBackend], `photos-ai-windows.md` §3), the twin of
 *    Android's `MediaPipeFaceBackend` with the detector swapped.
 *
 * ⚠⚠ **Calibrated, not assumed**: each pairing held ③ at the shared 0.44 on its own pixels. A change
 * to the detector, the mapping, the decode or the embedder runtime is a new pipeline number and owes
 * its own measurement.
 *
 * ⚠⚠ **A detector error is [FaceDetectionOutcome.Failed], never `Detected(empty)`.** An empty
 * detection is remembered against the photograph for good; a failure is not.
 *
 * ⚠⚠ **Detects only while it can embed** ([supports]), and only while the detector can run: faces
 * recorded with no embedder are faces nothing can use.
 *
 * ⚠ **One lock for everything**, as on Android and iOS: the indexer calls `detectFaces` and then
 * `embedFace` once per face with the SAME bytes, and the decoded image is cached between them, keyed
 * on the bytes' **identity** and the orientation, so a face is never cropped from another
 * photograph's pixels. The detector is called under the same lock.
 *
 * ⚠ No animal veto on either pairing: PT-D9 is off on every Vision platform (`photos-pets.md` §7), and
 * on YuNet it is not built (`photos-ai-windows.md` §3.2). Turning it on is another pipeline number.
 *
 * @param id the backend's id in the registry.
 * @param provenance ⚠⚠ the stamp on every vector [embedFace] returns: the model, and the pipeline.
 * @param locateEmbedder the installed `auraface_int8.onnx`, or `null`. Asked on every call.
 */
class OnnxFaceBackend(
    override val id: String,
    override val provenance: ModelProvenance,
    private val locateEmbedder: () -> String?,
    private val decoder: FaceImageDecoder,
    private val detector: FaceImageDetector,
    private val model: FaceModel,
    private val sessions: OnnxSessionFactory = OnnxSessionFactory(),
    private val environment: () -> OrtEnvironment = { OrtEnvironment.getEnvironment() },
    private val lane: CoroutineDispatcher = MediaWorkBudget.lane,
    /** The embedder, as a port: production runs ORT ([OrtFaceEmbedder]); a test passes a fake. */
    private val openEmbedder: (path: String) -> FaceEmbedderSession = { path -> OrtFaceEmbedder.open(path, model, sessions, environment) },
) : InferenceBackend, ModelBackedBackend {

    private val lock = Mutex()

    // Under [lock]. ⚠ The cached image is up to 2048 × 1536 ARGB, ~12–16 MB, held until the next
    // photograph or [close]: the price of decoding a photograph once for all its faces.
    private var session: FaceEmbedderSession? = null
    private var sessionKey: String? = null
    private var cachedBytes: ByteArray? = null
    private var cachedOrientation: Int? = null
    private var cachedImage: FaceImage? = null

    /** ⚠⚠ Latched per file: a model that is not the embedder is a property of the artifact. */
    @Volatile
    private var rejectedKey: String? = null

    /** How many decodes ran: for the cache's tests. */
    internal var decodes: Int = 0
        private set

    override fun supports(capability: InferenceCapability): Boolean =
        capability == InferenceCapability.FACE_CLUSTERING && embedderPath() != null && detector.available()

    override suspend fun detectFaces(bytes: ByteArray): FaceDetectionOutcome = detectFaces(bytes, null)

    override suspend fun embedFace(bytes: ByteArray, face: DetectedFace): ImageEmbedding? = embedFace(bytes, face, null)

    override suspend fun detectFaces(bytes: ByteArray, orientation: Int?): FaceDetectionOutcome = withContext(lane) {
        lock.withLock {
            // ⚠ A backend that cannot embed has not looked: Failed, which nothing remembers. Nor has one
            // whose detector cannot run, and it is asked BEFORE the decode, so a missing or refused
            // detector does not cost a full decode per photograph. One ask per call; a detector that
            // was available and then could not run still answers Failed itself.
            if (embedderPath() == null || !detector.available()) return@withLock FaceDetectionOutcome.Failed
            // ⚠ Only a decode refusal is Unreadable.
            val image: FaceImage = imageFor(bytes, orientation) ?: return@withLock FaceDetectionOutcome.Unreadable
            try {
                detector.detect(image)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Throwable) {
                // ⚠⚠ A detector that THREW is not a photograph with nobody in it.
                println("$id -> the detector failed on ${image.width}x${image.height}: $failure")
                FaceDetectionOutcome.Failed
            }
        }
    }

    override suspend fun embedFace(bytes: ByteArray, face: DetectedFace, orientation: Int?): ImageEmbedding? = withContext(lane) {
        lock.withLock {
            val held: FaceEmbedderSession = sessionNow() ?: return@withLock null
            val image: FaceImage = imageFor(bytes, orientation) ?: return@withLock null.also {
                println("$id -> embedFace could not decode the image")
            }
            val side: Int = model.template.side
            val input: FloatArray = try {
                val crop: FaceCrop = alignFace(face.landmarks, model.template, image.width, image.height)
                ImagePreprocessing.preprocessPixels(resampleFace(image.argb, image.width, image.height, side, crop), side, model.profile)
            } catch (failure: IllegalArgumentException) {
                println("$id -> align/resample refused: $failure")
                return@withLock null
            }
            val vector: FloatArray = try {
                held.embed(input)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Throwable) {
                println("$id -> the embedder failed: $failure")
                return@withLock null
            }
            // ⚠⚠ On EVERY vector: a NaN normalises to NaN and a zero vector to itself, and either
            // would be stored as a face no cluster can hold.
            TowerGuards.unusableReason(vector, model.dimensions)?.let { reason ->
                println("$id -> refused the embedder's vector: $reason")
                return@withLock null
            }
            ImageEmbedding(ImagePreprocessing.normalise(vector), provenance)
        }
    }

    /** Closes the embedder and the detector, and drops the cached image. */
    suspend fun close() {
        lock.withLock {
            closeSession()
            runCatching { detector.close() }
            cachedBytes = null
            cachedOrientation = null
            cachedImage = null
        }
    }

    // ⚠ Faces and nothing else.
    override suspend fun embedImage(bytes: ByteArray): ImageEmbedding? = null
    override suspend fun embedText(text: String): ImageEmbedding? = null
    override suspend fun tagImage(bytes: ByteArray, vocabulary: List<String>): List<ImageTag> = emptyList()
    override suspend fun recognizeText(bytes: ByteArray): List<TextRegion> = emptyList()

    /** The embedder to run, unless it is the one already refused. */
    private fun embedderPath(): String? = locateEmbedder()?.takeIf { fileKey(it) != rejectedKey }

    /** The decoded [bytes], from the cache when they are the very bytes it holds. Under [lock]. */
    private fun imageFor(bytes: ByteArray, orientation: Int?): FaceImage? {
        if (cachedBytes === bytes && cachedOrientation == orientation) cachedImage?.let { return it }
        cachedBytes = null
        cachedImage = null
        decodes++
        val decoded: FaceImage = runCatching { decoder.decodeUpright(bytes, orientation) }
            .onFailure { println("$id -> decode threw: $it") }
            .getOrNull() ?: return null
        cachedBytes = bytes
        cachedOrientation = orientation
        cachedImage = decoded
        return decoded
    }

    /** The session for what [locateEmbedder] names now. Under [lock]. */
    private fun sessionNow(): FaceEmbedderSession? {
        val path: String = embedderPath() ?: return null.also { closeSession() }
        val key: String = fileKey(path)
        session?.let { if (sessionKey == key) return it }
        closeSession()
        val opened: FaceEmbedderSession = try {
            openEmbedder(path)
        } catch (rejected: RejectedFaceEmbedderException) {
            println("$id -> refused $path: ${rejected.message}")
            rejectedKey = key
            return null
        } catch (failure: Throwable) {
            // ⚠ Not latched: a load that failed this time says nothing about the next.
            println("$id -> the embedder did not open: $failure")
            return null
        }
        session = opened
        sessionKey = key
        return opened
    }

    private fun closeSession() {
        val held: FaceEmbedderSession = session ?: return
        session = null
        sessionKey = null
        runCatching { held.close() }
    }

    /**
     * ⚠ What a loaded embedder is cached against — the path **and** the file's size and mtime, for
     * `MediaPipeFaceBackend.fileKey`'s reason: a side-loaded file replaced by hand at the same name.
     */
    private fun fileKey(path: String): String = File(path).let { "$path:${it.length()}:${it.lastModified()}" }
}

/**
 * The detector half of [OnnxFaceBackend], as a port: one upright decoded photograph in, the outcome out.
 * Called under the backend's lock.
 */
interface FaceImageDetector {
    /** Whether the detector can run now (its model is there and not refused). Cheap: nothing is opened. */
    fun available(): Boolean = true

    /**
     * ⚠⚠ [FaceDetectionOutcome.Detected] (possibly empty) only when the detector RAN; anything else is
     * [FaceDetectionOutcome.Failed]. May throw, which the backend also reads as `Failed`.
     */
    fun detect(image: FaceImage): FaceDetectionOutcome

    /** Releases what the detector holds. */
    fun close() {}
}

/**
 * People on Windows, Linux and a Mac without the Vision pair (`photos-ai-windows.md` §3): YuNet on ORT
 * ([OnnxYuNetDetector]) over the `javax.imageio` decode, AuraFace int8 on ORT.
 *
 * ⚠⚠ Stamped with [FaceModel.ONNX_YUNET_PIPELINE_VERSION] and no OS build: YuNet runs on ORT, not on
 * the OS. Calibrated on its own pixels (`photos-ai-windows.md` §3.5).
 *
 * @param locateEmbedder the installed `auraface_int8.onnx`, or `null`. Asked on every call.
 */
fun YuNetOnnxFaceBackend(
    locateEmbedder: () -> String?,
    decoder: FaceImageDecoder,
    detector: OnnxYuNetDetector,
    model: FaceModel = FaceModel.AuraFaceOnnxYuNet,
    lane: CoroutineDispatcher = MediaWorkBudget.lane,
    openEmbedder: ((path: String) -> FaceEmbedderSession)? = null,
): OnnxFaceBackend {
    val sessions = OnnxSessionFactory()
    val environment: () -> OrtEnvironment = { OrtEnvironment.getEnvironment() }
    return OnnxFaceBackend(
        id = "yunet-onnx-faces",
        provenance = model.provenance.copy(labelSetVersion = FaceModel.ONNX_YUNET_PIPELINE_VERSION),
        locateEmbedder = locateEmbedder,
        decoder = decoder,
        detector = YuNetImageDetector(detector),
        model = model,
        sessions = sessions,
        environment = environment,
        lane = lane,
        openEmbedder = openEmbedder ?: { path -> OrtFaceEmbedder.open(path, model, sessions, environment) },
    )
}

/** [OnnxYuNetDetector] as the backend's port: `null` (the model could not run) is `Failed`. */
internal class YuNetImageDetector(private val detector: OnnxYuNetDetector) : FaceImageDetector {
    override fun available(): Boolean = detector.available()

    override fun detect(image: FaceImage): FaceDetectionOutcome =
        detector.detect(image)?.let { FaceDetectionOutcome.Detected(it) } ?: FaceDetectionOutcome.Failed

    override fun close() = detector.close()
}

/** One open face embedder: pixels in, the raw (un-normalised) vector out. */
interface FaceEmbedderSession : AutoCloseable {
    fun embed(input: FloatArray): FloatArray
}

/** The file opened is not the face embedder this build pins: latched, never retried. */
class RejectedFaceEmbedderException(message: String) : Exception(message)

/** [FaceEmbedderSession] on ORT, through the module's one session policy ([OnnxSessionFactory]). */
internal class OrtFaceEmbedder private constructor(
    private val session: OrtSession,
    private val side: Int,
    private val environment: () -> OrtEnvironment,
) : FaceEmbedderSession {

    override fun embed(input: FloatArray): FloatArray =
        OnnxTensor.createTensor(environment(), FloatBuffer.wrap(input), longArrayOf(1, 3, side.toLong(), side.toLong())).use { tensor ->
            session.run(mapOf(session.inputNames.first() to tensor)).use { out ->
                ((out[0].value as Array<*>)[0] as FloatArray).copyOf()
            }
        }

    override fun close() = session.close()

    companion object {
        /**
         * Opens [path] and refuses it unless it is the face embedder: an NCHW input at the
         * template's side and an output [FaceModel.dimensions] wide (`MediaPipeFaceBackend.accepts`).
         */
        fun open(path: String, model: FaceModel, sessions: OnnxSessionFactory, environment: () -> OrtEnvironment): OrtFaceEmbedder {
            val session: OrtSession = sessions.open(path)
            val side: Long = model.template.side.toLong()
            val input = session.inputInfo[session.inputNames.firstOrNull()]?.info as? TensorInfo
            val output = session.outputInfo.values.firstOrNull()?.info as? TensorInfo
            val fits: Boolean = input != null && output != null &&
                input.shape.size == 4 && input.shape[1] == 3L && input.shape[2] == side && input.shape[3] == side &&
                output.shape.lastOrNull() == model.dimensions.toLong()
            if (!fits) {
                runCatching { session.close() }
                throw RejectedFaceEmbedderException("not a ${model.dimensions}-wide ${side}px face embedder")
            }
            return OrtFaceEmbedder(session, model.template.side, environment)
        }
    }
}
