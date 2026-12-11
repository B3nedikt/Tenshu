package org.tenshu.inference.proxy.onnx

import org.tenshu.inference.proxy.catalog.ModelArtifactRole

/**
 * The text-recognition engine off Apple platforms (`drive-content-search.md` §26, CS5-D23): a
 * PP-OCR detector and recogniser on ONNX Runtime, and the recogniser's dictionary, as one catalog
 * entry (CS5-D24).
 *
 * ⚠⚠ [Artifact.sha256] and [Artifact.byteSize] are the files §26.5 measured. A file that is not
 * these bytes is another engine and never runs under this descriptor's [revision], which is in every
 * stamp a reading carries (CS5-D26).
 */
class TextRecognitionModel(
    val modelId: String,
    val modelVersion: Int,
    val detector: Artifact,
    val recogniser: Artifact,
    val dictionary: Artifact,
) {
    /** One file of the entry, and the name a maintainer side-loads it under. */
    class Artifact(val role: String, val sideLoadName: String, val sha256: String, val byteSize: Long)

    val artifacts: List<Artifact> get() = listOf(detector, recogniser, dictionary)

    /** What a reading's stamp names: a new model reads every OCR'd document once (CS5-D26). */
    val revision: String get() = "$modelId-$modelVersion"

    companion object {
        /**
         * The catalog runtime of this engine. ⚠⚠ Its own, never plain `onnx`: only a device whose
         * build runs this engine and has no OS engine of its own (Vision) claims it, so a Mac is
         * never offered a download it would not use.
         */
        const val RUNTIME: String = "onnx+ocr"

        /**
         * PP-OCRv5 mobile: the multilingual detector and the Latin recogniser, from RapidOCR's ONNX
         * conversion at v3.10.0 (Apache-2.0, §26.5). The dictionary has 502 characters.
         */
        val PpOcrV5MobileLatin = TextRecognitionModel(
            modelId = "ppocr-v5-mobile-latin",
            modelVersion = 1,
            detector = Artifact(
                role = ModelArtifactRole.TEXT_DETECTOR,
                sideLoadName = "ppocr-v5-mobile-latin.detector.onnx",
                sha256 = "4d97c44a20d30a81aad087d6a396b08f786c4635742afc391f6621f5c6ae78ae",
                byteSize = 4_819_576L,
            ),
            recogniser = Artifact(
                role = ModelArtifactRole.TEXT_RECOGNISER,
                sideLoadName = "ppocr-v5-mobile-latin.recogniser.onnx",
                sha256 = "b20bd37c168a570f583afbc8cd7925603890efbcdc000a59e22c269d160b5f5a",
                byteSize = 7_904_513L,
            ),
            dictionary = Artifact(
                role = ModelArtifactRole.TEXT_DICTIONARY,
                sideLoadName = "ppocr-v5-mobile-latin.dictionary.txt",
                sha256 = "3c0a8a79b612653c25f765271714f71281e4e955962c153e272b7b8c1d2b13ff",
                byteSize = 1_634L,
            ),
        )
    }
}
