package app.tenshu.control.inference

import java.io.File
import org.tenshu.inference.proxy.catalog.ModelArtifactRole
import org.tenshu.inference.proxy.catalog.ModelStore
import org.tenshu.inference.proxy.onnx.AwtFaceImageDecoder
import org.tenshu.inference.proxy.onnx.FaceModel
import org.tenshu.inference.proxy.onnx.OnnxFaceBackend
import org.tenshu.inference.proxy.onnx.OnnxModelFiles
import org.tenshu.inference.proxy.onnx.OnnxYuNetDetector
import org.tenshu.inference.proxy.onnx.VisionOnnxFaceBackend
import org.tenshu.inference.proxy.onnx.YuNetOnnxFaceBackend
import org.tenshu.inference.proxy.vision.FaceImageDecoder

/**
 * People on desktop (`photos-ai-windows.md` §3, `ios-face-grouping.md` §10.8): every desktop has a face
 * pair. ⚠⚠ Split on **capability**, never on the OS, as [DesktopPets] is: where the Vision pair runs
 * ([MacFaces.runsHere]) Apple Vision detects, served under `onnx+vision`; everywhere else — Windows,
 * Linux, and a Mac without the FFM bridge — YuNet on ORT detects over the `javax.imageio` decode, served
 * under `onnx+yunet`. Each host therefore declares exactly one face runtime.
 *
 * ⚠⚠ **The one place the choice is made.** [pairFor] decides; the backend the proxy module builds
 * ([backendFor]) and the runtime the host declares ([runtimeFor], `desktopSupportedModelRuntimes`) both
 * read it, so the backend that runs and the catalog entries offered cannot disagree.
 */
object DesktopFaces {

    /** A desktop face pair: its catalog runtime and its backend's id. */
    enum class Pair(val runtime: String, val backendId: String) {
        /** Apple Vision detects, AuraFace on ORT embeds. */
        VISION(FaceModel.ONNX_VISION_RUNTIME, "vision-onnx-faces"),

        /** YuNet on ORT detects over `javax.imageio`, AuraFace on ORT embeds. */
        YUNET(FaceModel.ONNX_YUNET_RUNTIME, "yunet-onnx-faces"),
    }

    /** The pair that runs where [visionFaces] says whether the Vision pair does ([MacFaces.runsHere]). */
    fun pairFor(visionFaces: Boolean): Pair = if (visionFaces) Pair.VISION else Pair.YUNET

    /** The catalog runtime the face pair is served under where [visionFaces] says whether Vision runs. */
    fun runtimeFor(visionFaces: Boolean): String = pairFor(visionFaces).runtime

    /** The face pair's runtime on this machine. */
    val runtime: String get() = runtimeFor(MacFaces.runsHere)

    /**
     * The face backend for [visionFaces]' pair. ⚠ Claims FACE_CLUSTERING only while its files are there:
     * the embedder on the Vision pair (the `onnx+vision` entry, or the side-load
     * `auraface-v1-int8.embedder.onnx`); the embedder AND the detector on the YuNet pair (the `onnx+yunet`
     * entries, or the side-loads `auraface-v1-int8.embedder.onnx` and `yunet-2023mar.onnx`). Consent is
     * enforced per file by `MediaIndexer` and per read by `faceGroups`.
     * ⚠⚠ The Vision pair's stamp carries the OS build, so a macOS update re-indexes People once (FD9); the
     * YuNet pair's is pipeline 300, with no OS build.
     */
    fun backendFor(visionFaces: Boolean, store: ModelStore, contentRoot: File): OnnxFaceBackend =
        when (pairFor(visionFaces)) {
            Pair.VISION -> VisionOnnxFaceBackend(
                locateEmbedder = OnnxModelFiles.faceStoreLocator(
                    store, contentRoot, ModelArtifactRole.FACE_EMBEDDER, FaceModel.AuraFaceOnnxMac,
                ),
                decoder = MacFaces.Decoder,
                detector = MacFaces.Detector,
                osBuild = MacFaces.osBuild,
            )
            Pair.YUNET -> YuNetOnnxFaceBackend(
                locateEmbedder = OnnxModelFiles.faceStoreLocator(
                    store, contentRoot, ModelArtifactRole.FACE_EMBEDDER, FaceModel.AuraFaceOnnxYuNet,
                ),
                decoder = awtDecoder(),
                detector = OnnxYuNetDetector(locate = OnnxModelFiles.yunetDetectorStoreLocator(store, contentRoot)),
            )
        }

    /**
     * The upright decode off the Vision path: `javax.imageio`, oriented by the bytes' EXIF
     * (`readMediaMetadata`) unless the caller names an orientation, with WIC ([WicImageFallback]) behind
     * it for what `ImageIO` cannot read — a HEIC on Windows. Shared by the YuNet face pair and the pet pair
     * ([DesktopPets.decoderFor]).
     */
    fun awtDecoder(): FaceImageDecoder = AwtFaceImageDecoder(
        orientationOf = { bytes -> org.tenshu.core.file.readMediaMetadata(bytes).orientation },
        fallback = WicImageFallback,
    )
}
