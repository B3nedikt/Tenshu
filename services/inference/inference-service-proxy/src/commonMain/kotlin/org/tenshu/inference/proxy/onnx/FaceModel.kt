package org.tenshu.inference.proxy.onnx

import org.tenshu.inference.ModelProvenance
import org.tenshu.inference.proxy.FaceAlignmentTemplate
import org.tenshu.inference.proxy.FacePoint

/**
 * Everything about a face checkpoint pair a backend has to get right, in one place — the face twin
 * of [VisionModel], and for its reason: every field is silently wrong rather than loudly
 * wrong. A crop aligned to another model's template, or fed another model's normalisation, embeds
 * without error and lands in the wrong region of the space.
 *
 * ⚠⚠ **The template belongs to the EMBEDDER**, not to the detector: it is the constellation the
 * embedder was trained on, and `alignFace` maps every detector's landmarks onto it. That is why it
 * lives here and why [FaceAlignmentTemplate] refuses a default.
 */
data class FaceModel(
    /** The catalog entry's id — also the provenance stamp every stored template carries. */
    val modelId: String,
    val modelVersion: Int,
    val template: FaceAlignmentTemplate,
    val profile: ImagePreprocessing.Profile,
    /** The embedding width, used to reject an embedder artifact that is not this model. */
    val dimensions: Int,
    /**
     * The smallest raw (pre-normalisation) L2 norm a HUMAN face produces; below it the crop is not a
     * face (`photos-people-and-pets.md` §12.15). ⚠ Model-specific — the norm's scale belongs to the
     * weights — and `null` means no gate. ArcFace-family norms track how face-like the input is, which
     * is the signal; below ~30 px they track image quality instead, which is its limit.
     */
    val minFaceNorm: Float? = null,
) {
    /**
     * ⚠⚠ What `FaceTemplateStore` adopts on its first write and refuses to mix with afterwards. It
     * must move when the weights do — a backend-wide constant here would let a model swap append
     * vectors from a new space onto the old one (`MediaIndexer.currentProvenance`).
     */
    val provenance: ModelProvenance get() = ModelProvenance(modelId, modelVersion)

    companion object {
        /**
         * ⚠⚠ The catalog runtime of the face pair: a MediaPipe `.task` detector beside an ONNX
         * embedder. One entry carries one `runtime`, and neither `"onnx"` nor a new `"mediapipe"`
         * alone describes the pair — so a platform contributes this only when it can execute BOTH,
         * and a desktop build (no MediaPipe) is offered nothing it could not run (IN-D13).
         */
        const val RUNTIME = "onnx+mediapipe"

        /**
         * ⚠⚠ The catalog runtime of the iOS face pair (`ios-face-grouping.md` §12.3): Apple Vision
         * detects — a system framework, so nothing to download — and a Core ML archive embeds. Never
         * bare `"coreml"`: Photos on iOS contributes that for SigLIP alone, and would be offered a
         * ~130 MB face archive nothing in it can run.
         */
        const val COREML_VISION_RUNTIME = "coreml+vision"

        /**
         * ⚠⚠ The catalog runtime of the **macOS desktop** face pair (`ios-face-grouping.md` §10.8):
         * Apple Vision detects (a system framework, nothing to download) and the ONNX embedder Android
         * ships embeds, on ORT. Never bare `"onnx"`: every desktop build contributes that for SigLIP,
         * and Windows/Linux would be offered a face entry they cannot run. Contributed only on macOS.
         */
        const val ONNX_VISION_RUNTIME = "onnx+vision"

        /**
         * ⚠⚠ The macOS desktop detection pipeline: macOS Vision at [VISION_LANDMARKS_REVISION], the
         * shared corners-mid mapping, AuraFace on ORT (§10.8). Its own number, and its own range
         * (**200–299**), because neither neighbour's vectors are its own: macOS Vision's points are not
         * iOS Vision's (§11.3), and ORT int8 is not Core ML fp16 (§10.8's 0.183 against 0.176).
         * ⚠ A new mapping, floor, decode or embedder runtime takes a NEW number; never reuse one.
         */
        const val MAC_VISION_PIPELINE_VERSION = 200

        /**
         * The stamp's third field on macOS: [MAC_VISION_PIPELINE_VERSION] with **the OS build** folded
         * in (FD9: Vision's output depends on the OS that runs it). A macOS update therefore changes
         * the stamp, and `MediaIndexer` rebases the template store at the next pass, exactly as it
         * does for a model change: a re-index, never a name (labels are per-photograph).
         *
         * Layout: `1_000_000_000 + pipeline × 1_000_000 + crc32(osBuild) mod 1_000_000`, i.e.
         * 1 200 000 000 – 1 200 999 999 for pipeline 200: far from Android's (< 100) and iOS's
         * (100, 101), and a pipeline change still moves the whole range. ⚠ Two OS builds share a
         * stamp with odds of one in a million, and then an update would not re-index.
         */
        fun macVisionStamp(osBuild: String, pipeline: Int = MAC_VISION_PIPELINE_VERSION): Int {
            require(pipeline in 200..299) { "macOS Vision pipelines are 200–299, not $pipeline" }
            return 1_000_000_000 + pipeline * 1_000_000 + (crc32(osBuild.encodeToByteArray()) % 1_000_000L).toInt()
        }

        /**
         * ⚠⚠ The catalog runtime of the **YuNet** face pair (`photos-ai-windows.md` §3): YuNet on ORT detects
         * ([YuNetModel], a downloaded artifact, unlike Vision) and the ONNX embedder Android ships embeds.
         * Never bare `"onnx"`: every desktop build contributes that for SigLIP. Contributed by every desktop
         * where the Vision pair does not run (Windows, Linux, a Mac without the FFM bridge), so each host
         * declares exactly one face runtime.
         */
        const val ONNX_YUNET_RUNTIME = "onnx+yunet"

        /**
         * ⚠⚠ The YuNet detection pipeline (`photos-ai-windows.md` §3.5): [YuNetModel.Yunet2023Mar] over the
         * letterbox at the 640 and 320 long edges, score 0.9, NMS 0.3, the five points averaged with the
         * mirrored photograph's ([YuNet.MIRROR_AVERAGED]), mapped to the template with no swap, embedded by
         * AuraFace int8 on ORT. Its own range (**300–399**), apart from Android's (< 100), iOS's (100, 101)
         * and the Mac's (200–299). It carries no OS build: YuNet runs on ORT, not on the OS.
         * ⚠ A new detector file, pass, threshold, mapping, decode or embedder runtime takes a NEW number;
         * never reuse one.
         */
        const val ONNX_YUNET_PIPELINE_VERSION = 300

        /** Plain CRC-32 (IEEE), so the stamp is the same number on every JVM and in every test. */
        internal fun crc32(bytes: ByteArray): Long {
            var crc = 0xFFFFFFFFL
            for (b in bytes) {
                crc = crc xor (b.toLong() and 0xFF)
                repeat(8) { crc = if (crc and 1L != 0L) (crc ushr 1) xor 0xEDB88320L else crc ushr 1 }
            }
            return crc xor 0xFFFFFFFFL
        }

        /**
         * ⚠⚠ The iOS detection pipeline's stamp — the third field of every iOS face template's
         * provenance, as `FaceDetectionStrategy.pipelineVersion` is on Android.
         *
         * ⚠ Drawn from **≥ 100**, a range Android never uses (it has used 0, 1–4, 11–14 and 21–24),
         * so an iOS stamp can never read as an Android pipeline. Like Android's, a new Vision
         * revision, mapping or confidence floor takes a NEW number, which is what re-indexes; never
         * reuse one.
         */
        const val VISION_PIPELINE_VERSION = 100

        /**
         * ⚠⚠ The `VNDetectFaceLandmarksRequest` revision [VISION_PIPELINE_VERSION] was measured at
         * (F1a, F1b: `VNDetectFaceLandmarksRequestRevision3`, the 76-point constellation), pinned on
         * every request (FD9). ⚠ The pair moves together: another revision is another pipeline, so
         * a new [VISION_PIPELINE_VERSION] — `FaceModelTest` pins the two side by side. It is also in
         * the face preflight key (`RuntimeFingerprint.detectorRevision`).
         */
        const val VISION_LANDMARKS_REVISION = 3

        /**
         * ⚠⚠ The iOS pipeline **with the animal veto on** (`photos-pets.md` PT-D9): Vision's faces,
         * then `VNRecognizeAnimalsRequest` at [VISION_ANIMALS_REVISION], and every face inside a
         * confident cat or dog dropped by `AnimalVeto`. Its own number because it stores different
         * faces from [VISION_PIPELINE_VERSION]: turning the veto on re-indexes the library, and
         * turning it off again re-indexes it back. ⚠ A new veto threshold is a new number too.
         */
        const val VISION_ANIMAL_VETO_PIPELINE_VERSION = 101

        /**
         * The `VNRecognizeAnimalsRequest` revision the veto pins (`VNRecognizeAnimalsRequestRevision2`,
         * iOS 15+). ⚠ Moves with [VISION_ANIMAL_VETO_PIPELINE_VERSION]: another revision draws other boxes.
         */
        const val VISION_ANIMALS_REVISION = 2

        /**
         * The published ArcFace 112×112 constellation, `models.md` §5.6 — verified three ways and
         * shared by the whole ArcFace family, AuraFace included.
         */
        val ArcFaceTemplate = FaceAlignmentTemplate(
            leftEye = FacePoint(38.2946f, 51.6963f),
            rightEye = FacePoint(73.5318f, 51.5014f),
            noseTip = FacePoint(56.0252f, 71.7366f),
            mouthLeft = FacePoint(41.5493f, 92.3655f),
            mouthRight = FacePoint(70.7299f, 92.2041f),
            side = 112,
        )

        /**
         * ⭐ **The pinned pair** — `photos-people-and-pets.md` §10 Q1: AuraFace
         * (`fal/AuraFace-v1` `glintr100.onnx`), static QDQ int8 (§12.8b), beside MediaPipe Face
         * Landmarker.
         *
         * ⚠⚠ **Changing this is a re-index of every library on every device**, not an upgrade: the
         * template store is stamped with [provenance] and refuses foreign vectors. Names survive —
         * they are per-photograph `MediaLabel`s — so the cost is scaffolding, never a user's words.
         *
         * ⚠ The profile is SigLIP's by value, not by accident: RGB, (x/255 − 0.5)/0.5, CHW is
         * exactly ArcFace's (x − 127.5)/127.5, and the graph carries no normalisation of its own
         * (its first op is `Conv`, §12.8a).
         */
        val PinnedAuraFace = FaceModel(
            modelId = "auraface-v1-int8",
            modelVersion = 1,
            template = ArcFaceTemplate,
            profile = ImagePreprocessing.Profile.SIGLIP,
            dimensions = 512,
            // ⚠⚠ OFF (§12.15): 15.0 was measured on full-resolution originals, and on the
            // maintainer's library — indexed mostly from 1024 px previews — it rejected 26 real faces
            // alongside 22 non-faces. Re-enable only with a threshold measured on PREVIEWS.
            minFaceNorm = null,
        )

        /**
         * ⭐ The iOS twin of [PinnedAuraFace]: the SAME checkpoint (`glintr100.onnx`) converted to a
         * Core ML fp16 archive (`ios-face-grouping.md` §10.2, §12), run under
         * [COREML_VISION_RUNTIME] beside Apple Vision.
         *
         * ⚠⚠ **Same id and version on purpose** (FD4): one checkpoint is one catalog id across
         * runtimes, so the catalog entry is `(auraface-v1-int8, 1)` under its own runtime. What
         * tells an iOS stamp from an Android one is the pipeline field, [VISION_PIPELINE_VERSION].
         * The `-int8` is wrong for an fp16 file and is a recorded wart (§12.3).
         *
         * Same template, profile and width as Android: the archive's I/O is `input` Float32
         * `[1, 3, 112, 112]` → `embedding` 512 wide (§12.1). No norm gate, for [PinnedAuraFace]'s
         * reason.
         */
        val AuraFaceCoreMl = FaceModel(
            modelId = "auraface-v1-int8",
            modelVersion = 1,
            template = ArcFaceTemplate,
            profile = ImagePreprocessing.Profile.SIGLIP,
            dimensions = 512,
            minFaceNorm = null,
        )

        /**
         * ⭐ The macOS desktop twin (`ios-face-grouping.md` §10.8): Android's very artifact
         * (`auraface_int8.onnx`, the [PinnedAuraFace] weights) on ORT, beside macOS Vision under
         * [ONNX_VISION_RUNTIME]. Same id and version (FD4): what tells its stamp apart is
         * [macVisionStamp]. No norm gate, for [PinnedAuraFace]'s reason.
         */
        val AuraFaceOnnxMac = FaceModel(
            modelId = "auraface-v1-int8",
            modelVersion = 1,
            template = ArcFaceTemplate,
            profile = ImagePreprocessing.Profile.SIGLIP,
            dimensions = 512,
            minFaceNorm = null,
        )

        /**
         * ⭐ The YuNet pair's embedder (`photos-ai-windows.md` §3): Android's very artifact
         * (`auraface_int8.onnx`, the [PinnedAuraFace] weights) on ORT, beside YuNet under
         * [ONNX_YUNET_RUNTIME]. Same id and version (FD4): what tells its stamp apart is
         * [ONNX_YUNET_PIPELINE_VERSION]. No norm gate, for [PinnedAuraFace]'s reason.
         */
        val AuraFaceOnnxYuNet = FaceModel(
            modelId = "auraface-v1-int8",
            modelVersion = 1,
            template = ArcFaceTemplate,
            profile = ImagePreprocessing.Profile.SIGLIP,
            dimensions = 512,
            minFaceNorm = null,
        )
    }
}
