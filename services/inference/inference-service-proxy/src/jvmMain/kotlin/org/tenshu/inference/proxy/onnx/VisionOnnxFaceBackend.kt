package org.tenshu.inference.proxy.onnx

import ai.onnxruntime.OrtEnvironment
import kotlinx.coroutines.CoroutineDispatcher
import org.tenshu.core.common.proxy.MediaWorkBudget
import org.tenshu.inference.proxy.FaceDetectionOutcome
import org.tenshu.inference.proxy.vision.FaceImage
import org.tenshu.inference.proxy.vision.FaceImageDecoder
import org.tenshu.inference.proxy.vision.VisionDetection
import org.tenshu.inference.proxy.vision.VisionFaceDetector
import org.tenshu.inference.proxy.vision.facesOf

/**
 * People on **macOS desktop** (`ios-face-grouping.md` §10.8): Apple Vision finds faces and their
 * landmarks, the shared `VisionFaceLandmarks` → `alignFace` → `resampleFace` frames them, exactly as
 * on iOS, and the AuraFace ONNX model Android ships embeds them on ORT ([OnnxFaceBackend]).
 *
 * ⚠⚠ **Calibrated, not assumed**: this exact pairing (macOS Vision rev 3, corners-mid, ORT int8)
 * held ③ at the shared 0.44 with nearest different person 0.183 (§10.8). A change to the detector,
 * the mapping, the decode or the embedder runtime is a new [FaceModel.MAC_VISION_PIPELINE_VERSION]
 * and owes its own number.
 *
 * ⚠⚠ **Its stamp carries the OS build** ([FaceModel.macVisionStamp], FD9): Vision's points depend
 * on the OS that runs it, so a macOS update moves the stamp and `MediaIndexer` rebases the template
 * store at the next pass.
 *
 * ⚠⚠ **A Vision error is `Failed`, never `Detected(empty)`**, and so is a run at any revision but the
 * pinned one ([VisionImageDetector]).
 *
 * @param locateEmbedder the installed `auraface_int8.onnx`, or `null`. Asked on every call.
 * @param osBuild the running macOS build (`sw_vers -buildVersion`), stamped into the provenance.
 */
fun VisionOnnxFaceBackend(
    locateEmbedder: () -> String?,
    decoder: FaceImageDecoder,
    detector: VisionFaceDetector,
    osBuild: String,
    model: FaceModel = FaceModel.AuraFaceOnnxMac,
    sessions: OnnxSessionFactory = OnnxSessionFactory(),
    environment: () -> OrtEnvironment = { OrtEnvironment.getEnvironment() },
    lane: CoroutineDispatcher = MediaWorkBudget.lane,
    /** The embedder, as a port: production runs ORT ([OrtFaceEmbedder]); a test passes a fake. */
    openEmbedder: (path: String) -> FaceEmbedderSession = { path -> OrtFaceEmbedder.open(path, model, sessions, environment) },
): OnnxFaceBackend = OnnxFaceBackend(
    id = "vision-onnx-faces",
    provenance = model.provenance.copy(labelSetVersion = FaceModel.macVisionStamp(osBuild)),
    locateEmbedder = locateEmbedder,
    decoder = decoder,
    detector = VisionImageDetector(detector),
    model = model,
    sessions = sessions,
    environment = environment,
    lane = lane,
    openEmbedder = openEmbedder,
)

/**
 * [VisionFaceDetector] as [OnnxFaceBackend]'s port: Vision's observations through [facesOf]. A Vision
 * error propagates (the backend reads it as `Failed`).
 */
internal class VisionImageDetector(private val detector: VisionFaceDetector) : FaceImageDetector {
    override fun detect(image: FaceImage): FaceDetectionOutcome {
        val detection: VisionDetection = detector.detect(image)
        // ⚠⚠ Another revision finds other points: never stamped as this pipeline's (FD9).
        if (detection.revisionRun != FaceModel.VISION_LANDMARKS_REVISION) {
            println("vision-onnx-faces -> Vision ran revision ${detection.revisionRun}, not ${FaceModel.VISION_LANDMARKS_REVISION}")
            return FaceDetectionOutcome.Failed
        }
        return FaceDetectionOutcome.Detected(facesOf(detection.faces, image.width, image.height))
    }
}
