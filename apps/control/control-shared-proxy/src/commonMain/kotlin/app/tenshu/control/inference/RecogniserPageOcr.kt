package app.tenshu.control.inference

import org.tenshu.file.proxy.OcrPiece
import org.tenshu.file.proxy.PageOcr
import org.tenshu.inference.proxy.TextRecogniser

/**
 * A model this device downloaded, as the page reader the OCR extractors take
 * (`drive-content-search.md` CS5-D23): the inference module's engine and the file module's seam do
 * not see each other, and Control sees both.
 *
 * ⚠⚠ [id] is the [revision] the model had when the walk began: it is in every stamp this reader
 * writes (CS5-D26), so a reader is made per walk, never kept across a download.
 */
class RecogniserPageOcr(private val recogniser: TextRecogniser, revision: String) : PageOcr {

    override val id: String = revision

    /** ⚠ Throws when the model cannot run, which the extractors turn into "not now" (CS5-D9). */
    override fun read(width: Int, height: Int, argb: IntArray): List<OcrPiece> =
        recogniser.read(width, height, argb).map { piece ->
            OcrPiece(
                text = piece.text,
                confidence = piece.confidence,
                left = piece.left,
                top = piece.top,
                width = piece.width,
                height = piece.height,
            )
        }

    companion object {
        /** The reader for the model [recogniser] has now, or `null` while it has none. */
        fun current(recogniser: TextRecogniser): RecogniserPageOcr? =
            recogniser.revision()?.let { RecogniserPageOcr(recogniser, it) }
    }
}
