package org.tenshu.inference.proxy.onnx

import ai.onnxruntime.NodeInfo
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtException
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import java.io.File
import java.nio.FloatBuffer
import org.tenshu.inference.proxy.DetectedFace
import org.tenshu.inference.proxy.vision.FaceImage

/**
 * YuNet over ONNX Runtime (`photos-ai-windows.md` §3.5): an upright photograph in, faces with five
 * points out. The graph runs here; the letterbox, decode, NMS and mirror averaging are [YuNet]'s.
 *
 * ⚠⚠ **Not thread-safe, by design.** It is owned by one face backend and called under that backend's
 * lock, beside the embedder session.
 * ⚠⚠ `null` from [detect] means **the model could not run** — missing, rejected, or failed this time —
 * never "no faces". The backend answers `Failed` for it, which nothing remembers; an empty list is a
 * photograph with nobody in it, remembered for good.
 *
 * @param locate the model file, asked per call (a download or a side-load can arrive or vanish while the
 *   proxy runs).
 * @param mirrorAveraged whether each face's points are averaged with the mirrored photograph's: part of
 *   the pipeline's stamp ([YuNet.MIRROR_AVERAGED]); a parameter so the calibration can measure both.
 */
class OnnxYuNetDetector(
    private val locate: () -> String?,
    private val mirrorAveraged: Boolean = YuNet.MIRROR_AVERAGED,
    private val environment: () -> OrtEnvironment = { OrtEnvironment.getEnvironment() },
    private val sessions: OnnxSessionFactory = OnnxSessionFactory(environment = environment),
    /** Milliseconds, for [retryAfterMillis]; a test passes its own. */
    private val clock: () -> Long = { System.currentTimeMillis() },
    /** How long an open that failed for a reason outside the file waits before it is tried again. */
    private val retryAfterMillis: Long = RETRY_AFTER_MILLIS,
) : AutoCloseable {

    private var session: OrtSession? = null
    private var sessionKey: String? = null

    /**
     * ⚠⚠ Latched per file (path, size, mtime): a graph ORT cannot parse ([isBadArtifact]), or one that
     * opens with another interface, is a property of the artifact, not of a photograph.
     */
    @Volatile
    private var rejectedKey: String? = null

    /**
     * ⚠ Any other open failure (a file still locked by a virus scanner, ORT out of memory) is NOT latched:
     * the same file is tried again once [retryAfterMillis] has passed, and a changed file at once.
     */
    @Volatile
    private var backoffKey: String? = null

    @Volatile
    private var retryAt: Long = 0L

    /**
     * Whether a model file is there, not refused, and not waiting out a failed open. Cheap: no session is
     * opened.
     */
    fun available(): Boolean {
        val path = locate() ?: return false
        val key = fileKey(path)
        return key != rejectedKey && !backingOff(key)
    }

    /** Every face in [image], largest first; `null` when the model cannot run. */
    fun detect(image: FaceImage): List<DetectedFace>? {
        val held = session() ?: return null
        return runCatching { YuNet.detect(image, mirrorAveraged) { input -> run(held, input) } }
            .onFailure { println("OnnxYuNetDetector -> run failed on ${image.width}x${image.height}: $it") }
            .getOrNull()
    }

    /** Closes the session. */
    override fun close() {
        session?.let { runCatching { it.close() } }
        session = null
        sessionKey = null
    }

    private fun run(held: OrtSession, input: FloatArray): List<YuNetHeads> {
        val side = YuNet.SIDE.toLong()
        return OnnxTensor.createTensor(environment(), FloatBuffer.wrap(input), longArrayOf(1, 3, side, side)).use { tensor ->
            held.run(mapOf(held.inputNames.first() to tensor)).use { result ->
                fun read(name: String): FloatArray =
                    (result.get(name).get() as OnnxTensor).floatBuffer.let { FloatArray(it.remaining()).also { out -> it.get(out) } }
                YuNet.STRIDES.map { stride ->
                    YuNetHeads(stride, read("cls_$stride"), read("obj_$stride"), read("bbox_$stride"), read("kps_$stride"))
                }
            }
        }
    }

    private fun session(): OrtSession? {
        val path = locate() ?: return null
        val key = fileKey(path)
        if (key == rejectedKey || backingOff(key)) return null
        session?.let { if (sessionKey == key) return it }
        close()
        // ⚠⚠ A file ORT cannot parse is latched like one with the wrong interface: retried per photograph,
        // a corrupt detector would fail every one, and [available] would keep the backend claiming faces.
        // Any other failure waits [retryAfterMillis] and is tried again. A new file (another size or
        // mtime) is another key and is tried at once.
        val created = runCatching { sessions.open(path) }.getOrElse { failure ->
            if (isBadArtifact(failure)) {
                println("OnnxYuNetDetector -> $path is not a model ORT can load; refused until it changes: $failure")
                rejectedKey = key
            } else {
                println("OnnxYuNetDetector -> $path did not open; retried in ${retryAfterMillis}ms: $failure")
                backoffKey = key
                retryAt = clock() + retryAfterMillis
            }
            return null
        }
        backoffKey = null
        if (!accepts(created)) {
            println("OnnxYuNetDetector -> $path is not the YuNet interface; refused")
            runCatching { created.close() }
            rejectedKey = key
            return null
        }
        session = created
        sessionKey = key
        return created
    }

    /**
     * One `[1, 3, 640, 640]` input, and per stride *s* the four heads `[1, n, k]` with `n = (640 / s)²`
     * and `k` 1, 1, 4, 10 — by name, as OpenCV's `FaceDetectorYN` reads them.
     */
    private fun accepts(created: OrtSession): Boolean = runCatching {
        val side = YuNet.SIDE.toLong()
        fun shape(info: NodeInfo): List<Long> = (info.info as TensorInfo).shape.toList()
        val input = created.inputInfo.values.singleOrNull() ?: return false
        if (shape(input) != listOf(1L, 3L, side, side)) return false
        YuNet.STRIDES.all { stride ->
            val priors = (side / stride) * (side / stride)
            listOf("cls" to 1L, "obj" to 1L, "bbox" to 4L, "kps" to 10L).all { (head, width) ->
                created.outputInfo["${head}_$stride"]?.let(::shape) == listOf(1L, priors, width)
            }
        }
    }.getOrDefault(false)

    private fun backingOff(key: String): Boolean = key == backoffKey && clock() < retryAt

    private fun fileKey(path: String): String = File(path).let { "$path:${it.length()}:${it.lastModified()}" }

    companion object {
        /** One minute: long enough not to retry per photograph, short enough to recover within a pass. */
        const val RETRY_AFTER_MILLIS: Long = 60_000L

        /**
         * ⚠⚠ Whether [failure] says the FILE is bad: ORT could not parse it as a model, or parsed a graph
         * it cannot build. Everything else (I/O, memory, an unknown failure) is about this attempt.
         */
        internal fun isBadArtifact(failure: Throwable): Boolean =
            failure is OrtException && failure.code in BAD_ARTIFACT_CODES

        private val BAD_ARTIFACT_CODES = setOf(
            OrtException.OrtErrorCode.ORT_INVALID_PROTOBUF,
            OrtException.OrtErrorCode.ORT_INVALID_GRAPH,
            OrtException.OrtErrorCode.ORT_NOT_IMPLEMENTED,
        )
    }
}
