package app.tenshu.control.inference

import org.tenshu.inference.proxy.onnx.FaceModel
import org.tenshu.inference.proxy.onnx.PetEmbedderModel
import org.tenshu.inference.proxy.vision.FaceImageDecoder

/**
 * Pets on desktop (`photos-ai-windows.md` A2, `photos-pets.md` §10.20): the pet pair is ORT over an
 * upright decode, and every desktop has one. ⚠⚠ Split on **capability**, never on the OS: where the
 * Vision face pair runs ([MacFaces.runsHere]) pets share its decode and its catalog runtime
 * (`onnx+vision`); everywhere else — Windows, Linux, and a Mac without the FFM bridge — they decode
 * over `javax.imageio` and are served under their own runtime (`onnx+pets`).
 */
object DesktopPets {

    /** The catalog runtime the pet pair is served under where [visionFaces] says whether Vision runs. */
    fun runtimeFor(visionFaces: Boolean): String =
        if (visionFaces) FaceModel.ONNX_VISION_RUNTIME else PetEmbedderModel.RUNTIME

    /** The pet pair's runtime on this machine. */
    val runtime: String get() = runtimeFor(MacFaces.runsHere)

    /** The upright decode the pet pair runs over where [visionFaces] says whether Vision runs. */
    fun decoderFor(visionFaces: Boolean): FaceImageDecoder =
        if (visionFaces) MacFaces.Decoder else DesktopFaces.awtDecoder()
}
