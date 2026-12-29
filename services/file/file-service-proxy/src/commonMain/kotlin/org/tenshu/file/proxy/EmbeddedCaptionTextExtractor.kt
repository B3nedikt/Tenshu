package org.tenshu.file.proxy

import org.tenshu.core.file.readMediaMetadata

/**
 * A photo's own caption, as its text layer (`photos-embedded-captions.md` CAP-D4): the XMP, IPTC or
 * EXIF description `readMediaMetadata` reads (CAP-D2), so a photo is found by what somebody wrote
 * about it.
 *
 * ⚠⚠ **No model, no pixels.** It is in the plain set every device has
 * ([TextExtractors.Default]), under `TEXT_IN_DOCUMENTS` like any document's text. So a walk with
 * `TEXT_IN_IMAGES` off now lists images too, which CS5-D14 had said it never did. The read is a
 * prefix of [MAX_BYTES], once per content: the metadata comes before the image data in every
 * container this reads.
 *
 * ⚠ What it gives:
 * - the caption is the document's text and its text-layer slot ([TextExtraction.Text.layerGiven]);
 * - a photo with no caption is blank text and **no** layer, so nothing is published for it. A
 *   library of uncaptioned photos must not become a library of empty blobs in the realm;
 * - no amounts: a caption's "45 €" is not money spent (CS5-D13 counts only a receipt's), so its
 *   mention text is empty.
 */
class EmbeddedCaptionTextExtractor : TextExtractor {

    override val id: String = ID

    /** ⚠ Raise it when the reader changes what it finds in the same bytes: every image is read again. */
    override val version: Int = VERSION

    override val kind: TextKind = TextKind.TEXT_LAYER

    override val maxBytes: Int = MAX_BYTES

    override val prefixIsWhole: Boolean = true

    override fun handles(fileName: String): Boolean =
        fileName.substringAfterLast('.', "").lowercase() in OcrImages.EXTENSIONS

    override fun extract(bytes: ByteArray, cutShort: Boolean): TextExtraction {
        val caption = captionOf(bytes)
        return TextExtraction.Text(
            text = caption.orEmpty(),
            mentionText = "",
            layerGiven = true,
            layer = caption,
        )
    }

    companion object {
        const val ID = "embeddedCaption"
        const val VERSION = 1

        /**
         * ⚠ Enough for every container's metadata segments. A JPEG's are each under 64 KiB and come
         * first; an iPhone HEIC's `meta` box is at the front. A PNG whose XMP follows its image data
         * is the one case a prefix misses.
         */
        const val MAX_BYTES = 256 * 1024

        /** `null` for no caption, and for bytes that are not an image at all: the parser never throws. */
        internal fun captionOf(bytes: ByteArray): String? = readMediaMetadata(bytes).description
    }
}

/**
 * An image OCR reader that also reads the photo's caption (`photos-embedded-captions.md` CAP-D4).
 *
 * ⚠⚠ Why a wrapper rather than two readers. The walk gives each document ONE extractor, the first
 * that claims its name, and the OCR set goes ahead of the plain set. With `TEXT_IN_IMAGES` on, the
 * image OCR reader would take every photo and the caption would be lost. So the OCR reader carries
 * the caption itself, the way a mixed PDF's reader carries its text layer beside its OCR text
 * (CS5-D10, §24.10):
 * - the document's text is the caption and the OCR text together, so the OCR slot holds the whole
 *   document as it does for a PDF, and a device indexing from that slot finds the caption;
 * - the text-layer slot is the caption alone, so a device without OCR, or one that switched
 *   `TEXT_IN_IMAGES` off realm-wide, still finds it.
 *
 * ⚠ Its id is the reader's plus [CAPTION_SUFFIX], so every image an OCR reader stamped is read once
 * more when this ships: with OCR, which is the slow part. A one-time cost on idle and charging.
 *
 * ⚠ The mention text is the OCR text alone, so a caption's amounts count nowhere, and the pixel mark
 * a `TEXT_IN_IMAGES` off finds (CS5-D6) stays on the receipt's own.
 */
class CaptionedImageOcrExtractor(private val ocr: TextExtractor) : TextExtractor {

    override val id: String = ocr.id + CAPTION_SUFFIX

    override val version: Int = ocr.version

    override val kind: TextKind = ocr.kind

    override val maxBytes: Int = ocr.maxBytes

    override val prefixIsWhole: Boolean = ocr.prefixIsWhole

    override fun handles(fileName: String): Boolean = ocr.handles(fileName)

    override fun extract(bytes: ByteArray, cutShort: Boolean): TextExtraction {
        val caption = EmbeddedCaptionTextExtractor.captionOf(bytes)
        return when (val read = ocr.extract(bytes, cutShort)) {
            // ⚠⚠ The mention text stays the OCR text alone: a caption's "Total 300 €" must neither be
            // a spending row nor supply the total a photo's own amounts need (CS5-D13).
            // Given, so it is marked as still read from pixels where the reader's own was implied.
            is TextExtraction.Text -> read.copy(
                text = joined(caption, read.text),
                mentionText = read.mentionText ?: read.text,
                mentionTextFromPixels = read.mentionTextFromPixels || read.mentionText == null,
                layerGiven = true,
                layer = caption,
            )
            // ⚠ The pixels could not be read for good (too large, not decodable): the caption still
            // can, and it is stamped as the photo's text, as the failure would have been.
            is TextExtraction.Failed ->
                if (caption == null) {
                    read
                } else {
                    TextExtraction.Text(
                        text = caption,
                        kind = TextKind.TEXT_LAYER,
                        mentionText = "",
                        layerGiven = true,
                        layer = caption,
                    )
                }
            // ⚠ Unstamped, so read again: the next pass gets the OCR text AND the caption.
            is TextExtraction.NotNow -> read
        }
    }

    private fun joined(caption: String?, ocrText: String): String = when {
        caption == null -> ocrText
        ocrText.isBlank() -> caption
        else -> "$caption\n\n$ocrText"
    }

    companion object {
        const val CAPTION_SUFFIX = "+caption${EmbeddedCaptionTextExtractor.VERSION}"

        /** Whether text made by [producer], a stamp token, already holds the caption. */
        fun carriesCaption(producer: String): Boolean = CAPTION_SUFFIX in producer

        /**
         * [extractors] with every image OCR reader wrapped. ⚠ Only OCR readers that read images: a
         * PDF's keeps its id, so the scans already read are not read again for nothing, and the
         * plain caption reader, which claims images too, is never wrapped in itself.
         */
        fun wrapImageReaders(extractors: List<TextExtractor>): List<TextExtractor> = extractors.map { extractor ->
            if (extractor is CaptionedImageOcrExtractor || extractor.kind != TextKind.OCR) return@map extractor
            val readsImages = OcrImages.EXTENSIONS.any { extractor.handles("image.$it") }
            if (readsImages) CaptionedImageOcrExtractor(extractor) else extractor
        }
    }
}
