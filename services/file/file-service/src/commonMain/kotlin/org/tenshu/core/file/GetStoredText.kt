package org.tenshu.core.file

import org.tenshu.core.Operation
import org.tenshu.core.TByteArray
import org.tenshu.core.core.findOperation
import org.tenshu.core.schema.OperationSchema
import org.tenshu.core.schema.composite
import org.tenshu.core.schema.operation
import org.tenshu.core.schema.string
import org.tenshu.core.schema.toType
import org.tenshu.core.trait.TerminalOperation

/** Recorded by [File.TextLayer]'s template: the stored text blob of one kind, or null when absent here. */
fun File.getStoredText(kind: String): TByteArray =
    findOperation<GetStoredText>(GetStoredText.ID).getStoredText(this, kind)

/**
 * The resolver behind the extracted-text slots (`drive-content-search.md` §24): reads the blob a
 * device stored under the file's `contentId`, **local bytes only**. Like [GetStoredThumbnail] it
 * never fetches; landing the blob is the on-demand resolution's job.
 *
 * The blob is an [ExtractedTextCodec] encoding, still sealed-free here: the content plane decrypts
 * before it writes.
 */
interface GetStoredText : Operation {

    override val schema: OperationSchema
        get() = Schema

    fun getStoredText(file: File, kind: String): TByteArray

    companion object {
        const val ID = "tenshu/file/getStoredText"

        /** The document's own text, read from its text layer — [File.TextLayer]. */
        const val KIND_LAYER = "layer"

        /** The document's text as read with OCR, its scanned pages included — [File.TextOcr]. */
        const val KIND_OCR = "ocr"

        val Schema = operation(
            id = ID,
            receiver = File.Schema.toType(),
            params = {
                composite(id = Params.FILE, type = File.Schema)
                string(id = Params.KIND)
            },
            traits = listOf(TerminalOperation.Schema),
        )
    }

    object Params {
        const val FILE = "$ID/file"
        const val KIND = "$ID/kind"
    }
}
