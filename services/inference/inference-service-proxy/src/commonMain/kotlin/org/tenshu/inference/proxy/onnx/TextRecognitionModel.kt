package org.tenshu.inference.proxy.onnx

import org.tenshu.inference.proxy.catalog.ModelArtifactRole

/**
 * The text-recognition engine off Apple platforms (`drive-content-search.md` §26, CS5-D23): a
 * PP-OCR detector and recogniser on ONNX Runtime, and the recogniser's dictionary, as one catalog
 * entry (CS5-D24), with an optional line orientation classifier (CS5-D32).
 *
 * ⚠⚠ [Artifact.sha256] and [Artifact.byteSize] are the files §26.5 and §26.11 measured. A file that
 * is not these bytes is another engine and never runs under this descriptor's [revision], which is
 * in every stamp a reading carries (CS5-D26).
 */
class TextRecognitionModel(
    val modelId: String,
    val modelVersion: Int,
    val detector: Artifact,
    val recogniser: Artifact,
    val dictionary: Artifact,
    /** The 0°/180° line classifier that finds an upside-down page (§26.11); `null` reads as before it. */
    val orientation: Artifact? = null,
) {
    /** One file of the entry, and the name a maintainer side-loads it under. */
    class Artifact(val role: String, val sideLoadName: String, val sha256: String, val byteSize: Long)

    val artifacts: List<Artifact> get() = listOfNotNull(detector, recogniser, dictionary, orientation)

    /** What a reading's stamp names: a new model reads every OCR'd document once (CS5-D26). */
    val revision: String get() = "$modelId-$modelVersion"

    companion object {
        /**
         * The catalog runtime of this engine. ⚠⚠ Its own, never plain `onnx`: only a device whose
         * build runs this engine and has no OS engine of its own (Vision) claims it, so a Mac is
         * never offered a download it would not use.
         */
        const val RUNTIME: String = "onnx+ocr"

        private val DETECTOR = Artifact(
            role = ModelArtifactRole.TEXT_DETECTOR,
            sideLoadName = "ppocr-v5-mobile-latin.detector.onnx",
            sha256 = "4d97c44a20d30a81aad087d6a396b08f786c4635742afc391f6621f5c6ae78ae",
            byteSize = 4_819_576L,
        )
        private val RECOGNISER = Artifact(
            role = ModelArtifactRole.TEXT_RECOGNISER,
            sideLoadName = "ppocr-v5-mobile-latin.recogniser.onnx",
            sha256 = "b20bd37c168a570f583afbc8cd7925603890efbcdc000a59e22c269d160b5f5a",
            byteSize = 7_904_513L,
        )
        private val DICTIONARY = Artifact(
            role = ModelArtifactRole.TEXT_DICTIONARY,
            sideLoadName = "ppocr-v5-mobile-latin.dictionary.txt",
            sha256 = "3c0a8a79b612653c25f765271714f71281e4e955962c153e272b7b8c1d2b13ff",
            byteSize = 1_634L,
        )

        /**
         * PP-OCRv5 mobile: the multilingual detector and the Latin recogniser, from RapidOCR's ONNX
         * conversion at v3.10.0 (Apache-2.0, §26.5). The dictionary has 502 characters. Version 1 of
         * the entry, as first published: no orientation classifier.
         */
        val PpOcrV5MobileLatin = TextRecognitionModel(
            modelId = "ppocr-v5-mobile-latin",
            modelVersion = 1,
            detector = DETECTOR,
            recogniser = RECOGNISER,
            dictionary = DICTIONARY,
        )

        /**
         * Version 2 (§26.11, CS5-D32): version 1's three files, byte for byte, and PP-OCR's text-line
         * orientation classifier (PP-LCNet x0.25, `ch_PP-LCNet_x0_25_textline_ori_cls_mobile.onnx`
         * from the same repository and tag, Apache-2.0).
         */
        val PpOcrV5MobileLatinOriented = TextRecognitionModel(
            modelId = "ppocr-v5-mobile-latin",
            modelVersion = 2,
            detector = DETECTOR,
            recogniser = RECOGNISER,
            dictionary = DICTIONARY,
            orientation = Artifact(
                role = ModelArtifactRole.TEXT_ORIENTATION,
                sideLoadName = "ppocr-v5-mobile-latin.orientation.onnx",
                sha256 = "54379ae5174d026780215fc748a7f31910dee36818e63d49e17dc598ecc82df7",
                byteSize = 1_018_508L,
            ),
        )

        /**
         * Every version this build reads with, newest first. ⚠⚠ Version 1 stays: a device that has not
         * taken the update, or a catalog not yet re-signed with version 2, reads exactly as before
         * rather than not at all. Each names its own revision, so version 2 landing re-reads what
         * version 1 read.
         */
        val PpOcrV5MobileLatinVersions: List<TextRecognitionModel> = listOf(PpOcrV5MobileLatinOriented, PpOcrV5MobileLatin)
    }
}
